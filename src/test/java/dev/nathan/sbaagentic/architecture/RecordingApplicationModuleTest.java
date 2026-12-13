package dev.nathan.sbaagentic.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.recording.EventRecorder;
import dev.nathan.sbaagentic.recording.IngestionProperties;
import dev.nathan.sbaagentic.recording.ProjectScopeResolver;
import dev.nathan.sbaagentic.recording.TranscriptProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.modulith.test.ApplicationModuleTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@ApplicationModuleTest(module = "recording", extraIncludes = "query")
@EnableConfigurationProperties({IngestionProperties.class, TranscriptProperties.class})
@TestPropertySource(
        properties = {
            "sba.memory.embedding.enabled=false"
        })
class RecordingApplicationModuleTest {

    @MockitoBean
    ProjectScopeResolver projectScopes;

    @Autowired
    EventRecorder recorder;

    @Test
    void exposesTheRecordingEntryPoint() {
        assertThat(recorder).isNotNull();
    }
}
