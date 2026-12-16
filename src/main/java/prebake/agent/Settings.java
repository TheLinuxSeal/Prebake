package prebake.agent;

import java.nio.file.Path;
import java.util.Locale;

/**
 * The agent's options, as system properties so they can go next to {@code -javaagent:prebake.jar} in a launcher's
 * JVM arguments.
 */
final class Settings {
    /** {@code false}: the agent does nothing, and the game starts as usual. */
    static final String ENABLED = "prebake.enabled";
    /** {@code auto} (default): keep the JVM's class data archive of the baked game; {@code off}: do not. */
    static final String CACHE = "prebake.cache";
    /** {@code auto} (default): replace the launching process where possible; {@code child}: always start a new one. */
    static final String RELAUNCH = "prebake.relaunch";
    /** Where the bake is kept. Default: {@code .prebake} in the game directory. */
    static final String DIR = "prebake.dir";
    /**
     * {@code true}: when the game needs a bake, bake before it starts, showing the log in a window on a client and in
     * the console on a server; then, on a client, start the baked game hidden once, to save the class data archive.
     * {@code false}: start as usual and bake after the game exits. Default: {@code true} on a client with a display,
     * {@code false} on a server.
     */
    static final String AUTO = "prebake.auto";
    /** {@code true}: print stack traces with warnings. */
    static final String DEBUG = "prebake.debug";

    private Settings() {
    }

    static boolean enabled() {
        return !"false".equalsIgnoreCase(System.getProperty(ENABLED, "true").trim());
    }

    static boolean cache() {
        return !"off".equals(value(CACHE, "auto"));
    }

    static boolean childOnly() {
        return "child".equals(value(RELAUNCH, "auto"));
    }

    static boolean auto(boolean client) {
        String value = System.getProperty(AUTO);
        if (value != null && !value.isBlank()) return Boolean.parseBoolean(value.trim());
        return client && displayAvailable(System.getProperty("os.name", ""), System.getenv("DISPLAY"));
    }

    /** Whether a window can open: on Linux and other X11 systems, only with an X display (Java's AWT needs one). */
    static boolean displayAvailable(String osName, String display) {
        if (Boolean.getBoolean("java.awt.headless")) return false;

        String os = osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("windows") || os.startsWith("mac")) return true;
        return display != null && !display.isBlank();
    }

    static boolean debug() {
        return Boolean.getBoolean(DEBUG);
    }

    static Path bakeDir(Path workDir, Path gameDir) {
        String dir = System.getProperty(DIR);
        return dir != null ? workDir.resolve(dir).toAbsolutePath().normalize() : gameDir.resolve(".prebake");
    }

    private static String value(String key, String fallback) {
        return System.getProperty(key, fallback).trim().toLowerCase(Locale.ROOT);
    }
}
