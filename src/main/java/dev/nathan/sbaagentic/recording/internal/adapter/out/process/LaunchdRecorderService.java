package dev.nathan.sbaagentic.recording.internal.adapter.out.process;

import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.TrimmedRebuildCutover;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** The recorder as a per-user launchd job, for the cutover only. */
public final class LaunchdRecorderService implements TrimmedRebuildCutover.ServiceControl {

    private static final Duration START_BUDGET = Duration.ofSeconds(120);

    private final String label;
    private final Path plist;
    private final URI baseUrl;
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public LaunchdRecorderService(String label, Path plist, URI baseUrl) {
        this.label = label;
        this.plist = plist;
        this.baseUrl = baseUrl;
    }

    @Override
    public void stop() throws IOException {
        run(List.of("launchctl", "bootout", domain() + "/" + label), true);
    }

    @Override
    public boolean holdsFile(Path database) throws IOException {
        // The WAL and shared-memory files count: a holder of either can still write pages back.
        List<String> command = new ArrayList<>(List.of("lsof", "-t"));
        for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
            Path file = Path.of(database + suffix);
            if (Files.exists(file)) {
                command.add(file.toString());
            }
        }
        Process lsof = new ProcessBuilder(command).redirectErrorStream(true).start();
        String pids = new String(lsof.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        await(lsof);

        return !pids.isEmpty();
    }

    @Override
    public void start() throws IOException {
        run(List.of("launchctl", "bootstrap", domain(), plist.toString()), false);
    }

    @Override
    public void verify() throws IOException {
        Instant deadline = Instant.now().plus(START_BUDGET);
        while (Instant.now().isBefore(deadline)) {
            if (status() == 200) {
                capture();

                return;
            }
            pause();
        }
        throw new IOException("The recorder did not answer /api/status within " + START_BUDGET);
    }

    private int status() {
        try {
            HttpRequest request = HttpRequest.newBuilder(baseUrl.resolve("/api/status"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();

            return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException unreachable) {
            return -1;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();

            return -1;
        }
    }

    private void capture() throws IOException {
        String body = """
            {"source":"manual","clientSessionId":"trimmed-rebuild-cutover","eventType":"ManualCapture",
             "role":"system","text":"Trimmed rebuild cutover verification capture"}
            """;
        HttpRequest request = HttpRequest.newBuilder(baseUrl.resolve("/api/events"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            int code =
                    http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (code != 200) {
                throw new IOException("Verification capture returned HTTP " + code);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted during the verification capture", interrupted);
        }
    }

    private static String domain() throws IOException {
        Process id = new ProcessBuilder("id", "-u").start();
        String uid = new String(id.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        await(id);

        return "gui/" + uid;
    }

    private static void run(List<String> command, boolean tolerateFailure) throws IOException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        int exit = await(process);
        if (exit != 0 && !tolerateFailure) {
            throw new IOException(String.join(" ", command) + " failed (" + exit + "): " + output);
        }
    }

    private static int await(Process process) throws IOException {
        try {
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroy();
                throw new IOException(
                        "Timed out: " + process.info().commandLine().orElse("process"));
            }

            return process.exitValue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", interrupted);
        }
    }

    private static void pause() {
        try {
            Thread.sleep(1_000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
