package dev.nathan.sbaagentic.project.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.nathan.sbaagentic.project.ProjectAlias;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectAliasStore;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.EventRecorded;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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

    @Test
    void aGraphReadAcrossACommitCannotBePublishedAtTheOlderRevision() {
        ProjectAliasStore store = mock(ProjectAliasStore.class);
        AtomicLong visibleRevision = new AtomicLong(1);
        when(store.revision()).thenAnswer(call -> visibleRevision.get());
        when(store.findAll())
                .thenAnswer(call -> {
                    visibleRevision.set(2);

                    return List.of(alias("/leaf", "/new-root"));
                })
                .thenReturn(List.of());
        ProjectAliasService service = new ProjectAliasService(store, "");

        assertThat(service.resolve("/leaf")).isEqualTo("/new-root");
        // Another connection already has a read snapshot at revision 1.
        visibleRevision.set(1);
        assertThat(service.resolve("/leaf")).isEqualTo("/leaf");
    }

    @Test
    void aRepeatedSessionAndCwdDoNotReadTheAliasTable(@TempDir Path cwd) {
        ProjectAliasStore store = mock(ProjectAliasStore.class);
        ProjectAliasService service = new ProjectAliasService(store, "");
        EventRecorded event = recorded("session", cwd);
        service.discoverRecordedProject(event);
        clearInvocations(store);
        service.discoverRecordedProject(event);
        verifyNoInteractions(store);
    }

    @Test
    void aSessionPinFollowsChangesToItsCwd(@TempDir Path cwd) {
        ProjectAliasStore store = mock(ProjectAliasStore.class);
        ProjectAliasService service = new ProjectAliasService(store, "");
        service.discoverRecordedProject(recorded("session", cwd));
        clearInvocations(store);

        Path other = cwd.resolve("other");
        service.discoverRecordedProject(recorded("session", other));
        verify(store).findByAliasKey(other.toString());
    }

    @Test
    void startingAnEmptyDatabaseDoesNotReadOrPinAnEmptyAliasGraph() {
        ProjectAliasStore store = mock(ProjectAliasStore.class);
        ProjectAliasService service = new ProjectAliasService(store, "");
        service.discoverVerifiedAliases();
        verify(store, never()).findAll();
        verify(store, never()).revision();
    }

    private static EventRecorded recorded(String id, Path cwd) {
        var session =
                new AgentSession(id, "cli", id, null, cwd.toString(), null, Instant.EPOCH, Instant.EPOCH, 1, null);

        return new EventRecorded(session, null);
    }

    private static ProjectAlias alias(String path, String owner) {

        return new ProjectAlias(path, path, owner, "manual", Instant.EPOCH);
    }
}
