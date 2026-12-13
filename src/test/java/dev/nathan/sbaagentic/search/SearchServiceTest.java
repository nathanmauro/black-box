package dev.nathan.sbaagentic.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import dev.nathan.sbaagentic.memory.ElasticHealth;
import dev.nathan.sbaagentic.memory.MemoryEventReader;
import dev.nathan.sbaagentic.memory.PaletteSearchHit;
import dev.nathan.sbaagentic.memory.SearchResponse;
import dev.nathan.sbaagentic.memory.internal.application.SearchService;
import dev.nathan.sbaagentic.memory.internal.application.port.SearchIndex;
import dev.nathan.sbaagentic.project.ProjectScopeOperations;
import dev.nathan.sbaagentic.recording.AgentEvent;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SearchServiceTest {

    @Test
    void paletteLabelsKeepHumanWhitespaceAndExactClipBoundaries() {
        assertThat(PaletteSearchHit.label("  " + "x".repeat(118) + "🙂last", null, "Observation", false))
                .isEqualTo("x".repeat(118) + "…");
        assertThat(PaletteSearchHit.label("a".repeat(120), null, "Observation", false))
                .isEqualTo("a".repeat(120));
        assertThat(PaletteSearchHit.label("\uFEFF\u00a0a\t b\nnext ", null, "Observation", false))
                .isEqualTo("a b next");
        assertThat(PaletteSearchHit.label("\n \t\n  a\t b  \nnext", null, "UserPromptSubmit", true))
                .isEqualTo("a\t b");
        assertThat(PaletteSearchHit.label("x".repeat(159) + "🙂last", null, "UserPromptSubmit", true))
                .isEqualTo("x".repeat(159) + "…");
        assertThat(PaletteSearchHit.label(null, "Shell", "PostToolUse", false)).isEqualTo("Shell");
        assertThat(PaletteSearchHit.label("  ", null, "Observation", false)).isEqualTo("Observation");
        assertThat(PaletteSearchHit.label("  ", null, "Observation", true)).isNull();
    }

    @Test
    void paletteSkipsBothElasticSearchAndHealth() {
        var elastic = mock(SearchIndex.class);
        var service = new SearchService(mock(MemoryEventReader.class), elastic, mock(ProjectScopeOperations.class));
        service.paletteHits("plain", 8, false);
        service.paletteHits("kind:Decision", 8, true);
        verifyNoMoreInteractions(elastic);
    }

    @Test
    void suppressesElasticsearchForExactGroupedProjectScopeAndNegativeFacets() {
        MemoryEventReader repository = mock(MemoryEventReader.class);
        SearchIndex elastic = mock(SearchIndex.class);
        ProjectScopeOperations projectScopes = mock(ProjectScopeOperations.class);
        when(projectScopes.scopesFor(anyString())).thenReturn(List.of("/project"));
        when(repository.searchEvents(anyString(), anyList(), anyInt(), anyBoolean()))
                .thenReturn(List.<AgentEvent>of());
        when(elastic.health()).thenReturn(new ElasticHealth(true, true, "sba-agentic-events", "reachable"));
        SearchService service = new SearchService(repository, elastic, projectScopes);

        SearchResponse exact =
                service.search("kind:Decision project_exact:\"/Users/sample/Developer/proj/sba-agentic\"", 25);
        SearchResponse grouped = service.search("project_group:\"/Users/sample/Developer/proj/sba-agentic\"", 25);
        SearchResponse negative = service.search("NOT kind:PostToolUse project:sba-agentic", 25);
        SearchResponse session = service.search("session:abc failing", 25);
        SearchResponse timed = service.search("since:2026-08-01 deploy", 25);

        assertThat(exact.elastic()).isEmpty();
        assertThat(grouped.elastic()).isEmpty();
        assertThat(negative.elastic()).isEmpty();
        assertThat(session.elastic()).isEmpty();
        assertThat(timed.elastic()).isEmpty();
        verify(repository)
                .searchEvents(
                        "kind:Decision project_exact:\"/Users/sample/Developer/proj/sba-agentic\"",
                        List.of(),
                        25,
                        false);
        verify(repository)
                .searchEvents(
                        "project_group:\"/Users/sample/Developer/proj/sba-agentic\"", List.of("/project"), 25, false);
        verify(repository).searchEvents("NOT kind:PostToolUse project:sba-agentic", List.of(), 25, false);
        verify(repository).searchEvents("session:abc failing", List.of(), 25, false);
        verify(repository).searchEvents("since:2026-08-01 deploy", List.of(), 25, false);
        verify(elastic, times(5)).health();
        verifyNoMoreInteractions(elastic);
    }

    @Test
    void keepsElasticsearchForPlainSearchQueries() {
        MemoryEventReader repository = mock(MemoryEventReader.class);
        SearchIndex elastic = mock(SearchIndex.class);
        ProjectScopeOperations projectScopes = mock(ProjectScopeOperations.class);
        when(repository.searchEvents(anyString(), anyList(), anyInt(), anyBoolean()))
                .thenReturn(List.<AgentEvent>of());
        when(elastic.search("recall bug", 10)).thenReturn(List.of(Map.of("id", "event-1")));
        when(elastic.health()).thenReturn(new ElasticHealth(true, true, "sba-agentic-events", "reachable"));
        SearchService service = new SearchService(repository, elastic, projectScopes);

        SearchResponse response = service.search("recall bug", 10);

        assertThat(response.elastic()).containsExactly(Map.of("id", "event-1"));
        verify(repository).searchEvents("recall bug", List.of(), 10, false);
        verify(elastic).search("recall bug", 10);
        verify(elastic).health();
        verifyNoMoreInteractions(elastic);
    }
}
