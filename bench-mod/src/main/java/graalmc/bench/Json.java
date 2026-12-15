package graalmc.bench;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** A JSON object written on one line. Values: String, Number, Boolean, Json or null; NaN and infinities become null. */
final class Json {
    private final Map<String, Object> values = new LinkedHashMap<>();

    void put(String key, Object value) {
        values.put(key, value);
    }

    @Override
    public String toString() {
        StringBuilder out = new StringBuilder("{");

        for (Map.Entry<String, Object> entry : values.entrySet()) {
            if (out.length() > 1) out.append(',');
            string(out, entry.getKey());
            out.append(':');
            value(out, entry.getValue());
        }

        return out.append('}').toString();
    }

    private static void value(StringBuilder out, Object value) {
        if (value instanceof Double || value instanceof Float) {
            double number = ((Number) value).doubleValue();
            out.append(Double.isFinite(number) ? String.format(Locale.ROOT, "%.4f", number).replaceAll("\\.?0+$", "") : "null");
        } else if (value instanceof Number || value instanceof Boolean || value instanceof Json) {
            out.append(value);
        } else if (value == null) {
            out.append("null");
        } else {
            string(out, value.toString());
        }
    }

    private static void string(StringBuilder out, String value) {
        out.append('"');

        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }

        out.append('"');
    }
}
