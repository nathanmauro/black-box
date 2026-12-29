package dev.nathan.sbaagentic.platform.internal.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.nathan.sbaagentic.ask.AskModelProperties;
import dev.nathan.sbaagentic.ask.AskPromptRedactor;
import dev.nathan.sbaagentic.ask.AskProperties;
import dev.nathan.sbaagentic.memory.MemoryEmbeddingProperties;
import dev.nathan.sbaagentic.memory.MemoryRecallProperties;
import dev.nathan.sbaagentic.memory.MemoryVectorProperties;
import dev.nathan.sbaagentic.recording.ExportRedactor;
import dev.nathan.sbaagentic.recording.IngestionProperties;
import dev.nathan.sbaagentic.summary.SummaryExportProperties;
import dev.nathan.sbaagentic.summary.SummaryModelProperties;
import dev.nathan.sbaagentic.summary.SummaryProperties;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class SbaConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(SbaConfiguration.class);

    @Test
    void askUsesTheRedactorThatPreservesTextAfterCredentialFields() {
        var redactor = mock(ExportRedactor.class);
        when(redactor.redactForSummary("citation")).thenReturn("masked citation");

        contextRunner
                .withUserConfiguration(AskPromptConfiguration.class)
                .withBean(ExportRedactor.class, () -> redactor)
                .run(context -> assertThat(context.getBean(AskPromptRedactor.class).redact("citation"))
                        .isEqualTo("masked citation"));
    }

    @Test
    void disablesModelSummariesByDefault() {
        contextRunner.run(context -> {
            assertThat(context.getEnvironment().getProperty("sba.summary.backend"))
                    .isEqualTo("none");
            assertThat(context.getBean(SummaryProperties.class).getBackend()).isEqualTo("none");
            assertThat(context.getBean(AskProperties.class).getDefaultAskCitations())
                    .isEqualTo(6);
            assertThat(context.getBean(AskProperties.class).isEmbeddingEnabled())
                    .isTrue();
            assertThat(context.getEnvironment().containsProperty("sba.elasticsearch.enabled"))
                    .isFalse();
            assertThat(context.getBean(IngestionProperties.class).getMaxTextLength())
                    .isEqualTo(20_000);
            assertThat(context.getBean(SummaryModelProperties.class).getModel()).isEqualTo("local-model");
            assertThat(context.getBean(AskModelProperties.class).getModel()).isEqualTo("local-model");
            assertThat(context.getBean(MemoryEmbeddingProperties.class).getModel())
                    .isEqualTo("nomic-embed-text");
            assertThat(context.getBean(MemoryEmbeddingProperties.class).getDimensions())
                    .isEqualTo(768);
            assertThat(context.getBean(MemoryEmbeddingProperties.class).getDocumentPrefix())
                    .isEqualTo("search_document: ");
            assertThat(context.getBean(MemoryEmbeddingProperties.class).getQueryPrefix())
                    .isEqualTo("search_query: ");
            assertThat(context.getBean(MemoryRecallProperties.class).getRelevanceFloor())
                    .isEqualTo(0.61);
            assertThat(context.getBean(MemoryVectorProperties.class).getSqliteVecPath())
                    .isEmpty();
            assertThat(context.getBean(SummaryExportProperties.class).getTargets())
                    .singleElement()
                    .extracting(SummaryExportProperties.Target::getId)
                    .isEqualTo("obsidian");
        });
    }

    @Test
    void everyShutdownPhaseEndsBeforeBrowsersReconnectAndInsideTheServiceManagerExitTimeout() {
        // launchd sends SIGKILL 5 s after SIGTERM, losing queued and fan-out work. Browsers reconnect
        // an ended EventSource after 3 s, and a 503 from the paused connector would end it for good.
        contextRunner.run(context -> assertThat(Binder.get(context.getEnvironment())
                        .bind("spring.lifecycle.timeout-per-shutdown-phase", Duration.class)
                        .get())
                .isLessThan(Duration.ofSeconds(3)));
    }

    @Test
    void bindsExplicitLocalSummaryBackendOverride() {
        contextRunner.withPropertyValues("SBA_SUMMARY_BACKEND=local").run(context -> {
            assertThat(context.getEnvironment().getProperty("sba.summary.backend"))
                    .isEqualTo("local");
            assertThat(context.getBean(SummaryProperties.class).getBackend()).isEqualTo("local");
        });
    }

    @Test
    void bindsOfflineProfileWithZeroExternalCallsOrModelEndpoints() {
        contextRunner.withPropertyValues("spring.profiles.active=offline").run(context -> {
            assertThat(context.getBean(SummaryProperties.class).getBackend()).isEqualTo("local");
            assertThat(context.getBean(SummaryModelProperties.class).isEnabled())
                    .isFalse();
            assertThat(context.getBean(MemoryEmbeddingProperties.class).isEnabled())
                    .isFalse();
            assertThat(context.getBean(AskProperties.class).isEmbeddingEnabled())
                    .isFalse();
        });
    }

    @Test
    void preservesEnvironmentBindingAcrossModuleOwnedProperties() {
        contextRunner
                .withPropertyValues(
                        "SBA_LOCAL_AI_MODEL=fixture-model",
                        "SBA_MEMORY_EMBEDDING_MODEL=fixture-embedding",
                        "SBA_MEMORY_EMBEDDING_ENABLED=false",
                        "SBA_MEMORY_EMBEDDING_DOCUMENT_PREFIX=doc:",
                        "SBA_MEMORY_EMBEDDING_QUERY_PREFIX=query:",
                        "SBA_MEMORY_RECALL_RELEVANCE_FLOOR=0.42",
                        "SBA_SQLITE_VEC_PATH=/tmp/fixture-vec0.dylib",
                        "SBA_ASK_EMBEDDING_ENABLED=false",
                        "SBA_ASK_DEFAULT_CITATIONS=3",
                        "SBA_REDACT_ENABLED=false")
                .run(context -> {
                    assertThat(context.getBean(SummaryModelProperties.class).getModel())
                            .isEqualTo("fixture-model");
                    assertThat(context.getBean(AskModelProperties.class).getModel())
                            .isEqualTo("fixture-model");
                    assertThat(context.getBean(MemoryEmbeddingProperties.class).getModel())
                            .isEqualTo("fixture-embedding");
                    assertThat(context.getBean(MemoryEmbeddingProperties.class).isEnabled())
                            .isFalse();
                    assertThat(context.getBean(MemoryEmbeddingProperties.class).getDocumentPrefix())
                            .isEqualTo("doc:");
                    assertThat(context.getBean(MemoryEmbeddingProperties.class).getQueryPrefix())
                            .isEqualTo("query:");
                    assertThat(context.getBean(MemoryRecallProperties.class).getRelevanceFloor())
                            .isEqualTo(0.42);
                    assertThat(context.getBean(MemoryVectorProperties.class).getSqliteVecPath())
                            .isEqualTo("/tmp/fixture-vec0.dylib");
                    assertThat(context.getBean(AskProperties.class).isEmbeddingEnabled())
                            .isFalse();
                    assertThat(context.getBean(AskProperties.class).getDefaultAskCitations())
                            .isEqualTo(3);
                    assertThat(context.getBean(IngestionProperties.class).isRedactEnabled())
                            .isFalse();
                });
    }
}
