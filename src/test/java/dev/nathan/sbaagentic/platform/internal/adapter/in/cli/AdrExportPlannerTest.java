package dev.nathan.sbaagentic.platform.internal.adapter.in.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.nathan.sbaagentic.memory.MemoryRecallOperations;
import dev.nathan.sbaagentic.memory.RecallResult;
import dev.nathan.sbaagentic.memory.RecalledItem;
import dev.nathan.sbaagentic.recording.IngestionProperties;
import dev.nathan.sbaagentic.recording.internal.application.RedactionService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AdrExportPlannerTest {

    @TempDir
    Path tempDir;

    @Test
    void ordersDecisionsChronologicallyDetectsReferencedFilesAndWritesMarkdownWhenApplied() throws Exception {
        Path project = tempDir.resolve("project");
        Path srcDir = project.resolve("src/main");
        Files.createDirectories(srcDir);
        Files.writeString(srcDir.resolve("Storage.java"), "class Storage {}", StandardCharsets.UTF_8);
        Path outputDir = project.resolve("docs/adr");

        String marker = "ghp_" + "z".repeat(40);
        RecalledItem older = new RecalledItem(
                "evt-1",
                "sess-1",
                "decision",
                "claude",
                "client-1",
                project.toString(),
                Instant.parse("2026-09-01T10:00:00Z"),
                "Use SQLite WAL mode in src/main/Storage.java {\"token\": \"[REDACTED]\"} " + marker,
                "Keep {\"password\": \"" + marker + "\"} local setup single-file and fast.",
                List.of("External Postgres by default " + marker),
                0.9,
                List.of("Verify busy_timeout " + marker),
                null,
                null,
                null,
                null,
                "evt-2");
        RecalledItem newer = new RecalledItem(
                "evt-2",
                "sess-2",
                "decision",
                "codex",
                "client-2",
                project.toString(),
                Instant.parse("2026-10-01T12:00:00Z"),
                "Add IMMEDIATE transaction begin for SQLite writers",
                "Avoid SQLITE_BUSY upgrades after an initial read.",
                List.of("Retry loop in application code"),
                0.95,
                List.of(),
                null,
                null,
                null,
                "evt-1",
                null);

        MemoryRecallOperations recall = new MemoryRecallOperations() {
            @Override
            public RecallResult recall(String scope, int withinHours, List<String> kinds, Integer limit) {
                return new RecallResult(scope, withinHours, kinds, 2, List.of(newer, older), "lexical", false);
            }

            @Override
            public RecallResult recall(
                    String scope,
                    String projectScope,
                    String query,
                    int withinHours,
                    List<String> kinds,
                    Integer limit,
                    boolean includeSuperseded) {
                return new RecallResult(projectScope, withinHours, kinds, 2, List.of(newer, older), "lexical", false);
            }
        };

        AdrExportPlanner planner = new AdrExportPlanner(recall, new RedactionService(new IngestionProperties()));

        var dryRun = planner.export(project, outputDir, 8760, true, false);
        assertThat(dryRun.mode()).isEqualTo("dry-run");
        assertThat(dryRun.applied()).isFalse();
        assertThat(dryRun.count()).isEqualTo(2);
        assertThat(Files.exists(outputDir)).isFalse();
        assertThat(dryRun.decisions().get(0).number()).isEqualTo(1);
        assertThat(dryRun.decisions().get(0).status()).isEqualTo("Superseded by evt-2");
        assertThat(dryRun.decisions().get(0).drift().referencedFiles()).containsExactly("src/main/Storage.java");
        assertThat(dryRun.decisions().get(1).number()).isEqualTo(2);
        assertThat(dryRun.decisions().get(1).status()).isEqualTo("Accepted");
        assertThat(dryRun.decisions().get(1).markdown()).contains("- **Supersedes:** `evt-1`");

        Path occupied = Files.createDirectories(project.resolve("existing"));
        Path existing = occupied.resolve(dryRun.decisions().get(1).filename());
        Files.writeString(existing, "Maintainer notes");
        org.junit.jupiter.api.Assertions.assertAll(
                () -> assertThat(dryRun.toString()).doesNotContain(marker),
                () -> assertThatThrownBy(() -> planner.export(project, occupied, 8760, true, true))
                        .isInstanceOf(java.io.IOException.class),
                () -> assertThat(Files.readString(existing)).isEqualTo("Maintainer notes"),
                () -> assertThat(occupied.resolve("DECISIONS.md")).doesNotExist());

        var applied = planner.export(project, outputDir, 8760, true, true);
        assertThat(applied.applied()).isTrue();
        assertThat(Files.readString(
                        outputDir.resolve(applied.decisions().getFirst().filename())))
                .contains("local setup single-file and fast.", "External Postgres by default", "Verify busy_timeout")
                .doesNotContain(marker);
        assertThat(Files.exists(outputDir.resolve("DECISIONS.md"))).isTrue();
        assertThat(Files.exists(outputDir.resolve(applied.decisions().get(0).filename())))
                .isTrue();
        assertThat(Files.exists(outputDir.resolve(applied.decisions().get(1).filename())))
                .isTrue();
        assertThat(Files.readString(outputDir.resolve("DECISIONS.md")))
                .contains("ADR-0001", "ADR-0002", "Superseded by evt-2", "Accepted");
    }

    private AdrExportPlanner planner(RecalledItem... decisions) {
        return plannerFor(tempDir, decisions);
    }

    private AdrExportPlanner plannerFor(Path folder, RecalledItem... decisions) {
        var recall = mock(MemoryRecallOperations.class);
        String project = folder.toAbsolutePath().normalize().toString();
        when(recall.recall(null, project, null, 8760, List.of("decision"), 50, true))
                .thenReturn(new RecallResult(
                        project, 8760, List.of("decision"), decisions.length, List.of(decisions), "lexical"));

        return new AdrExportPlanner(recall, new RedactionService(new IngestionProperties()));
    }

    private static RecalledItem decision(String id, String title) {
        return new RecalledItem(
                id,
                "session",
                "decision",
                "codex",
                "client",
                null,
                Instant.parse("2026-10-01T12:00:00Z"),
                title,
                "Keep the original rationale.",
                List.of(),
                null,
                List.of(),
                null,
                null,
                null);
    }

    @Test
    void previewListsOnlyChangedExportsWithoutWritingThem() throws Exception {
        Path out = tempDir.resolve("docs/adr");
        var export = planner(decision("a", "First"), decision("b", "Second"));
        export.export(tempDir, out, 8760, true, true);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        Path edited = out.resolve("0002-second.md");
        Path index = out.resolve("DECISIONS.md");
        Files.writeString(edited, "My note", java.nio.file.StandardOpenOption.APPEND);
        Files.writeString(index, "My table", java.nio.file.StandardOpenOption.APPEND);

        var preview = export.export(tempDir, out, 8760, true, false);
        assertThat(mapper.valueToTree(preview).path("wouldOverwrite"))
                .isEqualTo(mapper.valueToTree(List.of("0002-second.md", "DECISIONS.md")));
        assertThat(Files.readString(edited)).endsWith("My note");
        assertThat(Files.readString(index)).endsWith("My table");
        export.export(tempDir, out, 8760, true, true);
        assertThat(mapper.valueToTree(export.export(tempDir, out, 8760, true, false))
                        .required("wouldOverwrite").isEmpty()).isTrue();
    }

    @Test
    void refreshesReleaseOutputAndOverwritesEditsInsideRecognizedFiles() throws Exception {
        Path out = Files.createDirectories(tempDir.resolve("docs/adr"));
        Path file = out.resolve("0001-first.md");
        Files.writeString(file, """
            # ADR-0001: First

            - **Status:** Accepted
            - **Date:** 2026-10-01 (`2026-10-01T12:00:00Z`)
            - **Source:** `codex` · session `session` · event `previous`
            - **Git Drift:** 3 commit(s) since capture

            ## Decision

            First

            Handwritten addition.
            """);
        Path index = out.resolve("DECISIONS.md");
        Files.writeString(index, """
            # Architecture Decision Records

            Exported from Black Box for `%s`.

            Hand-edited table.
            """.formatted(tempDir));
        var export = planner(decision("a", "First"), decision("b", "Second"));

        var refreshed = export.export(tempDir, out, 8760, true, true);

        assertThat(Files.readString(file))
                .isEqualTo(refreshed.decisions().getFirst().markdown())
                .contains("event `a`")
                .doesNotContain("Handwritten addition.");
        assertThat(Files.readString(index)).isEqualTo(refreshed.indexMarkdown()).contains("0002-second.md");
        assertThat(export.export(tempDir, out, 8760, true, true)).isEqualTo(refreshed);
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void refreshPreservesThePermissionsOfBothFiles() throws Exception {
        Path out = tempDir.resolve("docs/adr");
        var export = planner(decision("a", "First"));
        export.export(tempDir, out, 8760, true, true);
        Path file = out.resolve("0001-first.md");
        Path index = out.resolve("DECISIONS.md");
        Files.writeString(file, Files.readString(file) + "Edits\n");
        Files.writeString(index, Files.readString(index) + "Edits\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        Files.setPosixFilePermissions(index, PosixFilePermissions.fromString("rw-rw-r--"));

        export.export(tempDir, out, 8760, true, true);

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
                .isEqualTo("rw-r--r--");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(index)))
                .isEqualTo("rw-rw-r--");
        assertThat(Files.readString(file)).doesNotContain("Edits");
        assertThat(Files.readString(index)).doesNotContain("Edits");
    }

    @Test
    void refreshesAfterAStaleFileListedInThePreviewWasDeleted() throws Exception {
        Path out = tempDir.resolve("docs/adr");
        planner(decision("a", "First")).export(tempDir, out, 8760, true, true);
        var refresh = planner(decision("a", "Renamed"));

        assertThat(refresh.export(tempDir, out, 8760, true, false).staleFiles()).containsExactly("0001-first.md");
        Files.delete(out.resolve("0001-first.md"));
        refresh.export(tempDir, out, 8760, true, true);

        assertThat(Files.readString(out.resolve("DECISIONS.md")))
                .contains("0001-renamed.md")
                .doesNotContain("0001-first.md");
        assertThat(out.resolve("0001-first.md")).doesNotExist();
        assertThat(out.resolve("0001-renamed.md")).isRegularFile();
    }

    @Test
    void reportsRenumberedAndRetitledFilesInPreviewAndOnDiskWithoutDeletingThem() throws Exception {
        Path out = tempDir.resolve("docs/adr");
        var first = decision("a", "First");
        var second = decision("b", "Second");
        planner(first, second).export(tempDir, out, 8760, true, true);
        Path oldFirst = out.resolve("0001-first.md");
        Path oldSecond = out.resolve("0002-second.md");
        String firstText = Files.readString(oldFirst);
        String secondText = Files.readString(oldSecond);
        Files.writeString(out.resolve("0003-notes.md"), "A human note.");
        var refresh = planner(decision("a", "Renamed"), decision("aa", "Inserted"), second);

        var preview = refresh.export(tempDir, out, 8760, true, false);
        assertThat(preview.staleFiles()).containsExactly("0001-first.md", "0002-second.md");
        assertThat(out.resolve("0001-renamed.md")).doesNotExist();

        var applied = refresh.export(tempDir, out, 8760, true, true);
        assertThat(applied.staleFiles()).containsExactly("0001-first.md", "0002-second.md");
        assertThat(Files.readString(oldFirst)).isEqualTo(firstText);
        assertThat(Files.readString(oldSecond)).isEqualTo(secondText);
        assertThat(Files.readString(out.resolve("DECISIONS.md"))).contains("0001-renamed.md", "0003-second.md");
    }

    @Test
    void leavesAHandwrittenDecisionQuotingASourceInItsBodyAlone() throws Exception {
        Path out = Files.createDirectories(tempDir.resolve("docs/adr"));
        Path file = out.resolve("0001-first.md");
        String note = """
                # ADR-0001: First

                ## Decision

                Example from another record:

                - **Source:** `codex` · event `example`
                """;
        Files.writeString(file, note);
        var export = planner(decision("a", "First"));

        assertThatThrownBy(() -> export.export(tempDir, out, 8760, true, true))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("0001-first.md");
        assertThat(Files.readString(file)).isEqualTo(note);
        assertThat(out.resolve("DECISIONS.md")).doesNotExist();
    }

    @Test
    void masksACredentialLeftOnlyInTheOldFilename() throws Exception {
        Path out = Files.createDirectories(tempDir.resolve("docs/adr"));
        String marker = "sk-" + "a".repeat(24);
        Path file = out.resolve("0001-use-" + marker + ".md");
        Files.writeString(file, "# ADR-0001: Clean title\n\n- **Source:** `codex` · event `a`\n\n## Decision\n");
        var export = planner(decision("a", "New title"));

        var preview = export.export(tempDir, out, 8760, true, false);

        assertThat(preview.staleFiles()).containsExactly("0001-[REDACTED].md");
        assertThat(preview.toString()).doesNotContain(marker);
        assertThat(file).isRegularFile();
    }

    @Test
    void reportsAnOldCredentialBearingNameByNumberOnly() throws Exception {
        String marker = "ghp_" + "z".repeat(40);
        Path out = tempDir.resolve("docs/adr");
        planner(decision("a", "First")).export(tempDir, out, 8760, true, true);
        Path first = out.resolve("0001-first.md");
        String title = "First " + marker;
        Path old = out.resolve("0001-first-ghp-" + "z".repeat(40) + ".md");
        Files.writeString(old, Files.readString(first).replace("First", title));
        var export = planner(decision("a", title));

        var preview = export.export(tempDir, out, 8760, true, false);

        assertThat(preview.staleFiles()).contains("0001-[REDACTED].md");
        assertThat(preview.toString()).doesNotContain("z".repeat(40));
        assertThat(Files.readString(old)).contains(title);
    }

    @Test
    void exportsThroughASymbolicLinkToTheProject() throws Exception {
        Path project = Files.createDirectory(tempDir.resolve("project"));
        Path link = Files.createSymbolicLink(tempDir.resolve("linked-project"), project);
        var export = plannerFor(link, decision("a", "First"));

        export.export(link, link.resolve("docs/adr"), 8760, true, true);

        Path out = project.resolve("docs/adr");
        assertThat(Files.readString(out.resolve("0001-first.md"))).contains("# ADR-0001: First");
        assertThat(Files.readString(out.resolve("DECISIONS.md"))).contains("0001-first.md");
    }

    @Test
    void doesNotFollowALinkToAnOutputFolder() throws Exception {
        Path elsewhere = Files.createDirectory(tempDir.resolve("elsewhere"));
        Path docs = Files.createDirectory(tempDir.resolve("docs"));
        Path out = Files.createSymbolicLink(docs.resolve("adr"), elsewhere);
        var export = planner(decision("a", "First"));

        assertThatThrownBy(() -> export.export(tempDir, out, 8760, true, true))
                .isInstanceOf(IOException.class)
                .hasMessageContaining(out.toString());
        assertThat(elsewhere.resolve("DECISIONS.md")).doesNotExist();
        assertThat(elsewhere.resolve("0001-first.md")).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"human", "directory", "symlink", "dangling symlink", "wrong number", "missing event", "index"})
    void stopsBeforeWritingTheIndexOrAnyDecisionWhenOneTargetIsUnsafe(String conflict) throws Exception {
        Path out = tempDir.resolve("docs/adr");
        var one = decision("a", "First");
        var two = decision("b", "Second");
        planner(one, two).export(tempDir, out, 8760, true, true);
        Path first = out.resolve("0001-first.md");
        Path last = out.resolve("0002-second.md");
        Path index = out.resolve("DECISIONS.md");
        Path outside = tempDir.resolve("outside");
        Path target = conflict.equals("index") ? index : last;
        String original = Files.readString(last);
        Files.delete(target);
        switch (conflict) {
            case "directory" -> Files.createDirectory(last);
            case "symlink", "dangling symlink" -> {
                if (conflict.equals("symlink")) {
                    Files.writeString(outside, original);
                }
                Files.createSymbolicLink(last, outside);
            }
            case "wrong number" -> Files.writeString(last, original.replace("# ADR-0002:", "# ADR-0001:"));
            case "missing event" -> Files.writeString(last, original.replace(" · event `b`", ""));
            case "index" -> Files.writeString(index, "# Architecture Decision Records\n\nMy notes\n");
            default -> Files.writeString(last, "A maintainer's notes.");
        }
        String savedFirst = Files.readString(first) + "Do not overwrite.\n";
        Files.writeString(first, savedFirst);
        String savedIndex = Files.readString(index);
        String savedLast = Files.isRegularFile(last, LinkOption.NOFOLLOW_LINKS) ? Files.readString(last) : null;
        var export = planner(one, two, decision("c", "Third"));

        assertThatThrownBy(() -> export.export(tempDir, out, 8760, true, true))
                .isInstanceOf(IOException.class)
                .hasMessageContaining(target.getFileName().toString());
        assertThat(Files.readString(index)).isEqualTo(savedIndex);
        assertThat(Files.readString(first)).isEqualTo(savedFirst);
        assertThat(out.resolve("0003-third.md")).doesNotExist();
        if (savedLast != null) {
            assertThat(Files.readString(last)).isEqualTo(savedLast);
        } else if (conflict.equals("directory")) {
            try (var entries = Files.list(last)) {
                assertThat(entries.toList()).isEmpty();
            }
        } else {
            assertThat(Files.readSymbolicLink(last)).isEqualTo(outside);
            if (conflict.equals("symlink")) {
                assertThat(Files.readString(outside)).isEqualTo(original);
            } else {
                assertThat(outside).doesNotExist();
            }
        }
    }
}
