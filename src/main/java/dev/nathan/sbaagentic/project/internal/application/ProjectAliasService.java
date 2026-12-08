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
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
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

    private static final List<String> NESTED_WORKTREE_MARKERS = List.of("/.claude/worktrees/", "/.worktrees/");

    private static final int MAX_DISCOVERY_MISSES = 4096;
    private static final long DISCOVERY_RETRY_NANOS = Duration.ofSeconds(30).toNanos();

    private volatile AliasSnapshot cachedSnapshot;
    private final LinkedHashMap<String, Long> discoveryMisses = new LinkedHashMap<>();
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
        discoverVerifiedAlias(recorded.session().cwd(), true);
    }

    @Override
    public String resolve(String scope) {

        return snapshot().resolve(scope);
    }

    @Override
    public List<String> scopesFor(String scope) {

        return snapshot().scopesFor(scope);
    }

    @Override
    public List<ProjectScope> projectScopesFor(String scope) {

        return snapshot().projectScopesFor(scope);
    }

    @Override
    public ProjectAliasSnapshot snapshot() {

        return currentSnapshot();
    }

    private AliasSnapshot currentSnapshot() {
        // A caller's transaction may see its own writes or an older database snapshot.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {

            return new AliasSnapshot(repository.findAll());
        }
        AliasSnapshot current = cachedSnapshot;
        if (current == null) {
            synchronized (this) {
                current = cachedSnapshot;
                if (current == null) {
                    current = new AliasSnapshot(repository.findAll());
                    cachedSnapshot = current;
                }
            }
        }

        return current;
    }

    private void aliasesChanged() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    invalidateSnapshot();
                }
            });
        } else {
            invalidateSnapshot();
        }
    }

    private synchronized void invalidateSnapshot() {
        cachedSnapshot = null;
    }

    /**
     * Alias validation and persistence are one graph mutation. Black Box runs as a single local
     * service, so serializing mutations on this singleton prevents two inverse writes from both
     * passing cycle validation before either row is visible.
     */
    public synchronized ProjectAlias put(ProjectAliasRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Project alias request is required.");
        }
        String aliasKey = requiredScope(request.aliasKey(), "Alias key");
        String requestedCanonical = requiredScope(request.canonicalKey(), "Canonical key");
        rejectProtected(aliasKey);
        rejectProtected(requestedCanonical);

        String canonicalKey = resolve(requestedCanonical);
        if (aliasKey.equals(canonicalKey)) {
            throw new IllegalArgumentException("Alias and canonical project scopes must differ.");
        }
        Optional<ProjectAlias> existing = repository.findByAliasKey(aliasKey);
        if (existing.isPresent()) {
            ProjectAlias alias = existing.get();
            if (requestedCanonical.equals(alias.canonicalKey()) || canonicalKey.equals(resolve(alias.canonicalKey()))) {

                return alias;
            }
            throw new ResponseStatusException(CONFLICT, "Project scope is already aliased to " + alias.canonicalKey());
        }

        try {

            ProjectAlias inserted = repository.insert(
                    UUID.randomUUID().toString(), aliasKey, canonicalKey, MANUAL_SOURCE, Instant.now());
            aliasesChanged();

            return inserted;
        } catch (DataIntegrityViolationException ex) {
            aliasesChanged();
            Optional<ProjectAlias> concurrent = repository.findByAliasKey(aliasKey);
            if (concurrent.isPresent() && canonicalKey.equals(concurrent.get().canonicalKey())) {

                return concurrent.get();
            }
            if (concurrent.isPresent()) {
                throw new ResponseStatusException(
                        CONFLICT,
                        "Project scope is already aliased to "
                                + concurrent.get().canonicalKey());
            }
            throw ex;
        }
    }

    public synchronized void delete(String aliasKey) {
        String normalized = requiredScope(aliasKey, "Alias key");
        ProjectAlias existing = repository
                .findByAliasKey(normalized)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "Unknown project alias: " + normalized));
        if (!MANUAL_SOURCE.equals(existing.source()) && !CODEX_VOICE_SOURCE.equals(existing.source())) {
            throw new ResponseStatusException(CONFLICT, "Git worktree project aliases cannot be deleted.");
        }
        if (repository.delete(normalized) == 0) {
            throw new ResponseStatusException(NOT_FOUND, "Unknown project alias: " + normalized);
        }
        aliasesChanged();
    }

    /**
     * Persists only aliases whose owning repository is encoded by the worktree itself and backed by
     * Git metadata. Ambiguous basename-only layouts (for example
     * {@code ~/.codex/worktrees/<id>/<name>}) are deliberately left untouched unless their
     * still-existing Git metadata identifies a common directory.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void discoverVerifiedAliases() {
        for (String observedScope : repository.distinctObservedScopes()) {
            discoverVerifiedAlias(observedScope);
        }
    }

    public void discoverVerifiedAlias(String observedScope) {
        discoverVerifiedAlias(observedScope, false);
    }

    private void discoverVerifiedAlias(String observedScope, boolean reuseMiss) {
        try {
            if (observedScope == null || observedScope.isBlank() || protectedScope(observedScope)) {

                return;
            }
            String aliasKey = ProjectKeyCodec.canonicalize(observedScope);
            if (currentSnapshot().hasAlias(aliasKey) || (reuseMiss && recentlyChecked(aliasKey))) {

                return;
            }
            if (voiceCanonicalScope != null && isCodexVoiceScope(observedScope)) {
                persistDiscovered(observedScope, voiceCanonicalScope, CODEX_VOICE_SOURCE);

                return;
            }
            Optional<String> gitOwner = linkedGitOwner(observedScope);
            if (gitOwner.isPresent()) {
                persistDiscovered(observedScope, gitOwner.get(), GIT_COMMONDIR_SOURCE);

                return;
            }
            Optional<String> nestedOwner = nestedWorktreeOwner(observedScope);
            if (nestedOwner.isPresent()) {
                persistDiscovered(observedScope, nestedOwner.get(), NESTED_WORKTREE_SOURCE);
            } else {
                rememberDiscoveryMiss(aliasKey);
            }
        } catch (RuntimeException ex) {
            // Alias discovery is supporting metadata. It must never turn a successfully persisted
            // event into an ingestion failure; the raw project scope remains fully usable.
            LOGGER.warn("Unable to discover a verified project alias for scope {}", observedScope, ex);
        }
    }

    private synchronized boolean recentlyChecked(String scope) {
        Long checkedAt = discoveryMisses.get(scope);

        return checkedAt != null && System.nanoTime() - checkedAt < DISCOVERY_RETRY_NANOS;
    }

    private synchronized void rememberDiscoveryMiss(String scope) {
        discoveryMisses.putLast(scope, System.nanoTime());
        if (discoveryMisses.size() > MAX_DISCOVERY_MISSES) {
            discoveryMisses.pollFirstEntry();
        }
    }

    private synchronized void persistDiscovered(String aliasScope, String canonicalScope, String source) {
        String aliasKey = ProjectKeyCodec.canonicalize(aliasScope);
        String canonicalKey = ProjectKeyCodec.canonicalize(canonicalScope);
        if (protectedScope(aliasKey) || protectedScope(canonicalKey) || aliasKey.equals(canonicalKey)) {

            return;
        }
        if (aliasKey.equals(resolve(canonicalKey))) {
            LOGGER.warn(
                    "Skipping discovered project alias {} -> {} because it would create a cycle",
                    aliasKey,
                    canonicalKey);

            return;
        }
        Optional<ProjectAlias> existing = repository.findByAliasKey(aliasKey);
        if (existing.isPresent()) {

            return;
        }
        try {
            repository.insert(UUID.randomUUID().toString(), aliasKey, canonicalKey, source, Instant.now());
            aliasesChanged();
        } catch (DataIntegrityViolationException ignored) {
            aliasesChanged();
            // Concurrent ingestion can discover the same worktree twice. The unique alias key is
            // authoritative; discovery never replaces whichever mapping committed first.
        }
    }

    private Optional<String> nestedWorktreeOwner(String scope) {
        int nearestMarkerAt = -1;
        String nearestMarker = null;
        for (String marker : NESTED_WORKTREE_MARKERS) {
            int markerAt = scope.lastIndexOf(marker);
            if (markerAt > nearestMarkerAt) {
                nearestMarkerAt = markerAt;
                nearestMarker = marker;
            }
        }
        if (nearestMarkerAt <= 0
                || nearestMarker == null
                || nearestMarkerAt + nearestMarker.length() >= scope.length()) {

            return Optional.empty();
        }

        try {
            Path owner =
                    Path.of(scope.substring(0, nearestMarkerAt)).normalize().toAbsolutePath();
            Path home = Path.of(System.getProperty("user.home")).normalize().toAbsolutePath();
            Path dotGit = owner.resolve(".git");
            if (owner.equals(home)
                    || protectedScope(owner.toString())
                    || (!Files.isDirectory(dotGit) && !Files.isRegularFile(dotGit))) {

                return Optional.empty();
            }

            return Optional.of(owner.toString());
        } catch (InvalidPathException | SecurityException ignored) {

            return Optional.empty();
        }
    }

    private Optional<String> linkedGitOwner(String scope) {
        try {
            Path candidate = Path.of(scope);
            if (!candidate.isAbsolute() || !Files.exists(candidate)) {

                return Optional.empty();
            }
            Path current = Files.isDirectory(candidate) ? candidate : candidate.getParent();
            while (current != null) {
                Path dotGit = current.resolve(".git");
                if (Files.isRegularFile(dotGit)) {

                    return ownerFromGitFile(dotGit, current);
                }
                if (Files.isDirectory(dotGit)) {

                    return Optional.empty();
                }
                current = current.getParent();
            }
        } catch (InvalidPathException | SecurityException ignored) {
            // An ingested cwd is untrusted historical data. Invalid or inaccessible paths remain
            // separate scopes and can still be explicitly aliased later.
        }

        return Optional.empty();
    }

    private Optional<String> ownerFromGitFile(Path dotGit, Path worktreeRoot) {
        try {
            String pointer = Files.readString(dotGit).trim();
            if (!pointer.startsWith("gitdir:")) {

                return Optional.empty();
            }
            Path gitDir = Path.of(pointer.substring("gitdir:".length()).trim());
            if (!gitDir.isAbsolute()) {
                gitDir = worktreeRoot.resolve(gitDir);
            }
            gitDir = gitDir.normalize().toAbsolutePath();
            Path commonDirFile = gitDir.resolve("commondir");
            if (!Files.isRegularFile(commonDirFile)) {

                return Optional.empty();
            }
            Path commonDir = Path.of(Files.readString(commonDirFile).trim());
            if (!commonDir.isAbsolute()) {
                commonDir = gitDir.resolve(commonDir);
            }
            commonDir = commonDir.normalize().toAbsolutePath();
            if (!Files.isDirectory(commonDir)
                    || commonDir.getFileName() == null
                    || !".git".equals(commonDir.getFileName().toString())
                    || !gitDir.startsWith(commonDir.resolve("worktrees"))) {

                return Optional.empty();
            }
            Path owner = commonDir.getParent();
            if (owner == null || owner.equals(worktreeRoot) || protectedScope(owner.toString())) {

                return Optional.empty();
            }

            return Optional.of(owner.toString());
        } catch (IOException | InvalidPathException | SecurityException ignored) {

            return Optional.empty();
        }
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

    private static boolean protectedScope(String scope) {
        String normalized = ProjectKeyCodec.canonicalize(scope);

        return "/".equals(normalized) || ProjectKeyCodec.NO_PROJECT_KEY.equals(normalized);
    }
}
