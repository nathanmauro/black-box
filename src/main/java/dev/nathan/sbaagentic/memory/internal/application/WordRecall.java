package dev.nathan.sbaagentic.memory.internal.application;

import dev.nathan.sbaagentic.memory.internal.application.port.RankedRecallReader.RecallText;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the notes that answer a question by its words, for recall with no model running.
 *
 * <p>A note passes when it holds every identifier in the question, at least two of its terms (one if
 * that is all there is), and {@link #MIN_WEIGHT_SHARE} of the terms' total rarity weight. A term no
 * note contains keeps the largest weight, so a question about something never recorded finds nothing
 * instead of whatever shares its common words. Passing notes are ordered by BM25, newest first on a
 * tie.
 */
final class WordRecall {

    /** Chosen on a question set kept apart from the final one; see "Word matching" in docs/recall-benchmark.md. */
    private static final double MIN_WEIGHT_SHARE = 0.4;

    private static final int MIN_MATCHED_TERMS = 2;
    private static final int MAX_TERMS = 16;

    /** Below this many notes, "in every note" says little about how common a word is. */
    static final int MIN_BACKGROUND = 30;

    private static final double K1 = 1.2;
    private static final double B = 0.3;

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Pattern EDGE_PUNCTUATION = Pattern.compile("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$");
    private static final Pattern PLAIN_WORD = Pattern.compile("\\p{L}?\\p{Ll}+");

    /** A digit, an inner capital, or a joining mark other than a hyphen or an apostrophe. */
    private static final Pattern IDENTIFIER =
            Pattern.compile("\\p{N}|\\p{Ll}\\p{Lu}|[\\p{L}\\p{N}][._/:#\\\\]+[\\p{L}\\p{N}]");

    private static final Set<String> QUESTION_WORDS = Set.of(("a about after all also am an and any are as at be been "
                    + "before but by can could couldn did didn do does doesn doing don done for from get gets got had "
                    + "has hasn have haven how i if in into is isn it its just ll me my no not now of off on or our "
                    + "out over re should shouldn so some than that the their them then there these they this those "
                    + "to too up us ve was wasn we were what when where which while who why will with won would "
                    + "wouldn you your")
            .split(" "));

    /** Verbs that ask for a decision rather than name its subject. */
    private static final Set<String> DECISION_WORDS = Set.of(("agree agreed choice choose chose chosen decide decided "
                    + "decides decision decisions go going happen happened happens opt opted pick picked picks settle "
                    + "settled use used using went")
            .split(" "));

    private final List<String> words;
    private final List<String> identifiers;

    private WordRecall(List<String> words, List<String> identifiers) {
        this.words = words;
        this.identifiers = identifiers;
    }

    /** The question's terms; empty for an id, path or symbol, which only ever match literally. */
    static WordRecall of(String query) {
        if (query == null || isLocator(query.strip())) {
            return new WordRecall(List.of(), List.of());
        }
        Set<String> words = new LinkedHashSet<>();
        Set<String> identifiers = new LinkedHashSet<>();
        for (String raw : query.strip().split("\\s+")) {
            String token = EDGE_PUNCTUATION.matcher(raw).replaceAll("");
            if (IDENTIFIER.matcher(token).find()) {
                identifiers.add(token.toLowerCase(Locale.ROOT));
                continue;
            }
            for (String word : tokens(token)) {
                if (word.length() > 1 && !QUESTION_WORDS.contains(word) && !DECISION_WORDS.contains(word)) {
                    words.add(stem(word));
                }
            }
        }

        return new WordRecall(
                words.stream().limit(MAX_TERMS).toList(),
                identifiers.stream().limit(MAX_TERMS).toList());
    }

    private static boolean isLocator(String query) {
        if (query.startsWith("/") || query.startsWith("~") || query.startsWith("./") || query.startsWith("../")) {
            return true;
        }

        return !query.contains(" ")
                && !PLAIN_WORD
                        .matcher(EDGE_PUNCTUATION.matcher(query).replaceAll(""))
                        .matches();
    }

    boolean isEmpty() {
        return words.isEmpty() && identifiers.isEmpty();
    }

    /**
     * Only term counts and lengths are needed after each row. All notes contribute to rarity,
     * even those outside the window or otherwise excluded from the results.
     */
    final class Ranking {
        private final Set<String> eligible;
        private final int[] notesWithTerm = new int[words.size() + identifiers.size()];
        private final Map<String, Integer> positions = new HashMap<>();
        private final List<Note> candidates = new ArrayList<>();
        private long totalLength;
        private int size;

        Ranking(Set<String> eligible) {
            this.eligible = eligible;
            for (int i = 0; i < words.size(); i++) {
                positions.put(words.get(i), i);
            }
        }

        void add(RecallText source) {
            Note note = read(source, positions);
            totalLength += note.length();
            size++;
            boolean matched = false;
            for (int term = 0; term < notesWithTerm.length; term++) {
                if (note.counts()[term] > 0) {
                    notesWithTerm[term]++;
                    matched = true;
                }
            }
            if (matched && eligible.contains(source.id())) {
                candidates.add(note);
            }
        }

        int size() {
            return size;
        }

        List<String> results(int limit) {
            double[] weights = weights(notesWithTerm, size);
            double averageLength = Math.max(1.0, (double) totalLength / Math.max(1, size));

            return candidates.stream()
                    .filter(note -> passes(note, weights))
                    .map(note -> new Ranked(note.id(), bm25(note, weights, averageLength)))
                    .sorted(Comparator.comparingDouble(Ranked::score).reversed())
                    .limit(limit)
                    .map(Ranked::id)
                    .toList();
        }
    }

    private Note read(RecallText source, Map<String, Integer> positions) {
        String text = source.text() == null ? "" : source.text().toLowerCase(Locale.ROOT);
        int[] counts = new int[words.size() + identifiers.size()];
        int length = 0;
        Matcher matcher = WORD.matcher(text);
        while (matcher.find()) {
            length++;
            Integer position = positions.get(stem(matcher.group()));
            if (position != null) {
                counts[position]++;
            }
        }
        for (int i = 0; i < identifiers.size(); i++) {
            counts[words.size() + i] = occurrences(text, identifiers.get(i));
        }

        return new Note(source.id(), counts, length);
    }

    /** Literal occurrences, except that a number never matches inside a longer number. */
    private static int occurrences(String text, String identifier) {
        int count = 0;
        for (int at = text.indexOf(identifier); at >= 0; at = text.indexOf(identifier, at + 1)) {
            int end = at + identifier.length();
            boolean splitsStart = Character.isDigit(identifier.charAt(0)) && at > 0 && digitAt(text, at - 1);
            boolean splitsEnd = digitAt(text, end - 1) && end < text.length() && digitAt(text, end);
            if (!splitsStart && !splitsEnd) {
                count++;
            }
        }

        return count;
    }

    private static boolean digitAt(String text, int index) {
        return Character.isDigit(text.charAt(index));
    }

    private static double[] weights(int[] notesWithTerm, int notes) {
        int background = Math.max(MIN_BACKGROUND, notes);
        double[] weights = new double[notesWithTerm.length];
        for (int term = 0; term < weights.length; term++) {
            int found = notesWithTerm[term];
            weights[term] = Math.log(1.0 + (background - found + 0.5) / (found + 0.5));
        }

        return weights;
    }

    private boolean passes(Note note, double[] weights) {
        int matched = 0;
        double matchedWeight = 0;
        double totalWeight = 0;
        for (int term = 0; term < weights.length; term++) {
            totalWeight += weights[term];
            if (note.counts()[term] > 0) {
                matched++;
                matchedWeight += weights[term];
            } else if (term >= words.size()) {
                return false;
            }
        }

        return matched >= Math.min(MIN_MATCHED_TERMS, weights.length)
                && matchedWeight >= MIN_WEIGHT_SHARE * totalWeight;
    }

    private static double bm25(Note note, double[] weights, double averageLength) {
        double lengthPenalty = K1 * (1 - B + B * note.length() / averageLength);
        double score = 0;
        for (int term = 0; term < weights.length; term++) {
            int count = note.counts()[term];
            score += weights[term] * count * (K1 + 1) / (count + lengthPenalty);
        }

        return score;
    }

    private static List<String> tokens(String text) {
        return WORD.matcher(text.toLowerCase(Locale.ROOT))
                .results()
                .map(match -> match.group())
                .toList();
    }

    /** Folds plain English inflections: sessions/session, rotated/rotation, caching/cache. */
    static String stem(String word) {
        int length = word.length();
        if (length < 4) {
            return word;
        }
        if (word.endsWith("ies") && length >= 6) {
            return word.substring(0, length - 3);
        }
        if (word.endsWith("ation") && length >= 7) {
            return word.substring(0, length - 3);
        }
        if (word.endsWith("ations") && length >= 8) {
            return word.substring(0, length - 4);
        }
        if (word.endsWith("ing") && length >= 7) {
            return undouble(word.substring(0, length - 3));
        }
        if (word.endsWith("ed") && length >= 6) {
            return undouble(word.substring(0, length - 2));
        }
        if (word.endsWith("es") && length >= 6) {
            return word.substring(0, length - 2);
        }

        String singular = word;
        if (word.endsWith("s") && !word.endsWith("ss") && !word.endsWith("us") && !word.endsWith("is")) {
            singular = word.substring(0, length - 1);
        }
        if (singular.endsWith("e") && singular.length() >= 5) {
            return singular.substring(0, singular.length() - 1);
        }
        if (singular.endsWith("y")
                && singular.length() >= 4
                && "aeiou".indexOf(singular.charAt(singular.length() - 2)) < 0) {
            return singular.substring(0, singular.length() - 1);
        }

        return singular;
    }

    private static String undouble(String stem) {
        char last = stem.charAt(stem.length() - 1);
        boolean doubled = last == stem.charAt(stem.length() - 2) && "lsz".indexOf(last) < 0;

        return doubled ? stem.substring(0, stem.length() - 1) : stem;
    }

    private record Note(String id, int[] counts, int length) {}

    private record Ranked(String id, double score) {}
}
