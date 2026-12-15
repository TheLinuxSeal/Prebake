package graalmc.util;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** Reads and writes Java launcher argument files ({@code java @file}), whose quoting rules differ from a shell's. */
public final class ArgFiles {
    private ArgFiles() {
    }

    /** One argument per line, quoted when needed so that spaces, quotes and backslashes survive. */
    public static String format(List<String> args) {
        return args.stream().map(ArgFiles::quote).collect(Collectors.joining("\n", "", "\n"));
    }

    static String quote(String arg) {
        boolean needsQuotes = arg.isEmpty() || arg.chars().anyMatch(c -> Character.isWhitespace(c) || c == '"' || c == '\'' || c == '#' || c == '\\');
        if (!needsQuotes) return arg;

        // Inside double quotes the launcher treats backslash as an escape character.
        return '"' + arg.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    /**
     * Splits argument file content the way the java launcher does: arguments are separated by whitespace, may be
     * quoted with {@code "} or {@code '} (inside which backslash escapes {@code \\ \" \' \n \t \r \f} and
     * line continuations apply), and a {@code #} that starts an argument comments out the rest of the line.
     */
    public static List<String> parse(String content) {
        List<String> args = new ArrayList<>();
        StringBuilder current = null;
        char quote = 0;

        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);

            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else if (c == '\\' && i + 1 < content.length()) {
                    char next = content.charAt(++i);

                    switch (next) {
                        case 'n' -> current.append('\n');
                        case 't' -> current.append('\t');
                        case 'r' -> current.append('\r');
                        case 'f' -> current.append('\f');
                        case '\n', '\r' -> {
                            // Line continuation: drop the line break and the next line's indentation.
                            while (i + 1 < content.length() && Character.isWhitespace(content.charAt(i + 1))) i++;
                        }
                        default -> current.append(next);
                    }
                } else {
                    current.append(c);
                }
            } else if (Character.isWhitespace(c)) {
                if (current != null) {
                    args.add(current.toString());
                    current = null;
                }
            } else if (c == '#' && current == null) {
                while (i + 1 < content.length() && content.charAt(i + 1) != '\n') i++;
            } else {
                if (current == null) current = new StringBuilder();

                if (c == '"' || c == '\'') {
                    quote = c;
                } else {
                    current.append(c);
                }
            }
        }

        if (quote != 0) throw new IllegalArgumentException("unterminated " + quote + " quote in argument file");
        if (current != null) args.add(current.toString());
        return args;
    }
}
