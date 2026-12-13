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

    /** An FTS5 MATCH expression that requires every term, each as a quoted token prefix. */
    static String matchExpression(List<String> terms) {

        return terms.stream()
                .map(term -> "\"" + term.replace("\"", "\"\"") + "\"*")
                .collect(Collectors.joining(" "));
    }
}
