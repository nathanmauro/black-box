package dev.nathan.sbaagentic.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.memory.ContinuationSynthesisProperties;
import dev.nathan.sbaagentic.memory.ElasticsearchProperties;
import dev.nathan.sbaagentic.memory.MemoryEmbeddingProperties;
import dev.nathan.sbaagentic.memory.MemoryRecallProperties;
import dev.nathan.sbaagentic.memory.MemoryRetrievalOperations;
import dev.nathan.sbaagentic.memory.MemoryRetrievalProperties;
import dev.nathan.sbaagentic.memory.MemoryVectorProperties;
import dev.nathan.sbaagentic.project.ProjectMeldSummarizer;
import dev.nathan.sbaagentic.recording.IngestionProperties;
import dev.nathan.sbaagentic.recording.TranscriptProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.modulith.test.ApplicationModuleTest;
import org.springframework.modulith.test.ApplicationModuleTest.BootstrapMode;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@ApplicationModuleTest(module = "memory", mode = BootstrapMode.DIRECT_DEPENDENCIES)
@EnableConfigurationProperties({
    ContinuationSynthesisProperties.class,
    ElasticsearchProperties.class,
    IngestionProperties.class,
    TranscriptProperties.class,
    MemoryEmbeddingProperties.class,
    MemoryRecallProperties.class,
    MemoryRetrievalProperties.class,
    MemoryVectorProperties.class
})
@TestPropertySource(
        properties = {
            "sba.elasticsearch.enabled=false",
            "sba.memory.embedding.enabled=false"
        })
class MemoryApplicationModuleTest {

    @MockitoBean
    ProjectMeldSummarizer meldSummarizer;

    @Autowired
    MemoryRetrievalOperations retrieval;

    @Test
    void exposesTheMemoryRetrievalEntryPoint() {
        assertThat(retrieval).isNotNull();
    }
}
