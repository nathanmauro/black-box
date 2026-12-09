package dev.nathan.sbaagentic.memory.internal.adapter.in.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ReadReceiptsTest {
    private final AtomicLong now = new AtomicLong(100);
    private final ReadReceipts receipts = new ReadReceipts(now::get);
    private final List<String> query = List.of("project", "test");
    private final Map<String, Object> index = Map.of("mode", "lexical", "items", List.of("event"));

    @Test
    void unchangedIsConditionalOnTheCallersReceiptAndExpiresFromFirstIssue() {
        String receipt = receipts.reply(query, index, null).path("receipt").asText();
        now.addAndGet(Duration.ofSeconds(60).toNanos() - 1);
        assertThat(receipts.reply(query, index, receipt).path("mode").asText()).isEqualTo("unchanged");
        assertThat(receipts.reply(query, index, null).has("items")).isTrue();
        now.incrementAndGet();
        assertThat(receipts.reply(query, index, receipt).has("items")).isTrue();
    }

    @Test
    void reevaluatesChangedResultsAndScopesEvenWhenTheOtherInputMatches() {
        String receipt = receipts.reply(query, index, null).path("receipt").asText();
        assertThat(receipts.reply(List.of("other", "test"), index, receipt).has("items"))
                .isTrue();
        var changed = Map.of("mode", "lexical", "items", List.of("event"), "broadcastsOmitted", 1);
        assertThat(receipts.reply(query, changed, receipt).has("items")).isTrue();
    }

    @Test
    void invalidOrPreviousProcessReceiptsReturnTheCurrentBody() {
        String receipt = receipts.reply(query, index, null).path("receipt").asText();
        assertThat(receipts.reply(query, index, "?".repeat(54)).has("items")).isTrue();
        assertThat(receipts.reply(query, index, "x".repeat(256)).has("items")).isTrue();
        assertThat(new ReadReceipts(now::get).reply(query, index, receipt).has("items"))
                .isTrue();
    }
}
