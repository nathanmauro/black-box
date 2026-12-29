package dev.nathan.sbaagentic.summary.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.nathan.sbaagentic.summary.SummaryModelProperties;
import dev.nathan.sbaagentic.summary.SummaryProperties;
import dev.nathan.sbaagentic.summary.internal.adapter.out.http.LocalAiClient;
import dev.nathan.sbaagentic.summary.internal.adapter.out.process.ExternalSummaryClient;
import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class SummaryBackendTest {

    @Test
    void disabledBackendCannotDispatchEvenWhenCalledDirectly() {
        var local = mock(LocalAiClient.class);
        var external = mock(ExternalSummaryClient.class);
        var backend = new SummaryBackend(new SummaryProperties(), local, external);

        assertThatThrownBy(() -> backend.summarize("private transcript"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Model summaries are disabled");
        assertThat(backend.title("Stored handoff")).isEqualTo("Stored handoff");
        verifyNoInteractions(local, external);
    }

    @Test
    void unknownBackendCannotSilentlyEnableAProvider() {
        SummaryProperties properties = new SummaryProperties();
        assertThatThrownBy(() -> properties.setBackend("typo")).isInstanceOf(IllegalArgumentException.class);
        assertThat(properties.getBackend()).isEqualTo("none");
    }

    @Test
    void externalBackendUsesConfiguredCommand() {
        SummaryProperties properties = propertiesWithExternalCommand("sed 's/^/external: /'");
        SummaryBackend backend = new SummaryBackend(
                properties, new LocalAiClient(disabledLocalModel()), new ExternalSummaryClient(properties));

        assertThat(backend.summarize("agent transcript")).isEqualTo("external: agent transcript");
    }

    @Test
    void externalBackendFailsClosedWhenCommandFails() {
        SummaryProperties properties = propertiesWithExternalCommand("exit 42");
        SummaryBackend backend = new SummaryBackend(
                properties, new LocalAiClient(disabledLocalModel()), new ExternalSummaryClient(properties));

        assertThatThrownBy(() -> backend.summarize("fallback transcript"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("External summary command failed");
    }

    @Test
    void oneLocalFailurePausesEverySessionUntilTheRetryTime() {
        var settings = new SummaryProperties();
        settings.setBackend("local");
        var clock = mock(Clock.class);
        when(clock.instant()).thenReturn(Instant.EPOCH);
        var local = mock(LocalAiClient.class);
        when(local.enabled()).thenReturn(true);
        when(local.summarize("first")).thenThrow(new IllegalStateException("server offline"));
        when(local.summarize("second")).thenReturn("Recovered");
        var backend = new SummaryBackend(settings, local, mock(ExternalSummaryClient.class), clock);

        assertThatThrownBy(() -> backend.summarize("first")).hasMessage("server offline");
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(29));
        assertThatThrownBy(() -> backend.summarize("second")).isInstanceOf(IllegalStateException.class);
        verify(local, never()).summarize("second");
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(30));
        assertThat(backend.summarize("second")).isEqualTo("Recovered");
        verify(local).summarize("second");
    }

    @Test
    void disabledLocalModelCannotSupplyTranscriptAsSummary() {
        SummaryProperties properties = new SummaryProperties();
        properties.setBackend("local");
        SummaryBackend backend = new SummaryBackend(
                properties, new LocalAiClient(disabledLocalModel()), new ExternalSummaryClient(properties));

        assertThatThrownBy(() -> backend.summarize("local transcript"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("local transcript");
    }

    @Test
    void externalBackendDerivesTitleWithoutLocalAi() {
        SummaryProperties properties = propertiesWithExternalCommand("cat");
        SummaryBackend backend = new SummaryBackend(
                properties, new LocalAiClient(disabledLocalModel()), new ExternalSummaryClient(properties));

        assertThat(backend.title("""
            # Session Summary

            ## Search Query Bar Shipped

            User-facing details.
            """)).isEqualTo("Search Query Bar Shipped");
    }

    private static SummaryProperties propertiesWithExternalCommand(String command) {
        SummaryProperties properties = new SummaryProperties();
        properties.setBackend("external");
        properties.setExternalCommand(command);

        return properties;
    }

    private static SummaryModelProperties disabledLocalModel() {
        SummaryModelProperties properties = new SummaryModelProperties();
        properties.setEnabled(false);

        return properties;
    }
}
