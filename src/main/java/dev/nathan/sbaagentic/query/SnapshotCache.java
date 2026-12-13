package dev.nathan.sbaagentic.query;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.query.internal.application.port.CommittedReadEpoch;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.zip.GZIPOutputStream;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.web.server.Compression;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.WebRequest;

/** Caches completed, instance-wide JSON query results after authorization at the MVC boundary. */
@Component
public class SnapshotCache {

    private static final int MAX_KEYS = 128;
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final byte[] NO_SAVINGS = new byte[0];
    private final long minimumGzipBytes;
    private final Semaphore compressor = new Semaphore(1);
    private final ObjectMapper mapper;
    private final Optional<CommittedReadEpoch> epoch;
    private final LinkedHashMap<Object, Snapshot> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Object[] stripes =
            IntStream.range(0, 32).mapToObj(i -> new Object()).toArray();
    private int retainedBytes;

    public SnapshotCache(ObjectMapper mapper, Optional<CommittedReadEpoch> epoch, Optional<ServerProperties> server) {
        var compression = server.map(ServerProperties::getCompression).orElseGet(Compression::new);
        // Leave custom User-Agent exclusions and non-JSON MIME policies entirely to the connector.
        String[] excluded = compression.getExcludedUserAgents();
        String[] mimeTypes = compression.getMimeTypes();
        boolean eligible = compression.getEnabled()
                && (excluded == null || excluded.length == 0)
                && mimeTypes != null
                && Arrays.asList(mimeTypes).contains(MediaType.APPLICATION_JSON_VALUE);
        this.minimumGzipBytes = eligible ? compression.getMinResponseSize().toBytes() : Long.MAX_VALUE;
        this.mapper = mapper;
        this.epoch = epoch;
    }

    public ResponseEntity<?> json(Object key, WebRequest request, Supplier<?> query) {
        if (!plainJson(request)) {
            return ResponseEntity.ok(query.get());
        }

        // Tomcat retains its weighted, wildcard and transfer-coding negotiation. Only a plain
        // gzip offer selects our precomputed variant, as it would the connector's compressor.
        boolean gzip = minimumGzipBytes != Long.MAX_VALUE
                && request.getHeader(HttpHeaders.TE) == null
                && plainGzipOffer(request.getHeaderValues(HttpHeaders.ACCEPT_ENCODING));

        return json(key, gzip, query);
    }

    /**
     * Renders a result that its owner already caches on another policy, such as a time-boxed
     * snapshot, with the same weak validator, so an unchanged result still answers 304. Nothing is
     * retained here.
     */
    public ResponseEntity<?> validated(WebRequest request, Supplier<?> query) {
        if (!plainJson(request)) {
            return ResponseEntity.ok(query.get());
        }

        return render(query, -1).response(false, false);
    }

    /** Let MVC negotiate vendor JSON, explicit charsets and other media exactly as before. */
    private static boolean plainJson(WebRequest request) {
        String[] accepts = request.getHeaderValues(HttpHeaders.ACCEPT);
        String accept = accepts == null || accepts.length == 0 ? "" : accepts[0];
        if (accepts != null && accepts.length > 1) {
            return false;
        }

        return accept.isBlank() || accept.equals("*/*") || accept.equalsIgnoreCase(MediaType.APPLICATION_JSON_VALUE);
    }

    private static boolean plainGzipOffer(String[] values) {
        if (values == null) {
            return false;
        }
        if (values.length == 1 && values[0].indexOf(',') < 0) {
            return values[0].strip().equalsIgnoreCase("gzip");
        }
        boolean gzip = false;
        for (String value : values) {
            if (value.indexOf(';') >= 0 || value.indexOf('*') >= 0) {
                return false;
            }
            for (String coding : value.split(",")) {
                gzip |= coding.strip().equalsIgnoreCase("gzip");
            }
        }

        return gzip;
    }

    ResponseEntity<byte[]> json(Object key, Supplier<?> query) {
        return json(key, false, query);
    }

    private ResponseEntity<byte[]> json(Object key, boolean gzip, Supplier<?> query) {
        if (epoch.isEmpty() || TransactionSynchronizationManager.isActualTransactionActive()) {
            return render(query, -1).response(false, false);
        }

        synchronized (stripes[Math.floorMod(key.hashCode(), stripes.length)]) {
            OptionalLong before = epoch.get().current();
            if (before.isPresent()) {
                Snapshot cached = find(key, before.getAsLong());
                if (cached != null) {
                    return cachedResponse(key, cached, gzip, false);
                }
            }
            Snapshot result = render(query, before.orElse(-1));
            // A writer may have committed while the query was loading. Serve this read normally,
            // then require the next request to read the new version.
            if (before.isPresent() && before.equals(epoch.get().current()) && result.bytes().length <= MAX_BYTES) {
                return cachedResponse(key, result, gzip, true);
            }

            return result.response(false, false);
        }
    }

    private ResponseEntity<byte[]> cachedResponse(Object key, Snapshot snapshot, boolean gzip, boolean fresh) {
        // Larger snapshots use streaming connector compression. Bound the transient compressor
        // buffer as well as the two representations retained under the shared 16 MiB limit.
        boolean eligible = snapshot.bytes.length >= minimumGzipBytes && snapshot.bytes.length <= MAX_BYTES / 2;
        if (eligible && gzip && snapshot.compressed == null && compressor.tryAcquire()) {
            try {
                snapshot = snapshot.withGzip();
                fresh = true;
            } finally {
                compressor.release();
            }
        }
        if (fresh) {
            retain(key, snapshot);
        }

        return snapshot.response(gzip, eligible);
    }

    private synchronized Snapshot find(Object key, long version) {
        Snapshot snapshot = entries.get(key);

        return snapshot != null && snapshot.epoch() == version ? snapshot : null;
    }

    private synchronized void retain(Object key, Snapshot snapshot) {
        Snapshot old = entries.put(key, snapshot);
        if (old != null) {
            retainedBytes -= old.retainedBytes();
        }
        retainedBytes += snapshot.retainedBytes();
        var oldest = entries.entrySet().iterator();
        while (entries.size() > MAX_KEYS || retainedBytes > MAX_BYTES) {
            retainedBytes -= oldest.next().getValue().retainedBytes();
            oldest.remove();
        }
    }

    private Snapshot render(Supplier<?> query, long version) {
        try {
            byte[] bytes = mapper.writeValueAsBytes(query.get());
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);

            return new Snapshot(version, bytes, null, "W/\"" + HexFormat.of().formatHex(digest) + "\"");
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize a query snapshot", ex);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private record Snapshot(long epoch, byte[] bytes, byte[] compressed, String tag) {
        int retainedBytes() {
            return bytes.length + (compressed == null ? 0 : compressed.length);
        }

        Snapshot withGzip() {
            var out = new ByteArrayOutputStream();
            try (var compressor = new GZIPOutputStream(out)) {
                compressor.write(bytes);
            } catch (IOException e) {
                throw new IllegalStateException("Could not compress an in-memory snapshot", e);
            }
            byte[] encoded = out.size() < bytes.length ? out.toByteArray() : NO_SAVINGS;

            return new Snapshot(epoch, bytes, encoded, tag);
        }

        ResponseEntity<byte[]> response(boolean gzip, boolean varies) {
            var response =
                    ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).eTag(tag);
            if (varies) {
                response.varyBy(HttpHeaders.ACCEPT_ENCODING);
            }
            if (gzip && compressed != null && compressed != NO_SAVINGS) {
                return response.header(HttpHeaders.CONTENT_ENCODING, "gzip").body(compressed);
            }

            return response.body(bytes);
        }
    }
}
