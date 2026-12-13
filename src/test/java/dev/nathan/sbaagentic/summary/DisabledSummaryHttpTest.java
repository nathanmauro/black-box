package dev.nathan.sbaagentic.summary;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.verifyNoInteractions;

import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.CaptureHandoffRequest;
import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.RecordingCaptureOperations;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import dev.nathan.sbaagentic.summary.internal.adapter.out.http.LocalAiClient;
import dev.nathan.sbaagentic.summary.internal.adapter.out.process.ExternalSummaryClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "sba.ask.embedding-enabled=false",
            "sba.memory.embedding.enabled=false"
        })
class DisabledSummaryHttpTest {

    @Autowired
    TestRestTemplate http;

    @Autowired
    RecordingCaptureOperations capture;

    @Autowired
    RecordingCatalog catalog;

    @MockitoBean
    LocalAiClient local;

    @MockitoBean
    ExternalSummaryClient external;

    @Test
    void summaryProvidersStayIdleAcrossFinalizationExplicitRequestsAndBackfill() {
        stop("plain");
        String context = "Recorded the final session state in the canonical database. "
                .repeat(6)
                .strip();
        capture.captureHandoff(new CaptureHandoffRequest(
                "claude", "handoff", "/repos/demo", "next-session", context, List.of(), null));
        stop("handoff");

        // The handoff finishes after the plain session on the single finalization executor.
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(catalog.findSession("claude", "handoff"))
                        .map(AgentSession::summary)
                        .contains(context));
        AgentSession plain = catalog.findSession("claude", "plain").orElseThrow();
        assertThat(plain.summary()).isNull();

        var force = http.postForEntity("/api/sessions/" + plain.id() + "/summarize", null, String.class);
        assertThat(force.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(force.getBody()).contains("Model summaries are disabled");

        var backfill = http.postForEntity("/api/sessions/summarize-missing", null, SummaryBackfillResult.class);
        assertThat(backfill.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(backfill.getBody().summarized()).isZero();
        assertThat(backfill.getBody().sessions()).isEmpty();
        verifyNoInteractions(local, external);
    }

    private void stop(String client) {
        var stop = new EventIngestRequest(
                "claude",
                client,
                null,
                "Stop",
                "assistant",
                null,
                "/repos/demo",
                null,
                null,
                null,
                Map.of(),
                Instant.now());
        assertThat(http.postForEntity("/api/events", stop, String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }
}
