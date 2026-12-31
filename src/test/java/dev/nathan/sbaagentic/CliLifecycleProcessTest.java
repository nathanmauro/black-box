package dev.nathan.sbaagentic;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.summary.SummaryBackfillResult;
import dev.nathan.sbaagentic.summary.SummaryOperations;
import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;

class CliLifecycleProcessTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    static Stream<List<String>> readCommands() {
        return Stream.of(
                List.of("sessions"), List.of("search", "fixture"), List.of("doctor"), List.of("embeddings-backfill"));
    }

    @ParameterizedTest
    @MethodSource("readCommands")
    void readCommandsExitAfterJson(List<String> args) throws Exception {
        Fixture fixture = fixture();
        Result result = run(fixture, args);
        assertThat(result.exitCode()).as(result.output()).isZero();
        JsonNode json = mapper.readTree(result.output());
        assertThat(json).isNotNull();
        assertThat(eventCount(fixture)).isZero();
        if (args.getFirst().equals("embeddings-backfill"))
            assertThat(json.path("apply").asBoolean()).isFalse();
        if (args.getFirst().equals("doctor")) {
            assertThat(json.path("localAi").path("enabled").asBoolean()).isFalse();
            assertThat(json.has("elasticsearch")).isFalse();
        }
    }

    @Test
    void captureCommitsBeforeSuccessfulExit() throws Exception {
        Fixture fixture = fixture();
        Result result = run(fixture, List.of("ingest", "--session=cli-fixture", "--text=Durable fixture"));
        assertThat(result.exitCode()).as(result.output()).isZero();
        JsonNode capture = mapper.readTree(result.output());
        assertThat(capture.path("eventId").asText()).isNotBlank();
        assertThat(eventCount(fixture)).isEqualTo(1);
        assertThat(scalar(fixture, "SELECT text FROM agent_events")).isEqualTo("Durable fixture");
        assertThat(scalar(fixture, "SELECT id FROM agent_events"))
                .isEqualTo(capture.path("eventId").asText());
    }

    @Test
    void commandFailureStillExitsNonzero() throws Exception {
        Fixture fixture = fixture();
        Result result = run(fixture, List.of("search"));
        assertThat(result.exitCode()).isNotZero();
        assertThat(result.output()).contains("search requires a query");
        assertThat(eventCount(fixture)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"summarize", "summarize-missing"})
    void explicitSummaryFinishesAndPersistsBeforeExit(String command) throws Exception {
        Fixture fixture = fixture();
        Result capture = run(fixture, List.of("ingest", "--session=summary-fixture", "--text=Local fixture evidence"));
        assertThat(capture.exitCode()).as(capture.output()).isZero();
        String session = mapper.readTree(capture.output()).path("sessionId").asText();
        Result result = run(fixture, command.equals("summarize") ? List.of(command, session) : List.of(command));
        assertThat(result.exitCode()).as(result.output()).isZero();
        assertThat(mapper.readTree(result.output())).isNotNull();
        assertThat(scalar(fixture, "SELECT summary FROM agent_sessions")).contains("Local fixture evidence");
        assertThat(eventCount(fixture)).isEqualTo(1);
    }

    @Test
    void terminalCaptureRemainsCommittedWhenOptionalSummaryIsPendingAtClose() throws Exception {
        Fixture fixture = fixture();
        Path factories =
                Files.createDirectories(fixture.directory().resolve("META-INF")).resolve("spring.factories");
        Files.writeString(
                factories,
                ApplicationContextInitializer.class.getName() + "=" + BlockingSummaryInitializer.class.getName());
        Result result = run(
                fixture,
                List.of(
                        "ingest",
                        "--session=terminal-fixture",
                        "--type=Stop",
                        "--text=Terminal fixture evidence",
                        "--fixture.summary.marker=" + fixture.directory().resolve("summary-started")));
        assertThat(result.exitCode()).as(result.output()).isZero();
        assertThat(mapper.readTree(result.output()).path("eventId").asText()).isNotBlank();
        assertThat(fixture.directory().resolve("summary-started")).exists();
        assertThat(eventCount(fixture)).isEqualTo(1);
        assertThat(scalar(fixture, "SELECT event_type FROM agent_events")).isEqualTo("Stop");
        assertThat(scalar(fixture, "SELECT text FROM agent_events")).isEqualTo("Terminal fixture evidence");
        assertThat(scalar(fixture, "SELECT summary FROM agent_sessions")).isNull();
    }

    @Test
    void noCommandServerRemainsAvailableUntilGracefulShutdown() throws Exception {
        Fixture fixture = fixture();
        Process process = start(fixture, List.of("--logging.level.root=INFO"));
        try (HttpClient client = HttpClient.newHttpClient()) {
            int port = awaitServer(process, fixture);
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/status"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString())
                            .statusCode())
                    .isEqualTo(200);
            assertThat(process.isAlive()).isTrue();
            process.destroy();
            assertThat(process.waitFor(10, TimeUnit.SECONDS))
                    .as("Graceful owned server shutdown")
                    .isTrue();
            assertThat(Files.readString(fixture.output())).contains("Graceful shutdown complete", "Shutdown completed");
        } finally {
            stop(process);
        }
    }

    @Test
    void aSecondServerCannotInitializeTheSameDatabaseThroughAnotherName() throws Exception {
        Fixture first = fixture();
        Fixture second = fixture();
        Process owner = start(first, List.of());
        try {
            awaitServer(owner, first);
            Files.createLink(second.database(), first.database());
            Path init = Files.writeString(second.directory().resolve("probe.sql"), "CREATE TABLE duplicate_start(id);");
            Process contender = start(second, List.of("--spring.sql.init.data-locations=" + init.toUri()));
            try {
                assertThat(contender.waitFor(10, TimeUnit.SECONDS))
                        .as("Second server should exit. Output: %s", Files.readString(second.output()))
                        .isTrue();
                assertThat(contender.exitValue()).isNotZero();
                String message = Files.readString(second.output()).strip();
                assertThat(message)
                        .contains(
                                second.database().getFileName().toString(), "PID " + owner.pid(), "SBA_DATASOURCE_URL")
                        .doesNotContain("\n");
                assertThat(scalar(first, "SELECT count(*) FROM sqlite_master WHERE name='duplicate_start'"))
                        .isEqualTo("0");
                assertThat(owner.isAlive()).isTrue();
            } finally {
                stop(contender);
            }
        } finally {
            stop(owner);
        }

        Process restarted = start(first, List.of());
        try {
            awaitServer(restarted, first);
        } finally {
            restarted.destroy();
            stopAfterGracePeriod(restarted);
        }
    }

    @Test
    void ingestSurvivesABriefStartupLock() throws Exception {
        Fixture fixture = fixture();
        Path label = Path.of(fixture.database() + "-server.lock");
        Files.writeString(label, "Black Box PID " + ProcessHandle.current().pid());
        try (var channel = FileChannel.open(label, StandardOpenOption.WRITE)) {
            var startup = channel.lock(1, 1, false);
            Process command = start(fixture, List.of("ingest", "--session=waiting", "--text=Orchard"));
            try {
                assertThat(command.waitFor(1400, TimeUnit.MILLISECONDS)).isFalse();
                startup.release();
                assertThat(command.waitFor(10, TimeUnit.SECONDS)).isTrue();
                assertThat(command.exitValue())
                        .as(Files.readString(fixture.output()))
                        .isZero();
                assertThat(eventCount(fixture)).isOne();
            } finally {
                stop(command);
            }
        }
    }

    @Test
    void localCommandsWaitForTheServerToFinishPreparingTheDatabase() throws Exception {
        Fixture server = fixture();
        Fixture command = fixture();
        Path factories =
                Files.createDirectories(server.directory().resolve("META-INF")).resolve("spring.factories");
        Files.writeString(
                factories, ApplicationContextInitializer.class.getName() + "=" + PauseStartup.class.getName());
        Path marker = server.directory().resolve("preparing");
        Process owner = start(server, List.of("--fixture.preparing=" + marker));
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.exists(marker) && owner.isAlive() && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            assertThat(marker).as(Files.readString(server.output())).exists();
            Files.createLink(command.database(), server.database());
            Result busy = run(command, List.of("doctor"));
            assertThat(busy.exitCode()).as(busy.output()).isEqualTo(73);
            assertThat(busy.output().strip())
                    .contains("PID " + owner.pid(), "Retry", "startup")
                    .doesNotContain("\n");
            assertThat(Files.size(server.database())).isZero();
            Files.delete(command.database());
            Files.delete(marker);
            awaitServer(owner, server);

            Result ready = run(
                    command, List.of("doctor", "--spring.datasource.hikari.jdbc-url=jdbc:sqlite:" + server.database()));
            assertThat(ready.exitCode()).as(ready.output()).isZero();
            assertThat(mapper.readTree(ready.output()).has("health")).isTrue();
            assertThat(command.database()).doesNotExist();
        } finally {
            stop(owner);
        }
    }

    public static class PauseStartup implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            Path marker = Path.of(context.getEnvironment().getRequiredProperty("fixture.preparing"));
            try {
                Files.createFile(marker);
                while (Files.exists(marker)) {
                    Thread.sleep(25);
                }
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }
    }

    @Test
    void aSecondServerUsesTheServiceLogWhenTheConsoleIsOff() throws Exception {
        Fixture first = fixture();
        Fixture second = fixture();
        Process owner = start(first, List.of());
        try {
            awaitServer(owner, first);
            Path serviceLog = second.directory().resolve("service.log");
            var denied = run(
                    second,
                    List.of(
                            "--spring.datasource.hikari.jdbc-url=jdbc:sqlite:" + first.database(),
                            "--logging.file.name=" + serviceLog,
                            "--logging.threshold.console=OFF"));
            assertThat(denied.exitCode()).isEqualTo(73);
            assertThat(denied.output()).isBlank();
            assertThat(Files.readString(serviceLog).strip())
                    .contains("PID " + owner.pid())
                    .doesNotContain("\n");
            assertThat(second.database()).doesNotExist();
        } finally {
            owner.destroy();
            stopAfterGracePeriod(owner);
        }
    }

    private void stopAfterGracePeriod(Process process) throws Exception {
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            stop(process);
        }
    }

    private int awaitServer(Process process, Fixture fixture) throws Exception {
        var portPattern = Pattern.compile("Tomcat started on port (\\d+)");
        int port = 0;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline && process.isAlive()) {
            var match = portPattern.matcher(Files.readString(fixture.output()));
            if (match.find()) {
                port = Integer.parseInt(match.group(1));
                break;
            }
            Thread.sleep(50);
        }
        assertThat(port).as(Files.readString(fixture.output())).isPositive();

        return port;
    }

    private Result run(Fixture fixture, List<String> args) throws Exception {
        Process process = start(fixture, args);
        try {
            assertThat(process.waitFor(10, TimeUnit.SECONDS))
                    .as("Command exits after completing: " + args)
                    .isTrue();

            return new Result(process.exitValue(), Files.readString(fixture.output()));
        } finally {
            stop(process);
        }
    }

    private Process start(Fixture fixture, List<String> args) throws Exception {
        String classpath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(path -> Path.of(path).toAbsolutePath().toString())
                .collect(Collectors.joining(File.pathSeparator));
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + fixture.home(),
                "-Djava.io.tmpdir=" + fixture.directory(),
                "-cp",
                fixture.directory() + File.pathSeparator + classpath,
                SbaAgenticApplication.class.getName()));
        command.addAll(args);
        command.addAll(List.of(
                "--spring.config.location=classpath:/application.yml",
                "--spring.datasource.url=jdbc:sqlite:" + fixture.database(),
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--sba.auth.enabled=false",
                "--sba.editor.enabled=false",
                "--sba.local-ai.enabled=false",
                "--sba.summary.backend=external",
                "--sba.summary.external-command=/bin/cat",
                "--sba.memory.embedding.enabled=false",
                "--sba.ask.embedding-enabled=false",
                "--sba.exports.targets[0].enabled=false",
                "--sba.storage.retire-workflow=false",
                "--sba.transcript.claude-roots[0]=" + fixture.home().resolve("unavailable"),
                "--sba.transcript.codex-roots[0]=" + fixture.home().resolve("unavailable"),
                "--spring.main.banner-mode=off"));
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(fixture.directory().toFile())
                .redirectErrorStream(true)
                .redirectOutput(fixture.output().toFile());
        builder.environment().clear();
        builder.environment()
                .putAll(Map.of(
                        "HOME",
                        fixture.home().toString(),
                        "TMPDIR",
                        fixture.directory().toString(),
                        "LANG",
                        "C.UTF-8"));
        Process process = builder.start();
        process.getOutputStream().close();

        return process;
    }

    private void stop(Process process) throws Exception {
        if (process.isAlive()) {
            process.destroyForcibly();
            assertThat(process.waitFor(5, TimeUnit.SECONDS))
                    .as("Owned fixture process reaped")
                    .isTrue();
        }
    }

    private Fixture fixture() throws Exception {
        Path directory = Files.createDirectory(tempDir.resolve(UUID.randomUUID().toString()));

        return new Fixture(
                directory,
                Files.createDirectory(directory.resolve("home")),
                directory.resolve("fixture.db"),
                directory.resolve("output.log"));
    }

    private String scalar(Fixture fixture, String sql) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + fixture.database());
                var statement = connection.createStatement();
                var rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();

            return rows.getString(1);
        }
    }

    private int eventCount(Fixture fixture) throws Exception {
        return Integer.parseInt(scalar(fixture, "SELECT count(*) FROM agent_events"));
    }

    private record Fixture(Path directory, Path home, Path database, Path output) {}

    private record Result(int exitCode, String output) {}

    /** Activated only by this test's temporary spring.factories resource in its isolated child JVM. */
    public static class BlockingSummaryInitializer
            implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            CountDownLatch started = new CountDownLatch(1);
            Path marker = Path.of(context.getEnvironment().getRequiredProperty("fixture.summary.marker"));
            SummaryOperations fake = new SummaryOperations() {
                @Override
                public AgentSession summarize(String sessionId) {
                    try {
                        Files.writeString(marker, "optional summary began");
                        started.countDown();
                        new CountDownLatch(1).await();
                        throw new AssertionError("Blocking fixture unexpectedly completed");
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Fixture summary interrupted during shutdown", ex);
                    } catch (java.io.IOException ex) {
                        throw new IllegalStateException(ex);
                    }
                }

                @Override
                public AgentSession summarizeFinished(String sessionId) {
                    return summarize(sessionId);
                }

                @Override
                public AgentSession summarize(String source, String clientSessionId) {
                    return summarize(clientSessionId);
                }

                @Override
                public SummaryBackfillResult summarizeMissing(int limit) {
                    throw new UnsupportedOperationException();
                }
            };
            context.addBeanFactoryPostProcessor(
                    factory -> factory.registerResolvableDependency(SummaryOperations.class, fake));
            context.addApplicationListener(event -> {
                if (event instanceof ApplicationReadyEvent) {
                    try {
                        if (!started.await(5, TimeUnit.SECONDS))
                            throw new IllegalStateException("Fixture summary never started");
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(ex);
                    }
                }
            });
        }
    }
}
