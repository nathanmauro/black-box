package dev.nathan.sbaagentic.summary;

import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "sba.summary")
public class SummaryProperties {

    private String backend = "none";
    private String externalCommand = "scripts/summarize-with-codex.sh";
    private Duration timeout = Duration.ofMinutes(10);

    public String getBackend() {

        return backend;
    }

    public void setBackend(String backend) {
        String selected = backend == null ? "" : backend.strip().toLowerCase(Locale.ROOT);
        if (!Set.of("none", "local", "external").contains(selected)) {
            throw new IllegalArgumentException("Summary backend must be none, local, or external");
        }
        this.backend = selected;
    }

    public String getExternalCommand() {

        return externalCommand;
    }

    public void setExternalCommand(String externalCommand) {
        this.externalCommand = externalCommand;
    }

    public Duration getTimeout() {

        return timeout;
    }

    public void setTimeout(Duration timeout) {
        this.timeout = timeout;
    }
}
