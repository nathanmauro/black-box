package dev.nathan.sbaagentic.recording.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class JsonSpansTest {

    @Test
    void stringLeavesKeepTheirRawSpansDecodedValuesAndDocumentOrder() {
        String json = "{ \"a\" : \"x\\n\\u00e9\", \"b\": [1.50, \"y\", {\"c~/d\": \"z\"}], \"e\": null }";

        List<JsonSpans.Leaf> leaves = JsonSpans.stringLeaves(JsonSpans.parse(json));

        assertThat(leaves).extracting(JsonSpans.Leaf::path).containsExactly("/a", "/b/1", "/b/2/c~0~1d");
        assertThat(leaves).extracting(leaf -> leaf.node().value()).containsExactly("x\né", "y", "z");
        JsonSpans.Node first = leaves.getFirst().node();
        assertThat(json.substring(first.start(), first.end())).isEqualTo("\"x\\n\\u00e9\"");
    }

    @Test
    void numbersAndMembersKeepTheirExactText() {
        JsonSpans.Node root = JsonSpans.parse("{\"n\":1e-7,\"k\":\"v\",\"k\":\"w\"}");

        assertThat(root.get("n").value()).isEqualTo("1e-7");
        assertThat(root.text("k")).isEqualTo("w");
        assertThat(root.members()).extracting(JsonSpans.Member::keyStart).containsExactly(1, 10, 18);
    }

    @Test
    void rejectsAnythingButOneDocument() {
        assertThatThrownBy(() -> JsonSpans.parse("{\"a\":1} trailing")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JsonSpans.parse("\"unterminated")).isInstanceOf(IllegalArgumentException.class);
        assertThat(JsonSpans.tryParse("not json")).isNull();
    }

    @Test
    void codecDetectsTheStoredEscapeStyle() {
        String value = "é\u0001\"\\/";

        assertThat(JsonStringCodec.detect("\"é\\u0001\\\"\\\\/\"", value)).contains(JsonStringCodec.JSON);
        assertThat(JsonStringCodec.detect("\"é\\u0001\\\"\\\\/\"", value).get().encode(value))
                .isEqualTo("\"é\\u0001\\\"\\\\/\"");
        assertThat(JsonStringCodec.detect("\"\\u00e9\\u0001\\\"\\\\/\"", value)).contains(JsonStringCodec.ASCII);
        assertThat(JsonStringCodec.detect("\"\\u00E9\\u0001\\\"\\\\/\"", value)).contains(JsonStringCodec.ASCII_UPPER);
        // An escaped solidus is valid JSON but no supported writer emits it: not restorable exactly.
        assertThat(JsonStringCodec.detect("\"é\\u0001\\\"\\\\\\/\"", value)).isEmpty();
    }
}
