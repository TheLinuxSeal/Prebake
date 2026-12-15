package prebake.util;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

/**
 * Game arguments handed to the baked game in an environment variable rather than on its command line. Any user of
 * the machine can read a process's command line, and the arguments may hold the player's access token (which some
 * launchers deliberately pass on standard input); a process's environment is private to its user.
 */
public final class EncodedArgs {
    public static final String ENV = "PREBAKE_GAME_ARGS";

    private EncodedArgs() {
    }

    /** {@code <count>:<base64>,<base64>,...}; Base64 has no commas, and the count tells no arguments from one empty one. */
    public static String encode(List<String> args) {
        StringBuilder out = new StringBuilder().append(args.size()).append(':');
        Base64.Encoder encoder = Base64.getEncoder();

        for (int i = 0; i < args.size(); i++) {
            if (i > 0) out.append(',');
            out.append(encoder.encodeToString(args.get(i).getBytes(StandardCharsets.UTF_8)));
        }

        return out.toString();
    }

    public static String[] decode(String value) {
        int colon = value.indexOf(':');
        int count = Integer.parseInt(value.substring(0, colon));
        String[] args = new String[count];
        if (count == 0) return args;

        String[] parts = value.substring(colon + 1).split(",", -1);
        if (parts.length != count) throw new IllegalArgumentException("expected " + count + " arguments, found " + parts.length);

        Base64.Decoder decoder = Base64.getDecoder();
        for (int i = 0; i < count; i++) args[i] = new String(decoder.decode(parts[i]), StandardCharsets.UTF_8);
        return args;
    }

    /** The arguments from {@value #ENV} if the agent started this game, else {@code args}. */
    public static String[] fromEnvironmentOr(String[] args) {
        String value = System.getenv(ENV);
        return value != null ? decode(value) : args;
    }
}
