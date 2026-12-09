package dev.nathan.sbaagentic.memory.internal.adapter.in.mcp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.ai.util.json.JsonParser;

/** A client can acknowledge its previous response without the recorder storing what it read. */
final class ReadReceipts {
    // One 54-character token plus the serialized JSON property and punctuation.
    static final int WIRE_RESERVE = 72;
    private static final long WINDOW = Duration.ofSeconds(60).toNanos();
    private static final int TOKEN_BYTES = Long.BYTES + 32;
    private final SecretKeySpec key;
    private final LongSupplier clock;

    ReadReceipts() {
        this(System::nanoTime);
    }

    ReadReceipts(LongSupplier clock) {
        this.clock = clock;
        byte[] randomKey = new byte[32];
        new SecureRandom().nextBytes(randomKey);
        key = new SecretKeySpec(randomKey, "HmacSHA256");
    }

    ObjectNode boundedReply(Object request, Object result, String previous, int maxBytes, int maxTokens) {
        ObjectNode reply = reply(request, result, previous);
        if (!McpTokenBudget.fits(JsonParser.toJson(reply), maxBytes, maxTokens)) {
            throw new IllegalArgumentException("The requested metadata exceeds the compact response budget.");
        }

        return reply;
    }

    ObjectNode reply(Object request, Object result, String previous) {
        ObjectNode body = JsonParser.getObjectMapper().valueToTree(result);
        byte[] selector = JsonParser.toJson(request).getBytes(StandardCharsets.UTF_8);
        byte[] content = body.toString().getBytes(StandardCharsets.UTF_8);
        long now = clock.getAsLong();
        byte[] earlier = decode(previous);
        if (earlier != null) {
            long issued = ByteBuffer.wrap(earlier).getLong();
            long age = now - issued;
            if (age >= 0 && age < WINDOW && MessageDigest.isEqual(earlier, token(issued, selector, content))) {

                return JsonParser.getObjectMapper()
                        .createObjectNode()
                        .put("mode", "unchanged")
                        .put("receipt", previous);
            }
        }
        String receipt = Base64.getUrlEncoder().withoutPadding().encodeToString(token(now, selector, content));

        return body.put("receipt", receipt);
    }

    private byte[] token(long issued, byte[] selector, byte[] content) {
        ByteBuffer bytes = ByteBuffer.allocate(TOKEN_BYTES).putLong(issued);
        try {
            Mac mac = Mac.getInstance(key.getAlgorithm());
            mac.init(key);
            mac.update(bytes.array(), 0, Long.BYTES);
            mac.update(selector);
            // JSON strings escape NUL, making the two inputs unambiguous.
            mac.update((byte) 0);
            bytes.put(mac.doFinal(content));

            return bytes.array();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA-256 is unavailable", ex);
        }
    }

    private static byte[] decode(String previous) {
        if (previous == null || previous.length() != 54) {

            return null;
        }
        try {
            byte[] token = Base64.getUrlDecoder().decode(previous);

            return token.length == TOKEN_BYTES ? token : null;
        } catch (IllegalArgumentException ex) {

            return null;
        }
    }
}
