package dev.nathan.sbaagentic.memory.internal.application;

import java.util.List;
import java.util.stream.Collectors;

/** A new open thread needs space in its project; existing threads stay available for review. */
public class OpenTentacleLimit extends RuntimeException {
    public static final int MAX_OPEN = 7;

    public record Existing(String key, String id, String projectScope) {}

    private final List<Existing> oldest;

    public OpenTentacleLimit(List<Existing> oldest) {
        super("This project already has seven or more open tentacles. Refresh an existing key or "
                + "clear a finished thread before adding another. The three oldest open keys are "
                + oldest.stream()
                        .map(row -> row.key() + " (" + row.projectScope() + ")")
                        .collect(Collectors.joining(", "))
                + ".");
        this.oldest = List.copyOf(oldest);
    }

    public List<Existing> oldest() {

        return oldest;
    }
}
