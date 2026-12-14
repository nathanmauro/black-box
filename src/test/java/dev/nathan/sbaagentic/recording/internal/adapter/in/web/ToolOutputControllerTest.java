package dev.nathan.sbaagentic.recording.internal.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ToolOutputControllerTest {

    @Test
    void onlyLoopbackClientsWithLoopbackHostAndOriginMayLoadTranscripts() {
        assertThat(ToolOutputController.fromLoopback(request("127.0.0.1", "localhost:8766", null)))
                .isTrue();
        assertThat(ToolOutputController.fromLoopback(request("::1", "[::1]:8766", "http://[::1]:8766")))
                .isTrue();
        assertThat(ToolOutputController.fromLoopback(request("127.0.0.1", "127.0.0.1", "http://localhost:5173")))
                .isTrue();

        assertThat(ToolOutputController.fromLoopback(request("10.0.0.7", "localhost:8766", null)))
                .isFalse();
        assertThat(ToolOutputController.fromLoopback(request("127.0.0.1", "recorder.example:8766", null)))
                .isFalse();
        assertThat(ToolOutputController.fromLoopback(request("127.0.0.1", "localhost", "https://evil.example")))
                .isFalse();
        assertThat(ToolOutputController.fromLoopback(request("127.0.0.1", null, null)))
                .isFalse();
    }

    private static MockHttpServletRequest request(String remote, String host, String origin) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/events/e/tool-output");
        request.setRemoteAddr(remote);
        request.removeHeader("Host");
        if (host != null) {
            request.addHeader("Host", host);
        }
        if (origin != null) {
            request.addHeader("Origin", origin);
        }

        return request;
    }
}
