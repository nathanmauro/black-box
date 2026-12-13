package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

abstract class CommandPayloadStoreContract {
    static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    DataSource dataSource;
    JdbcTemplate jdbc;
    DataSourceTransactionManager transactions;

    abstract DataSource createDataSource() throws Exception;

    abstract String backend();

    @BeforeEach
    void seedHistoricalEvent() throws Exception {
        dataSource = createDataSource();
        jdbc = new JdbcTemplate(dataSource);
        transactions = backend().equals("sqlite")
                ? new SqliteTransactionManager(dataSource)
                : new DataSourceTransactionManager(dataSource);
        jdbc.execute("CREATE TABLE agent_events (id TEXT PRIMARY KEY, text TEXT)");
        jdbc.update("INSERT INTO agent_events VALUES ('historical', 'existing full output')");
    }

    CommandPayloadStore store(boolean enabled, long maxBytes, int elapsedSeconds) {
        var setting = new CommandPayloadStore.Settings(enabled, Duration.ofSeconds(10), maxBytes);
        var clock = Clock.fixed(START.plusSeconds(elapsedSeconds), ZoneOffset.UTC);
        var store = new CommandPayloadStore(dataSource, transactions, setting, clock, backend());
        store.initialize();

        return store;
    }

    void event(String id) {
        jdbc.update("INSERT INTO agent_events VALUES (?, 'receipt')", id);
    }

    long used() {

        return jdbc.queryForObject("SELECT used_bytes FROM command_payload_budget", Long.class);
    }

    @Test
    void preparingTheReceiptIsPureAndRetentionRechecksTheWritersBudget() {
        var source = store(true, 64, 0);
        var smaller = store(true, 4, 0);
        var disabled = store(false, 64, 0);
        String redacted = "\"🙂[REDACTED]\"";
        var prepared = source.prepare(redacted);
        assertThat(prepared).isNotNull();
        assertThat(smaller.prepare(redacted)).isNull();
        assertThat(disabled.prepare(redacted)).isNull();
        assertThat(used()).isZero();
        event("prepared");
        assertThat(smaller.retainPrepared("prepared", prepared)).isFalse();
        assertThat(disabled.retainPrepared("prepared", prepared)).isFalse();
        assertThat(source.retainPrepared("prepared", prepared)).isTrue();
        assertThat(source.read("prepared")).contains(redacted);
        assertThat(used()).isEqualTo(16);
    }

    @Test
    void independentProcessesCanEnableRetentionAtTheSameTime() throws Exception {
        var start = new CyclicBarrier(2);
        Callable<CommandPayloadStore> open = () -> {
            start.await(5, TimeUnit.SECONDS);

            return store(true, 64, 0);
        };
        try (var executor = Executors.newFixedThreadPool(2)) {
            var stores = executor.invokeAll(List.of(open, open));
            event("ready");
            assertThat(stores.getFirst().get().retainNew("ready", "\"safe\"")).isTrue();
            assertThat(stores.getLast().get().read("ready")).contains("\"safe\"");
            assertThat(used()).isEqualTo(6);
        }
    }

    @Test
    void inactiveStoreNeitherCreatesOutputNorRewritesHistoricalRowsAndCanReadAPeerOptIn() {
        var off = store(false, 64, 0);
        off.sweep();
        assertThat(off.retainNew("historical", "\"existing full output\"")).isFalse();
        assertThat(off.read("historical")).isEmpty();
        String catalogCheck = backend().equals("postgres")
                ? "SELECT to_regclass('command_full_payloads') IS NOT NULL"
                : "SELECT EXISTS(SELECT 1 FROM sqlite_schema WHERE name='command_full_payloads')";
        assertThat(jdbc.queryForObject(catalogCheck, Boolean.class)).isFalse();
        var enabled = store(true, 64, 0);
        assertThat(enabled.read("historical")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT text FROM agent_events WHERE id='historical'", String.class))
                .isEqualTo("existing full output");
        event("new");
        assertThat(enabled.retainNew("new", "\"formatted output\"")).isTrue();
        assertThat(off.read("new")).contains("\"formatted output\"");
    }

    @Test
    void rollbackOfTheCanonicalWriteAlsoRollsBackPayloadMeterAndEviction() {
        var store = store(true, 7, 0);
        event("one");
        assertThat(store.retainNew("one", "\"one\"")).isTrue();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            event("two");
            assertThat(store.retainNew("two", "\"two\"")).isTrue();
            assertThat(store.read("one")).isEmpty();
            assertThat(store.read("two")).contains("\"two\"");
            status.setRollbackOnly();
        });
        assertThat(store.read("one")).contains("\"one\"");
        assertThat(store.read("two")).isEmpty();
        assertThat(used()).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_events WHERE id='two'", Integer.class))
                .isZero();
    }

    @Test
    void byteLimitCountsUtf8AndAnOversizeRowCannotEvictAnything() {
        var store = store(true, 15, 0);
        for (String id : List.of("a", "b", "c", "oversize")) {
            event(id);
        }
        assertThat(store.retainNew("a", "\"α🙂\"")).isTrue();
        assertThat(store.retainNew("b", "\"ab\"")).isTrue();
        assertThat(used()).isEqualTo(12);
        assertThat(store.retainNew("oversize", "\"🙂🙂🙂🙂\"")).isFalse();
        assertThat(store.retainNew("oversize", String.valueOf(Character.MIN_HIGH_SURROGATE)))
                .isFalse();
        assertThat(used()).isEqualTo(12);
        assertThat(store.read("a")).isPresent();
        assertThat(store.read("b")).isPresent();

        assertThat(store.retainNew("c", "\"abc\"")).isTrue();
        assertThat(store.read("a")).isEmpty();
        assertThat(store.read("b")).isPresent();
        assertThat(store.read("c")).isPresent();
        assertThat(used()).isEqualTo(9);
        jdbc.update("DELETE FROM agent_events WHERE id='b'");
        assertThat(store.read("b")).isEmpty();
        assertThat(used()).isEqualTo(5);
    }

    @Test
    void retryCannotExtendTheOriginalExpiryAndAnExactReadCanBeatTheSweep() {
        var store = store(true, 64, 0);
        event("a");
        assertThat(store.retainNew("a", "\"first\"")).isTrue();
        var peer = store(true, 64, 7);
        assertThat(peer.retainNew("a", "\"changed\"")).isTrue();
        assertThat(peer.read("a")).contains("\"first\"");

        var expired = store(false, 64, 10);
        assertThat(expired.read("a")).isEmpty();
        assertThat(used()).isEqualTo(7);
        expired.sweep();
        assertThat(used()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_events WHERE id='a'", Integer.class))
                .isOne();
    }

    @Test
    void aFailedInsertRollsBackEvictionAndALowerLimitOnlyTrimsOptionalOutput() {
        var original = store(true, 12, 0);
        event("first");
        event("second");
        assertThat(original.retainNew("first", "\"first\"")).isTrue();
        assertThat(original.retainNew("second", "\"two\"")).isTrue();
        assertThatThrownBy(() -> original.retainNew("absent-event", "\"other\""))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(used()).isEqualTo(12);
        assertThat(original.read("first")).isPresent();
        assertThat(original.read("second")).isPresent();
        var smaller = store(false, 6, 1);
        smaller.sweep();
        assertThat(smaller.read("first")).isEmpty();
        assertThat(smaller.read("second")).isPresent();
        assertThat(used()).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_events", Integer.class))
                .isEqualTo(3);
    }

    @Test
    void concurrentWritersShareOneQuotaIncludingDuplicateAttempts() throws Exception {
        var first = store(true, 32, 0);
        var peer = store(true, 32, 0);
        List<Callable<Boolean>> calls = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            String id = "parallel-" + i;
            event(id);
            calls.add(() -> first.retainNew(id, "\"safe\""));
            calls.add(() -> peer.retainNew(id, "\"safe\""));
        }
        try (var executor = Executors.newFixedThreadPool(4)) {
            for (var result : executor.invokeAll(calls)) {
                assertThat(result.get()).isTrue();
            }
        }
        assertThat(used()).isEqualTo(30);
        assertThat(jdbc.queryForObject("SELECT sum(payload_bytes) FROM command_full_payloads", Long.class))
                .isEqualTo(used());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_events", Integer.class))
                .isEqualTo(25);
    }

    @Test
    void hardLimitsRejectOversizedConfiguration() {
        assertThatThrownBy(() -> new CommandPayloadStore.Settings(true, Duration.ofDays(31), 100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CommandPayloadStore.Settings(true, Duration.ofDays(30), (1L << 30) + 1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
