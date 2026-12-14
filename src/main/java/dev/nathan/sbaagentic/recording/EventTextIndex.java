package dev.nathan.sbaagentic.recording;

import java.util.List;
import java.util.stream.Collectors;

/**
 * The recording-owned SQLite FTS5 index over event text, exposed so read-side modules can replace
 * leading-wildcard scans with a token-prefix match. The index lives in table {@code event_fts}
 * keyed by {@code agent_events.rowid}.
 */
public interface EventTextIndex {

    /** True once the index covers every committed event; until then callers keep their scans. */
    boolean ready();

    /** Reports a failed MATCH so every caller drops to its fallback until the next re-probe. */
    void markUnavailable();

    /**
     * At or below this many matches a page reads the matched rows directly; above it, it walks the
     * time index and probes the match set. On a 20 GB ledger, walking a cold index for a term with
     * no matches took 2.8 s, and reading 2,444 matched rows to sort them took 0.5 s, so the direct
     * read is kept to a few hundred rows.
     */
    int FEW_MATCHES = 300;

    /** Counts a MATCH expression's rows, stopping just past {@link #FEW_MATCHES}. */
    String FEW_MATCHES_SQL = "SELECT count(*) FROM (SELECT rowid FROM event_fts WHERE event_fts MATCH ? LIMIT "
            + (FEW_MATCHES + 1) + ")";

    /** An FTS5 MATCH expression that requires every term, each as a quoted token prefix. */
    static String matchExpression(List<String> terms) {
        return terms.stream()
                .map(term -> "\"" + term.replace("\"", "\"\"") + "\"*")
                .collect(Collectors.joining(" "));
    }
}
