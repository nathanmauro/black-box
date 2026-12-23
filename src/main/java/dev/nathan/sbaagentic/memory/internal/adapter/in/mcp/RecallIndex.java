package dev.nathan.sbaagentic.memory.internal.adapter.in.mcp;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.nathan.sbaagentic.memory.RecallResult;
import dev.nathan.sbaagentic.memory.RecalledBroadcast;
import dev.nathan.sbaagentic.memory.RecalledItem;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.ai.util.json.JsonParser;

/** The MCP discovery view retains ranking, decision lineage and the highest-priority broadcasts. */
record RecallIndex(
        String scope,
        int withinHours,
        List<String> kinds,
        int count,
        List<Hit> items,
        String mode,
        boolean truncated,
        List<RecalledBroadcast> broadcasts,
        int broadcastsOmitted) {
    static final int MAX_BYTES = 2400;
    private static final int BROADCAST_BYTES = 1000;

    static RecallIndex of(RecallResult result) {
        List<RecalledBroadcast> notices = new ArrayList<>();
        String scope = ContextIndexText.clip(result.scope(), 160);
        boolean truncated = result.truncated() || !Objects.equals(scope, result.scope());
        for (RecalledBroadcast notice : result.broadcasts()) {
            String message = ContextIndexText.clip(notice.message(), 280);
            notices.add(new RecalledBroadcast(
                    notice.key(),
                    notice.kind(),
                    notice.severity(),
                    message,
                    notice.updatedAt(),
                    notice.expiresAt(),
                    notice.followUpAt()));
            if (wireBytes(notices) > BROADCAST_BYTES) {
                notices.removeLast();
                break;
            }
            truncated |= !Objects.equals(message, notice.message());
        }
        int omitted = result.broadcastsOmitted() + result.broadcasts().size() - notices.size();
        RecallIndex header = new RecallIndex(
                scope,
                result.withinHours(),
                result.kinds(),
                0,
                List.of(),
                result.mode(),
                truncated,
                List.copyOf(notices),
                omitted);
        while (!header.fits() && !header.broadcasts.isEmpty()) {
            header = header.withHitsAndNotices(List.of(), header.broadcasts.subList(0, header.broadcasts.size() - 1));
        }
        if (!header.fits()) {
            throw new IllegalArgumentException("The recall scope and filters exceed the compact index budget.");
        }
        if (result.items().isEmpty()) {

            return header;
        }

        List<Hit> hits = new ArrayList<>();
        for (RecalledItem item : result.items()) {
            Hit hit = Hit.from(item);
            hits.add(hit);
            truncated |= !Objects.equals(hit.headline(), item.headline());
        }
        RecallIndex index = new RecallIndex(
                scope,
                result.withinHours(),
                result.kinds(),
                hits.size(),
                List.copyOf(hits),
                result.mode(),
                header.truncated || truncated,
                header.broadcasts,
                header.broadcastsOmitted);
        if (index.fits()) {

            return index;
        }

        // Keep ordered references and decision lineage before allocating space to headline text.
        var selected = McpTokenBudget.fitRanked(
                        index.items,
                        240,
                        Hit::withHeadline,
                        rows -> index.withHitsAndNotices(rows, index.broadcasts).fits())
                .orElseThrow();

        return index.withHitsAndNotices(selected, index.broadcasts);
    }

    private boolean fits() {

        return McpTokenBudget.fitsReceiptBody(this, MAX_BYTES, McpTokenBudget.INDEX);
    }

    private RecallIndex withHitsAndNotices(List<Hit> hits, List<RecalledBroadcast> notices) {

        return new RecallIndex(
                scope,
                withinHours,
                kinds,
                hits.size(),
                hits,
                mode,
                true,
                notices,
                broadcastsOmitted + broadcasts.size() - notices.size());
    }

    static int wireBytes(Object result) {

        return JsonParser.toJson(result).getBytes(StandardCharsets.UTF_8).length;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Hit(
            String eventId,
            String sessionId,
            String kind,
            Instant observedAt,
            String headline,
            Double score,
            String supersedesEventId,
            String supersededByEventId,
            String match) {
        Hit withHeadline(int allowance) {

            return new Hit(
                    eventId,
                    sessionId,
                    kind,
                    observedAt,
                    McpTokenBudget.excerpt(headline, allowance),
                    score,
                    supersedesEventId,
                    supersededByEventId,
                    match);
        }

        static Hit from(RecalledItem item) {

            return new Hit(
                    item.eventId(),
                    item.sessionId(),
                    item.kind(),
                    item.observedAt(),
                    ContextIndexText.clip(item.headline(), 240),
                    item.score(),
                    item.supersedesEventId(),
                    item.supersededByEventId(),
                    item.match());
        }
    }
}
