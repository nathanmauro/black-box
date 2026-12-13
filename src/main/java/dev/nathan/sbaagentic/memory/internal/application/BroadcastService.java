package dev.nathan.sbaagentic.memory.internal.application;

import dev.nathan.sbaagentic.memory.BroadcastChanged;
import dev.nathan.sbaagentic.memory.ProjectBroadcast;
import dev.nathan.sbaagentic.memory.internal.application.port.BroadcastStore;
import dev.nathan.sbaagentic.memory.internal.application.port.BroadcastStore.StoredBroadcast;
import dev.nathan.sbaagentic.memory.internal.application.port.BroadcastStore.Visibility;
import dev.nathan.sbaagentic.memory.internal.domain.BroadcastDigest;
import dev.nathan.sbaagentic.memory.internal.domain.BroadcastKind;
import dev.nathan.sbaagentic.memory.internal.domain.BroadcastSeverity;
import dev.nathan.sbaagentic.memory.internal.domain.ContinuationText;
import dev.nathan.sbaagentic.memory.internal.domain.SessionStartState;
import dev.nathan.sbaagentic.project.ProjectKey;
import dev.nathan.sbaagentic.recording.BranchHandoffs;
import dev.nathan.sbaagentic.recording.IngestionRedactor;
import dev.nathan.sbaagentic.recording.ProjectScopeResolver;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Per-project broadcasts: the mutable live set every concurrent or newly started session in a
 * project should see. Decisions are immutable and handoffs are snapshots; a broadcast is added,
 * refreshed by key, and subtracted when its condition ends.
 *
 * <p>Tentacles carry the "started but not finished" contract: only an explicit clear closes one.
 * A tentacle's TTL hides it from recall once it lapses, but the stale sweep keeps reporting it, so
 * an unfinished thread can fall out of view without falling out of tracking.
 */
@Service
public class BroadcastService implements RecallBroadcastSource {

    static final int MAX_MESSAGE_CHARS = 280;
    static final int MAX_TTL_HOURS = 24 * 365;
    static final int DEFAULT_STALE_AFTER_HOURS = 72;
    static final int DEFAULT_LIST_LIMIT = 50;
    static final int MAX_LIST_LIMIT = 200;

    private static final int MAX_REASON_CHARS = 500;
    private static final Pattern KEY = Pattern.compile("[a-z0-9][a-z0-9._:-]{0,79}");

    private final IngestionRedactor redactor;
    private final BroadcastStore store;
    private final BranchHandoffs handoffs;
    private final ProjectScopeResolver projects;
    private final Clock clock;
    private final ApplicationEventPublisher events;

    public BroadcastService(
            BroadcastStore store,
            ProjectScopeResolver projects,
            BranchHandoffs handoffs,
            Clock clock,
            ApplicationEventPublisher events,
            IngestionRedactor redactor) {
        this.redactor = redactor;
        this.handoffs = handoffs;
        this.store = store;
        this.projects = projects;
        this.clock = clock;
        this.events = events;
    }

    @Transactional
    public ProjectBroadcast set(BroadcastUpsert command) {
        if (command == null) {
            throw new IllegalArgumentException("Broadcast request is required.");
        }
        Instant now = now();
        BroadcastKind kind = BroadcastKind.parseOrDefault(command.kind());
        BroadcastSeverity severity = BroadcastSeverity.parseOrDefault(command.severity(), kind.defaultSeverity());

        Instant followUp = followUpAt(command.followUpAt());
        List<String> scopes = requiredScopes(command.repo());
        String key = key(command.key());
        var opener = ReportedBroadcastActor.read(command.source(), command.clientSessionId(), redactor);
        StoredBroadcast candidate = new StoredBroadcast(
                UUID.randomUUID().toString(),
                store.scopeForKey(scopes, ProjectKey.of(command.repo()).value(), key),
                key,
                kind.wireName(),
                storedText(message(command.message()), MAX_MESSAGE_CHARS),
                severity.wireName(),
                opener.displaySource(),
                opener.clientSessionId(),
                now,
                now,
                expiresAt(kind, command.ttlHours(), followUp, now),
                command.ttlHours() != null,
                followUp,
                null,
                null,
                null);

        ProjectBroadcast saved = view(store.upsert(candidate, scopes, opener), now, defaultStaleAfter());
        announce(saved, BroadcastChanged.CHANGE_SET);

        return saved;
    }

    @Transactional
    public BroadcastClearResult clear(BroadcastClear command) {
        if (command == null) {
            throw new IllegalArgumentException("Clear request is required.");
        }
        Instant now = now();
        List<String> scopes = requiredScopes(command.repo());
        String key = key(command.key());
        String scope = store.scopeForKey(scopes, ProjectKey.of(command.repo()).value(), key);
        var actor = ReportedBroadcastActor.read(command.source(), command.clientSessionId(), redactor);
        String reason = storedText(bounded(command.reason(), MAX_REASON_CHARS, "reason"), MAX_REASON_CHARS);

        var closed = store.clear(scope, key, now, actor, reason);
        if (closed.isPresent()) {
            ProjectBroadcast cleared = view(closed.get(), now, defaultStaleAfter());
            announce(cleared, BroadcastChanged.CHANGE_CLEARED);

            return new BroadcastClearResult(scope, key, true, cleared);
        }

        // Idempotent: a repeated clear reports the earlier one instead of failing.
        ProjectBroadcast previous = store.latestCleared(scope, key)
                .map(row -> view(row, now, defaultStaleAfter()))
                .orElse(null);

        return new BroadcastClearResult(scope, key, false, previous);
    }

    /** Reviews one displayed revision without reopening a cleared row or replacing an agent's message. */
    @Transactional
    public Optional<ProjectBroadcast> review(String id, Instant expected, String action) {
        return review(id, expected, action, null, null);
    }

    @Transactional
    public Optional<ProjectBroadcast> review(
            String id, Instant expected, String action, String source, String session) {
        if (expected == null || action == null) {
            throw new IllegalArgumentException("expectedUpdatedAt and action are required.");
        }
        if (!expected.equals(expected.truncatedTo(ChronoUnit.MILLIS))) {
            return Optional.empty();
        }
        Instant now = now();
        var actor = ReportedBroadcastActor.read(source, session, redactor);
        Optional<StoredBroadcast> changed =
                switch (action) {
                    case "renew" -> renew(id, expected, now);
                    case "resolve" -> store.clearReviewed(id, expected, now, "resolved", actor);
                    case "abandon" -> store.clearReviewed(id, expected, now, "abandoned", actor);
                    default -> throw new IllegalArgumentException("action must be renew, resolve, or abandon.");
                };

        return changed.map(row -> {
            ProjectBroadcast result = view(row, now, defaultStaleAfter());
            announce(result, row.clearedAt() == null ? BroadcastChanged.CHANGE_SET : BroadcastChanged.CHANGE_CLEARED);

            return result;
        });
    }

    private Optional<StoredBroadcast> renew(String id, Instant expected, Instant now) {
        var observed = store.byId(id).filter(row -> row.clearedAt() == null && expected.equals(row.updatedAt()));
        if (observed.isEmpty()) {
            return Optional.empty();
        }
        StoredBroadcast row = observed.get();
        Instant updated = now.isAfter(expected) ? now : expected.plusMillis(1);
        Instant previousExpiry = BroadcastKind.effectiveExpiry(row.kind(), row.updatedAt(), row.expiresAt());
        Instant expires =
                previousExpiry == null ? null : updated.plus(Duration.between(row.updatedAt(), previousExpiry));
        Instant followUp = row.followUpAt();
        if (followUp != null && !followUp.isAfter(updated)) {
            followUp = updated.plus(defaultStaleAfter());
        }

        return store.renew(id, expected, updated, expires, followUp);
    }

    public BroadcastListResponse list(BroadcastListQuery query) {
        BroadcastListQuery filters =
                query == null ? new BroadcastListQuery(null, null, null, null, null, null, null) : query;
        Instant now = now();
        boolean allProjects = Boolean.TRUE.equals(filters.allProjects());
        boolean staleOnly = Boolean.TRUE.equals(filters.staleOnly());
        int staleAfterHours = staleAfterHours(filters.staleAfterHours());
        Duration staleAfter = Duration.ofHours(staleAfterHours);

        List<String> scopes = allProjects ? null : requiredScopes(filters.project());
        String kind = kindFilter(filters.kind(), staleOnly);
        Visibility visibility = staleOnly
                ? Visibility.STALE
                : Boolean.TRUE.equals(filters.includeCleared()) ? Visibility.ALL : Visibility.OPEN;
        List<ProjectBroadcast> page =
                store
                        .find(scopes, kind, visibility, now, now.minus(staleAfter), listLimit(filters.limit()))
                        .rows()
                        .stream()
                        .map(row -> view(row, now, staleAfter))
                        .toList();

        return new BroadcastListResponse(page, page.size(), staleAfterHours, now);
    }

    @Transactional(readOnly = true)
    public SessionStartState sessionStart(String project, boolean subagent, String branch, String repoRoot) {
        ProjectScopeResolver aliases = projects.snapshot();
        List<String> scopes = SessionStartScopes.forDirectory(project, repoRoot, path -> requiredScopes(path, aliases));
        Instant now = clock.instant();
        Optional<String> nextAction = Optional.empty();
        Instant cutoff = now.minus(defaultStaleAfter());
        List<StoredBroadcast> rows = new ArrayList<>(
                store.find(scopes, "hazard", Visibility.ACTIVE, now, cutoff, 8).rows());
        if (!subagent) {
            if (BranchHandoffs.valid(branch)) {
                nextAction = handoffs.nextAction(scopes, branch, now.minus(Duration.ofDays(3)), now);
            }
            rows.addAll(store.find(scopes, "invariant", Visibility.ACTIVE, now, cutoff, 3)
                    .rows());
            rows.addAll(store.find(scopes, "tentacle", Visibility.UPCOMING, now, now.plus(Duration.ofDays(1)), 3)
                    .rows());
        }

        return SessionStartState.from(
                rows.stream().map(row -> view(row, now, defaultStaleAfter())).toList(), nextAction, subagent);
    }

    @Override
    public BroadcastDigest digestFor(List<String> projectScopes) {
        if (projectScopes == null || projectScopes.isEmpty()) {
            return BroadcastDigest.EMPTY;
        }
        Instant now = now();
        Set<String> scopes = new LinkedHashSet<>();
        for (String scope : projectScopes) {
            if (scope != null && !scope.isBlank()) {
                scopes.add(ProjectKey.of(scope).value());
            }
        }
        if (scopes.isEmpty()) {
            return BroadcastDigest.EMPTY;
        }

        var page = store.find(
                scopes, null, Visibility.ACTIVE, now, now.minus(defaultStaleAfter()), BroadcastDigest.MAX_ITEMS);
        List<ProjectBroadcast> active = page.rows().stream()
                .map(row -> view(row, now, defaultStaleAfter()))
                .toList();
        var digest = BroadcastDigest.select(active);

        return new BroadcastDigest(digest.items(), page.omittedFromRecallPage() + digest.omitted());
    }

    // Listeners that touch live clients run after commit, so a refresh never reads ahead of it.
    private void announce(ProjectBroadcast broadcast, String change) {
        events.publishEvent(new BroadcastChanged(broadcast.projectScope(), broadcast.key(), broadcast.kind(), change));
    }

    private ProjectBroadcast view(StoredBroadcast row, Instant now, Duration staleAfter) {
        Instant expiry = BroadcastKind.effectiveExpiry(row.kind(), row.updatedAt(), row.expiresAt());

        return new ProjectBroadcast(
                row.id(),
                row.projectScope(),
                row.key(),
                row.kind(),
                row.message(),
                row.severity(),
                row.source(),
                row.clientSessionId(),
                row.createdAt(),
                row.updatedAt(),
                expiry,
                row.followUpAt(),
                row.clearedAt(),
                row.clearedBy(),
                row.clearReason(),
                status(row, expiry, now),
                stale(row, now, staleAfter));
    }

    private static String status(StoredBroadcast row, Instant expiry, Instant now) {
        if (row.clearedAt() != null) {
            return ProjectBroadcast.STATUS_CLEARED;
        }
        if (expiry != null && !expiry.isAfter(now)) {
            return ProjectBroadcast.STATUS_EXPIRED;
        }

        return ProjectBroadcast.STATUS_ACTIVE;
    }

    /**
     * A tentacle is stale when it lapsed while still open, when its explicit follow-up has passed,
     * or, with no follow-up set, when nobody has touched it within the threshold. An explicit
     * follow-up overrides the age rule: the agent that set it already said when to look again.
     */
    private static boolean stale(StoredBroadcast row, Instant now, Duration staleAfter) {
        if (row.clearedAt() != null || !BroadcastKind.TENTACLE.wireName().equals(row.kind())) {
            return false;
        }
        if (expired(row, now)) {
            return true;
        }
        if (row.followUpAt() != null) {
            return !row.followUpAt().isAfter(now);
        }

        // Legacy finite TTLs were always explicit for tentacles. An old NULL TTL carries no
        // evidence of whether the writer chose sticky or simply accepted the previous default.
        boolean explicit = row.ttlExplicit() != null ? row.ttlExplicit() : row.expiresAt() != null;

        return !explicit && !row.updatedAt().plus(staleAfter).isAfter(now);
    }

    private static boolean expired(StoredBroadcast row, Instant now) {
        return row.expiresAt() != null && !row.expiresAt().isAfter(now);
    }

    private List<String> requiredScopes(String project) {
        return requiredScopes(project, projects);
    }

    private static List<String> requiredScopes(String project, ProjectScopeResolver aliases) {
        if (project == null || project.isBlank()) {
            throw new IllegalArgumentException("repo or project is required unless allProjects is true.");
        }
        Set<String> scopes = new LinkedHashSet<>();
        List<String> resolved = aliases.scopesFor(project.strip());
        if (resolved != null) {
            resolved.forEach(scope -> scopes.add(ProjectKey.of(scope).value()));
        }
        scopes.add(ProjectKey.of(project).value());

        return List.copyOf(scopes);
    }

    private static String kindFilter(String kind, boolean staleOnly) {
        if (kind == null || kind.isBlank()) {
            return staleOnly ? BroadcastKind.TENTACLE.wireName() : null;
        }
        BroadcastKind parsed = BroadcastKind.parse(kind);
        if (staleOnly && parsed != BroadcastKind.TENTACLE) {
            throw new IllegalArgumentException("staleOnly applies to tentacles only.");
        }

        return parsed.wireName();
    }

    private static String key(String value) {
        String normalized = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        if (!KEY.matcher(normalized).matches()) {
            throw new IllegalArgumentException(
                    "key must be a slug of 1-80 characters: letters, digits, '.', '_', ':', or '-'.");
        }

        return normalized;
    }

    private String storedText(String value, int limit) {
        // A redaction marker can expand a short credential. Bound the result after masking.
        return value == null ? null : ContinuationText.clip(redactor.redact(value), limit);
    }

    private static String message(String value) {
        String stripped = value == null ? "" : value.strip();
        if (stripped.isEmpty()) {
            throw new IllegalArgumentException("message is required.");
        }
        if (stripped.length() > MAX_MESSAGE_CHARS) {
            throw new IllegalArgumentException("message must be at most " + MAX_MESSAGE_CHARS
                    + " characters; put detail in a handoff or observation and reference it.");
        }

        return stripped;
    }

    private static String bounded(String value, int maxChars, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String stripped = value.strip();
        if (stripped.length() > maxChars) {
            throw new IllegalArgumentException(field + " must be at most " + maxChars + " characters.");
        }

        return stripped;
    }

    private static Instant expiresAt(BroadcastKind kind, Integer ttlHours, Instant followUp, Instant now) {
        if (ttlHours == null) {
            if (kind == BroadcastKind.TENTACLE && followUp != null) return null;

            return kind.defaultTtl().map(now::plus).orElse(null);
        }
        if (ttlHours < 0 || ttlHours > MAX_TTL_HOURS) {
            throw new IllegalArgumentException("ttlHours must be between 0 and " + MAX_TTL_HOURS + ".");
        }

        Instant requested = ttlHours == 0 ? null : now.plus(ttlHours, ChronoUnit.HOURS);

        return BroadcastKind.effectiveExpiry(kind.wireName(), now, requested);
    }

    static Instant followUpAt(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String stripped = value.strip();
        try {
            return OffsetDateTime.parse(stripped).toInstant().truncatedTo(ChronoUnit.MILLIS);
        } catch (DateTimeException ignored) {
            // Fall through to a bare date.
        }
        try {
            return LocalDate.parse(stripped).atStartOfDay().toInstant(ZoneOffset.UTC);
        } catch (DateTimeException ex) {
            throw new IllegalArgumentException("followUpAt must be an ISO-8601 date-time with offset or a date.");
        }
    }

    private static int staleAfterHours(Integer value) {
        if (value == null || value <= 0) {
            return DEFAULT_STALE_AFTER_HOURS;
        }

        return Math.min(value, MAX_TTL_HOURS);
    }

    private static int listLimit(Integer value) {
        if (value == null || value <= 0) {
            return DEFAULT_LIST_LIMIT;
        }

        return Math.min(value, MAX_LIST_LIMIT);
    }

    private static Duration defaultStaleAfter() {
        return Duration.ofHours(DEFAULT_STALE_AFTER_HOURS);
    }

    /** Stored timestamps have millisecond precision, so reads compare equal to what was written. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }
}
