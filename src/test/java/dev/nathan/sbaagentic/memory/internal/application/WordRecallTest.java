package dev.nathan.sbaagentic.memory.internal.application;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.memory.internal.application.port.RankedRecallReader.RecallText;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@DisplayName("Match a question to notes by its words")
class WordRecallTest {

    @ParameterizedTest
    @CsvSource({
        "sessions,session",
        "rotated,rotation",
        "rotate,rotating",
        "caching,cache",
        "policies,policy",
        "logging,log",
        "deployed,deploys",
        "calls,called"
    })
    void inflectionsOfOneWordShareAStem(String left, String right) {
        assertThat(WordRecall.stem(left)).isEqualTo(WordRecall.stem(right));
    }

    @ParameterizedTest
    @CsvSource({"status,status", "aws,aws", "https,http", "string,string", "process,process", "keys,key"})
    void shortAndSIsEndingWordsSurviveStemming(String word, String stem) {
        assertThat(WordRecall.stem(word)).isEqualTo(stem);
    }

    @Test
    void aWordNeverMatchesInsideALongerOne() {
        assertThat(find("where is the log", "the login decision")).isEmpty();
    }

    @Test
    void aHyphenatedPhraseMatchesItsSpacedForm() {
        assertThat(find("what about rate-limiting", "rate limits for the public endpoint"))
                .containsExactly("0");
    }

    @Test
    void aNumberMustMatchWhole() {
        assertThat(find("exit code 137", "exit code 1", "exit code 1370", "exit code 137 means killed"))
                .containsExactly("2");
    }

    @Test
    void aLoneNoteIsFoundThoughSomeWordsOfTheQuestionAreMissing() {
        assertThat(find("how do refresh tokens behave after rotation", "refresh-token rotation, no session store"))
                .containsExactly("0");
    }

    @Test
    void theTimeWindowNeverChangesWhetherANotePasses() {
        List<RecallText> notes = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            notes.add(new RecallText("n" + i, i % 2 == 0 ? "session cache in the gateway" : "release checklist"));
        }
        notes.add(new RecallText("target", "session storage lives in Postgres"));
        WordRecall words = WordRecall.of("where does session storage live");

        List<String> all = rank(words, notes, ids(notes), 50);
        List<String> windowed = rank(words, notes, Set.of("target"), 50);

        assertThat(all).startsWith("target");
        assertThat(windowed).containsExactly("target");
    }

    @Test
    void equallyGoodMatchesKeepNewestFirst() {
        assertThat(find("token rotation", "rotation of the token", "token of the rotation"))
                .containsExactly("0", "1");
    }

    private static List<String> find(String query, String... newestFirst) {
        List<RecallText> notes = new ArrayList<>();
        for (String text : newestFirst) {
            notes.add(new RecallText(String.valueOf(notes.size()), text));
        }

        return rank(WordRecall.of(query), notes, ids(notes), 50);
    }

    private static List<String> rank(WordRecall words, List<RecallText> notes, Set<String> eligible, int limit) {
        WordRecall.Ranking ranking = words.new Ranking(eligible);
        notes.forEach(ranking::add);

        return ranking.results(limit);
    }

    private static Set<String> ids(List<RecallText> notes) {
        return notes.stream().map(RecallText::id).collect(Collectors.toSet());
    }
}
