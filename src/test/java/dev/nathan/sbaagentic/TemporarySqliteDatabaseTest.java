package dev.nathan.sbaagentic;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;

class TemporarySqliteDatabaseTest {
    @Test
    void closingOneContextCleansOnlyItsFilesAfterBothPools() throws Exception {
        try (var first = new GenericApplicationContext();
                var second = new GenericApplicationContext()) {
            var fixture = new TemporarySqliteDatabase();
            fixture.initialize(first);
            fixture.initialize(second);
            first.refresh();
            second.refresh();
            var one = file(first);
            var two = file(second);
            var closeOrder = new java.util.ArrayList<Boolean>();
            for (String pool : List.of("sqliteWriter", "sqliteReader")) {
                first.getDefaultListableBeanFactory()
                        .registerDisposableBean(pool, () -> closeOrder.add(Files.exists(one)));
            }
            for (String suffix : List.of("-journal", "-wal", "-shm")) {
                Files.createFile(one.resolveSibling(one.getFileName() + suffix));
            }
            assertThat(one).isNotEqualTo(two);
            first.close();
            assertThat(closeOrder).containsExactly(true, true);
            for (String suffix : List.of("", "-journal", "-wal", "-shm")) {
                assertThat(one.resolveSibling(one.getFileName() + suffix)).doesNotExist();
            }
            assertThat(two).isRegularFile();
            second.close();
            assertThat(two).doesNotExist();
        }
    }

    private static Path file(GenericApplicationContext context) {
        String url = context.getEnvironment().getRequiredProperty("spring.datasource.url");

        return Path.of(url.substring("jdbc:sqlite:".length()));
    }
}
