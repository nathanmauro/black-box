package dev.nathan.sbaagentic.memory.internal.config;

import dev.nathan.sbaagentic.memory.internal.adapter.out.process.LocalGitReachability;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalCommitReachability;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "sba.broadcasts.local-ref.enabled", havingValue = "true")
@EnableConfigurationProperties(LocalRefConfiguration.Settings.class)
class LocalRefConfiguration {
    @ConfigurationProperties("sba.broadcasts.local-ref")
    record Settings(Map<String, Path> repositories) {}

    @Bean
    LocalCommitReachability localCommitReachability(Settings settings) {
        return new LocalGitReachability(settings.repositories() == null ? Map.of() : settings.repositories());
    }
}
