package prebake.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class JsonTest {
    @Test
    void parsesEveryValueType() {
        Object value = Json.parse(" {\"a\": [1, -2.5e1, true, false, null, \"x\\\"\\\\\\/\\n\\u00e9\"], \"b\": {}, \"c\": []} ");

        assertEquals(Map.of("a", Arrays.asList(1L, -25.0, true, false, null, "x\"\\/\né"), "b", Map.of(), "c", List.of()), value);
        assertEquals(List.of("a", "b", "c"), List.copyOf(((Map<?, ?>) value).keySet()), "document order");
        assertEquals(12345678901234567890.0, Json.parse("12345678901234567890"));
    }

    @Test
    void accessorsTolerateMissingAndMistypedMembers() {
        Object value = Json.parse("{\"s\": \"v\", \"n\": 1, \"l\": [1]}");

        assertEquals("v", Json.string(value, "s"));
        assertNull(Json.string(value, "n"));
        assertNull(Json.get("not an object", "s"));
        assertEquals(List.of(1L), Json.list(value, "l"));
        assertEquals(List.of(), Json.list(value, "missing"));
    }

    @Test
    void writesWhatItReads() {
        String text = "{\"a\": [1, -2.5, true, null, \"x\\\"\\\\\\u000a\\u007fé\"], \"b\": {}}";
        assertEquals(text, Json.text(Json.parse(text)));
    }

    @Test
    void rejectsMalformedInput() {
        for (String text : List.of("", "{", "[1,]", "{\"a\" 1}", "tru", "\"unterminated", "1 2", "{\"a\":1,}", "\"\\x\"", "\"\\u12\"")) {
            assertThrows(IllegalArgumentException.class, () -> Json.parse(text), text);
        }
    }
}
