package dev.nathan.sbaagentic.memory.internal.adapter.in.mcp;

import dev.nathan.sbaagentic.recording.EventTextExcerpt;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** A single bounded read of the exact canonical rows selected from an index. */
record RecallFetch(String mode, int count, List<Entry> items, List<String> missingIds, boolean truncated) {
    static final int MAX_BYTES = 6000;

    static RecallFetch load(RecordingCatalog catalog, List<String> requested) {
        if (requested.isEmpty()
                || requested.size() > 5
                || requested.stream().anyMatch(id -> id == null || id.isBlank() || id.length() > 128)) {
            throw new IllegalArgumentException("Pass one to five nonblank event IDs, each at most 128 characters.");
        }
        List<String> ids = requested.stream().distinct().toList();
        var found = catalog.eventTextExcerpts(ids, MAX_BYTES + 1);
        List<String> missing = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        for (String id : ids) {
            EventTextExcerpt row = found.get(id);
            if (row == null) {
                missing.add(id);
            } else {
                entries.add(Entry.of(row));
            }
        }
        // Reserve every ID and provenance field first, including explicit unknown IDs.
        int available = MAX_BYTES
                - ReadReceipts.WIRE_RESERVE
                - RecallIndex.wireBytes(new RecallFetch("fetch", entries.size(), entries, missing, false));
        if (available < 0) {
            throw new IllegalArgumentException(
                    "The requested identifiers exceed the response budget. Fetch fewer at once.");
        }
        boolean clipped = false;
        for (int i = 0; i < entries.size(); i++) {
            Entry item = entries.get(i);
            String original = found.get(item.eventId()).text();
            if (original == null) {
                continue;
            }
            int allowance = available / (entries.size() - i);
            String text = allowance < 3 ? "" : ContextIndexText.clip(original, allowance);
            boolean cut = !Objects.equals(text, original);
            Entry expanded = new Entry(
                    item.eventId(), item.sessionId(), item.source(), item.eventType(), item.observedAt(), text, cut);
            available -= RecallIndex.wireBytes(expanded) - RecallIndex.wireBytes(item);
            entries.set(i, expanded);
            clipped |= cut;
        }

        return new RecallFetch("fetch", entries.size(), List.copyOf(entries), List.copyOf(missing), clipped);
    }

    record Entry(
            String eventId,
            String sessionId,
            String source,
            String eventType,
            String observedAt,
            String text,
            boolean truncated) {
        static Entry of(EventTextExcerpt row) {

            return new Entry(
                    row.eventId(),
                    row.sessionId(),
                    ContextIndexText.clip(row.source(), 64),
                    ContextIndexText.clip(row.eventType(), 64),
                    row.observedAt(),
                    row.text() == null ? null : "",
                    false);
        }
    }
}
