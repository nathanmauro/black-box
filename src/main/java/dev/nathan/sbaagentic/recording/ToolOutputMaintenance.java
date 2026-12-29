package dev.nathan.sbaagentic.recording;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.nathan.sbaagentic.recording.internal.adapter.out.process.LaunchdRecorderService;
import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.TrimmedRebuild;
import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.TrimmedRebuildCutover;
import dev.nathan.sbaagentic.recording.internal.application.ToolOutputRetentionSettings;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.convert.DurationStyle;

/**
 * The {@code rebuild-trimmed} command. It runs before (and without) the application context, so
 * it never opens the configured database:
 *
 * <ul>
 *   <li>default: a dry run over a snapshot copy, reporting what would be trimmed;
 *   <li>{@code --apply}: an offline rebuild into a new file, verified against the snapshot;
 *   <li>{@code --install-dirty-log}: the trigger log a later cutover needs, on the live file;
 *   <li>{@code --cutover}: the guarded swap, only with every explicit flag.
 * </ul>
 */
public final class ToolOutputMaintenance {

    public static final String COMMAND = "rebuild-trimmed";

    public static final String USAGE = COMMAND + " --snapshot=<verified copy.db> [--apply --output=<new.db>]"
            + " [--work-dir=<dir>] [--min-age=14d] [--sample=1000] [--threads=6] [--limit=<rows>]"
            + " [--transcript-root=<dir>]... [--zstd=zstd]\n"
            + "      " + COMMAND + " --install-dirty-log --live=<db> --confirm-live-write\n"
            + "      " + COMMAND + " --cutover --live=<db> --rebuilt=<new.db> --confirm=<build id>"
            + " --swap-live-database --launchd-label=<label> --launchd-plist=<plist> --url=http://127.0.0.1:8766";

    private static final Set<String> FLAGS =
            Set.of("apply", "cutover", "install-dirty-log", "confirm-live-write", "swap-live-database");

    private ToolOutputMaintenance() {}

    /** Runs the command; returns the process exit code (0 ok, 2 failed checks, 64 usage). */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        Map<String, List<String>> options;
        try {
            options = parse(args);
        } catch (IllegalArgumentException usage) {
            err.println(usage.getMessage());
            err.println("Usage: java -jar <application.jar> " + USAGE);

            return 64;
        }
        try {
            Map<String, Object> report;
            if (options.containsKey("cutover")) {
                report = cutover(options, err);
            } else if (options.containsKey("install-dirty-log")) {
                report = installDirtyLog(options);
            } else {
                report = rebuild(options, err);
            }
            String json = new ObjectMapper()
                    .enable(SerializationFeature.INDENT_OUTPUT)
                    .writeValueAsString(report);
            out.println(json);
            if (report.get("output") instanceof String output) {
                Path path = Path.of(output + ".report.json");
                TrimmedRebuild.createPrivateFile(path);
                Files.writeString(
                        path, json, java.nio.file.StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            }

            return Boolean.TRUE.equals(report.get("ok")) ? 0 : 2;
        } catch (IllegalArgumentException refused) {
            err.println(refused.getMessage());

            return 64;
        } catch (Exception failure) {
            err.println(COMMAND + " failed: " + failure);

            return 1;
        }
    }

    private static Map<String, Object> rebuild(Map<String, List<String>> options, PrintStream progress)
            throws Exception {
        Path snapshot = Path.of(required(options, "snapshot"));
        boolean apply = options.containsKey("apply");
        Path output = apply ? Path.of(required(options, "output")) : null;
        Path workDir = options.containsKey("work-dir")
                ? Path.of(one(options, "work-dir"))
                : apply ? output.resolveSibling(output.getFileName() + ".work") : null;
        List<String> roots =
                options.getOrDefault("transcript-root", ToolOutputRetentionSettings.defaultTranscriptRoots());
        var rebuild = new TrimmedRebuild.Options(
                snapshot,
                output,
                workDir,
                apply,
                DurationStyle.detectAndParse(value(options, "min-age", "14d")),
                Integer.parseInt(value(options, "sample", "1000")),
                Integer.parseInt(value(options, "threads", String.valueOf(defaultThreads()))),
                Long.parseLong(value(options, "limit", String.valueOf(Long.MAX_VALUE))),
                roots,
                value(options, "zstd", "zstd"),
                Clock.systemUTC());
        if (rebuild.minAge().compareTo(Duration.ofDays(1)) < 0) {
            throw new IllegalArgumentException("--min-age must be at least 1d");
        }

        return TrimmedRebuild.run(rebuild, progress);
    }

    private static Map<String, Object> installDirtyLog(Map<String, List<String>> options) throws Exception {
        Path live = Path.of(required(options, "live"));
        if (!options.containsKey("confirm-live-write")) {
            throw new IllegalArgumentException(
                    "--install-dirty-log writes to the live database; add --confirm-live-write");
        }
        Map<String, Object> report = new LinkedHashMap<>(TrimmedRebuildCutover.installDirtyLog(live));
        report.put("ok", true);

        return report;
    }

    private static Map<String, Object> cutover(Map<String, List<String>> options, PrintStream progress)
            throws Exception {
        List<String> missing = new ArrayList<>();
        for (String name : List.of("live", "rebuilt", "confirm", "launchd-label", "launchd-plist", "url")) {
            if (!options.containsKey(name)) {
                missing.add("--" + name);
            }
        }
        if (!options.containsKey("swap-live-database")) {
            missing.add("--swap-live-database");
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("--cutover refuses to run without " + String.join(", ", missing));
        }
        var service = new LaunchdRecorderService(
                one(options, "launchd-label"), Path.of(one(options, "launchd-plist")), URI.create(one(options, "url")));
        var cutover = new TrimmedRebuildCutover.Options(
                Path.of(one(options, "live")),
                Path.of(one(options, "rebuilt")),
                one(options, "confirm"),
                Clock.systemUTC());

        return TrimmedRebuildCutover.run(cutover, service, progress);
    }

    private static Map<String, List<String>> parse(String[] args) {
        Map<String, List<String>> options = new LinkedHashMap<>();
        for (int index = 1; index < args.length; index++) {
            String arg = args[index];
            if (!arg.startsWith("--")) {
                throw new IllegalArgumentException("Unexpected argument: " + arg);
            }
            int equals = arg.indexOf('=');
            String name = equals < 0 ? arg.substring(2) : arg.substring(2, equals);
            if (equals < 0 && !FLAGS.contains(name)) {
                throw new IllegalArgumentException("--" + name + " needs a value (--" + name + "=...)");
            }
            options.computeIfAbsent(name, ignored -> new ArrayList<>())
                    .add(equals < 0 ? "" : arg.substring(equals + 1));
        }

        return options;
    }

    private static String required(Map<String, List<String>> options, String name) {
        if (!options.containsKey(name) || one(options, name).isBlank()) {
            throw new IllegalArgumentException("--" + name + " is required");
        }

        return one(options, name);
    }

    private static String value(Map<String, List<String>> options, String name, String fallback) {
        return options.containsKey(name) ? one(options, name) : fallback;
    }

    private static String one(Map<String, List<String>> options, String name) {
        return options.get(name).getLast();
    }

    private static int defaultThreads() {
        return Math.max(1, Math.min(6, Runtime.getRuntime().availableProcessors() - 2));
    }
}
