package dev.nathan.sbaagentic.recording;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.internal.application.RedactionService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class RedactionServiceTest {

    @Test
    void durableAndServerSanitizersShareCredentialExamples() throws Exception {
        var fixture = java.nio.file.Path.of("scripts/hooks/fixtures/capture-redaction-v1.json");
        var mapper = new ObjectMapper();
        var cases = mapper.readTree(fixture.toFile()).required("javaCases");
        assertThat(cases.isArray()).isTrue();
        RedactionService service = redactionService();
        var checks = new SoftAssertions();
        for (var example : cases) {
            var parts = mapper.treeToValue(example.required("input"), String[].class);
            String input = String.join("", parts);
            checks.assertThat(service.redact(input)).isEqualTo(example.required("expected").asText());
        }
        checks.assertAll();
    }

    @Test
    void anAuthorizationSchemeCannotExposeAnAlreadyMaskedValue() throws Exception {
        var fixture = java.nio.file.Path.of("scripts/hooks/fixtures/capture-redaction-v1.json");
        var mapper = new ObjectMapper();
        var service = redactionService();
        String header = "Authorization: Scheme ";
        for (var example : mapper.readTree(fixture.toFile()).required("javaCases")) {
            String input = String.join("", mapper.treeToValue(example.required("input"), String[].class));
            String masked = service.redact(input);
            // Masking the scheme can leave the complete sanitized line or consume more of it.
            assertThat(service.redact(header + input))
                    .as(input)
                    .isIn("Authorization: [REDACTED] " + masked, service.redact(header + masked));
        }
    }

    @Test
    void masksAQuotedFlagArgumentAndItsAssignedValue() {
        var service = redactionService();
        String prefix = "{\"note\":\"--api-key\",\"password\":";
        String value = "\"sample" + "7Pq\"";

        assertThat(service.redact(prefix + value + "}"))
                .isEqualTo("{\"note\":\"--api-key\",\"[REDACTED]\":\"[REDACTED]\"}");
        assertThat(service.redact(prefix + "[{\"password\":" + value + "}]}"))
                .doesNotContain("sample" + "7Pq");
    }

    @Test
    void masksSuccessiveAssignmentsAcrossSchemeBoundaries() {
        var service = redactionService();
        var random = new java.util.Random(42);
        for (String first : List.of("token_type: Basic", "Authorization: Bearer", "API_KEY=Token")) {
            for (String gap : List.of("\n", "\r\n", "\\n", "\\t", " ")) {
                for (String separator : List.of(": ", " = ", " => ")) {
                    for (String quote : List.of("", "\"", "\\\"", "\\\\\\\"")) {
                        String value = "sample" + Integer.toHexString(random.nextInt());
                        String text = first + gap + "client_secret" + separator + quote + value + quote;
                        assertThat(service.redact(text)).as(text).doesNotContain(value);
                    }
                }
            }
        }
    }

    @Test
    void masksCredentialValuesInSharedExamples() throws Exception {
        var fixture = java.nio.file.Path.of("scripts/hooks/fixtures/capture-redaction-v1.json");
        var mapper = new ObjectMapper();
        var examples = mapper.readTree(fixture.toFile()).required("alwaysMasked").required("values");
        var service = redactionService();
        var checks = new SoftAssertions();
        String marker = "sample9qA3";
        for (var example : examples) {
            String input = String.join("", mapper.treeToValue(example, String[].class)).replace("%s", marker);
            checks.assertThat(service.redact(input))
                    .as(input)
                    .contains("[REDACTED]")
                    .doesNotContain(marker, "argument7zY4", "segment7zY4");
        }
        checks.assertAll();
    }

    @Test
    void masksOnlyCredentialArgumentsInMixedOptionLists() throws Exception {
        var service = redactionService();
        var mapper = new ObjectMapper();
        String value = "sample" + "6qP";
        for (String option : List.of("--no-password", "--no-api-key", "--password-stdin", "--token-file")) {
            var args = List.of("tool", option, "run", "--api-key", value);
            for (String text : List.of(String.join(" ", args), mapper.writeValueAsString(args))) {
                assertThat(service.redact(text)).as(text).isEqualTo(text.replace(value, "[REDACTED]"));
            }
            assertThat(service.redactDeep(args))
                    .isEqualTo(List.of("tool", option, "run", "--api-key", "[REDACTED]"));
        }
    }

    @Test
    void masksCommandArgumentsInNestedText() throws Exception {
        var fixture = java.nio.file.Path.of("scripts/hooks/fixtures/capture-redaction-v1.json");
        var mapper = new ObjectMapper();
        var commands = mapper.readTree(fixture.toFile()).required("alwaysMasked").required("commands");
        var service = redactionService();
        String marker = "sample" + "5qR";
        var checks = new SoftAssertions();
        for (var parts : commands) {
            String text = String.join("", mapper.treeToValue(parts, String[].class)).replace("%s", marker);
            for (int depth = 0; depth <= 3; depth++) {
                String expected = text.replace(marker, "[REDACTED]");
                checks.assertThat(service.redact(text)).as(text).isEqualTo(expected);
                checks.assertThat(service.redact(expected)).as(text).isEqualTo(expected);
                text = mapper.writeValueAsString(Map.of("message", text));
            }
        }
        checks.assertAll();
    }

    @Test
    void masksCompleteQuotedArgumentsInNestedLists() throws Exception {
        var mapper = new ObjectMapper();
        var service = redactionService();
        for (String suffix : List.of(" \"two words\"", "\\", "\", \"more")) {
            String value = "sample" + "5qR" + suffix;
            String text = mapper.writeValueAsString(List.of("tool", "--password", value, "--port", "80"));
            String masked = mapper.writeValueAsString(List.of("tool", "--password", "[REDACTED]", "--port", "80"));
            for (int depth = 0; depth <= 3; depth++) {
                assertThat(service.redact(text)).as(text).isEqualTo(masked);
                text = mapper.writeValueAsString(Map.of("log", text));
                masked = mapper.writeValueAsString(Map.of("log", masked));
            }
        }
    }

    @Test
    void masksCredentialFieldsInNestedToolRecords() throws Exception {
        var fixture = java.nio.file.Path.of("scripts/hooks/fixtures/capture-redaction-v1.json");
        var mapper = new ObjectMapper();
        var records = mapper.readTree(fixture.toFile()).required("alwaysMasked").required("records");
        var service = redactionService();
        for (var parts : records) {
            String input = String.join("", mapper.treeToValue(parts, String[].class))
                    .replace("%s", "sample9qA3")
                    .replace("%p", "plain5hX2");
            for (int depth = 0; depth <= 3; depth++) {
                String masked = service.redact(input);
                assertThat(masked).as(input).contains("[REDACTED]", "plain5hX2").doesNotContain("sample9qA3");
                for (int layer = 0; layer < depth; layer++) {
                    masked = mapper.readTree(masked).required("message").asText();
                }
                input = mapper.writeValueAsString(Map.of("message", input));
            }
        }
    }

    @Test
    void alwaysMasksAuthorizationValues() throws Exception {
        var fixture = java.nio.file.Path.of("scripts/hooks/fixtures/capture-redaction-v1.json");
        var patterns = new ObjectMapper().readTree(fixture.toFile()).required("alwaysMasked");
        var service = redactionService();
        // Use letters only so each masked value resembles prose.
        for (int i = 0; i < 256; i++) {
            String marker = "sample" + (char) ('a' + i / 16) + (char) ('a' + i % 16);
            for (String header : List.of("Authorization: ", "Proxy-Authorization:\t")) {
                for (var pattern : patterns.required("authorization")) {
                    String input = header + pattern.asText().formatted(marker);
                    assertThat(service.redact(input)).as(input).contains("[REDACTED]").doesNotContain(marker);
                }
            }
        }
    }

    @Test
    void theScanBoundaryDoesNotLeaveTheStartOfAProviderToken() {
        String prefix = "ghp_" + "A7b".repeat(14);
        String text = " ".repeat(49_985) + prefix;
        assertThat(redactionService().redact(text)).doesNotContain("A7b").contains("[REDACTED]");
    }

    @Test
    void redactsPrivateKeyBlocks() {
        RedactionService redactionService = redactionService();

        String redacted = redactionService.redact("""
            before
            -----BEGIN RSA PRIVATE KEY-----
            private material
            -----END RSA PRIVATE KEY-----
            after
            """);

        assertThat(redacted).isEqualTo("""
            before
            [REDACTED]
            after
            """);
    }

    @Test
    void redactsSecretAssignmentsAndPreservesKeyName() {
        RedactionService redactionService = redactionService();

        assertThat(redactionService.redact("export AWS_SECRET_ACCESS_KEY=wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"))
                .isEqualTo("export AWS_SECRET_ACCESS_KEY=[REDACTED]");
    }

    // Assembled from parts, so that no source line looks like a credential to a scanner.
    static Stream<String> providerCredentials() {
        String body = "F4KE7fake".repeat(5);

        return Stream.of(
                "xapp-" + "1-" + body,
                "github" + "_pat_" + body,
                "glpat" + "-" + body,
                "npm" + "_" + body.substring(0, 36),
                "sk" + "_live_" + body,
                "rk" + "_test_" + body,
                "AIza" + body.substring(0, 35),
                "eyJ" + body + ".eyJ" + body + "." + body);
    }

    @ParameterizedTest
    @MethodSource("providerCredentials")
    void redactsProviderCredentialsInText(String credential) {
        assertThat(redactionService().redact("use " + credential + " here")).isEqualTo("use [REDACTED] here");
    }

    @Test
    void redactsTheCredentialAfterABasicScheme() {
        RedactionService redactionService = redactionService();

        assertThat(redactionService.redact("curl -H \"Authorization: Basic RjRLRTc6ZmFrZQ==\" url"))
                .isEqualTo("curl -H \"Authorization: Basic [REDACTED]\" url");
        assertThat(redactionService.redact("basic understanding of the parser"))
                .isEqualTo("basic understanding of the parser");
    }

    @Test
    void redactsAPrivateKeyCutOffBeforeItsEndLine() {
        RedactionService redactionService = redactionService();
        String line = "F4KE7fake".repeat(7);

        assertThat(redactionService.redact("a\n-----BEGIN PRIVATE KEY-----\n" + line + "\n" + line))
                .isEqualTo("a\n[REDACTED]");
        assertThat(redactionService.redact("grep -- '-----BEGIN PRIVATE KEY-----' notes.txt"))
                .isEqualTo("grep -- '-----BEGIN PRIVATE KEY-----' notes.txt");
    }

    static Stream<String> printedCutOffKeys() {
        String begin = "-----BEGIN PRIVATE KEY-----";
        String line = "F4KE7fake".repeat(7);

        return Stream.of(
                "     1\t" + begin + "\n     2\t" + line + "\n     3\t" + line,
                "     1\\t" + begin + "\\n     2\\t" + line + "\\n     3\\t" + line,
                "     1→" + begin + "\n     2→" + line + "\n     3→" + line,
                "tls.key:" + begin + "\ntls.key-" + line + "\ntls.key-" + line,
                "my-tls.key:9:" + begin + "\nmy-tls.key-10-" + line + "\nmy-tls.key-11-" + line,
                "9:" + begin + "\n10-" + line + "\n11-" + line,
                "> " + begin + "\n> " + line + "\n> " + line,
                "-" + begin + "\n-" + line + "\n-" + line,
                begin + "\nProc-Type: 4,ENCRYPTED\nDEK-Info: AES-256-CBC,F4KE\n\n" + line + "\n" + line,
                "1\t" + begin + "\n2\tProc-Type: 4,ENCRYPTED\n3\t\n4\t" + line + "\n5\t" + line);
    }

    @ParameterizedTest
    @MethodSource("printedCutOffKeys")
    void redactsACutOffPrivateKeyAsToolsPrintIt(String text) {
        assertThat(redactionService().redact(text + "\nafter it"))
                .endsWith("[REDACTED]\nafter it")
                .doesNotContain("F4KE7");
    }

    @Test
    void keepsTheLinesAfterACutOffPrivateKeyThatBelongToOtherFiles() {
        String line = "F4KE7fake".repeat(7);

        assertThat(redactionService()
                        .redact("tls.key:-----BEGIN PRIVATE KEY-----\ntls.key-" + line
                                + "\nnotes.txt-internationalization"))
                .isEqualTo("tls.key:[REDACTED]\nnotes.txt-internationalization");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "github_pat_expiration_days_remaining",
                "xapp-token-rotation",
                "glpat-prefix-is-for-personal-tokens",
                "sk_test_internationalization"
            })
    void keepsNamesThatOnlyStartLikeAProviderKey(String name) {
        assertThat(redactionService().redact("rename " + name + " here")).isEqualTo("rename " + name + " here");
    }

    @Test
    void readsALongCutOffPrivateKeyWithoutRunningOutOfStack() {
        String text = "-----BEGIN PRIVATE KEY-----" + ("\n> " + "F4KE7fake".repeat(7)).repeat(20_000);

        // Long text is shortened first, which can leave the start of one key line.
        assertThat(redactionService().redact(text)).startsWith("[REDACTED]").hasSizeLessThan(60);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "-eyJ",
                "eyJaaaaaaaaa.",
                "-----BEGIN PRIVATE KEY-----\n",
                "-----BEGIN PRIVATE KEY-----\na-b-c-d: e-f\n",
                "-----BEGIN PRIVATE KEY-----\n1-2-3-4-",
                "glpat-",
                "token=",
                "token=\"a\"",
                "Authorization: Scheme password: sample ",
                "Authorization: Digest name=sample;other, nonce=code ",
                "Basic "
            })
    void staysLinearOnRepeatedNearMisses(String nearMiss) {
        RedactionService redactionService = redactionService();
        String text = nearMiss.repeat(100_000 / nearMiss.length());

        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> redactionService.redact(text));
    }

    @Test
    void redactsPrefixedAndHyphenatedKeyNames() {
        RedactionService redactionService = redactionService();

        assertThat(redactionService.redact("MY_SECRET_KEY=abcd1234efgh")).isEqualTo("MY_SECRET_KEY=[REDACTED]");
        assertThat(redactionService.redact("DB-ACCESS-TOKEN: hunter22hunter")).isEqualTo("DB-ACCESS-TOKEN: [REDACTED]");
    }

    @Test
    void staysLinearOnKeywordDenseInput() {
        RedactionService redactionService = redactionService();
        // ~100k chars of bare secret keywords with no assignment value: the old greedy
        // flanked pattern backtracked quadratically here (seconds of CPU); the bounded
        // shape plus the scan clip must stay comfortably under the timeout.
        String hostile = "token ".repeat(17_000);

        String redacted = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> redactionService.redact(hostile));

        assertThat(redacted).contains("token");
    }

    @Test
    void clipsOversizedInputBeforeScanning() {
        RedactionService redactionService = redactionService();
        String early = "password=supersecret123 ";
        String oversized = early + "x".repeat(70_000);

        String redacted = redactionService.redact(oversized);

        assertThat(redacted).startsWith("password=[REDACTED]");
        assertThat(redacted).endsWith("…[truncated]");
        assertThat(redacted.length()).isLessThan(51_000);
    }

    @ParameterizedTest
    @ValueSource(ints = {49_998, 49_999, 50_000})
    void scalarScanLimitKeepsSupplementaryCharactersWhole(int prefixLength) {
        RedactionService redaction = redactionService();
        String prefix = "x".repeat(prefixLength);
        String input = prefix + "🧪" + "tail";
        String expected = (prefixLength == 49_998 ? prefix + "🧪" : prefix) + " …[truncated]";

        assertThat(redaction.redact(input)).isEqualTo(expected);
        assertThat(redaction.redactForExport(input)).isEqualTo(expected);
        assertThat(redaction.redactDeep(Map.of("nested", List.of(input))))
                .isEqualTo(Map.of("nested", List.of(expected)));
    }

    @Test
    void scalarExactlyAtScanLimitRemainsUnchanged() {
        RedactionService redaction = redactionService();
        String input = "x".repeat(49_998) + "🧪";

        assertThat(redaction.redact(input)).isEqualTo(input);
        assertThat(redaction.redactForExport(input)).isEqualTo(input);
    }

    @Test
    void redactsAuthorizationBearerTokens() {
        RedactionService redactionService = redactionService();

        assertThat(redactionService.redact("Authorization: Bearer sk-proj-abc123def456ghi789jkl"))
                .isEqualTo("Authorization: Bearer [REDACTED]");
    }

    @Test
    @SuppressWarnings("unchecked")
    void redactsDeepStringValuesAndPreservesStructure() {
        RedactionService redactionService = redactionService();
        Map<String, Object> input = Map.of(
                "stdout",
                "ghp_abcdefghijklmnopqrstuvwxyz0123456789AB",
                "nested",
                Map.of("list", List.of("xoxb-1234567890-abcdefghij")));

        Object redacted = redactionService.redactDeep(input);

        assertThat(redacted).isInstanceOf(Map.class);
        Map<String, Object> redactedMap = (Map<String, Object>) redacted;
        assertThat(redactedMap).containsEntry("stdout", "[REDACTED]");
        assertThat(redactedMap.get("nested")).isInstanceOf(Map.class);
        assertThat((Map<String, Object>) redactedMap.get("nested")).containsEntry("list", List.of("[REDACTED]"));
    }

    @Test
    void disabledRedactionPassesInputsThrough() {
        IngestionProperties properties = new IngestionProperties();
        properties.setRedactEnabled(false);
        RedactionService redactionService = new RedactionService(properties);
        String text = "ghp_abcdefghijklmnopqrstuvwxyz0123456789AB";
        Map<String, Object> input = Map.of("stdout", text);

        assertThat(redactionService.redact(text)).isSameAs(text);
        assertThat(redactionService.redactDeep(input)).isSameAs(input);
    }

    @Test
    void leavesBenignTextUntouched() {
        RedactionService redactionService = redactionService();

        assertThat(redactionService.redact("the token bucket algorithm")).isEqualTo("the token bucket algorithm");
        assertThat(redactionService.redact("password requirements documented"))
                .isEqualTo("password requirements documented");
    }

    @Test
    void customPatternsReplaceDefaultPatterns() {
        IngestionProperties properties = new IngestionProperties();
        properties.setRedactPatterns(List.of("INTERNAL-[0-9]{4}"));
        RedactionService redactionService = new RedactionService(properties);

        assertThat(redactionService.redact("INTERNAL-1234 ghp_abcdefghijklmnopqrstuvwxyz0123456789AB"))
                .isEqualTo("[REDACTED] ghp_abcdefghijklmnopqrstuvwxyz0123456789AB");
    }

    private static RedactionService redactionService() {

        return new RedactionService(new IngestionProperties());
    }
}
