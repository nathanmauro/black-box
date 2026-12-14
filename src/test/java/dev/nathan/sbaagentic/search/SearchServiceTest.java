package dev.nathan.sbaagentic.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import dev.nathan.sbaagentic.memory.MemoryEventReader;
import dev.nathan.sbaagentic.memory.PaletteSearchHit;
import dev.nathan.sbaagentic.memory.SearchResponse;
import dev.nathan.sbaagentic.memory.internal.application.SearchService;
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
    void answersEveryQueryShapeFromTheCanonicalReader() {
        MemoryEventReader repository = mock(MemoryEventReader.class);
        ProjectScopeOperations projectScopes = mock(ProjectScopeOperations.class);
        when(projectScopes.scopesFor(anyString())).thenReturn(List.of("/project"));
        AgentEvent event = mock(AgentEvent.class);
        when(repository.searchEvents(anyString(), anyList(), anyInt(), anyBoolean()))
                .thenReturn(List.of(event));
        SearchService service = new SearchService(repository, projectScopes);

        SearchResponse plain = service.search("recall bug", 10);
        SearchResponse grouped = service.search("project_group:\"/work/sba-agentic\"", 25);
        SearchResponse human = service.search("deploy", 500, true);

        assertThat(plain.query()).isEqualTo("recall bug");
        assertThat(plain.local()).containsExactly(event);
        assertThat(grouped.local()).containsExactly(event);
        assertThat(human.local()).containsExactly(event);
        verify(repository).searchEvents("recall bug", List.of(), 10, false);
        verify(repository).searchEvents("project_group:\"/work/sba-agentic\"", List.of("/project"), 25, false);
        verify(repository).searchEvents("deploy", List.of(), 100, true);
        verifyNoMoreInteractions(repository);
    }

    @Test
    void servesTheCuratedFieldListAndStoredValues() {
        MemoryEventReader repository = mock(MemoryEventReader.class);
        when(repository.distinctFieldValues("source", "cl", 50)).thenReturn(List.of("claude"));
        SearchService service = new SearchService(repository, mock(ProjectScopeOperations.class));

        assertThat(service.fields())
                .extracting(field -> field.get("name"))
                .containsExactly(
                        "source",
                        "eventType",
                        "toolName",
                        "cwd",
                        "clientSessionId",
                        "sessionId",
                        "turnId",
                        "title",
                        "text");
        assertThat(service.fields().getLast())
                .isEqualTo(Map.of("name", "text", "type", "text", "searchable", true, "aggregatable", false));
        assertThat(service.fieldValues("source", "cl", 500)).containsExactly("claude");
        assertThat(service.fieldValues(" ", "cl", 5)).isEmpty();
    }
}
