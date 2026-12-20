package prebake.util;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small JSON reader for launcher metadata. prebake.jar has no dependencies on purpose: it also sits on the baked
 * game's class path, where a bundled Gson would clash with the game's own.
 *
 * <p>Objects become {@code Map<String, Object>} (in document order), arrays {@code List<Object>}, numbers
 * {@code Long} or {@code Double}, plus {@code String}, {@code Boolean} and {@code null}.
 */
public final class Json {
    private final String text;
    private int pos;

    private Json(String text) {
        this.text = text;
    }

    public static Object parse(String text) {
        Json json = new Json(text);
        json.skipWhitespace();
        Object value = json.value();
        json.skipWhitespace();
        if (json.pos != text.length()) throw json.error("trailing characters");
        return value;
    }

    /** The object member {@code key} of {@code node}, or null if {@code node} is not an object or lacks it. */
    public static Object get(Object node, String key) {
        return node instanceof Map<?, ?> map ? map.get(key) : null;
    }

    public static String string(Object node, String key) {
        return get(node, key) instanceof String s ? s : null;
    }

    public static List<?> list(Object node, String key) {
        return get(node, key) instanceof List<?> l ? l : List.of();
    }

    /** The text for a value as {@link #parse} returns it. */
    public static String text(Object value) {
        return switch (value) {
            case Map<?, ?> map -> "{" + String.join(", ", map.entrySet().stream().map(e -> quoted((String) e.getKey()) + ": " + text(e.getValue())).toList()) + "}";
            case List<?> list -> "[" + String.join(", ", list.stream().map(Json::text).toList()) + "]";
            case String text -> quoted(text);
            case null, default -> String.valueOf(value);
        };
    }

    /** Also a string in TOML. */
    public static String quoted(String value) {
        StringBuilder text = new StringBuilder("\"");

        for (char c : value.toCharArray()) {
            if (c == '"' || c == '\\') {
                text.append('\\').append(c);
            } else if (c < 0x20 || c == 0x7f) {
                text.append(String.format("\\u%04x", (int) c));
            } else {
                text.append(c);
            }
        }

        return text.append('"').toString();
    }

    private Object value() {
        if (pos >= text.length()) throw error("unexpected end");

        char c = text.charAt(pos);

        return switch (c) {
            case '{' -> object();
            case '[' -> array();
            case '"' -> string();
            case 't' -> literal("true", Boolean.TRUE);
            case 'f' -> literal("false", Boolean.FALSE);
            case 'n' -> literal("null", null);
            default -> {
                if (c == '-' || (c >= '0' && c <= '9')) yield number();
                throw error("unexpected character '" + c + "'");
            }
        };
    }

    private Map<String, Object> object() {
        Map<String, Object> result = new LinkedHashMap<>();
        pos++; // {
        skipWhitespace();

        if (peek() == '}') {
            pos++;
            return result;
        }

        while (true) {
            skipWhitespace();
            if (peek() != '"') throw error("expected a member name");
            String key = string();
            skipWhitespace();
            expect(':');
            skipWhitespace();
            result.put(key, value());
            skipWhitespace();

            char c = next();
            if (c == '}') return result;
            if (c != ',') throw error("expected ',' or '}'");
        }
    }

    private List<Object> array() {
        List<Object> result = new ArrayList<>();
        pos++; // [
        skipWhitespace();

        if (peek() == ']') {
            pos++;
            return result;
        }

        while (true) {
            skipWhitespace();
            result.add(value());
            skipWhitespace();

            char c = next();
            if (c == ']') return result;
            if (c != ',') throw error("expected ',' or ']'");
        }
    }

    private String string() {
        pos++; // "
        StringBuilder result = new StringBuilder();

        while (true) {
            char c = next();

            if (c == '"') return result.toString();

            if (c != '\\') {
                if (c < 0x20) throw error("control character in string");
                result.append(c);
                continue;
            }

            char escape = next();

            switch (escape) {
                case '"', '\\', '/' -> result.append(escape);
                case 'b' -> result.append('\b');
                case 'f' -> result.append('\f');
                case 'n' -> result.append('\n');
                case 'r' -> result.append('\r');
                case 't' -> result.append('\t');
                case 'u' -> {
                    if (pos + 4 > text.length()) throw error("truncated \\u escape");
                    try {
                        result.append((char) Integer.parseInt(text, pos, pos + 4, 16));
                    } catch (NumberFormatException e) {
                        throw error("invalid \\u escape");
                    }
                    pos += 4;
                }
                default -> throw error("invalid escape '\\" + escape + "'");
            }
        }
    }

    private Number number() {
        int start = pos;
        if (peek() == '-') pos++;
        boolean integral = true;

        while (pos < text.length()) {
            char c = text.charAt(pos);

            if (c >= '0' && c <= '9') {
                pos++;
            } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                integral = false;
                pos++;
            } else {
                break;
            }
        }

        String literal = text.substring(start, pos);

        try {
            if (integral) {
                try {
                    return Long.parseLong(literal);
                } catch (NumberFormatException e) {
                    // Too large for a long.
                }
            }

            return Double.parseDouble(literal);
        } catch (NumberFormatException e) {
            throw error("invalid number '" + literal + "'");
        }
    }

    private Object literal(String word, Object value) {
        if (!text.startsWith(word, pos)) throw error("unexpected token");
        pos += word.length();
        return value;
    }

    private void skipWhitespace() {
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') return;
            pos++;
        }
    }

    private char peek() {
        if (pos >= text.length()) throw error("unexpected end");
        return text.charAt(pos);
    }

    private char next() {
        char c = peek();
        pos++;
        return c;
    }

    private void expect(char c) {
        if (next() != c) throw error("expected '" + c + "'");
    }

    private IllegalArgumentException error(String message) {
        return new IllegalArgumentException("invalid JSON at offset " + pos + ": " + message);
    }
}
