package dev.nathan.sbaagentic.recording.internal.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ToolOutputControllerTest {

    @Test
    void acceptsMappedIpv4LoopbackOnlyFromTheSocket() {
        for (String mapped : new String[] {"::ffff:127.0.0.1", "0:0:0:0:0:FFFF:127.0.0.2"}) {
            assertThat(ToolOutputController.fromLoopback(request(mapped, "localhost", null))).isTrue();
            assertThat(ToolOutputController.fromLoopback(request("127.0.0.1", "[" + mapped + "]", null))).isFalse();
            assertThat(ToolOutputController.fromLoopback(request(mapped, "localhost", "http://[" + mapped + "]")))
                    .isFalse();
        }
        for (String remote : new String[] {"::ffff:10.0.0.1", "::ffff:127.2", "::ffff:localhost"}) {
            assertThat(ToolOutputController.fromLoopback(request(remote, "localhost", null))).isFalse();
        }
    }

    @Test
    void toolOutputUsesTheSameLiteralHostsAsTheRecorder() {
        assertThat(ToolOutputController.fromLoopback(
                        request("127.0.0.2", "127.5.6.7:9981", "http://[0:0:0:0:0:0:0:1]:9981")))
                .isTrue();
        assertThat(ToolOutputController.fromLoopback(request("127.0.0.2", "[::1].invalid", null)))
                .isFalse();
        assertThat(ToolOutputController.fromLoopback(request("127.2", "localhost", null)))
                .isFalse();
        assertThat(ToolOutputController.fromLoopback(request("127.0.0.1", "shop.localhost", null)))
                .isFalse();
    }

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
