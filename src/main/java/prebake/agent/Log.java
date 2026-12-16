package prebake.agent;

import java.io.PrintStream;

/**
 * Messages of the agent, on standard output, where launchers show the game's log. Minecraft later routes
 * {@code System.out} into its logger, which is shut down before the agent's exit message, so this keeps the
 * original stream ({@link #init} runs in premain).
 */
public final class Log {
    private static final PrintStream OUT = System.out;

    private Log() {
    }

    /** Loads this class, and so captures standard output, before the game replaces it. */
    public static void init() {
    }

    public static void info(String message) {
        OUT.println("[prebake] " + message);
        OUT.flush();
    }

    /** A line as is, such as a line of a log that the agent follows. */
    static void line(String line) {
        OUT.println(line);
        OUT.flush();
    }

    public static void warn(String message, Throwable error) {
        OUT.println("[prebake] warning: " + message + (error != null ? " (" + error + ")" : ""));
        if (error != null && Settings.debug()) error.printStackTrace(OUT);
        OUT.flush();
    }
}
