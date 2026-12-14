package dev.nathan.sbaagentic.recording.internal.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A JSON reader that remembers where every value sits in the original text. Trimming rewrites a
 * stored column by splicing those spans, so every byte outside a clipped string stays exactly as
 * captured (numbers, key order, whitespace and escape style included).
 */
public final class JsonSpans {

    private static final int MAX_DEPTH = 512;

    public enum Kind {
        OBJECT,
        ARRAY,
        STRING,
        NUMBER,
        LITERAL
    }

    /** One value and its raw span {@code [start, end)}; strings carry their decoded text. */
    public static final class Node {
        private final Kind kind;
        private final int start;
        private int end;
        private final String value;
        private final List<Member> members;
        private final List<Node> items;

        private Node(Kind kind, int start, String value) {
            this.kind = kind;
            this.start = start;
            this.value = value;
            this.members = kind == Kind.OBJECT ? new ArrayList<>() : List.of();
            this.items = kind == Kind.ARRAY ? new ArrayList<>() : List.of();
        }

        public Kind kind() {
            return kind;
        }

        public int start() {
            return start;
        }

        public int end() {
            return end;
        }

        /** Decoded string text, or the raw literal for numbers, booleans and null. */
        public String value() {
            return value;
        }

        public List<Member> members() {
            return members;
        }

        public List<Node> items() {
            return items;
        }

        /** The last member with this key, matching how JSON readers resolve duplicates. */
        public Node get(String key) {
            Node found = null;
            for (Member member : members) {
                if (member.key().equals(key)) {
                    found = member.value();
                }
            }

            return found;
        }

        public String text(String key) {
            Node child = get(key);

            return child != null && child.kind == Kind.STRING ? child.value : null;
        }
    }

    /** An object member: its key, where the key's opening quote sits, and its value. */
    public record Member(String key, int keyStart, Node value) {}

    /** A string value in document order: its ordinal among string values and a readable path. */
    public record Leaf(int ordinal, String path, Node node) {}

    private final String text;
    private int position;

    private JsonSpans(String text) {
        this.text = text;
    }

    /** Parses one complete JSON document; throws {@link IllegalArgumentException} otherwise. */
    public static Node parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("No JSON text");
        }
        JsonSpans reader = new JsonSpans(text);
        reader.skipWhitespace();
        Node root = reader.readValue(0);
        reader.skipWhitespace();
        if (reader.position != text.length()) {
            throw reader.failure("Trailing content");
        }

        return root;
    }

    /** Parses, or returns null for text that is not exactly one JSON document. */
    public static Node tryParse(String text) {
        try {
            return parse(text);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    /** Every string value (never a key) in document order. */
    public static List<Leaf> stringLeaves(Node root) {
        List<Leaf> leaves = new ArrayList<>();
        visit(root, "", leaf -> leaves.add(new Leaf(leaves.size(), leaf.path(), leaf.node())));

        return leaves;
    }

    private static void visit(Node node, String path, Consumer<Leaf> sink) {
        switch (node.kind) {
            case STRING -> sink.accept(new Leaf(-1, path.isEmpty() ? "/" : path, node));
            case OBJECT -> {
                for (Member member : node.members) {
                    visit(member.value(), path + "/" + pointerEscape(member.key()), sink);
                }
            }
            case ARRAY -> {
                for (int index = 0; index < node.items.size(); index++) {
                    visit(node.items.get(index), path + "/" + index, sink);
                }
            }
            default -> {}
        }
    }

    private static String pointerEscape(String key) {
        return key.replace("~", "~0").replace("/", "~1");
    }

    private Node readValue(int depth) {
        if (depth > MAX_DEPTH) {
            throw failure("Nesting too deep");
        }
        if (position >= text.length()) {
            throw failure("Unexpected end");
        }
        char next = text.charAt(position);

        return switch (next) {
            case '{' -> readObject(depth);
            case '[' -> readArray(depth);
            case '"' -> readString();
            case 't' -> readLiteral("true");
            case 'f' -> readLiteral("false");
            case 'n' -> readLiteral("null");
            default -> readNumber();
        };
    }

    private Node readObject(int depth) {
        Node node = new Node(Kind.OBJECT, position, null);
        position++;
        skipWhitespace();
        if (peek() == '}') {
            position++;
            node.end = position;

            return node;
        }
        while (true) {
            skipWhitespace();
            if (peek() != '"') {
                throw failure("Expected a key");
            }
            int keyStart = position;
            String key = readString().value;
            skipWhitespace();
            expect(':');
            skipWhitespace();
            node.members.add(new Member(key, keyStart, readValue(depth + 1)));
            skipWhitespace();
            char separator = peek();
            position++;
            if (separator == '}') {
                node.end = position;

                return node;
            }
            if (separator != ',') {
                throw failure("Expected , or }");
            }
        }
    }

    private Node readArray(int depth) {
        Node node = new Node(Kind.ARRAY, position, null);
        position++;
        skipWhitespace();
        if (peek() == ']') {
            position++;
            node.end = position;

            return node;
        }
        while (true) {
            skipWhitespace();
            node.items.add(readValue(depth + 1));
            skipWhitespace();
            char separator = peek();
            position++;
            if (separator == ']') {
                node.end = position;

                return node;
            }
            if (separator != ',') {
                throw failure("Expected , or ]");
            }
        }
    }

    private Node readString() {
        int start = position;
        position++;
        StringBuilder decoded = null;
        int runStart = position;
        while (true) {
            if (position >= text.length()) {
                throw failure("Unterminated string");
            }
            char current = text.charAt(position);
            if (current == '"') {
                String value = decoded == null
                        ? text.substring(runStart, position)
                        : decoded.append(text, runStart, position).toString();
                position++;
                Node node = new Node(Kind.STRING, start, value);
                node.end = position;

                return node;
            }
            if (current < 0x20) {
                throw failure("Control character in string");
            }
            if (current != '\\') {
                position++;
                continue;
            }
            if (decoded == null) {
                decoded = new StringBuilder();
            }
            decoded.append(text, runStart, position);
            decoded.append(readEscape());
            runStart = position;
        }
    }

    private char readEscape() {
        position++;
        if (position >= text.length()) {
            throw failure("Unterminated escape");
        }
        char escaped = text.charAt(position);
        position++;

        return switch (escaped) {
            case '"' -> '"';
            case '\\' -> '\\';
            case '/' -> '/';
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'u' -> readUnicodeEscape();
            default -> throw failure("Invalid escape");
        };
    }

    private char readUnicodeEscape() {
        if (position + 4 > text.length()) {
            throw failure("Short unicode escape");
        }
        int value = 0;
        for (int index = 0; index < 4; index++) {
            int digit = Character.digit(text.charAt(position + index), 16);
            if (digit < 0) {
                throw failure("Invalid unicode escape");
            }
            value = value * 16 + digit;
        }
        position += 4;

        return (char) value;
    }

    private Node readLiteral(String literal) {
        if (!text.startsWith(literal, position)) {
            throw failure("Invalid literal");
        }
        Node node = new Node(Kind.LITERAL, position, literal);
        position += literal.length();
        node.end = position;

        return node;
    }

    private Node readNumber() {
        int start = position;
        if (peek() == '-') {
            position++;
        }
        int digits = position;
        while (position < text.length() && isNumberChar(text.charAt(position))) {
            position++;
        }
        if (position == digits) {
            throw failure("Unexpected character");
        }
        Node node = new Node(Kind.NUMBER, start, text.substring(start, position));
        node.end = position;

        return node;
    }

    private static boolean isNumberChar(char value) {
        return (value >= '0' && value <= '9')
                || value == '.'
                || value == 'e'
                || value == 'E'
                || value == '+'
                || value == '-';
    }

    private void expect(char expected) {
        if (peek() != expected) {
            throw failure("Expected " + expected);
        }
        position++;
    }

    private char peek() {
        if (position >= text.length()) {
            throw failure("Unexpected end");
        }

        return text.charAt(position);
    }

    private void skipWhitespace() {
        while (position < text.length()) {
            char current = text.charAt(position);
            if (current != ' ' && current != '\n' && current != '\r' && current != '\t') {
                return;
            }
            position++;
        }
    }

    private IllegalArgumentException failure(String reason) {
        return new IllegalArgumentException(reason + " at " + position);
    }
}
