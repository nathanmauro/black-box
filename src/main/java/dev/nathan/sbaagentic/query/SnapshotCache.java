package dev.nathan.sbaagentic.query;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.query.internal.application.port.CommittedReadEpoch;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Caches completed, instance-wide JSON query results after authorization at the MVC boundary. */
@Component
public class SnapshotCache {

    private static final int MAX_KEYS = 128;
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private final ObjectMapper mapper;
    private final Optional<CommittedReadEpoch> epoch;
    private final LinkedHashMap<Object, Snapshot> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Object[] stripes =
            IntStream.range(0, 32).mapToObj(i -> new Object()).toArray();
    private int retainedBytes;

    public SnapshotCache(ObjectMapper mapper, Optional<CommittedReadEpoch> epoch) {
        this.mapper = mapper;
        this.epoch = epoch;
    }

    public ResponseEntity<?> json(Object key, String accept, Supplier<?> query) {
        // Let MVC negotiate vendor JSON, explicit charsets and other media exactly as before.
        if (accept != null
                && !accept.isBlank()
                && !accept.equals("*/*")
                && !accept.equalsIgnoreCase(MediaType.APPLICATION_JSON_VALUE)) {

            return ResponseEntity.ok(query.get());
        }

        return json(key, query);
    }

    ResponseEntity<byte[]> json(Object key, Supplier<?> query) {
        if (epoch.isEmpty() || TransactionSynchronizationManager.isActualTransactionActive()) {

            return render(query, -1).response();
        }

        synchronized (stripes[Math.floorMod(key.hashCode(), stripes.length)]) {
            OptionalLong before = epoch.get().current();
            if (before.isPresent()) {
                Snapshot cached = find(key, before.getAsLong());
                if (cached != null) {

                    return cached.response();
                }
            }
            Snapshot result = render(query, before.orElse(-1));
            // A writer may have committed while the query was loading. Serve this read normally,
            // then require the next request to read the new version.
            if (before.isPresent() && before.equals(epoch.get().current()) && result.bytes().length <= MAX_BYTES) {
                retain(key, result);
            }

            return result.response();
        }
    }

    private synchronized Snapshot find(Object key, long version) {
        Snapshot snapshot = entries.get(key);

        return snapshot != null && snapshot.epoch() == version ? snapshot : null;
    }

    private synchronized void retain(Object key, Snapshot snapshot) {
        Snapshot old = entries.put(key, snapshot);
        if (old != null) {
            retainedBytes -= old.bytes().length;
        }
        retainedBytes += snapshot.bytes().length;
        var oldest = entries.entrySet().iterator();
        while (entries.size() > MAX_KEYS || retainedBytes > MAX_BYTES) {
            retainedBytes -= oldest.next().getValue().bytes().length;
            oldest.remove();
        }
    }

    private Snapshot render(Supplier<?> query, long version) {
        try {
            byte[] bytes = mapper.writeValueAsBytes(query.get());
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);

            return new Snapshot(version, bytes, "W/\"" + HexFormat.of().formatHex(digest) + "\"");
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize a query snapshot", ex);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private record Snapshot(long epoch, byte[] bytes, String tag) {
        ResponseEntity<byte[]> response() {

            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .eTag(tag)
                    .body(bytes);
        }
    }
}
