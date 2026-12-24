package dev.nathan.sbaagentic;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs a command in a directory that holds its own application.yml, which names another database. */
class ConfigurationLocationProcessTest {
    @TempDir
    Path directory;

    @BeforeEach
    void anotherProjectsConfiguration() throws Exception {
        Files.writeString(
                directory.resolve("application.yml"),
                "spring.datasource.url: jdbc:sqlite:" + directory.resolve("other.db"));
    }

    @Test
    void configurationInTheWorkingDirectoryIsNotRead() throws Exception {
        run(Map.of());

        assertThat(directory.resolve("own.db")).exists();
        assertThat(directory.resolve("other.db")).doesNotExist();
    }

    @Test
    void theServerDoesNotReadItEither() throws Exception {
        Process server = start(Map.of(), "--server.port=0", "--server.address=127.0.0.1");
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (server.isAlive() && System.nanoTime() < deadline && !Files.exists(directory.resolve("own.db"))) {
                Thread.sleep(50);
            }
            assertThat(directory.resolve("own.db")).exists();
            assertThat(directory.resolve("other.db")).doesNotExist();
        } finally {
            server.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void configurationTheUserNamesIsRead() throws Exception {
        run(Map.of("SPRING_CONFIG_ADDITIONAL_LOCATION", "file:" + directory.resolve("application.yml")));

        assertThat(directory.resolve("other.db")).exists();
        assertThat(directory.resolve("own.db")).doesNotExist();
    }

    private void run(Map<String, String> environment) throws Exception {
        Process process = start(environment, "sessions");
        try {
            assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue())
                    .as(Files.readString(directory.resolve("output.log")))
                    .isZero();
        } finally {
            process.destroyForcibly();
        }
    }

    private Process start(Map<String, String> environment, String... arguments) throws Exception {
        String classpath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(path -> Path.of(path).toAbsolutePath().toString())
                .collect(Collectors.joining(File.pathSeparator));
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + directory,
                "-Djava.io.tmpdir=" + directory,
                "-cp",
                classpath,
                SbaAgenticApplication.class.getName()));
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(directory.resolve("output.log").toFile());
        builder.environment().clear();
        builder.environment()
                .putAll(Map.of(
                        "HOME", directory.toString(),
                        "SBA_DATASOURCE_URL", "jdbc:sqlite:" + directory.resolve("own.db"),
                        "SBA_LOCAL_AI_ENABLED", "false",
                        "SBA_SUMMARY_BACKEND", "local",
                        "SBA_MEMORY_EMBEDDING_ENABLED", "false",
                        "SBA_ASK_EMBEDDING_ENABLED", "false",
                        "SBA_EDITOR_ENABLED", "false"));
        builder.environment().putAll(environment);
        Process process = builder.start();
        process.getOutputStream().close();

        return process;
    }
}
