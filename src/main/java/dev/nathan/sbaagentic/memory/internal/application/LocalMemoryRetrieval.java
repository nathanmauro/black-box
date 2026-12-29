package dev.nathan.sbaagentic.memory.internal.application;

import dev.nathan.sbaagentic.memory.MemoryEmbeddingProperties;
import dev.nathan.sbaagentic.memory.MemoryHit;
import dev.nathan.sbaagentic.memory.MemoryRecallProperties;
import dev.nathan.sbaagentic.memory.MemoryRetrievalOperations;
import dev.nathan.sbaagentic.memory.MemoryRetrievalStatus;
import dev.nathan.sbaagentic.memory.MemoryRetrievalUnavailable;
import dev.nathan.sbaagentic.memory.internal.application.port.EventRelevanceReader;
import dev.nathan.sbaagentic.memory.internal.application.port.EventRelevanceReader.EventMatch;
import dev.nathan.sbaagentic.memory.internal.application.port.MemoryVectorStore;
import dev.nathan.sbaagentic.memory.internal.application.port.MemoryVectorStore.ScoredKey;
import dev.nathan.sbaagentic.memory.internal.application.port.TextEmbedder;
import dev.nathan.sbaagentic.memory.internal.domain.EmbeddingVector;
import dev.nathan.sbaagentic.recording.ExportRedactor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Ask's retrieval, answered from Black Box's own database: lexical relevance over every recorded
 * event, and kNN over the structured-intent vectors recall already keeps.
 */
@Service
public class LocalMemoryRetrieval implements MemoryRetrievalOperations {

    private static final String EVENT_KEY_PREFIX = "event:";
    private static final int MAX_TERMS = 16;
    private static final int SNIPPET_CHARS = 480;

    /** Matches the FTS5 unicode61 tokenizer closely enough: runs of letters and digits. */
    private static final Pattern TOKEN_SEPARATOR = Pattern.compile("[^\\p{L}\\p{N}]+");

    /**
     * Question words that would OR-match most of the ledger and drown bm25 in common postings.
     * Kept short on purpose: anything domain-specific stays a term.
     */
    private static final Set<String> STOPWORDS = Set.of(
            "a", "about", "after", "all", "an", "and", "any", "are", "as", "at", "be", "been", "before", "but", "by",
            "can", "could", "did", "do", "does", "for", "from", "had", "has", "have", "how", "i", "if", "in", "into",
            "is", "it", "its", "me", "my", "of", "on", "or", "our", "should", "so", "that", "the", "their", "them",
            "then", "there", "these", "this", "those", "to", "us", "was", "we", "were", "what", "when", "where",
            "which", "who", "why", "will", "with", "would", "you", "your");

    private final EventRelevanceReader events;
    private final TextEmbedder embedder;
    private final MemoryVectorStore vectorStore;
    private final MemoryEmbeddingProperties embeddingProperties;
    private final MemoryRecallProperties recallProperties;
    private final ExportRedactor redactor;

    public LocalMemoryRetrieval(
            EventRelevanceReader events,
            TextEmbedder embedder,
            MemoryVectorStore vectorStore,
            MemoryEmbeddingProperties embeddingProperties,
            MemoryRecallProperties recallProperties,
            ExportRedactor redactor) {
        this.events = events;
        this.embedder = embedder;
        this.vectorStore = vectorStore;
        this.embeddingProperties = embeddingProperties;
        this.recallProperties = recallProperties;
        this.redactor = redactor;
    }

    @Override
    public MemoryRetrievalStatus lexicalStatus() {
        return switch (events.lexicalMode()) {
            case "fts5_bm25" -> MemoryRetrievalStatus.available("SQLite FTS5 bm25 over recorded events");
            case "postgres_like" -> MemoryRetrievalStatus.available("PostgreSQL LIKE scan over recorded events");
            default -> MemoryRetrievalStatus.available("SQLite LIKE scan; the full-text index is not ready");
        };
    }

    @Override
    public MemoryRetrievalStatus embeddingStatus() {
        if (!semanticEnabled()) {
            return MemoryRetrievalStatus.disabled("memory embeddings disabled");
        }

        return embedder.available()
                ? MemoryRetrievalStatus.available(embedder.model())
                : MemoryRetrievalStatus.unavailable("embedding provider unreachable");
    }

    @Override
    public MemoryRetrievalStatus vectorStatus() {
        return MemoryRetrievalStatus.available(vectorStore.backend() + " over structured intent");
    }

    @Override
    public boolean semanticEnabled() {
        return embeddingProperties.isEnabled();
    }

    @Override
    public String embeddingModel() {
        return embedder.model();
    }

    @Override
    public int embeddingDimensions() {
        return embedder.dimensions();
    }

    @Override
    public List<MemoryHit> lexical(String query, int limit) {
        List<String> terms = terms(query);
        if (terms.isEmpty()) {
            return List.of();
        }

        return events.rank(terms, limit).stream()
                .map(match -> hit(match, terms))
                .toList();
    }

    @Override
    public List<MemoryHit> semantic(String query, int limit) {
        if (limit <= 0 || query == null || query.isBlank()) {
            return List.of();
        }
        if (!semanticEnabled()) {
            throw new MemoryRetrievalUnavailable("memory embeddings disabled");
        }
        EmbeddingVector embedded;
        try {
            embedded = embedder.embedQuery(query.strip());
        } catch (TextEmbeddingUnavailable ex) {
            throw new MemoryRetrievalUnavailable(ex.getMessage());
        }

        Map<String, Double> scores = new LinkedHashMap<>();
        // Hydration removes superseded decisions. Leave room for their replacements while
        // keeping the ID lookup bounded, including on SQLite builds with small bind limits.
        int candidates = Math.min(limit, 125) * 4;
        for (ScoredKey key : vectorStore.knnEvents(embedded, candidates, ignored -> true)) {
            // Nearest is not relevant: below recall's floor a neighbour would only pad the answer.
            if (!admits(key.score())) {
                continue;
            }
            if (key.key().startsWith(EVENT_KEY_PREFIX)) {
                scores.put(key.key().substring(EVENT_KEY_PREFIX.length()), key.score());
            }
        }
        List<String> noTerms = List.of();

        return events.events(new ArrayList<>(scores.keySet())).stream()
                .limit(limit)
                .map(match -> hit(withScore(match, scores.get(match.id())), noTerms))
                .toList();
    }

    /** The same cosine floor recall applies to these vectors; zero or below turns it off. */
    private boolean admits(double score) {
        double floor = recallProperties.getRelevanceFloor();

        return floor <= 0.0 || score >= floor;
    }

    /** Lowercase letter-or-digit tokens without question words, deduplicated, at most 16. */
    static List<String> terms(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        Set<String> all = new LinkedHashSet<>();
        Set<String> meaningful = new LinkedHashSet<>();
        for (String token : TOKEN_SEPARATOR.split(query.toLowerCase(Locale.ROOT))) {
            if (token.isEmpty()) {
                continue;
            }
            all.add(token);
            if (token.length() >= 2 && !STOPWORDS.contains(token)) {
                meaningful.add(token);
            }
        }
        // A question made only of common words still deserves an answer rather than nothing.
        Set<String> chosen = meaningful.isEmpty() ? all : meaningful;

        return chosen.stream().limit(MAX_TERMS).toList();
    }

    /** A window of the event text around the first term it contains, else its opening. */
    static String snippet(String text, List<String> terms) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String flat = text.strip();
        if (flat.length() <= SNIPPET_CHARS) {
            return flat;
        }
        // Lowercasing the entire note can change its length. Find offsets in the original string.
        // A masking marker is not a match for a question about redacted text. Keep offsets intact.
        String searchable = flat.replace("[REDACTED]", " ".repeat("[REDACTED]".length()));
        int first = -1;
        for (String term : terms) {
            var match = Pattern.compile(term, Pattern.LITERAL | Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                    .matcher(searchable);
            if (match.find() && (first < 0 || match.start() < first)) {
                first = match.start();
            }
        }
        int start = first < 0 ? 0 : Math.max(0, first - SNIPPET_CHARS / 4);
        int end = Math.min(flat.length(), start + SNIPPET_CHARS);
        start = Math.max(0, end - SNIPPET_CHARS);
        if (start > 0 && Character.isLowSurrogate(flat.charAt(start))) {
            start++;
        }
        if (end < flat.length() && Character.isHighSurrogate(flat.charAt(end - 1))) {
            end--;
        }
        String window = flat.substring(start, end);

        return (start > 0 ? "…" : "") + window + (end < flat.length() ? "…" : "");
    }

    private MemoryHit hit(EventMatch match, List<String> terms) {
        // A historical credential can straddle either end of a citation window.
        String masked = EventRelevanceReader.window(redactor.redactForSummary(match.text()));

        return new MemoryHit(
                match.id(),
                match.score(),
                title(match),
                nullToEmpty(match.source()),
                nullToEmpty(match.sessionCwd()),
                nullToEmpty(match.sessionId()),
                nullToEmpty(match.clientSessionId()),
                nullToEmpty(match.observedAt()),
                nullToEmpty(masked),
                snippet(masked, terms));
    }

    private static String title(EventMatch match) {
        String kind = match.toolName() == null || match.toolName().isBlank()
                ? nullToEmpty(match.eventType())
                : nullToEmpty(match.eventType()) + " " + match.toolName();
        String session = match.sessionTitle();
        if (session == null || session.isBlank()) {
            return kind;
        }

        return kind.isBlank() ? session : kind + " · " + session;
    }

    private static EventMatch withScore(EventMatch match, Double score) {
        return new EventMatch(
                match.id(),
                score == null ? 0.0 : score,
                match.sessionId(),
                match.clientSessionId(),
                match.source(),
                match.eventType(),
                match.observedAt(),
                match.text(),
                match.toolName(),
                match.sessionTitle(),
                match.sessionCwd());
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
