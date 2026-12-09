package dev.nathan.sbaagentic.project.internal.application;

import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

import dev.nathan.sbaagentic.project.ProjectAlias;
import dev.nathan.sbaagentic.project.ProjectAliasRequest;
import dev.nathan.sbaagentic.project.ProjectAliasSnapshot;
import dev.nathan.sbaagentic.project.ProjectScope;
import dev.nathan.sbaagentic.project.ProjectScopeOperations;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectAliasStore;
import dev.nathan.sbaagentic.project.internal.domain.ProjectKeyCodec;
import dev.nathan.sbaagentic.recording.EventRecorded;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ProjectAliasService implements ProjectScopeOperations {

    private static final Logger LOGGER = LoggerFactory.getLogger(ProjectAliasService.class);

    static final String MANUAL_SOURCE = "manual";
    static final String NESTED_WORKTREE_SOURCE = "nested-worktree";
    static final String GIT_COMMONDIR_SOURCE = "git-commondir";
    static final String CODEX_VOICE_SOURCE = "codex-voice";

    private static final Pattern CODEX_VOICE_FOLDER =
            Pattern.compile("(?:\\d{4}-\\d{2}-\\d{2}/realtime-voice-chat(?:-[1-9]\\d*)?"
                    + "|\\d{4}-\\d{2}-\\d{2}-new-realtime-voice-chat)");

    private record CachedAliases(long revision, long loadedAt, AliasSnapshot snapshot) {}

    private static final long SNAPSHOT_MAX_AGE_NANOS = Duration.ofSeconds(30).toNanos();
    private volatile CachedAliases cachedAliases;
    private final WorktreeDiscovery worktrees = new WorktreeDiscovery();
    private final Map<String, SessionPin> sessionPins = WorktreeDiscovery.boundedCache();

    private record SessionPin(String cwd, Long mutableRevision, WorktreeDiscovery.Observation miss) {
        boolean currentFor(String scope, ProjectAliasStore repository) {
            if (!cwd.equals(scope)) {

                return false;
            }
            if (miss != null) {

                return miss.current();
            }

            // Structural aliases are durable. Manual and voice aliases support explicit deletion.
            return mutableRevision == null || mutableRevision.longValue() == repository.revision();
        }
    }

    private final ProjectAliasStore repository;
    private final String voiceCanonicalScope;

    @Autowired
    public ProjectAliasService(
            ProjectAliasStore repository, @Value("${sba.projects.voice.canonical.scope:}") String voiceCanonicalScope) {
        this.repository = repository;
        this.voiceCanonicalScope = voiceCanonicalScope == null || voiceCanonicalScope.isBlank()
                ? null
                : requiredScope(voiceCanonicalScope, "Voice canonical scope");
        if (this.voiceCanonicalScope != null && !isCodexVoiceScope(this.voiceCanonicalScope)) {
            throw new IllegalArgumentException("Voice canonical scope must be a dated Codex voice directory");
        }
    }

    @EventListener
    @Order(10)
    public void discoverRecordedProject(EventRecorded recorded) {
        discoverVerifiedAlias(recorded.session().cwd(), recorded.session().id());
    }

    @Override
    @Transactional(readOnly = true)
    public String resolve(String scope) {

        return snapshot().resolve(scope);
    }

    @Override
    @Transactional(readOnly = true)
    public List<String> scopesFor(String scope) {

        return snapshot().scopesFor(scope);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ProjectScope> projectScopesFor(String scope) {

        return snapshot().projectScopesFor(scope);
    }

    @Override
    @Transactional(readOnly = true)
    public ProjectAliasSnapshot snapshot() {

        return currentSnapshot();
    }

    private AliasSnapshot currentSnapshot() {
        // A caller's transaction may see its own writes or an older database snapshot.
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {

            return new AliasSnapshot(repository.findAll());
        }
        long revision = repository.revision();
        long now = System.nanoTime();
        CachedAliases current = cachedAliases;
        if (current != null && current.revision() == revision && now - current.loadedAt() < SNAPSHOT_MAX_AGE_NANOS) {

            return current.snapshot();
        }
        AliasSnapshot snapshot = new AliasSnapshot(repository.findAll());
        // Unscoped discovery and READ COMMITTED can span a commit. An older read transaction
        // must never reuse that newer graph under its own revision.
        if (repository.revision() == revision) {
            cacheCommittedSnapshot(revision, now, snapshot);
        }

        return snapshot;
    }

    private synchronized void cacheCommittedSnapshot(long revision, long now, AliasSnapshot snapshot) {
        if (cachedAliases == null || cachedAliases.revision() <= revision) {
            cachedAliases = new CachedAliases(revision, now, snapshot);
        }
    }

    private <T> T mutate(Supplier<T> operation) {

        return repository.mutate(() -> {
            T result = operation.get();
            if (TransactionSynchronizationManager.isSynchronizationActive()
                    && TransactionSynchronizationManager.getSynchronizations().stream()
                            .noneMatch(sync ->
                                    sync instanceof PublishAliases publication && publication.owner() == this)) {
                TransactionSynchronizationManager.registerSynchronization(new PublishAliases());
            }

            return result;
        });
    }

    private final class PublishAliases implements TransactionSynchronization {
        private long revision;
        private AliasSnapshot snapshot;

        private ProjectAliasService owner() {

            return ProjectAliasService.this;
        }

        @Override
        public void beforeCommit(boolean readOnly) {
            // Read once after all mutations, including any savepoint rollbacks.
            revision = repository.revision();
            snapshot = new AliasSnapshot(repository.findAll());
        }

        @Override
        public void afterCommit() {
            cacheCommittedSnapshot(revision, System.nanoTime(), snapshot);
        }
    }

    public ProjectAlias put(ProjectAliasRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Project alias request is required.");
        }
        String aliasKey = requiredScope(request.aliasKey(), "Alias key");
        String requestedCanonical = requiredScope(request.canonicalKey(), "Canonical key");
        rejectProtected(aliasKey);
        rejectProtected(requestedCanonical);

        return mutate(() -> putLocked(aliasKey, requestedCanonical));
    }

    private ProjectAlias putLocked(String aliasKey, String requestedCanonical) {
        AliasSnapshot graph = new AliasSnapshot(repository.findAll());
        String canonicalKey = graph.resolve(requestedCanonical);
        if (aliasKey.equals(canonicalKey)) {
            throw new IllegalArgumentException("Alias and canonical project scopes must differ.");
        }
        Optional<ProjectAlias> inserted =
                repository.insert(UUID.randomUUID().toString(), aliasKey, canonicalKey, MANUAL_SOURCE, Instant.now());
        if (inserted.isPresent()) {

            return inserted.get();
        }
        ProjectAlias existing = repository.findByAliasKey(aliasKey).orElseThrow();
        if (requestedCanonical.equals(existing.canonicalKey())
                || canonicalKey.equals(graph.resolve(existing.canonicalKey()))) {

            return existing;
        }
        throw new ResponseStatusException(CONFLICT, "Project scope is already aliased to " + existing.canonicalKey());
    }

    public void delete(String aliasKey) {
        String normalized = requiredScope(aliasKey, "Alias key");
        mutate(() -> {
            ProjectAlias existing = repository
                    .findByAliasKey(normalized)
                    .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "Unknown project alias: " + normalized));
            if (!MANUAL_SOURCE.equals(existing.source()) && !CODEX_VOICE_SOURCE.equals(existing.source())) {
                throw new ResponseStatusException(CONFLICT, "Git worktree project aliases cannot be deleted.");
            }
            if (repository.delete(normalized) == 0) {
                throw new ResponseStatusException(NOT_FOUND, "Unknown project alias: " + normalized);
            }

            return null;
        });
    }

    /**
     * Persists only aliases whose owning repository is encoded by the worktree itself and backed by
     * Git metadata. Ambiguous basename-only layouts (for example
     * {@code ~/.codex/worktrees/<id>/<name>}) are deliberately left untouched unless their
     * still-existing Git metadata identifies a common directory.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void discoverVerifiedAliases() {
        List<String> scopes = repository.distinctObservedScopes();
        if (scopes.isEmpty()) {

            return;
        }
        AliasSnapshot known = currentSnapshot();
        for (String observedScope : scopes) {
            if (!known.hasAlias(observedScope)) {
                discoverVerifiedAlias(observedScope);
            }
        }
    }

    public void discoverVerifiedAlias(String observedScope) {
        discoverVerifiedAlias(observedScope, null);
    }

    private void discoverVerifiedAlias(String observedScope, String sessionId) {
        try {
            if (observedScope == null || observedScope.isBlank() || protectedScope(observedScope)) {

                return;
            }
            String cwd = ProjectKeyCodec.canonicalize(observedScope);
            // Pins are shared between requests. A caller's uncommitted work or old snapshot
            // must neither consume nor publish one.
            boolean pin = sessionId != null && !TransactionSynchronizationManager.isActualTransactionActive();
            SessionPin previous = pin ? sessionPins.get(sessionId) : null;
            if (previous != null && previous.currentFor(cwd, repository)) {

                return;
            }

            long revision = pin ? repository.revision() : 0;
            Optional<ProjectAlias> existing = repository.findByAliasKey(cwd);
            if (existing.isEmpty()) {
                if (voiceCanonicalScope != null && isCodexVoiceScope(cwd)) {
                    existing = persistDiscovered(cwd, voiceCanonicalScope, CODEX_VOICE_SOURCE);
                } else {
                    var observed = worktrees.lookup(cwd, sessionId == null);
                    if (observed.owner() == null) {
                        if (pin) {
                            sessionPins.put(sessionId, new SessionPin(cwd, null, observed));
                        }

                        return;
                    }
                    existing = persistDiscovered(cwd, observed.owner(), observed.source());
                }
            }
            if (pin && existing.isPresent()) {
                String source = existing.get().source();
                boolean structural = GIT_COMMONDIR_SOURCE.equals(source) || NESTED_WORKTREE_SOURCE.equals(source);
                sessionPins.put(sessionId, new SessionPin(cwd, structural ? null : revision, null));
            }
        } catch (RuntimeException ex) {
            // Discovery runs after recording. A historical or inaccessible cwd must stay usable.
            LOGGER.warn("Unable to discover a verified project alias for scope {}", observedScope, ex);
        }
    }

    private Optional<ProjectAlias> persistDiscovered(String aliasScope, String canonicalScope, String source) {
        String aliasKey = ProjectKeyCodec.canonicalize(aliasScope);
        String canonicalKey = ProjectKeyCodec.canonicalize(canonicalScope);
        if (protectedScope(aliasKey) || protectedScope(canonicalKey) || aliasKey.equals(canonicalKey)) {

            return Optional.empty();
        }

        return mutate(() -> {
            AliasSnapshot graph = new AliasSnapshot(repository.findAll());
            if (aliasKey.equals(graph.resolve(canonicalKey))) {
                LOGGER.warn(
                        "Skipping discovered project alias {} -> {} because it would create a cycle",
                        aliasKey,
                        canonicalKey);

                return Optional.empty();
            }

            return repository
                    .insert(UUID.randomUUID().toString(), aliasKey, canonicalKey, source, Instant.now())
                    .or(() -> repository.findByAliasKey(aliasKey));
        });
    }

    private static String requiredScope(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " is required.");
        }

        return ProjectKeyCodec.canonicalize(value);
    }

    private static boolean isCodexVoiceScope(String scope) {
        String prefix =
                Path.of(System.getProperty("user.home"), "Documents", "Codex").toString() + "/";
        String normalized = ProjectKeyCodec.canonicalize(scope);
        if (!normalized.startsWith(prefix)) {

            return false;
        }
        String relative = normalized.substring(prefix.length());
        if (!CODEX_VOICE_FOLDER.matcher(relative).matches()) {

            return false;
        }
        try {
            LocalDate.parse(relative.substring(0, 10));

            return true;
        } catch (DateTimeParseException ex) {

            return false;
        }
    }

    private static void rejectProtected(String scope) {
        if (protectedScope(scope)) {
            throw new IllegalArgumentException("Protected project scope cannot be aliased: " + scope);
        }
    }

    static boolean protectedScope(String scope) {
        String normalized = ProjectKeyCodec.canonicalize(scope);

        return "/".equals(normalized) || ProjectKeyCodec.NO_PROJECT_KEY.equals(normalized);
    }
}
