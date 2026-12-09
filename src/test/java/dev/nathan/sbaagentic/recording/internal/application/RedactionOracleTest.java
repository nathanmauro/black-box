package dev.nathan.sbaagentic.recording.internal.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.IngestionProperties;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** Expected bytes from the unmodified 300dddb5 redactor. All credential-shaped data is synthetic. */
class RedactionOracleTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CANARY = "fixture-Q91zAc3P6!";
    private static final List<String> LEAVES = List.of(
            "",
            "one ordinary fact",
            "日本語 🙌",
            "custom:425",
            CANARY,
            "<key>API_TOKEN</key>",
            "<string>fixture-value</string>",
            "--api-key",
            "authorization: Bearer fixture-ABC123",
            "fixture-" + CANARY + "-suffix");
    private static final List<String> NAMES = List.of("note", "custom:425", "password", "safe", CANARY, "[REDACTED]");

    @Test
    void matchesFrozenCaptureExportAndSummaryOutputs() throws Exception {
        List<String> actual = new ArrayList<>();
        for (String profile : List.of("default", "custom", "configured-only")) {
            IngestionProperties properties = new IngestionProperties();
            if (profile.equals("custom")) {
                properties.setRedactPatterns(List.of("custom:[0-9]+"));
            }
            properties.setRedactEnabled(!profile.equals("configured-only"));
            var redactor = new RedactionService(properties, ConfiguredSecretMasker.ofValues(List.of(CANARY)));
            for (var entry : fixtures().entrySet()) {
                String raw = JSON.writeValueAsString(entry.getValue());
                var outputs = Arrays.asList(
                        redactor.redact(raw),
                        redactor.redactDeep(entry.getValue()),
                        redactor.redactForExport(raw),
                        redactor.redactForSummary(raw),
                        redactor.redactJsonForSummary(raw),
                        redactor.redactJsonForSummary(raw, 24));
                String digest = HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(outputs)));
                actual.add(profile + "/" + entry.getKey() + " " + digest);
            }
        }
        try (var reader = new BufferedReader(new InputStreamReader(
                Objects.requireNonNull(getClass().getResourceAsStream("/redaction/300dddb5.sha256")),
                StandardCharsets.UTF_8))) {
            assertThat(actual).containsExactlyElementsOf(reader.lines().toList());
        }
    }

    private static Map<String, Object> fixtures() {
        Map<String, Object> cases = new LinkedHashMap<>();
        cases.put("null", null);
        cases.put("scalar-types", Arrays.asList(null, true, false, -2, 1.25, ""));
        cases.put("clean-tree", Map.of("notes", List.of("evidence", Map.of("count", 2))));
        cases.put("secret-container", Map.of("authorization", List.of(Map.of("a", CANARY))));
        Map<String, Object> collisions = new LinkedHashMap<>();
        collisions.put(CANARY, List.of("first"));
        collisions.put("[REDACTED]", List.of("second"));
        collisions.put("[REDACTED] (redacted key 1)", List.of("third"));
        cases.put("redacted-key-collisions", collisions);
        cases.put("list-flags", List.of("--api-key", "fixture-raw", "--verbose"));
        cases.put("split-plist", List.of("<key>API_TOKEN</key>", "", "<string>fixture-raw</string>", "preserve"));
        cases.put(
                "split-key-block",
                List.of("before -----BEGIN PRIVATE KEY-----", "fixture-bytes", "-----END PRIVATE KEY----- after"));
        cases.put("near-clip-boundary", "a".repeat(49_990) + CANARY + " after");
        Object deep = "bottom";
        for (int i = 0; i < 259; i++) {
            deep = List.of(deep);
        }
        cases.put("deep-list", deep);

        Random random = new Random(388);
        for (int i = 0; i < 96; i++) {
            cases.put("seed-388-" + i, tree(random, 4));
        }

        return cases;
    }

    private static Object tree(Random random, int depth) {
        int kind = depth == 0 ? 0 : random.nextInt(4);
        if (kind == 0) {

            return LEAVES.get(random.nextInt(LEAVES.size()));
        }
        int children = random.nextInt(5);
        if (kind == 1) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (int i = 0; i < children; i++) {
                map.put(NAMES.get(random.nextInt(NAMES.size())), tree(random, depth - 1));
            }

            return map;
        }
        List<Object> list = new ArrayList<>();
        for (int i = 0; i < children; i++) {
            list.add(tree(random, depth - 1));
        }

        return list;
    }
}
