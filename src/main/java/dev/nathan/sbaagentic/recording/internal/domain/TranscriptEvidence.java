package dev.nathan.sbaagentic.recording.internal.domain;

import java.util.List;

/**
 * The decoded strings of the transcript records that mention one tool call. Only strings long
 * enough to contain a clippable value are kept: a shorter string can never prove a long one.
 */
public record TranscriptEvidence(Status status, List<String> strings) {

    public enum Status {
        FOUND,
        NO_POINTER,
        MISSING_FILE,
        OUTSIDE_ROOTS,
        ID_NOT_FOUND,
        UNREADABLE,
        ZSTD_UNAVAILABLE
    }

    public TranscriptEvidence {
        strings = strings == null ? List.of() : List.copyOf(strings);
    }

    public static TranscriptEvidence of(Status status) {
        return new TranscriptEvidence(status, List.of());
    }

    public static TranscriptEvidence found(List<String> strings) {
        return new TranscriptEvidence(Status.FOUND, strings);
    }

    public boolean found() {
        return status == Status.FOUND;
    }

    /** Whether {@code value} appears verbatim inside one decoded transcript string. */
    public boolean contains(String value) {
        for (String candidate : strings) {
            if (candidate.length() >= value.length() && candidate.contains(value)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Finds the original of a clipped value: a substring of {@code length} chars that starts with
     * {@code head}, ends with {@code tail} and hashes to {@code sha256}. Null when none does.
     */
    public String locate(String head, String tail, int length, String sha256) {
        for (String candidate : strings) {
            int from = candidate.indexOf(head);
            while (from >= 0 && from + length <= candidate.length()) {
                int end = from + length;
                if (candidate.startsWith(tail, end - tail.length())) {
                    String original = candidate.substring(from, end);
                    if (Sha256.hex(original).equals(sha256)) {
                        return original;
                    }
                }
                from = candidate.indexOf(head, from + 1);
            }
        }

        return null;
    }

    /** As {@link #locate} for a value known only by its last chars, its length and its hash. */
    public String locateSuffix(String tail, int length, String sha256) {
        for (String candidate : strings) {
            int at = candidate.indexOf(tail);
            while (at >= 0) {
                int end = at + tail.length();
                int start = end - length;
                if (start >= 0) {
                    String original = candidate.substring(start, end);
                    if (Sha256.hex(original).equals(sha256)) {
                        return original;
                    }
                }
                at = candidate.indexOf(tail, at + 1);
            }
        }

        return null;
    }

    /** The length of the longest prefix of {@code value} that appears in one transcript string. */
    public int longestPrefix(String value) {
        return longestPiece(value, true);
    }

    /** The length of the longest suffix of {@code value} that appears in one transcript string. */
    public int longestSuffix(String value) {
        return longestPiece(value, false);
    }

    /** Containment is monotonic in the piece length, so a binary search finds the longest. */
    private int longestPiece(String value, boolean prefix) {
        int found = 0;
        int high = value.length();
        while (found < high) {
            int middle = (found + high + 1) >>> 1;
            String piece = prefix ? value.substring(0, middle) : value.substring(value.length() - middle);
            if (contains(piece)) {
                found = middle;
            } else {
                high = middle - 1;
            }
        }

        return found;
    }
}
