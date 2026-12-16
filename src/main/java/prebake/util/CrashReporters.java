package prebake.util;

import java.util.Map;

/**
 * Turns off crash reporting mods in a JVM that runs a modded game's startup but is not the player's game: a bake, or
 * the hidden start of automatic mode. These processes end without the game's usual shutdown, which such a mod reports
 * as a crash, in a window of its own.
 */
public final class CrashReporters {
    /**
     * Crash Assistant starts a program of its own from its early service (Forge, NeoForge) or language adapter (Fabric),
     * which shows its crash window once the game's process ends without Minecraft's stop(). With this variable set to
     * "true" it does not start that program (its own switch, in JarInJarHelper.launchCrashAssistantApp).
     */
    static final String CRASH_ASSISTANT_OFF = "DisableEntirelyCrashAssistantModOnSystem";

    private CrashReporters() {
    }

    /** Adds the variables that turn crash reporting mods off to the environment of a process about to start. */
    public static void turnOff(Map<String, String> environment) {
        environment.put(CRASH_ASSISTANT_OFF, "true");
    }
}
