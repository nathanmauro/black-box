package dev.nathan.sbaagentic.summary;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.EventRecorder;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(properties = {"sba.summary.backend=local", "sba.local-ai.enabled=false"})
@ActiveProfiles("offline")
class OfflineSessionSummaryTest {

    @Test
    void noModelLeavesTheOriginalTitleAndARetryableSession(
            @Autowired EventRecorder recorder,
            @Autowired RecordingCatalog catalog,
            @Autowired SummaryOperations summaries) {
        String id = recorder.ingest(new EventIngestRequest(
                        "fixture",
                        "retry",
                        null,
                        "UserPromptSubmit",
                        "user",
                        "Plan the local build",
                        "/fixture",
                        null,
                        null,
                        null,
                        Map.of(),
                        Instant.now()))
                .sessionId();
        AgentSession initial = catalog.findSessionById(id).orElseThrow();

        summaries.summarizeFinished(id);

        AgentSession after = catalog.findSessionById(id).orElseThrow();
        assertThat(after.summary()).isNull();
        assertThat(after.title()).isEqualTo(initial.title());
    }
}
