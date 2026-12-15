package prebake.agent;

import java.io.PrintStream;

/**
 * Messages of the agent, on standard output, where launchers show the game's log. Minecraft later routes
 * {@code System.out} into its logger, which is shut down before the agent's exit message, so this keeps the
 * original stream ({@link #init} runs in premain).
 */
final class Log {
    private static final PrintStream OUT = System.out;

    private Log() {
    }

    /** Loads this class, and so captures standard output, before the game replaces it. */
    static void init() {
    }

    static void info(String message) {
        OUT.println("[prebake] " + message);
        OUT.flush();
    }

    static void warn(String message, Throwable error) {
        OUT.println("[prebake] warning: " + message + (error != null ? " (" + error + ")" : ""));
        if (error != null && Settings.debug()) error.printStackTrace(OUT);
        OUT.flush();
    }
}
