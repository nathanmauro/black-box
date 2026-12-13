package dev.nathan.sbaagentic;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;

/** Owns one file-backed test database for the lifetime of its cached Spring context. */
public final class TemporarySqliteDatabase implements ApplicationContextInitializer<GenericApplicationContext> {
    private static final String OWNER = TemporarySqliteDatabase.class.getName();

    @Override
    public void initialize(GenericApplicationContext context) {
        Path file;
        try {
            file = Files.createTempFile("black-box-spring-", ".db");
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        var beans = context.getDefaultListableBeanFactory();
        beans.registerDisposableBean(OWNER, () -> {
            for (String suffix : List.of("-journal", "-wal", "-shm", "")) {
                Files.deleteIfExists(file.resolveSibling(file.getFileName() + suffix));
            }
        });
        beans.registerDependentBean(OWNER, "sqliteWriter");
        beans.registerDependentBean(OWNER, "sqliteReader");
        TestPropertyValues.of("spring.datasource.url=jdbc:sqlite:" + file).applyTo(context);
    }
}
