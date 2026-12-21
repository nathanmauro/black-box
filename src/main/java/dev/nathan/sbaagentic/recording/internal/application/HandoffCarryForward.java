package dev.nathan.sbaagentic.recording.internal.application;

import dev.nathan.sbaagentic.recording.OpenLoopOperations;
import dev.nathan.sbaagentic.recording.UnaccountedLoops;
import dev.nathan.sbaagentic.recording.internal.application.port.HandoffHistory;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Handoff;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Origin;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.stereotype.Service;

/**
 * Finds the handoffs a new one replaces, and lists the loops no handoff has closed.
 *
 * <p>Carry-forward runs for every session unless the settings narrow it. The patterns let an operator
 * limit it to some sessions or repos while trying it out; the read side lists every session either way.
 */
@Service
@EnableConfigurationProperties(HandoffCarryForward.Settings.class)
public class HandoffCarryForward implements OpenLoopOperations {

    static final int SESSION_HISTORY_LIMIT = 500;
    static final int NAMED_LIMIT = 50;
    static final int LATER_LIMIT = 200;
    static final int UNACCOUNTED_SCAN_LIMIT = 20_000;

    /**
     * Handoff carry-forward settings.
     *
     * @param carryForward whether new handoffs carry earlier open loops forward at all
     * @param checkpointPattern a regex found in the opening of a hook-filed checkpoint's summary;
     *     blank means no handoff is treated as a checkpoint
     * @param sessionPattern when set, carry only for client session ids it fully matches
     * @param repoPattern when set, carry only for repos it fully matches
     */
    @ConfigurationProperties("sba.handoffs")
    public record Settings(
            @DefaultValue("true") boolean carryForward,
            String checkpointPattern,
            String sessionPattern,
            String repoPattern) {

        public static Settings defaults() {
            return new Settings(true, null, null, null);
        }
    }

    private final HandoffHistory history;
    private final Clock clock;
    private final boolean enabled;
    private final Pattern checkpoint;
    private final Pattern sessions;
    private final Pattern repos;

    @Autowired
    public HandoffCarryForward(HandoffHistory history, Settings settings, Clock clock) {
        this.history = history;
        this.clock = clock;
        this.enabled = settings.carryForward();
        this.checkpoint = compile("sba.handoffs.checkpoint-pattern", settings.checkpointPattern(), Pattern.MULTILINE);
        this.sessions = compile("sba.handoffs.session-pattern", settings.sessionPattern(), 0);
        this.repos = compile("sba.handoffs.repo-pattern", settings.repoPattern(), 0);
    }

    public HandoffCarryForward(HandoffHistory history, Settings settings) {
        this(history, settings, Clock.systemUTC());
    }

    /** Whether a handoff from this session and repo carries earlier loops forward. */
    public boolean appliesTo(String clientSessionId, String repo) {
        if (!enabled) {
            return false;
        }
        if (sessions != null
                && (clientSessionId == null
                        || !sessions.matcher(clientSessionId).matches())) {
            return false;
        }

        return repos == null || (repo != null && repos.matcher(repo.strip()).matches());
    }

    public boolean isCheckpoint(String contextSummary) {
        return HandoffLoops.isCheckpoint(contextSummary, checkpoint);
    }

    /**
     * The handoffs a new handoff replaces: its session's current one, and for an authored handoff any
     * other session's current handoff whose short id its summary names.
     */
    public List<Handoff> predecessors(String clientSessionId, String contextSummary) {
        boolean newIsCheckpoint = isCheckpoint(contextSummary);
        List<Handoff> session = history.sessionHandoffs(clientSessionId, SESSION_HISTORY_LIMIT);
        Optional<Handoff> authored = firstAuthored(session);
        List<Handoff> out = new ArrayList<>();

        if (newIsCheckpoint) {
            // A checkpoint replaces only an earlier checkpoint of a session that wrote no handoff itself.
            if (authored.isEmpty() && !session.isEmpty()) {
                out.add(session.getFirst());
            }

            return out;
        }

        if (authored.isPresent()) {
            if (!namedLater(authored.get())) {
                out.add(authored.get());
            }
        } else if (!session.isEmpty()) {
            out.add(session.getFirst());
        }

        for (Handoff named : history.namedIn(contextSummary, NAMED_LIMIT)) {
            if (isSuccessorTarget(named, clientSessionId, contextSummary, out)) {
                out.add(named);
            }
        }

        return out;
    }

    @Override
    public UnaccountedLoops unaccounted(String repo, int withinHours, int limit) {
        int hours = Math.max(1, Math.min(withinHours <= 0 ? DEFAULT_WITHIN_HOURS : withinHours, MAX_WITHIN_HOURS));
        int cap = Math.max(1, Math.min(limit <= 0 ? DEFAULT_LIMIT : limit, MAX_LIMIT));
        Instant since = clock.instant().minus(Duration.ofHours(hours));
        String repoFilter = repo == null || repo.isBlank() ? null : stripTrailingSlash(repo.strip());

        List<Handoff> handoffs = history.since(since, UNACCOUNTED_SCAN_LIMIT);
        List<UnaccountedLoops.Item> items = new ArrayList<>();
        for (Handoff head : HandoffLoops.standing(handoffs, checkpoint)) {
            if (repoFilter != null && !underRepo(head.repo(), repoFilter)) {
                continue;
            }
            for (String loop : head.openLoops()) {
                Origin origin = head.originOf(loop);
                items.add(new UnaccountedLoops.Item(
                        loop,
                        origin.since() == null ? null : origin.since().toString(),
                        origin.eventId(),
                        head.id(),
                        head.source(),
                        head.clientSessionId(),
                        head.repo(),
                        head.carried(loop)));
            }
        }
        // Oldest first; a loop with no recorded time sorts first, since it predates the records.
        items.sort(Comparator.comparing((UnaccountedLoops.Item item) ->
                        item.since() == null ? Instant.MIN : Instant.parse(item.since()))
                .thenComparing(UnaccountedLoops.Item::handoff));
        int total = items.size();
        List<UnaccountedLoops.Item> page = items.size() > cap ? List.copyOf(items.subList(0, cap)) : List.copyOf(items);

        return new UnaccountedLoops(hours, total, total > page.size(), page);
    }

    private boolean isSuccessorTarget(Handoff named, String clientSessionId, String summary, List<Handoff> chosen) {
        String shortId = named.shortId();
        if (shortId.isEmpty() || !summary.contains(shortId)) {
            return false;
        }
        if (named.clientSessionId() != null && named.clientSessionId().equals(clientSessionId)) {
            return false;
        }
        if (isCheckpoint(named.contextSummary()) || chosen.stream().anyMatch(h -> h.id().equals(named.id()))) {
            return false;
        }
        // Only a session's current handoff can be replaced; an older one was replaced already.
        Optional<Handoff> head = firstAuthored(history.sessionHandoffs(named.clientSessionId(), SESSION_HISTORY_LIMIT));
        if (head.isEmpty() || !head.get().id().equals(named.id())) {
            return false;
        }

        return !namedLater(named);
    }

    /** Whether a later authored handoff already named this one, which took its loops over. */
    private boolean namedLater(Handoff handoff) {
        String shortId = handoff.shortId();
        if (shortId.isEmpty()) {
            return false;
        }

        return history.laterMentioning(shortId, handoff.observedAt(), LATER_LIMIT).stream()
                .anyMatch(later -> !later.id().equals(handoff.id())
                        && !isCheckpoint(later.contextSummary())
                        && later.contextSummary().contains(shortId));
    }

    private Optional<Handoff> firstAuthored(List<Handoff> newestFirst) {
        return newestFirst.stream()
                .filter(handoff -> !isCheckpoint(handoff.contextSummary()))
                .findFirst();
    }

    private static boolean underRepo(String repo, String filter) {
        if (repo == null) {
            return false;
        }
        String normalized = stripTrailingSlash(repo.strip());

        return normalized.equals(filter) || normalized.startsWith(filter + "/");
    }

    private static String stripTrailingSlash(String path) {
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static Pattern compile(String property, String regex, int flags) {
        if (regex == null || regex.isBlank()) {
            return null;
        }
        try {
            return Pattern.compile(regex, flags);
        } catch (PatternSyntaxException ex) {
            throw new IllegalArgumentException(property + " is not a valid regular expression: " + ex.getMessage(), ex);
        }
    }
}
