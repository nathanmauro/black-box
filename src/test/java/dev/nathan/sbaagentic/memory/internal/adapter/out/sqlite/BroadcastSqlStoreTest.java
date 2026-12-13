package dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.nathan.sbaagentic.memory.BroadcastChanged;
import dev.nathan.sbaagentic.memory.ProjectBroadcast;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastClear;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastClearResult;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastListQuery;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastService;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastUpsert;
import dev.nathan.sbaagentic.memory.internal.application.OpenTentacleLimit;
import dev.nathan.sbaagentic.memory.internal.domain.BroadcastDigest;
import dev.nathan.sbaagentic.recording.BranchHandoffs;
import dev.nathan.sbaagentic.recording.IngestionProperties;
import dev.nathan.sbaagentic.recording.internal.application.RedactionService;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

/** The broadcast service over a real SQLite file, with a clock the test moves by hand. */
class BroadcastSqlStoreTest {

    private static final String BLACK_BOX = "/work/black-box";
    private static final String CATALOG = "/work/catalog";

    private static final BranchHandoffs NO_HANDOFFS = (scopes, branch, since, asOf) -> java.util.Optional.empty();

    private final MovableClock clock = new MovableClock(Instant.parse("2026-11-21T12:00:00Z"));

    private final List<Object> published = new ArrayList<>();

    private JdbcTemplate jdbc;
    private BroadcastService service;

    @BeforeEach
    void setUp() throws Exception {
        DataSource source = initializedDatabase();
        jdbc = new JdbcTemplate(source);
        service = new BroadcastService(
                new BroadcastSqlStore(jdbc, backend()),
                scope -> List.of(scope),
                NO_HANDOFFS,
                clock,
                published::add,
                new RedactionService(new IngestionProperties()));
    }

    protected String backend() {
        return "sqlite";
    }

    protected DataSource initializedDatabase() throws Exception {
        Path database =
                Path.of(System.getProperty("java.io.tmpdir"), "bb-broadcast-store-test-" + UUID.randomUUID() + ".db");
        database.toFile().deleteOnExit();

        DriverManagerDataSource dataSource = new DriverManagerDataSource("jdbc:sqlite:" + database);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);

        return dataSource;
    }

    protected DataSource independentWriter() throws Exception {
        var source = (DriverManagerDataSource) jdbc.getDataSource();

        return new DriverManagerDataSource(source.getUrl() + "?transaction_mode=IMMEDIATE&busy_timeout=10000");
    }

    @Test
    void competingWritersCanFillOnlyOneRemainingSlot() throws Exception {
        for (int i = 0; i < 6; i++) {
            service.set(broadcast(BLACK_BOX, "old-" + i, "tentacle", "Already open", null));
        }
        var connections = List.of(independentWriter(), independentWriter());
        var start = new CyclicBarrier(8);
        List<Callable<Boolean>> writes = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String key = "race-" + i;
            var source = connections.get(i % 2);
            var write = new TransactionTemplate(new DataSourceTransactionManager(source));
            var peer = new BroadcastService(
                    new BroadcastSqlStore(new JdbcTemplate(source), backend()),
                    scope -> List.of(scope),
                    NO_HANDOFFS,
                    clock,
                    event -> {},
                    new RedactionService(new IngestionProperties()));
            writes.add(() -> {
                start.await(10, TimeUnit.SECONDS);
                try {
                    write.executeWithoutResult(
                            status -> peer.set(broadcast(BLACK_BOX, key, "tentacle", "New thread", null)));

                    return true;
                } catch (OpenTentacleLimit full) {
                    assertThat(full.oldest()).hasSize(3);

                    return false;
                }
            });
        }
        int created = 0;
        try (var executor = Executors.newFixedThreadPool(8)) {
            for (var result : executor.invokeAll(writes)) {
                if (result.get()) {
                    created++;
                }
            }
        }
        assertThat(created).isOne();
        assertThat(rowCount()).isEqualTo(7);
    }

    @Test
    void mergedProjectsRetainTheirOldKeysAndOverCapHistoryIncludingStaleThreads() {
        List<String> originals = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String scope = i % 2 == 0 ? BLACK_BOX : CATALOG;
            var row = service.set(broadcast(scope, "old-" + i, "tentacle", "Before alias", null));
            originals.add(row.id());
            clock.advance(Duration.ofSeconds(1));
        }
        clock.advance(Duration.ofDays(5));
        var merged = new BroadcastService(
                new BroadcastSqlStore(jdbc, backend()),
                ignored -> List.of(BLACK_BOX, CATALOG),
                NO_HANDOFFS,
                clock,
                published::add,
                new RedactionService(new IngestionProperties()));
        assertThatThrownBy(() -> merged.set(broadcast(CATALOG, "new", "tentacle", "Over cap", null)))
                .isInstanceOfSatisfying(
                        OpenTentacleLimit.class,
                        error -> assertThat(error.oldest())
                                .extracting(OpenTentacleLimit.Existing::key)
                                .containsExactly("old-0", "old-1", "old-2"));
        assertThat(rowCount()).isEqualTo(10);
        var refreshed = merged.set(broadcast(BLACK_BOX, "old-1", "tentacle", "After alias", null));
        assertThat(refreshed.id()).isEqualTo(originals.get(1));
        assertThat(refreshed.projectScope()).isEqualTo(CATALOG);
        var hazard = merged.set(hazard(CATALOG, "spare", "Unrelated notice"));
        assertThat(hazard.projectScope()).isEqualTo(BLACK_BOX);
        assertThatThrownBy(() -> merged.set(broadcast(BLACK_BOX, "spare", "tentacle", "Promotion", null)))
                .isInstanceOf(OpenTentacleLimit.class);
        for (int i = 0; i < 3; i++) {
            var clear = new BroadcastClear("manual", "test", BLACK_BOX, "old-" + i, "done");
            assertThat(merged.clear(clear).cleared()).isTrue();
            assertThat(merged.clear(clear).cleared()).isFalse();
        }
        assertThatThrownBy(() -> merged.set(broadcast(BLACK_BOX, "new", "tentacle", "Still full", null)))
                .isInstanceOf(OpenTentacleLimit.class);
        merged.set(hazard(BLACK_BOX, "old-3", "Now a hazard"));
        assertThat(merged.set(broadcast(CATALOG, "new", "tentacle", "Space available", null))
                        .projectScope())
                .isEqualTo(BLACK_BOX);
        assertThat(rowCount()).isEqualTo(12);
    }

    @Test
    void sessionStartShowsCurrentProjectStateAndOnlyTheNextDayOfFollowUps() {
        service.set(hazard(CATALOG, "other", "Other project"));
        assertThat(service.sessionStart(BLACK_BOX, false, null, null).context()).isEmpty();
        service.set(hazard(BLACK_BOX, "lock", "Database busy"));
        service.set(broadcast(BLACK_BOX, "contract", "invariant", "Use the stable API", null));
        service.set(broadcast(
                BLACK_BOX,
                "soon",
                "tentacle",
                "Review by tomorrow",
                clock.instant().plus(Duration.ofDays(1)).toString()));
        service.set(broadcast(
                BLACK_BOX,
                "later",
                "tentacle",
                "Next week",
                clock.instant().plus(Duration.ofDays(7)).toString()));
        service.set(broadcast(
                BLACK_BOX,
                "overdue",
                "tentacle",
                "Stale noise",
                clock.instant().minusSeconds(2).toString()));
        var parent = service.sessionStart(BLACK_BOX, false, null, null);
        assertThat(parent.items()).isEqualTo(3);
        assertThat(parent.context())
                .contains("hazard [lock] Database busy", "invariant [contract]", "tentacle [soon]")
                .doesNotContain("later", "overdue", "Other project");
        assertThat(service.sessionStart(BLACK_BOX, true, null, null).context())
                .isEqualTo("hazard [lock] Database busy");
        clock.advance(Duration.ofDays(1));
        assertThat(service.sessionStart(BLACK_BOX, false, null, null).context()).doesNotContain("tentacle");
    }

    @Test
    void sessionStartBoundsUnicodeAndKeepsEachKeyedMessageOnOneLine() {
        for (int i = 0; i < 8; i++) {
            service.set(hazard(BLACK_BOX, "long-" + i, "first\nnext " + "🧪".repeat(90)));
        }
        for (boolean subagent : List.of(false, true)) {
            var state = service.sessionStart(BLACK_BOX, subagent, null, null);
            assertThat((state.context() + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
                    .isLessThanOrEqualTo(subagent ? 120 : 300);
            assertThat(state.context()).contains("first next").doesNotContain("�", "\nnext");
            assertThat(state.context().lines().count()).isEqualTo(state.items());
        }
    }

    @Test
    void nestedStatePinsOneAliasSnapshotForRootAndExactDirectory() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var resolver = new dev.nathan.sbaagentic.recording.ProjectScopeResolver() {
            @Override
            public List<String> scopesFor(String scope) {
                throw new AssertionError("Scope lookup escaped pinned alias snapshot");
            }

            @Override
            public dev.nathan.sbaagentic.recording.ProjectScopeResolver snapshot() {
                calls.incrementAndGet();

                return List::of;
            }
        };
        var reader = new BroadcastService(
                new BroadcastSqlStore(jdbc, backend()),
                resolver,
                NO_HANDOFFS,
                clock,
                published::add,
                new RedactionService(new IngestionProperties()));
        service.set(broadcast(BLACK_BOX, "root", "hazard", "One pinned snapshot", null));
        assertThat(reader.sessionStart(BLACK_BOX + "/module/child", false, null, BLACK_BOX)
                        .context())
                .contains("One pinned snapshot");
        assertThat(calls.get()).isOne();
    }

    @Test
    void aSameMillisecondAgentEditInvalidatesThePreviouslyDisplayedVersion() {
        var before = service.set(broadcast(BLACK_BOX, "review", "tentacle", "Initial", null));
        var after = service.set(broadcast(BLACK_BOX, "review", "tentacle", "Edited", null));
        assertThat(after.id()).isEqualTo(before.id());
        assertThat(after.updatedAt()).isAfter(before.updatedAt());
        assertThat(service.review(before.id(), before.updatedAt(), "resolve")).isEmpty();
        assertThat(service.review(after.id(), after.updatedAt(), "renew")).hasValueSatisfying(renewed -> {
            assertThat(renewed.message()).isEqualTo("Edited");
            assertThat(renewed.followUpAt()).isNull();
            assertThat(renewed.expiresAt()).isEqualTo(renewed.updatedAt().plus(Duration.ofHours(72)));
        });
    }

    @Test
    void upsertBySameKeyRefreshesTheOpenRowInsteadOfAddingOne() {
        ProjectBroadcast first = service.set(hazard(BLACK_BOX, "dirty-main", "Main has 3 uncommitted edits."));
        clock.advance(Duration.ofMinutes(5));

        ProjectBroadcast second = service.set(new BroadcastUpsert(
                "codex",
                "s-2",
                BLACK_BOX + "/",
                "Dirty-Main",
                "hazard",
                "Main has 1 uncommitted edit.",
                "blocker",
                null,
                null));

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.createdAt()).isEqualTo(first.createdAt());
        assertThat(second.updatedAt()).isEqualTo(first.updatedAt().plus(Duration.ofMinutes(5)));
        assertThat(second.message()).isEqualTo("Main has 1 uncommitted edit.");
        assertThat(second.severity()).isEqualTo("blocker");
        assertThat(second.source()).isEqualTo("codex");
        assertThat(second.key()).isEqualTo("dirty-main");
        assertThat(second.projectScope()).isEqualTo(BLACK_BOX);
        assertThat(rowCount()).isEqualTo(1);
    }

    @Test
    void immutableOpeningAndFirstClearingActorSurviveSameTickRetryAndReopen() {
        var first = service.set(
                new BroadcastUpsert("AGENT", "open:session", BLACK_BOX, "actor", "tentacle", "Task", null, null, null));
        var last = service.set(new BroadcastUpsert(
                "other", "new:setter", BLACK_BOX, "actor", "tentacle", "Refreshed", null, null, null));
        assertThat(last.updatedAt()).isAfter(first.updatedAt());
        assertThat(last.source()).isEqualTo("other");
        var closed = service.clear(new BroadcastClear("agent:other", "done:session", BLACK_BOX, "actor", null));
        assertThat(closed.broadcast().clearedAt()).isAfterOrEqualTo(last.updatedAt());
        assertThat(service.clear(new BroadcastClear("repeat", "ignored", BLACK_BOX, "actor", null))
                        .cleared())
                .isFalse();
        assertThat(jdbc.queryForMap("SELECT * FROM project_broadcasts WHERE id=?", first.id()))
                .containsEntry("opening_source", "agent")
                .containsEntry("opening_client_session_id", "open:session")
                .containsEntry("clearing_source", "agent:other")
                .containsEntry("clearing_client_session_id", "done:session")
                .containsEntry("closure_method", "requested");

        var reopened = service.set(
                new BroadcastUpsert(null, "only-session", BLACK_BOX, "actor", "tentacle", "Again", null, null, null));
        assertThat(reopened.id()).isNotEqualTo(first.id());
        assertThat(reopened.source()).isEqualTo("manual");
        service.review(reopened.id(), reopened.updatedAt(), "abandon", null, null)
                .orElseThrow();
        assertThat(jdbc.queryForMap("SELECT * FROM project_broadcasts WHERE id=?", reopened.id()))
                .containsEntry("opening_source", null)
                .containsEntry("opening_client_session_id", "only-session")
                .containsEntry("clearing_source", null)
                .containsEntry("clearing_client_session_id", null)
                .containsEntry("closure_method", "review");
    }

    @Test
    void kindDefaultsDecideSeverityAndExpiry() {
        ProjectBroadcast hazard = service.set(broadcast(
                BLACK_BOX,
                "lock",
                "hazard",
                "Release build running.",
                clock.instant().toString()));
        ProjectBroadcast invariant = service.set(broadcast(
                BLACK_BOX, "freeze", "invariant", "API frozen.", clock.instant().toString()));
        ProjectBroadcast tentacle = service.set(broadcast(BLACK_BOX, "tangent", "tentacle", "Half-built.", null));

        assertThat(service.digestFor(List.of(BLACK_BOX)).items()).hasSize(3);
        assertThat(hazard.severity()).isEqualTo("warn");
        assertThat(hazard.expiresAt()).isEqualTo(clock.instant().plus(Duration.ofHours(48)));
        assertThat(invariant.severity()).isEqualTo("info");
        assertThat(invariant.expiresAt()).isNull();
        assertThat(tentacle.expiresAt()).isEqualTo(clock.instant().plus(Duration.ofHours(72)));
        assertThat(List.of(hazard, invariant, tentacle))
                .allSatisfy(b -> assertThat(b.status()).isEqualTo("active"));
    }

    @Test
    void implicitLeaseAndDueFollowUpDisappearAtTheBoundaryAndRemainReviewable() {
        ProjectBroadcast leased = service.set(broadcast(BLACK_BOX, "default-lease", "tentacle", "Review", null));
        ProjectBroadcast due = service.set(broadcast(
                CATALOG,
                "follow-up",
                "tentacle",
                "Review",
                clock.instant().plus(Duration.ofHours(72)).toString()));
        clock.advance(Duration.ofHours(72).minusMillis(1));
        assertThat(service.digestFor(List.of(BLACK_BOX, CATALOG)).items()).hasSize(2);
        clock.advance(Duration.ofMillis(1));
        assertThat(service.digestFor(List.of(BLACK_BOX, CATALOG)).items()).isEmpty();
        assertThat(list(BLACK_BOX, "tentacle", true, false).broadcasts())
                .extracting(ProjectBroadcast::id)
                .containsExactly(leased.id());
        assertThat(list(CATALOG, "tentacle", true, false).broadcasts())
                .extracting(ProjectBroadcast::id)
                .containsExactly(due.id());
        var renewed = service.review(due.id(), due.updatedAt(), "renew").orElseThrow();
        assertThat(renewed.followUpAt()).isEqualTo(clock.instant().plus(Duration.ofHours(72)));
        assertThat(service.digestFor(List.of(CATALOG)).items())
                .extracting(ProjectBroadcast::id)
                .containsExactly(due.id());
        assertThat(service.review(leased.id(), leased.updatedAt(), "abandon")).isPresent();
        assertThat(service.review(due.id(), due.updatedAt(), "resolve")).isEmpty();
        assertThat(service.review(due.id(), renewed.updatedAt(), "resolve")).isPresent();
    }

    @Test
    void operatorStickyFiniteAndScheduledLeasesSurviveTheDefaultDeadline() {
        var future = clock.instant().plus(Duration.ofDays(7)).toString();
        service.set(new BroadcastUpsert("manual", null, BLACK_BOX, "sticky", "tentacle", "Sticky", null, 0, null));
        service.set(new BroadcastUpsert("manual", null, BLACK_BOX, "week", "tentacle", "Seven days", null, 168, null));
        service.set(broadcast(BLACK_BOX, "scheduled", "tentacle", "Scheduled", future));
        clock.advance(Duration.ofDays(4));
        assertThat(service.digestFor(List.of(BLACK_BOX)).items())
                .extracting(ProjectBroadcast::key)
                .containsExactlyInAnyOrder("sticky", "week", "scheduled");
        assertThat(list(BLACK_BOX, "tentacle", true, false).broadcasts()).isEmpty();
        clock.advance(Duration.ofDays(3));
        assertThat(service.digestFor(List.of(BLACK_BOX)).items())
                .extracting(ProjectBroadcast::key)
                .containsExactly("sticky");
    }

    @Test
    void eligibilityAndPriorityAreAppliedBeforePageLimits() {
        service.set(new BroadcastUpsert("manual", null, BLACK_BOX, "old-lock", "hazard", "Lock", null, 0, null));
        service.set(broadcast(
                BLACK_BOX, "old-due", "tentacle", "Review", clock.instant().toString()));
        clock.advance(Duration.ofHours(1));
        String now = BroadcastSqlStore.format(clock.instant());
        jdbc.update("""
            WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 2200)
            INSERT INTO project_broadcasts
              (id, project_scope, broadcast_key, kind, message, severity, source, created_at, updated_at, follow_up_at)
            SELECT 'noise-' || n, ?, 'noise-' || n, 'tentacle', 'Fixture', 'info', 'manual', ?, ?,
                   CASE WHEN n % 2 = 0 THEN ? ELSE NULL END FROM seq
            """, BLACK_BOX, now, now, now);

        var digest = service.digestFor(List.of(BLACK_BOX));
        assertThat(digest.items().getFirst().key()).isEqualTo("old-lock");
        assertThat(digest.omitted()).isEqualTo(1101 - digest.items().size());
        var stale = service.list(new BroadcastListQuery(BLACK_BOX, "tentacle", true, null, false, false, 1));
        assertThat(stale.broadcasts()).extracting(ProjectBroadcast::key).containsExactly("old-due");
    }

    @Test
    void legacyNullExpiryHasAnEffectiveLeaseWithoutRewritingItsHistory() {
        var original = service.set(broadcast(BLACK_BOX, "legacy", "tentacle", "Legacy", null));
        jdbc.update("UPDATE project_broadcasts SET expires_at = NULL, ttl_explicit = NULL WHERE id = ?", original.id());
        var before = jdbc.queryForMap("SELECT * FROM project_broadcasts WHERE id = ?", original.id());
        clock.advance(Duration.ofHours(72));
        assertThat(service.digestFor(List.of(BLACK_BOX)).items()).isEmpty();
        assertThat(list(BLACK_BOX, "tentacle", true, false).broadcasts()).hasSize(1);
        assertThat(jdbc.queryForMap("SELECT * FROM project_broadcasts WHERE id = ?", original.id()))
                .isEqualTo(before);
        var renewed =
                service.review(original.id(), original.updatedAt(), "renew").orElseThrow();
        assertThat(service.digestFor(List.of(BLACK_BOX)).items())
                .extracting(ProjectBroadcast::id)
                .containsExactly(renewed.id());
    }

    @Test
    void setAndClearAnnounceEachRealChangeOnce() {
        service.set(hazard(BLACK_BOX, "lock", "Release build running."));
        service.clear(new BroadcastClear("claude", "s-1", BLACK_BOX, "lock", "build finished"));
        service.clear(new BroadcastClear("claude", "s-1", BLACK_BOX, "lock", null));

        assertThat(published)
                .containsExactly(
                        new BroadcastChanged(BLACK_BOX, "lock", "hazard", BroadcastChanged.CHANGE_SET),
                        new BroadcastChanged(BLACK_BOX, "lock", "hazard", BroadcastChanged.CHANGE_CLEARED));
    }

    @Test
    void clearIsIdempotentAndKeepsHistory() {
        service.set(hazard(BLACK_BOX, "lock", "Release build running."));

        BroadcastClearResult first =
                service.clear(new BroadcastClear("claude", "s-1", BLACK_BOX, "lock", "build finished"));
        BroadcastClearResult again = service.clear(new BroadcastClear("claude", "s-1", BLACK_BOX, "lock", null));
        BroadcastClearResult unknown = service.clear(new BroadcastClear("claude", "s-1", BLACK_BOX, "never-set", null));

        assertThat(first.cleared()).isTrue();
        assertThat(first.broadcast().status()).isEqualTo("cleared");
        assertThat(first.broadcast().clearedBy()).isEqualTo("claude:s-1");
        assertThat(first.broadcast().clearReason()).isEqualTo("build finished");
        assertThat(again.cleared()).isFalse();
        assertThat(again.broadcast().id()).isEqualTo(first.broadcast().id());
        assertThat(unknown.cleared()).isFalse();
        assertThat(unknown.broadcast()).isNull();

        assertThat(list(BLACK_BOX, null, false, false).broadcasts()).isEmpty();
        assertThat(service.list(new BroadcastListQuery(BLACK_BOX, null, null, null, null, true, null))
                        .broadcasts())
                .singleElement()
                .satisfies(b -> assertThat(b.status()).isEqualTo("cleared"));
    }

    @Test
    void settingAKeyAfterItWasClearedStartsAFreshRow() {
        ProjectBroadcast original = service.set(hazard(BLACK_BOX, "lock", "First lock."));
        service.clear(new BroadcastClear("claude", null, BLACK_BOX, "lock", "done"));

        ProjectBroadcast reopened = service.set(hazard(BLACK_BOX, "lock", "Second lock."));

        assertThat(reopened.id()).isNotEqualTo(original.id());
        assertThat(rowCount()).isEqualTo(2);
    }

    @Test
    void ttlExpiryDropsHazardsFromRecallAndListingButKeepsTentaclesOpen() {
        service.set(new BroadcastUpsert("claude", "s", BLACK_BOX, "lock", "hazard", "Short lock.", null, 2, null));
        service.set(new BroadcastUpsert(
                "claude", "s", BLACK_BOX, "spike", "tentacle", "Spike in a worktree.", null, 2, null));
        assertThat(service.digestFor(List.of(BLACK_BOX)).items()).hasSize(2);

        clock.advance(Duration.ofHours(2));

        assertThat(service.digestFor(List.of(BLACK_BOX)).items()).isEmpty();
        assertThat(list(BLACK_BOX, null, false, false).broadcasts())
                .singleElement()
                .satisfies(b -> {
                    assertThat(b.key()).isEqualTo("spike");
                    assertThat(b.status()).isEqualTo("expired");
                    assertThat(b.stale()).isTrue();
                });
    }

    @Test
    void hazardAttestationsBoundNewAndRefreshedRowsAndKeepShorterLeases() {
        for (int requested : List.of(0, 2, 48, 49, 8760)) {
            String key = "lock-" + requested;
            var command = new BroadcastUpsert(
                    "manual", "fixture", BLACK_BOX, key, "hazard", "Still held", null, requested, "2037-01-01");
            var first = service.set(command);
            Duration lease = Duration.ofHours(requested == 2 ? 2 : 48);
            assertThat(first.expiresAt()).isEqualTo(first.updatedAt().plus(lease));
            clock.advance(Duration.ofMinutes(1));
            var updated = service.set(command);
            assertThat(updated.id()).isEqualTo(first.id());
            assertThat(updated.expiresAt()).isEqualTo(updated.updatedAt().plus(lease));
            var renewed =
                    service.review(updated.id(), updated.updatedAt(), "renew").orElseThrow();
            assertThat(renewed.expiresAt()).isEqualTo(renewed.updatedAt().plus(lease));
        }
    }

    @Test
    void historicalStickyAndLongHazardsDisappearAtTheExactBoundaryBeforeApplyingTheLimit() {
        var sticky = service.set(hazard(BLACK_BOX, "legacy-sticky", "Historic lock"));
        var extended = service.set(hazard(BLACK_BOX, "legacy-long", "Extended lock"));
        jdbc.update("UPDATE project_broadcasts SET expires_at = NULL, ttl_explicit = TRUE WHERE id = ?", sticky.id());
        jdbc.update(
                "UPDATE project_broadcasts SET expires_at = ?, ttl_explicit = TRUE WHERE id = ?",
                "2030-01-01T00:00:00.000Z",
                extended.id());
        var prior = jdbc.queryForList("SELECT * FROM project_broadcasts ORDER BY id");
        Instant deadline = clock.instant().plus(Duration.ofHours(48));
        clock.advance(Duration.ofHours(48).minusMillis(1));
        var current = list(BLACK_BOX, "hazard", false, false).broadcasts();
        assertThat(current).hasSize(2).allSatisfy(b -> assertThat(b.expiresAt()).isEqualTo(deadline));
        assertThat(service.sessionStart(BLACK_BOX, true, null, null).items()).isEqualTo(2);
        clock.advance(Duration.ofMillis(1));
        assertThat(list(BLACK_BOX, "hazard", false, false).broadcasts()).isEmpty();
        assertThat(service.digestFor(List.of(BLACK_BOX)).items()).isEmpty();
        assertThat(service.sessionStart(BLACK_BOX, true, null, null).items()).isZero();
        assertThat(list(BLACK_BOX, "hazard", false, true).broadcasts())
                .hasSize(2)
                .allSatisfy(b -> {
                    assertThat(b.status()).isEqualTo("expired");
                    assertThat(b.expiresAt()).isEqualTo(deadline);
                });
        assertThat(jdbc.queryForList("SELECT * FROM project_broadcasts ORDER BY id"))
                .isEqualTo(prior);

        service.set(new BroadcastUpsert(null, null, BLACK_BOX, "fresh", "hazard", "Live", "info", 0, null));
        var firstPage = service.list(new BroadcastListQuery(BLACK_BOX, "hazard", false, null, false, false, 1));
        assertThat(firstPage.broadcasts()).extracting(ProjectBroadcast::key).containsExactly("fresh");
        var renewed = service.review(sticky.id(), sticky.updatedAt(), "renew").orElseThrow();
        assertThat(renewed.expiresAt()).isEqualTo(renewed.updatedAt().plus(Duration.ofHours(48)));
        assertThat(service.review(sticky.id(), sticky.updatedAt(), "renew")).isEmpty();
        clock.advance(Duration.ofHours(48));
        assertThat(list(BLACK_BOX, "hazard", false, false).broadcasts()).isEmpty();
    }

    @Test
    void refreshingAnExpiredBroadcastRevivesTheSameRow() {
        ProjectBroadcast first =
                service.set(new BroadcastUpsert("claude", "s", BLACK_BOX, "lock", "hazard", "Lock.", null, 1, null));
        clock.advance(Duration.ofHours(3));

        ProjectBroadcast refreshed =
                service.set(new BroadcastUpsert("claude", "s", BLACK_BOX, "lock", "hazard", "Lock.", null, 1, null));

        assertThat(refreshed.id()).isEqualTo(first.id());
        assertThat(refreshed.status()).isEqualTo("active");
        assertThat(service.digestFor(List.of(BLACK_BOX)).items()).hasSize(1);
    }

    @Test
    void staleTentaclesAreListedAcrossProjectsLongestNeglectedFirst() {
        service.set(broadcast(BLACK_BOX, "old-spike", "tentacle", "Vector spike never merged.", null));
        clock.advance(Duration.ofHours(10));
        service.set(broadcast(CATALOG, "hook-tangent", "tentacle", "Hook rewrite paused.", null));
        service.set(broadcast(CATALOG, "dirty-tree", "hazard", "Not a tentacle.", null));
        service.set(broadcast(CATALOG, "later", "tentacle", "Resume next week.", "2026-12-01"));
        clock.advance(Duration.ofHours(75));
        service.set(broadcast(BLACK_BOX, "fresh", "tentacle", "Just started.", null));

        var all = service.list(new BroadcastListQuery(null, "tentacle", null, null, true, null, null));
        var stale = service.list(new BroadcastListQuery(null, null, true, null, true, null, null));
        var staleSooner = service.list(new BroadcastListQuery(null, "tentacle", true, 1, true, null, null));

        assertThat(all.broadcasts())
                .extracting(ProjectBroadcast::key)
                .containsExactlyInAnyOrder("old-spike", "hook-tangent", "later", "fresh");
        assertThat(stale.broadcasts()).extracting(ProjectBroadcast::key).containsExactly("old-spike", "hook-tangent");
        assertThat(stale.broadcasts())
                .extracting(ProjectBroadcast::projectScope)
                .containsExactly(BLACK_BOX, CATALOG);
        assertThat(stale.staleAfterHours()).isEqualTo(72);
        // The explicit follow-up keeps "later" quiet even under a one-hour threshold.
        assertThat(staleSooner.broadcasts())
                .extracting(ProjectBroadcast::key)
                .containsExactly("old-spike", "hook-tangent");
    }

    @Test
    void passedFollowUpMakesATentacleStaleRegardlessOfAge() {
        service.set(broadcast(BLACK_BOX, "check-ci", "tentacle", "Check CI after merge.", "2026-11-21T13:00:00Z"));

        assertThat(list(BLACK_BOX, "tentacle", true, false).broadcasts()).isEmpty();

        clock.advance(Duration.ofHours(1));

        assertThat(list(BLACK_BOX, "tentacle", true, false).broadcasts())
                .singleElement()
                .satisfies(b -> assertThat(b.stale()).isTrue());
    }

    @Test
    void digestOrdersByKindThenSeverityAndHonorsTheCaps() {
        service.set(broadcast(BLACK_BOX, "fact", "invariant", "Schema is frozen.", null));
        service.set(broadcast(BLACK_BOX, "thread", "tentacle", "Half-done migration.", null));
        service.set(new BroadcastUpsert("claude", "s", BLACK_BOX, "warn-lock", "hazard", "Lock.", "warn", null, null));
        service.set(new BroadcastUpsert("claude", "s", BLACK_BOX, "stop", "hazard", "Stop.", "blocker", null, null));
        for (int i = 0; i < 6; i++) {
            service.set(broadcast(BLACK_BOX, "fact-" + i, "invariant", "Fact " + i + ".", null));
        }
        service.set(broadcast(CATALOG, "elsewhere", "hazard", "Other project.", null));

        BroadcastDigest digest = service.digestFor(List.of(BLACK_BOX));

        assertThat(digest.items()).hasSize(BroadcastDigest.MAX_ITEMS);
        assertThat(digest.omitted()).isEqualTo(2);
        assertThat(digest.items())
                .extracting(ProjectBroadcast::key)
                .startsWith("stop", "warn-lock", "thread")
                .doesNotContain("elsewhere");
    }

    @Test
    void rejectsInputThatWouldBloatOrConfuseTheLiveSet() {
        assertThatThrownBy(() -> service.set(hazard(BLACK_BOX, "bad key!", "Message.")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("key");
        assertThatThrownBy(() -> service.set(hazard(BLACK_BOX, "long", "x".repeat(281))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("280");
        assertThatThrownBy(() -> service.set(hazard(" ", "key", "Message.")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("repo");
        assertThatThrownBy(() -> service.set(broadcast(BLACK_BOX, "k", "rumor", "Message.", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("kind");
        assertThatThrownBy(() -> service.list(new BroadcastListQuery(null, null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("allProjects");
        assertThatThrownBy(
                        () -> service.list(new BroadcastListQuery(BLACK_BOX, "hazard", true, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tentacles");
    }

    private BroadcastUpsert hazard(String repo, String key, String message) {
        return broadcast(repo, key, "hazard", message, null);
    }

    private static BroadcastUpsert broadcast(String repo, String key, String kind, String message, String followUp) {
        return new BroadcastUpsert("claude", "s-1", repo, key, kind, message, null, null, followUp);
    }

    private dev.nathan.sbaagentic.memory.internal.application.BroadcastListResponse list(
            String project, String kind, boolean staleOnly, boolean includeCleared) {
        return service.list(new BroadcastListQuery(project, kind, staleOnly, null, null, includeCleared, null));
    }

    private int rowCount() {
        return jdbc.queryForObject("SELECT count(*) FROM project_broadcasts", Integer.class);
    }

    /** A clock that only moves when the test says so. */
    private static final class MovableClock extends Clock {

        private Instant now;

        MovableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
