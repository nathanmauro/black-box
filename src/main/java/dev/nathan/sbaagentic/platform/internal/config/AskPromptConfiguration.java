package dev.nathan.sbaagentic.platform.internal.config;

import dev.nathan.sbaagentic.ask.AskPromptRedactor;
import dev.nathan.sbaagentic.recording.ExportRedactor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class AskPromptConfiguration {
    @Bean
    AskPromptRedactor askPromptRedactor(ExportRedactor redactor) {
        return redactor::redactForSummary;
    }
}
