package dev.nathan.sbaagentic.project.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.nathan.sbaagentic.project.ProjectAlias;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectAliasStore;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProjectAliasCacheTest {
    @Test
    void readsReuseOneGraphIncludingReverseChainsAndIsolateLegacyCycles() {
        ProjectAliasStore store = mock(ProjectAliasStore.class);
        when(store.findAll())
                .thenReturn(List.of(
                        alias("/leaf", "/branch"),
                        alias("/branch", "/root"),
                        alias("/loop1", "/loop2"),
                        alias("/loop2", "/loop1"),
                        alias("/depends", "/loop1")));
        ProjectAliasService service = new ProjectAliasService(store, "");

        assertThat(service.resolve("/leaf/")).isEqualTo("/root");
        assertThat(service.projectScopesFor("/branch")).hasSize(3);
        assertThat(service.scopesFor("/root")).containsExactly("/root", "/leaf", "/branch");
        assertThat(service.resolve("/unmapped")).isEqualTo("/unmapped");
        assertThatThrownBy(() -> service.resolve("/depends")).isInstanceOf(IllegalStateException.class);
        verify(store).findAll();
    }

    private static ProjectAlias alias(String path, String owner) {

        return new ProjectAlias(path, path, owner, "manual", Instant.EPOCH);
    }
}
