package dev.nathan.sbaagentic.memory.internal.adapter.in.mcp;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.util.json.JsonParser;

/** Measure application JSON locally with the bundled o200k vocabulary. */
final class McpTokenBudget {
    private static final Logger LOG = LoggerFactory.getLogger(McpTokenBudget.class);
    static final int INDEX = 600;
    static final int FETCH = 1500;

    private McpTokenBudget() {}

    private static final class Vocabulary {
        private static final Encoding O200K = load();

        private static Encoding load() {
            try {

                return Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
            } catch (RuntimeException | LinkageError failure) {
                LOG.warn(
                        "Compact MCP replies will use the UTF-8 byte bound because o200k_base could not load ({})",
                        failure.getClass().getSimpleName());

                return null;
            }
        }

        private static boolean fits(String json, int maxTokens) {

            return O200K != null && O200K.countTokensOrdinary(json) <= maxTokens;
        }
    }

    static boolean fitsReceiptBody(Object body, int maxBytes, int maxTokens) {

        // The receipt is ASCII. Reserve a token for every possible appended byte, independently
        // of the random MAC, so unchanged content is clipped identically across calls.
        return fits(
                JsonParser.toJson(body), maxBytes - ReadReceipts.WIRE_RESERVE, maxTokens - ReadReceipts.WIRE_RESERVE);
    }

    static boolean fits(String json, int maxBytes, int maxTokens) {
        int bytes = json.getBytes(StandardCharsets.UTF_8).length;

        // Each ordinary BPE token covers at least one byte. Small replies need no vocabulary load.
        return bytes <= maxBytes && (bytes <= maxTokens || Vocabulary.fits(json, maxTokens));
    }

    static <T> Optional<List<T>> fitRanked(
            List<T> ranked, int maxExcerpt, BiFunction<T, Integer, T> clip, Predicate<List<T>> fits) {
        if (fits.test(ranked)) {

            return Optional.of(ranked);
        }

        List<T> references = new ArrayList<>();
        int keep = 0;
        for (T row : ranked) {
            references.add(clip.apply(row, 0));
            if (!fits.test(references)) {
                break;
            }
            keep++;
        }
        List<T> selected = ranked.subList(0, keep);

        return fitExcerpts(
                maxExcerpt,
                allowance ->
                        selected.stream().map(row -> clip.apply(row, allowance)).toList(),
                fits);
    }

    static <T> Optional<T> fitExcerpts(int maximum, IntFunction<T> withAllowance, Predicate<T> fits) {
        T best = withAllowance.apply(0);
        if (!fits.test(best)) {

            return Optional.empty();
        }

        int lo = 0;
        int hi = maximum;
        for (int probe = 0; lo < hi && probe < 6; probe++) {
            int mid = (lo + hi + 1) / 2;
            T candidate = withAllowance.apply(mid);
            if (fits.test(candidate)) {
                best = candidate;
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }

        // BPE counts can vary nonmonotonically near a boundary. Only return an inspected fit.
        return Optional.of(best);
    }

    static String excerpt(String value, int allowance) {
        if (value == null || value.isEmpty()) {

            return value;
        }

        return allowance < 3 ? "" : ContextIndexText.clip(value, allowance);
    }
}
