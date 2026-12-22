package dev.nathan.sbaagentic.recording.internal.application;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * How alike two wordings are, from 0 to 1: Python's {@code difflib.SequenceMatcher.ratio()} over
 * lower-cased text, reproduced here so a replay agrees with the script that measured it first.
 */
final class WordingSimilarity {

    /** From this length on, difflib ignores characters that make up more than one percent. */
    private static final int POPULARITY_LENGTH = 200;

    private final int[] first;
    private final int[] second;
    private final Map<Integer, List<Integer>> positions = new HashMap<>();

    private WordingSimilarity(String first, String second) {
        this.first = codePoints(first);
        this.second = codePoints(second);
        for (int i = 0; i < this.second.length; i++) {
            positions.computeIfAbsent(this.second[i], key -> new ArrayList<>()).add(i);
        }
        if (this.second.length >= POPULARITY_LENGTH) {
            int most = this.second.length / 100 + 1;
            positions.values().removeIf(where -> where.size() > most);
        }
    }

    static double ratio(String first, String second) {
        WordingSimilarity pair = new WordingSimilarity(first, second);
        int length = pair.first.length + pair.second.length;

        return length == 0 ? 1.0 : 2.0 * pair.matching() / length;
    }

    /** Whether {@link #ratio} reaches {@code least}, skipping pairs whose lengths rule it out. */
    static boolean atLeast(String first, String second, double least) {
        int shorter = Math.min(first.length(), second.length());
        int length = first.length() + second.length();

        return 2.0 * shorter >= least * length && ratio(first, second) >= least;
    }

    private int matching() {
        int total = 0;
        Deque<int[]> ranges = new ArrayDeque<>();
        ranges.push(new int[] {0, first.length, 0, second.length});
        while (!ranges.isEmpty()) {
            int[] range = ranges.pop();
            int[] block = longest(range[0], range[1], range[2], range[3]);
            int size = block[2];
            if (size == 0) {
                continue;
            }
            total += size;
            if (range[0] < block[0] && range[2] < block[1]) {
                ranges.push(new int[] {range[0], block[0], range[2], block[1]});
            }
            if (block[0] + size < range[1] && block[1] + size < range[3]) {
                ranges.push(new int[] {block[0] + size, range[1], block[1] + size, range[3]});
            }
        }

        return total;
    }

    /** The longest run both texts share inside these bounds: where it starts in each, and its size. */
    private int[] longest(int firstFrom, int firstTo, int secondFrom, int secondTo) {
        int bestFirst = firstFrom;
        int bestSecond = secondFrom;
        int bestSize = 0;
        Map<Integer, Integer> endingHere = new HashMap<>();
        for (int i = firstFrom; i < firstTo; i++) {
            Map<Integer, Integer> next = new HashMap<>();
            for (int j : positions.getOrDefault(first[i], List.of())) {
                if (j < secondFrom) {
                    continue;
                }
                if (j >= secondTo) {
                    break;
                }
                int size = endingHere.getOrDefault(j - 1, 0) + 1;
                next.put(j, size);
                if (size > bestSize) {
                    bestFirst = i - size + 1;
                    bestSecond = j - size + 1;
                    bestSize = size;
                }
            }
            endingHere = next;
        }

        while (bestFirst > firstFrom && bestSecond > secondFrom && first[bestFirst - 1] == second[bestSecond - 1]) {
            bestFirst--;
            bestSecond--;
            bestSize++;
        }
        while (bestFirst + bestSize < firstTo
                && bestSecond + bestSize < secondTo
                && first[bestFirst + bestSize] == second[bestSecond + bestSize]) {
            bestSize++;
        }

        return new int[] {bestFirst, bestSecond, bestSize};
    }

    private static int[] codePoints(String text) {
        return text.toLowerCase(Locale.ROOT).codePoints().toArray();
    }
}
