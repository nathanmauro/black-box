package dev.nathan.sbaagentic.recording;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.nathan.sbaagentic.recording.internal.application.RedactionService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class RedactionServiceTest {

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

    @ParameterizedTest
    @ValueSource(strings = {"-eyJ", "eyJaaaaaaaaa.", "-----BEGIN PRIVATE KEY-----\n", "glpat-", "Basic "})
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
