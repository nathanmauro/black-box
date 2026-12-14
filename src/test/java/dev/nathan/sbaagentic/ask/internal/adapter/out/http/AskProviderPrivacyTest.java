package dev.nathan.sbaagentic.ask.internal.adapter.out.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import dev.nathan.sbaagentic.ask.AskModelProperties;
import dev.nathan.sbaagentic.ask.AskProperties;
import dev.nathan.sbaagentic.ask.internal.application.AskDependencyUnavailable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AskProviderPrivacyTest {
    private static final String MARKER = "synthetic-provider-diagnostic-17";
    private HttpServer server;
    private LocalAskSynthesizer chat;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] bytes = ("model response " + MARKER).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/" + MARKER;
        var models = new AskModelProperties();
        models.setEnabled(true);
        models.setBaseUrl(url);
        models.setTimeout(Duration.ofSeconds(2));
        chat = new LocalAskSynthesizer(models, new AskProperties());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void providerResponsesKeepStatusButOmitTheBody() {
        assertSafeFailure("503");
    }

    @Test
    void transportFailuresOmitTheConfiguredUrl() {
        server.stop(0);
        assertSafeFailure("failed");
    }

    private void assertSafeFailure(String diagnostic) {
        var status = chat.status();
        assertThat(status.enabled()).isTrue();
        assertThat(status.available()).isFalse();
        assertThat(status.detail()).contains(diagnostic).doesNotContain(MARKER);
        assertThatThrownBy(() -> chat.synthesize("ordinary question", List.of()))
                .isInstanceOf(AskDependencyUnavailable.class)
                .hasMessageContaining(diagnostic)
                .hasMessageNotContaining(MARKER)
                .hasNoCause();
    }
}
