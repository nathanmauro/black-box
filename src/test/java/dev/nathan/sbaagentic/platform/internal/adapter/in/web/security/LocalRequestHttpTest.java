package dev.nathan.sbaagentic.platform.internal.adapter.in.web.security;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ContextConfiguration;

/** Real HTTP over a plain socket, because Java's HTTP client does not let a test choose the Host. */
@ExtendWith(OutputCaptureExtension.class)
@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "sba.local-ai.enabled=false",
            "sba.summary.backend=local",
            "sba.memory.embedding.enabled=false",
            "server.shutdown=immediate",
            "SBA_AUTH_ENABLED=false",
            "SBA_ALLOWED_HOSTS=box.example"
        })
class LocalRequestHttpTest {
    private static final String TOOLS = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}";
    private static final String ACCEPT = "Accept: application/json, text/event-stream";

    @LocalServerPort
    int port;

    @Test
    void agentsAndCommandLineClientsSendNoOriginAndAreAnswered() throws Exception {
        assertThat(get("/api/status", "Host: localhost:" + port)).startsWith("HTTP/1.1 200");
        assertThat(get("/api/status", "Host: 127.0.0.1:" + port)).startsWith("HTTP/1.1 200");
        assertThat(mcp("application/json", "Host: 127.0.0.1:" + port)).startsWith("HTTP/1.1 200");
    }

    @Test
    void theServersOwnPagesMayWrite() throws Exception {
        String host = "localhost:" + port;

        assertThat(post("/api/sessions/summarize-missing", "", "Host: " + host, "Origin: http://" + host))
                .startsWith("HTTP/1.1 200");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/api/status", "/api/stream", "/actuator/health", "/mcp"})
    void anUnknownHostNameIsRefusedOnEveryRoute(String path) throws Exception {
        assertThat(get(path, "Host: other.example"))
                .startsWith("HTTP/1.1 403")
                .contains("host_not_allowed", "SBA_ALLOWED_HOSTS");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://other.example", "http://localhost:3000", "null"})
    void anotherPagesOriginIsRefusedOnWritesStreamsAndMcp(String origin) throws Exception {
        String[] headers = {"Host: localhost:" + port, "Origin: " + origin};

        assertThat(post("/api/sessions/summarize-missing", "", headers))
                .startsWith("HTTP/1.1 403")
                .contains("origin_not_allowed");
        assertThat(get("/api/stream", headers)).startsWith("HTTP/1.1 403");
        assertThat(mcp("application/json", headers)).startsWith("HTTP/1.1 403");
    }

    @Test
    void aConfiguredHostNameIsAnsweredWithItsOwnPages() throws Exception {
        assertThat(get("/api/status", "Host: box.example")).startsWith("HTTP/1.1 200");
        assertThat(mcp("application/json", "Host: box.example", "Origin: https://box.example"))
                .startsWith("HTTP/1.1 200");
    }

    @Test
    void theRefusalIsLoggedOnceWithTheSettingToChange(CapturedOutput output) throws Exception {
        get("/api/status", "Host: logged.example");
        get("/api/status", "Host: logged.example");

        assertThat(output.getAll().split("Refused a request whose Host is 'logged.example'", -1))
                .hasSize(2);
        assertThat(output.getAll()).contains("add its host name to SBA_ALLOWED_HOSTS");
    }

    @Test
    void mcpTakesJsonBodiesOnly() throws Exception {
        String host = "Host: localhost:" + port;

        assertThat(mcp("application/json; charset=utf-8", host)).startsWith("HTTP/1.1 200");
        assertThat(mcp("text/plain", host)).startsWith("HTTP/1.1 415");
        assertThat(post("/mcp", TOOLS, host, ACCEPT)).startsWith("HTTP/1.1 415");
    }

    @Test
    void headerNamesInLowerCaseWorkTheSame() throws Exception {
        String[] headers = {
            "host: localhost:" + port, "accept: application/json, text/event-stream", "content-type: application/json"
        };

        assertThat(post("/mcp", TOOLS, headers)).startsWith("HTTP/1.1 200");
    }

    @Test
    void askingMcpForAStreamStillAnswersMethodNotAllowed() throws Exception {
        assertThat(get("/mcp", "Host: localhost:" + port, "Accept: text/event-stream"))
                .startsWith("HTTP/1.1 405");
    }

    @ParameterizedTest
    @ValueSource(strings = {"HEAD", "OPTIONS", "DELETE"})
    void anUnknownHostNameIsRefusedForEveryMethod(String method) throws Exception {
        assertThat(exchange(method + " /no-such-page", "", "Host: other.example"))
                .startsWith("HTTP/1.1 403");
    }

    @Test
    void aRequestWithoutAHostIsRefused() throws Exception {
        assertThat(get("/api/status", "Accept: */*")).startsWith("HTTP/1.1 400");
        assertThat(get("/api/status", "Host:")).containsPattern("^HTTP/1.1 40[03]");
    }

    @Test
    void anotherSiteMayLinkHereButNotEmbedAnything() throws Exception {
        String host = "Host: localhost:" + port;
        String crossSite = "Sec-Fetch-Site: cross-site";

        assertThat(get("/", host, crossSite, "Sec-Fetch-Mode: navigate")).startsWith("HTTP/1.1 200");
        assertThat(get("/api/status", host, crossSite, "Sec-Fetch-Mode: no-cors"))
                .startsWith("HTTP/1.1 403")
                .contains("cross_site_not_allowed");
        assertThat(post("/api/sessions/summarize-missing", "", host, crossSite, "Sec-Fetch-Mode: navigate"))
                .startsWith("HTTP/1.1 403");
        assertThat(get("/api/status", host, "Sec-Fetch-Site: same-origin", "Sec-Fetch-Mode: cors"))
                .startsWith("HTTP/1.1 200");
    }

    private String mcp(String contentType, String... headers) throws IOException {
        String[] all = Arrays.copyOf(headers, headers.length + 2);
        all[headers.length] = ACCEPT;
        all[headers.length + 1] = "Content-Type: " + contentType;

        return post("/mcp", TOOLS, all);
    }

    private String get(String path, String... headers) throws IOException {
        return exchange("GET " + path, "", headers);
    }

    private String post(String path, String body, String... headers) throws IOException {
        return exchange("POST " + path, body, headers);
    }

    private String exchange(String line, String body, String... headers) throws IOException {
        byte[] content = body.getBytes(StandardCharsets.UTF_8);
        String request = line + " HTTP/1.1\r\n" + String.join("\r\n", headers) + "\r\nContent-Length: " + content.length
                + "\r\nConnection: close\r\n\r\n" + body;
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(15_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));

            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
