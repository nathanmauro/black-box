package dev.nathan.sbaagentic.recording.internal.adapter.out.file;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.internal.application.ToolOutputRetentionSettings;
import dev.nathan.sbaagentic.recording.internal.application.port.ToolTranscriptReader;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputPointer;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim;
import dev.nathan.sbaagentic.recording.internal.domain.TranscriptEvidence;
import dev.nathan.sbaagentic.recording.internal.domain.TranscriptEvidence.Status;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Reads Claude, Codex and Antigravity transcripts for tool evidence. A Claude transcript's
 * session folder (subagents, workflow agents, spilled tool results) counts as part of it, and a
 * Codex rollout compressed to {@code .jsonl.zst} is read through the {@code zstd} command, and one
 * moved to {@code archived_sessions} is found there by name. Every file must resolve, after
 * symlinks, under a configured transcript root.
 */
@Component
public class ToolTranscriptFiles implements ToolTranscriptReader {

    /** Tool ids as Claude, Codex and Antigravity write them. */
    private static final Pattern TOOL_ID = Pattern.compile("toolu_[A-Za-z0-9_]+|exec-[0-9a-f-]{36}|call_[A-Za-z0-9_]+");

    private static final Pattern STEP_INDEX = Pattern.compile("\"step_index\"\\s*:\\s*\"?(\\d+)");
    private static final String PERSISTED = "Full output saved to: ";
    private static final long MAX_PERSISTED_BYTES = 256L * 1024 * 1024;
    private static final int MAX_NESTED_DEPTH = 4;
    private static final long ZSTD_EXIT_WAIT_SECONDS = 30;

    private final List<Path> roots;
    private final String zstdCommand;
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    public ToolTranscriptFiles(ToolOutputRetentionSettings settings) {
        this(settings.transcriptRoots(), settings.zstdCommand());
    }

    public ToolTranscriptFiles(List<String> roots, String zstdCommand) {
        this.roots = resolvedRoots(roots);
        this.zstdCommand = zstdCommand == null || zstdCommand.isBlank() ? "zstd" : zstdCommand;
    }

    @Override
    public Map<ToolOutputPointer, TranscriptEvidence> read(Collection<ToolOutputPointer> pointers) {
        Map<String, List<ToolOutputPointer>> byPath = new LinkedHashMap<>();
        for (ToolOutputPointer pointer : pointers) {
            if (pointer != null && pointer.transcriptPath() != null) {
                byPath.computeIfAbsent(pointer.transcriptPath(), path -> new ArrayList<>())
                        .add(pointer);
            }
        }
        Map<ToolOutputPointer, TranscriptEvidence> evidence = new HashMap<>();
        for (var group : byPath.entrySet()) {
            readTranscript(group.getKey(), group.getValue(), evidence);
        }

        return evidence;
    }

    private void readTranscript(
            String transcript, List<ToolOutputPointer> pointers, Map<ToolOutputPointer, TranscriptEvidence> out) {
        Located located = locate(transcript);
        if (located.status() != null) {
            pointers.forEach(pointer -> out.put(pointer, TranscriptEvidence.of(located.status())));

            return;
        }
        Wanted wanted = new Wanted(pointers);
        try {
            scan(located.file(), located.compressed(), wanted, located.folder());
            if (located.folder() != null) {
                for (Path child : folderTranscripts(located.folder())) {
                    try {
                        scan(child, false, wanted, located.folder());
                    } catch (NoSuchFileException vanished) {
                        // A live session can remove a subagent file mid-scan; the rest still counts.
                    }
                }
            }
        } catch (ZstdUnavailable missing) {
            pointers.forEach(pointer -> out.put(pointer, TranscriptEvidence.of(Status.ZSTD_UNAVAILABLE)));

            return;
        } catch (IOException | RuntimeException unreadable) {
            pointers.forEach(pointer -> out.put(pointer, TranscriptEvidence.of(Status.UNREADABLE)));

            return;
        }
        for (ToolOutputPointer pointer : pointers) {
            Set<String> strings = wanted.stringsFor(pointer);
            out.put(
                    pointer,
                    strings == null
                            ? TranscriptEvidence.of(Status.ID_NOT_FOUND)
                            : TranscriptEvidence.found(List.copyOf(strings)));
        }
    }

    /** The transcript file (or its {@code .zst}), its session folder, or why it is unusable. */
    private record Located(Path file, boolean compressed, Path folder, Status status) {

        static Located failed(Status status) {
            return new Located(null, false, null, status);
        }
    }

    private Located locate(String transcript) {
        Path given;
        try {
            given = Path.of(transcript);
        } catch (RuntimeException invalid) {
            return Located.failed(Status.MISSING_FILE);
        }
        if (!given.isAbsolute()) {
            return Located.failed(Status.OUTSIDE_ROOTS);
        }
        Path file = given;
        boolean compressed = false;
        if (!Files.isRegularFile(file)) {
            file = Path.of(transcript + ".zst");
            compressed = true;
        }
        Path real;
        if (Files.isRegularFile(file)) {
            real = confined(file);
            if (real == null) {
                return Located.failed(Status.OUTSIDE_ROOTS);
            }
        } else {
            Located archived = archivedRollout(given);
            if (archived == null) {
                return Located.failed(Status.MISSING_FILE);
            }

            return archived;
        }
        Path folder = null;
        String name = given.getFileName().toString();
        if (name.endsWith(".jsonl")) {
            Path candidate = given.resolveSibling(name.substring(0, name.length() - ".jsonl".length()));
            if (Files.isDirectory(candidate)) {
                folder = confined(candidate);
            }
        }

        return new Located(real, compressed, folder, null);
    }

    /**
     * Codex archiving moves {@code sessions/YYYY/MM/DD/rollout-*.jsonl} into the flat
     * {@code archived_sessions} folder, so a pointer recorded before the move looks there by file
     * name: beside the {@code sessions} ancestor, then directly under each transcript root. Only a
     * candidate that resolves under a root counts.
     */
    private Located archivedRollout(Path given) {
        String name = given.getFileName().toString();
        if (!name.startsWith("rollout-") || !name.endsWith(".jsonl")) {
            return null;
        }
        Set<Path> folders = new LinkedHashSet<>();
        for (Path ancestor = given.getParent(); ancestor != null; ancestor = ancestor.getParent()) {
            Path folderName = ancestor.getFileName();
            if (folderName != null && folderName.toString().equals("sessions")) {
                folders.add(ancestor.resolveSibling("archived_sessions"));
            }
        }
        folders.addAll(roots);
        for (Path folder : folders) {
            for (boolean compressed : new boolean[] {false, true}) {
                Path candidate = folder.resolve(compressed ? name + ".zst" : name);
                if (!Files.isRegularFile(candidate)) {
                    continue;
                }
                Path real = confined(candidate);
                if (real != null) {
                    return new Located(real, compressed, null, null);
                }
            }
        }

        return null;
    }

    /** The real path when it sits under a transcript root, else null. */
    private Path confined(Path path) {
        if (path == null) {
            return null;
        }
        try {
            Path real = path.toRealPath();
            for (Path root : roots) {
                if (real.startsWith(root)) {
                    return real;
                }
            }
        } catch (IOException | RuntimeException unresolved) {
            return null;
        }

        return null;
    }

    /** Every {@code .jsonl} under the session folder; entries that vanish during the walk are skipped. */
    private List<Path> folderTranscripts(Path folder) throws IOException {
        List<Path> found = new ArrayList<>();
        Files.walkFileTree(folder, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile() && file.getFileName().toString().endsWith(".jsonl")) {
                    found.add(file);
                }

                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) {
                return FileVisitResult.CONTINUE;
            }
        });
        found.sort(null);

        return found;
    }

    private void scan(Path file, boolean compressed, Wanted wanted, Path folder) throws IOException {
        if (!compressed) {
            // InputStreamReader replaces malformed UTF-8 instead of failing the whole transcript;
            // a damaged line can then only fail its own SHA-256 match.
            try (BufferedReader reader =
                    new BufferedReader(new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8))) {
                scanLines(reader, wanted, folder);
            }

            return;
        }
        Process process;
        try {
            process = new ProcessBuilder(zstdCommand, "-dcq", file.toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException missing) {
            throw new ZstdUnavailable();
        }
        // zstd closes its output a moment before it exits; killing it at end of stream instead of
        // waiting turned a good read into "could not decompress", depending on timing.
        boolean exited = false;
        try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            process.getOutputStream().close();
            scanLines(reader, wanted, folder);
            exited = process.waitFor(ZSTD_EXIT_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while decompressing", interrupted);
        } finally {
            if (!exited) {
                process.destroyForcibly();
            }
        }
        if (!exited || process.exitValue() != 0) {
            throw new IOException("zstd could not decompress " + file.getFileName());
        }
    }

    private void scanLines(BufferedReader reader, Wanted wanted, Path folder) throws IOException {
        for (String line; (line = reader.readLine()) != null; ) {
            List<Object> keys = wanted.keysIn(line);
            if (keys.isEmpty()) {
                continue;
            }
            Set<String> strings = new LinkedHashSet<>();
            JsonNode record;
            try {
                record = json.readTree(line);
            } catch (IOException malformed) {
                continue;
            }
            collect(record, strings, 0);
            addPersistedOutputs(strings, folder);
            for (Object key : keys) {
                wanted.add(key, strings);
            }
        }
    }

    private void collect(JsonNode node, Set<String> strings, int depth) {
        if (node.isTextual()) {
            String value = node.textValue();
            if (value.length() <= ToolOutputTrim.CLIP_OVER) {
                return;
            }
            strings.add(value);
            // Codex keeps call arguments as JSON inside a string; its values count once decoded.
            if (depth < MAX_NESTED_DEPTH && looksLikeJson(value)) {
                try {
                    collect(json.readTree(value), strings, depth + 1);
                } catch (IOException notJson) {
                    // Plain text that happens to start with a bracket.
                }
            }

            return;
        }
        for (JsonNode child : node) {
            collect(child, strings, depth);
        }
    }

    private static boolean looksLikeJson(String value) {
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (!Character.isWhitespace(current)) {
                return current == '{' || current == '[';
            }
        }

        return false;
    }

    /** Claude spills large results to the session's tool-results folder and keeps a preview. */
    private void addPersistedOutputs(Set<String> strings, Path folder) throws IOException {
        if (folder == null) {
            return;
        }
        List<String> found = new ArrayList<>();
        for (String value : strings) {
            int at = value.indexOf(PERSISTED);
            if (at < 0) {
                continue;
            }
            int start = at + PERSISTED.length();
            int end = value.indexOf('\n', start);
            String location = (end < 0 ? value.substring(start) : value.substring(start, end)).strip();
            Path spilled = confined(pathOrNull(location));
            if (spilled == null || !spilled.startsWith(folder.resolve("tool-results"))) {
                continue;
            }
            if (Files.size(spilled) <= MAX_PERSISTED_BYTES) {
                String content = new String(Files.readAllBytes(spilled), StandardCharsets.UTF_8);
                if (content.length() > ToolOutputTrim.CLIP_OVER) {
                    found.add(content);
                }
            }
        }
        strings.addAll(found);
    }

    private static Path pathOrNull(String location) {
        try {
            return location.isEmpty() ? null : Path.of(location);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static List<Path> resolvedRoots(List<String> configured) {
        List<Path> resolved = new ArrayList<>();
        for (String root : configured == null ? List.<String>of() : configured) {
            if (root == null || root.isBlank()) {
                continue;
            }
            Path path = Path.of(root).toAbsolutePath().normalize();
            try {
                resolved.add(Files.exists(path) ? path.toRealPath() : path);
            } catch (IOException unresolved) {
                resolved.add(path);
            }
        }

        return List.copyOf(resolved);
    }

    /** The tool ids and steps one transcript scan looks for, and what it found for each. */
    private static final class Wanted {
        private final Set<String> ids = new HashSet<>();
        private final List<String> unusualIds = new ArrayList<>();
        private final Set<Integer> steps = new HashSet<>();
        private final Map<Object, Set<String>> found = new HashMap<>();

        Wanted(List<ToolOutputPointer> pointers) {
            for (ToolOutputPointer pointer : pointers) {
                if (pointer.matchesByStep()) {
                    steps.add(pointer.stepIdx());
                } else if (pointer.toolUseId() != null) {
                    ids.add(pointer.toolUseId());
                    if (!TOOL_ID.matcher(pointer.toolUseId()).matches()) {
                        unusualIds.add(pointer.toolUseId());
                    }
                }
            }
        }

        List<Object> keysIn(String line) {
            List<Object> keys = new ArrayList<>();
            if (!ids.isEmpty()) {
                Matcher matcher = TOOL_ID.matcher(line);
                while (matcher.find()) {
                    String id = matcher.group();
                    if (ids.contains(id) && !keys.contains(id)) {
                        keys.add(id);
                    }
                }
                for (String id : unusualIds) {
                    if (line.contains(id) && !keys.contains(id)) {
                        keys.add(id);
                    }
                }
            }
            if (!steps.isEmpty()) {
                Matcher matcher = STEP_INDEX.matcher(line);
                if (matcher.find()) {
                    Integer step = Integer.valueOf(matcher.group(1));
                    if (steps.contains(step)) {
                        keys.add(step);
                    }
                }
            }

            return keys;
        }

        void add(Object key, Set<String> strings) {
            found.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).addAll(strings);
        }

        Set<String> stringsFor(ToolOutputPointer pointer) {
            if (pointer.matchesByStep()) {
                return found.get(pointer.stepIdx());
            }

            return pointer.toolUseId() == null ? null : found.get(pointer.toolUseId());
        }
    }

    private static final class ZstdUnavailable extends RuntimeException {
        ZstdUnavailable() {
            super("zstd is not installed", null, false, false);
        }
    }
}
