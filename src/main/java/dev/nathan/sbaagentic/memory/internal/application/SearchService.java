package dev.nathan.sbaagentic.memory.internal.application;

import dev.nathan.sbaagentic.memory.MemoryEventReader;
import dev.nathan.sbaagentic.memory.MemorySearchOperations;
import dev.nathan.sbaagentic.memory.PaletteSearchHit;
import dev.nathan.sbaagentic.memory.SearchResponse;
import dev.nathan.sbaagentic.project.ProjectScopeOperations;
import dev.nathan.sbaagentic.query.EventQuery;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class SearchService implements MemorySearchOperations {

    /**
     * Query-bar autocomplete fields. The identity columns are enumerable through
     * {@link #fieldValues}; {@code title} and {@code text} are searchable free text, so value
     * autocomplete on them yields nothing.
     */
    private static final List<Map<String, Object>> FIELDS = List.of(
            keyword("source"),
            keyword("eventType"),
            keyword("toolName"),
            keyword("cwd"),
            keyword("clientSessionId"),
            keyword("sessionId"),
            keyword("turnId"),
            text("title"),
            text("text"));

    private final MemoryEventReader repository;
    private final ProjectScopeOperations projectScopes;

    public SearchService(MemoryEventReader repository, ProjectScopeOperations projectScopes) {
        this.repository = repository;
        this.projectScopes = projectScopes;
    }

    @Override
    public SearchResponse search(String query, int limit, boolean humanOnly) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        EventQuery facets = EventQuery.parse(query);

        return new SearchResponse(query, repository.searchEvents(query, scopes(facets), safeLimit, humanOnly));
    }

    @Override
    public List<PaletteSearchHit> paletteHits(String query, int limit, boolean humanOnly) {
        EventQuery facets = EventQuery.parse(query);

        return repository.paletteHits(facets, scopes(facets), Math.clamp(limit, 1, 100), humanOnly).stream()
                .filter(hit -> hit.label() != null)
                .toList();
    }

    private List<String> scopes(EventQuery facets) {
        return facets.projectGroups().stream()
                .flatMap(group -> projectScopes.scopesFor(group).stream())
                .distinct()
                .toList();
    }

    /** Field list as plain {@code {name,type,searchable,aggregatable}} maps for JSON. */
    @Override
    public List<Map<String, Object>> fields() {
        return FIELDS;
    }

    /**
     * Distinct stored values for an identity field, by prefix. Free-text fields ({@code text},
     * {@code title}) and unknown names return empty. The limit is clamped to {@code [1,50]}.
     */
    @Override
    public List<String> fieldValues(String field, String prefix, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 50));
        if (field == null || field.isBlank()) {
            return List.of();
        }

        // The repository accepts the UI (camelCase) field name and returns empty for text/unknown.
        return repository.distinctFieldValues(field, prefix, safeLimit);
    }

    private static Map<String, Object> keyword(String name) {
        return field(name, "keyword", true);
    }

    private static Map<String, Object> text(String name) {
        return field(name, "text", false);
    }

    private static Map<String, Object> field(String name, String type, boolean aggregatable) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("name", name);
        field.put("type", type);
        field.put("searchable", true);
        field.put("aggregatable", aggregatable);

        return Collections.unmodifiableMap(field);
    }
}
