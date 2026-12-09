import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.EventFacetCounts;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.EventFtsIndex;
import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.RecordingSqlStore;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionOperations;

/** Measures sharing only predicates that survive the same counted-field includes. */
public class FacetIncludeProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final RecordingCatalog shipped;
    private final RecordingCatalog candidate;
    private int groupedRows;

    /** Load a second version of the store while sharing the DTOs, JDBC driver and connection. */
    private static URLClassLoader isolatedStore(Path directory) throws Exception {
        String store = RecordingSqlStore.class.getName();

        return new URLClassLoader(new URL[] {directory.toUri().toURL()}, FacetIncludeProbe.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(store) && !name.startsWith(store + "$")) {
                    return super.loadClass(name, resolve);
                }
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    loaded = findClass(name);
                }
                if (resolve) {
                    resolveClass(loaded);
                }

                return loaded;
            }
        };
    }

    private FacetIncludeProbe(Connection cx, boolean pg, ClassLoader baseline) throws Exception {
        var jdbc = new JdbcTemplate(new SingleConnectionDataSource(cx, true)) {
            @Override
            public void query(String sql, RowCallbackHandler handler, Object... args) {
                super.query(
                        sql,
                        rs -> {
                            groupedRows++;
                            handler.processRow(rs);
                        },
                        args);
            }
        };
        var clock = Clock.systemUTC();
        var fts = new EventFtsIndex(jdbc, clock) {
            @Override
            public boolean ready() {
                return !pg;
            }
        };
        String backend = pg ? "postgres" : "sqlite";
        candidate = new RecordingSqlStore(jdbc, JSON, clock, fts, backend, null);
        var type = baseline.loadClass(RecordingSqlStore.class.getName());
        var ctor = type.getConstructor(
                JdbcTemplate.class,
                ObjectMapper.class,
                Clock.class,
                EventFtsIndex.class,
                String.class,
                TransactionOperations.class);
        shipped = (RecordingCatalog) ctor.newInstance(jdbc, JSON, clock, fts, backend, null);
    }

    private record Timed(double ms, EventFacetCounts body) {}

    private Timed measure(String q, boolean candidate) throws Exception {
        groupedRows = 0;
        long start = System.nanoTime();
        var body = (candidate ? this.candidate : shipped).facetCounts(q, false, List.of(), false);
        if (groupedRows > 1 + 3 * EventFacetCounts.VALUE_LIMIT) {
            throw new IllegalStateException("Too many grouping rows crossed JDBC: " + groupedRows);
        }

        return new Timed((System.nanoTime() - start) / 1_000_000.0, body);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4 || !(args[0].equals("postgres") || args[0].equals("sqlite"))) {
            throw new IllegalArgumentException(
                    "Usage: FacetIncludeProbe sqlite|postgres new-directory repetitions baseline-classes");
        }
        int repetitions = Integer.parseInt(args[2]);
        if (repetitions < 1) {
            throw new IllegalArgumentException("Positive repetitions required");
        }
        boolean pg = args[0].equals("postgres");
        Path baselineClasses = Path.of(args[3]);
        String storeClass = RecordingSqlStore.class.getName().replace('.', '/') + ".class";
        var digest = MessageDigest.getInstance("SHA-256");
        String baselineHash =
                HexFormat.of().formatHex(digest.digest(Files.readAllBytes(baselineClasses.resolve(storeClass))));
        String currentHash;
        try (var current = RecordingSqlStore.class.getResourceAsStream("/" + storeClass)) {
            currentHash = HexFormat.of().formatHex(digest.digest(current.readAllBytes()));
        }
        if (currentHash.equals(baselineHash)) {
            throw new IllegalArgumentException("Supply a baseline compiled from a different recorder revision");
        }
        var folder = Files.createDirectory(Path.of(args[1]));
        try (var cx = FacetTupleProbe.open(folder, pg);
                var fixture = FacetTupleProbe.isolate(cx, pg);
                var baseline = isolatedStore(baselineClasses)) {
            FacetTupleProbe.seed(cx, pg, true);
            var runner = new FacetIncludeProbe(cx, pg, baseline);
            var cases = new LinkedHashMap<String, Integer>();
            cases.put("source:manual", 620000);
            cases.put("source:source-7", 20000);
            cases.put("kind:evt-0 -source:source-7", 8236);
            cases.put("tool:tool-0", 1932);
            cases.put("project:fixture -source:manual", 154768);
            cases.put("source:manual kind:PostToolUse", 620000);
            cases.put("source:source-0 kind:evt-0", 1177);
            cases.put("source:source-0 session:s-0", 1);
            cases.put("source:absentfixture", 0);
            if (!pg) {
                cases.put("source:manual lowfixture", 620000);
                cases.put("source:source-7 highfixture", 20000);
                cases.put("source:source-7 unique159999", 1);
            }
            var report = new LinkedHashMap<String, Object>();
            report.put("baselineClassSha256", baselineHash);
            report.put("candidateClassSha256", currentHash);
            report.put("engine", cx.getMetaData().getDatabaseProductVersion());
            for (var entry : cases.entrySet()) {
                var shipped = new ArrayList<Double>();
                var shared = new ArrayList<Double>();
                long total = 0;
                for (int pair = -1; pair < repetitions; pair++) {
                    boolean reverse = pair % 2 == 0;
                    var first = runner.measure(entry.getKey(), reverse);
                    var second = runner.measure(entry.getKey(), !reverse);
                    if (!first.body().equals(second.body())
                            || first.body().total() == null
                            || first.body().total().longValue() != entry.getValue()) {
                        throw new IllegalStateException(
                                entry.getKey() + " mismatch: " + first.body() + " vs " + second.body());
                    }
                    total = first.body().total();
                    if (pair >= 0) {
                        shipped.add(reverse ? second.ms() : first.ms());
                        shared.add(reverse ? first.ms() : second.ms());
                    }
                }
                var row = Map.of(
                        "shipped",
                        FacetTupleProbe.stats(shipped),
                        "shared",
                        FacetTupleProbe.stats(shared),
                        "total",
                        total);
                report.put(entry.getKey(), row);
                JSON.writeValue(folder.resolve("report.json").toFile(), report);
                System.out.println(entry.getKey() + " " + row);
            }
        }
    }
}
