package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import jakarta.annotation.PostConstruct;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Optional full output for newly recorded commands. The capture transaction supplies already-redacted JSON. */
@Repository
@DependsOnDatabaseInitialization
@EnableConfigurationProperties(CommandPayloadStore.Settings.class)
public class CommandPayloadStore {
    private static final long MAX_BYTES = 1L << 30;
    private static final Duration MAX_AGE = Duration.ofDays(30);
    private static final int EVICTION_BATCH = 256;
    private final JdbcTemplate jdbc;
    private final DataSource dataSource;
    private final TransactionTemplate write;
    private final TransactionTemplate read;
    private final Settings settings;
    private final Clock clock;
    private final String backend;
    private volatile boolean installed;

    @ConfigurationProperties("sba.ingestion.command-retention.full")
    public record Settings(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("30d") Duration maxAge,
            @DefaultValue("1073741824") long maxBytes) {
        public Settings {
            if (maxAge == null
                    || maxAge.compareTo(Duration.ofMillis(1)) < 0
                    || maxAge.compareTo(MAX_AGE) > 0
                    || maxBytes < 1
                    || maxBytes > MAX_BYTES) {
                throw new IllegalArgumentException(
                        "Full command retention requires an age from 1 ms to 30 days and a byte limit from 1 to"
                                + " 1073741824.");
            }
        }
    }

    public CommandPayloadStore(
            DataSource dataSource,
            PlatformTransactionManager transactions,
            Settings settings,
            Clock clock,
            @Value("${sba.storage.backend:sqlite}") String backend) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.dataSource = dataSource;
        this.write = new TransactionTemplate(transactions);
        this.read = new TransactionTemplate(transactions);
        this.read.setReadOnly(true);
        this.settings = settings;
        this.clock = clock;
        this.backend = backend.strip().toLowerCase(Locale.ROOT);
    }

    @PostConstruct
    void initialize() {
        if (!List.of("sqlite", "postgres").contains(backend)) {
            throw new IllegalArgumentException("Unsupported command payload storage backend");
        }
        if (!settings.enabled() || installed()) {

            return;
        }
        ResourceDatabasePopulator schema = new ResourceDatabasePopulator(
                new ClassPathResource("db/command-payload/tables.sql"),
                new ClassPathResource("db/command-payload/" + backend + ".sql"));
        schema.setSeparator("@@");
        write.executeWithoutResult(status -> {
            if (backend.equals("postgres")) {
                // Independent CLI and server processes may both enable retention on an empty schema.
                jdbc.query(
                        "SELECT pg_advisory_xact_lock(hashtext(current_schema()), hashtext('command-full-payloads'))",
                        rs -> null);
            }
            if (!tableExists()) {
                schema.execute(dataSource);
            }
        });
        installed = true;
    }

    private boolean tableExists() {
        String query = backend.equals("sqlite")
                ? "SELECT EXISTS (SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = 'command_full_payloads')"
                : "SELECT to_regclass('command_full_payloads') IS NOT NULL";

        return Boolean.TRUE.equals(jdbc.queryForObject(query, Boolean.class));
    }

    private boolean installed() {
        if (!installed && tableExists()) {
            installed = true;
        }

        return installed;
    }

    /** An eligible payload whose UTF-8 size was measured before inserting its canonical receipt. */
    public static final class Prepared {
        private final String redactedJson;
        private final long bytes;

        private Prepared(String redactedJson, long bytes) {
            this.redactedJson = redactedJson;
            this.bytes = bytes;
        }
    }

    /** Returns null when this recorder will not retain the supplied, already-redacted JSON. */
    public Prepared prepare(String redactedJson) {
        if (!settings.enabled()
                || redactedJson == null
                || redactedJson.length() > settings.maxBytes()
                || redactedJson.isBlank()) {

            return null;
        }
        long bytes = utf8BytesWithinBudget(redactedJson);

        return bytes < 0 ? null : new Prepared(redactedJson, bytes);
    }

    public boolean retainNew(String eventId, String redactedJson) {

        return retainPrepared(eventId, prepare(redactedJson));
    }

    /**
     * Called only when the canonical event is newly inserted. A replayed capture must not revive
     * a payload that was already expired or evicted. Existing rows keep their original expiry.
     */
    public boolean retainPrepared(String eventId, Prepared payload) {
        if (!settings.enabled() || payload == null || payload.bytes > settings.maxBytes()) {

            return false;
        }

        return Boolean.TRUE.equals(write.execute(status -> {
            long position = lockBudget();
            long now = clock.millis();
            List<Long> existing = jdbc.queryForList(
                    "SELECT expires_at_ms FROM command_full_payloads WHERE event_id = ?", Long.class, eventId);
            if (!existing.isEmpty()) {

                return existing.getFirst() > now;
            }
            removeExpired(now);
            trimTo(settings.maxBytes() - payload.bytes);
            jdbc.update(
                    """
                    INSERT INTO command_full_payloads
                           (event_id, retained_position, expires_at_ms, payload_bytes, redacted_json)
                    VALUES (?, ?, ?, ?, ?)
                    """, eventId, position, now + settings.maxAge().toMillis(), payload.bytes, payload.redactedJson);

            return true;
        }));
    }

    /** Count encoded bytes without allocating a second copy of a potentially large command. */
    private long utf8BytesWithinBudget(String value) {
        long bytes = value.length();
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch >= 0x800) {
                bytes += 2;
                if (Character.isSurrogate(ch)) {
                    if (++i >= value.length() || !Character.isSurrogatePair(ch, value.charAt(i))) {

                        return -1;
                    }
                }
            } else if (ch >= 0x80) {
                bytes++;
            }
            if (bytes > settings.maxBytes()) {

                return -1;
            }
        }

        return bytes;
    }

    /** Exact lookup only. Expired output disappears even if the periodic sweep has not run. */
    @Transactional(readOnly = true)
    public Optional<String> read(String eventId) {
        if (!installed()) {

            return Optional.empty();
        }

        return jdbc.queryForList("""
            SELECT redacted_json FROM command_full_payloads WHERE event_id = ? AND expires_at_ms > ?
            """, String.class, eventId, clock.millis()).stream()
                .findFirst();
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(fixedDelay = 3600000, initialDelay = 3600000)
    public void sweep() {
        if (Boolean.TRUE.equals(read.execute(status -> needsSweep()))) {
            write.executeWithoutResult(status -> {
                lockBudget();
                removeExpired(clock.millis());
                trimTo(settings.maxBytes());
            });
        }
    }

    private boolean needsSweep() {

        return installed()
                && Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM command_full_payloads WHERE expires_at_ms <= ?)
                        OR EXISTS(SELECT 1 FROM command_payload_budget WHERE used_bytes > ?)
                    """, Boolean.class, clock.millis(), settings.maxBytes()));
    }

    private long lockBudget() {

        // Both dialects serialize writers on this singleton before inspecting inventory.
        return jdbc.queryForObject("""
            UPDATE command_payload_budget SET next_position = next_position + 1
             WHERE id = 1 RETURNING next_position
            """, Long.class);
    }

    private void removeExpired(long now) {
        jdbc.update("DELETE FROM command_full_payloads WHERE expires_at_ms <= ?", now);
    }

    private record StoredSize(long position, long bytes) {}

    private void trimTo(long limit) {
        long used = jdbc.queryForObject("SELECT used_bytes FROM command_payload_budget WHERE id = 1", Long.class);
        while (used > limit) {
            List<StoredSize> oldest =
                    jdbc.query("""
                        SELECT retained_position, payload_bytes FROM command_full_payloads
                         ORDER BY retained_position LIMIT ?
                        """, (rs, row) -> new StoredSize(rs.getLong(1), rs.getLong(2)), EVICTION_BATCH);
            if (oldest.isEmpty()) {
                throw new IllegalStateException("Command payload byte meter does not match retained rows");
            }
            long cut = 0;
            for (StoredSize row : oldest) {
                used -= row.bytes();
                cut = row.position();
                if (used <= limit) {
                    break;
                }
            }
            jdbc.update("DELETE FROM command_full_payloads WHERE retained_position <= ?", cut);
        }
    }
}
