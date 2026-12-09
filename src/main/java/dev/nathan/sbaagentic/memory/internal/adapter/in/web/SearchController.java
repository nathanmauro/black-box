package dev.nathan.sbaagentic.memory.internal.adapter.in.web;

import dev.nathan.sbaagentic.memory.MemorySearchOperations;
import dev.nathan.sbaagentic.memory.PaletteSearchHit;
import dev.nathan.sbaagentic.memory.SearchResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class SearchController {

    private final MemorySearchOperations searchService;

    public SearchController(MemorySearchOperations searchService) {
        this.searchService = searchService;
    }

    @GetMapping("/search")
    public SearchResponse search(
            @RequestParam String q,
            @RequestParam(defaultValue = "25") int limit,
            @RequestParam(defaultValue = "false") boolean humanOnly) {
        return searchService.search(q, safeLimit(limit), humanOnly);
    }

    @GetMapping(value = "/search", params = "view=palette")
    public List<PaletteSearchHit> palette(
            @RequestParam String q,
            @RequestParam(defaultValue = "8") int limit,
            @RequestParam(defaultValue = "false") boolean humanOnly) {
        return searchService.paletteHits(q, safeLimit(limit), humanOnly);
    }

    @GetMapping("/search/fields")
    public List<Map<String, Object>> searchFields() {
        return searchService.fields();
    }

    @GetMapping("/search/values")
    public List<String> searchValues(
            @RequestParam String field,
            @RequestParam(required = false, defaultValue = "") String prefix,
            @RequestParam(defaultValue = "20") int limit) {
        return searchService.fieldValues(field, prefix, safeValueLimit(limit));
    }

    private static int safeLimit(int limit) {
        return Math.max(1, Math.min(limit, 250));
    }

    private static int safeValueLimit(int limit) {
        return Math.max(1, Math.min(limit, 50));
    }
}
