package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.EventFacetCounts;
import dev.nathan.sbaagentic.recording.SqliteReadInterrupt;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs the packaged facet query and read deadline directly on isolated read-only connections. */
public class ReaderTempProbe {
    private static final ObjectMapper JSON = new ObjectMapper();

    record Result(String query, long micros, String digest, boolean deadline) {}

    record Reader(Connection physical, RecordingSqlStore store, TransactionTemplate read) implements AutoCloseable {
        @Override
        public void close() throws Exception {
            physical.close();
        }
    }

    public static void main(String[] args) throws Exception {
        Path db = Path.of(args[0]).toRealPath();
        String mode = args[1];
        int kib = Integer.parseInt(args[2]);
        int concurrency = Integer.parseInt(args[3]);
        int passes = Integer.parseInt(args[4]);
        int broad = Integer.parseInt(args[5]);
        Path output = Path.of(args[6]);
        boolean varied = "varied".equals(args[7]);
        if (!List.of("MEMORY", "FILE").contains(mode) || kib <= 0 || concurrency <= 0 || passes <= 0) {
            throw new IllegalArgumentException("Invalid benchmark settings");
        }
        var readers = new ArrayList<Reader>();
        var results = new ArrayList<Result>();
        try (ExecutorService workers = Executors.newFixedThreadPool(concurrency)) {
            for (int i = 0; i < concurrency; i++) {
                Reader reader = open(db, mode, kib, broad);
                readers.add(reader);
                measure(reader, "mark " + broad, 1);
            }
            Files.createFile(output.resolve("ready"));
            long until = System.nanoTime() + 30_000_000_000L;
            while (!Files.exists(output.resolve("go"))) {
                if (System.nanoTime() > until) throw new IllegalStateException("Fixture sampler did not start");
                Thread.sleep(10);
            }
            for (int pass = 0; pass < passes; pass++) {
                if (varied) {
                    variedLookups(workers, readers, broad, results);
                } else {
                    results.addAll(wave(workers, readers, "mark", broad));
                    results.addAll(wave(workers, readers, "mark " + broad, 1));
                }
            }
            String sqlite = new JdbcTemplate(
                            new SingleConnectionDataSource(readers.getFirst().physical(), true))
                    .queryForObject("SELECT sqlite_version()", String.class);
            var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            JSON.writeValue(
                    output.resolve("queries.json").toFile(),
                    Map.of(
                            "sqlite",
                            sqlite,
                            "results",
                            results,
                            "heapCommittedBytes",
                            heap.getCommitted(),
                            "heapUsedBytes",
                            heap.getUsed()));
        } finally {
            for (Reader reader : readers) reader.close();
        }
    }

    private static Reader open(Path db, String mode, int kib, int rows) throws Exception {
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toUri() + "?mode=ro&immutable=1");
        try {
            try (Statement config = connection.createStatement()) {
                config.execute("PRAGMA query_only = ON");
                config.execute("PRAGMA temp_store = " + mode);
                config.execute("PRAGMA cache_size = -" + kib);
            }
            var source = new SingleConnectionDataSource(connection, true);
            var jdbc = new JdbcTemplate(source);
            if (jdbc.queryForObject("PRAGMA query_only", Integer.class) != 1
                    || jdbc.queryForObject("PRAGMA cache_size", Integer.class) != -kib
                    || jdbc.queryForObject("PRAGMA temp_store", Integer.class) != (mode.equals("FILE") ? 1 : 2)
                    || jdbc.queryForObject(
                                    "SELECT event_count FROM agent_sessions WHERE id='tomcat-reader'", Integer.class)
                            != rows) {
                throw new IllegalStateException("The fixture or SQLite read settings do not match");
            }
            var clock = Clock.systemUTC();
            // The generator already built the FTS table and all triggers. Skip its writable startup.
            var fts = new EventFtsIndex(jdbc, clock) {
                @Override
                public boolean ready() {
                    return true;
                }
            };
            var store = new RecordingSqlStore(jdbc, JSON, clock, fts);
            var read = new TransactionTemplate(new SqliteTransactionManager(source));
            read.setReadOnly(true);

            return new Reader(connection, store, read);
        } catch (Exception ex) {
            connection.close();
            throw ex;
        }
    }

    private static void variedLookups(ExecutorService workers, List<Reader> readers, int broad, List<Result> results)
            throws Exception {
        // These upper-half numeric terms are unique, including with prefix matching.
        int range = broad - broad / 2;
        int keys = Math.min(256, range);
        for (int i = 0; i < 256; i++) {
            int offset = (i * 73) % 256;
            if (offset >= keys) continue;
            int number = broad - range + 1 + (int) ((long) range * offset / keys);
            for (Result match : wave(workers, readers, "mark " + number, 1)) {
                results.add(new Result("varied", match.micros(), match.digest(), match.deadline()));
            }
        }
    }

    private static List<Result> wave(ExecutorService workers, List<Reader> readers, String q, int expected)
            throws Exception {
        var ready = new CountDownLatch(readers.size());
        var go = new CountDownLatch(1);
        var futures = new ArrayList<Future<Result>>();
        for (var reader : readers) {
            futures.add(workers.submit(() -> {
                ready.countDown();
                go.await();

                return measure(reader, q, expected);
            }));
        }
        ready.await();
        go.countDown();
        var result = new ArrayList<Result>();
        for (var future : futures) result.add(future.get());

        return result;
    }

    private static Result measure(Reader reader, String q, int expected) throws Exception {
        long start = System.nanoTime();
        EventFacetCounts counts;
        try {
            counts = reader.read().execute(status -> reader.store().facetCounts(q, false, List.of(), false));
        } catch (RuntimeException ex) {
            if (SqliteReadInterrupt.causedBy(ex)) {
                return new Result(q, (System.nanoTime() - start) / 1000, null, true);
            }
            throw ex;
        }
        long micros = (System.nanoTime() - start) / 1000;
        if (counts == null || counts.total() == null || counts.total() != expected) {
            throw new IllegalStateException("Unexpected facet count: " + counts);
        }
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(counts));

        return new Result(q, micros, HexFormat.of().formatHex(hash), false);
    }
}
