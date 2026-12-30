package dev.nathan.sbaagentic.recording;

import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.SqliteServerLock;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.util.StringUtils;

/** After profile and command-line overrides, before the banner, connection pools and schema. */
public final class SqliteServerStartup implements ApplicationListener<ApplicationEnvironmentPreparedEvent> {
    @Override
    public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
        var environment = event.getEnvironment();
        if (!environment.getProperty("sba.storage.backend", "sqlite").equalsIgnoreCase("sqlite")) {
            return;
        }
        String url = environment.getProperty(
                "spring.datasource.hikari.jdbc-url", environment.getProperty("spring.datasource.url", ""));
        // The launchd template rotates the application log and disables console logging.
        boolean fileLog = StringUtils.hasText(environment.getProperty("logging.file.name"))
                || StringUtils.hasText(environment.getProperty("logging.file.path"));
        var log = LoggerFactory.getLogger(SqliteServerStartup.class);
        try {
            var lock = SqliteServerLock.start(url, fileLog ? log::warn : System.err::println);
            // Boot runs these handlers only after closing the application context and both pools.
            SpringApplication.getShutdownHandlers().add(lock::close);
        } catch (SqliteServerLock.Busy busy) {
            if (fileLog) {
                log.error(busy.getMessage());
            } else {
                System.err.println(busy.getMessage());
            }
            System.exit(73);
        }
    }
}
