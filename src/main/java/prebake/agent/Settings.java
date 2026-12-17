package prebake.agent;

import java.nio.file.Path;
import java.util.Locale;

import prebake.runtime.LiveMixins;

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
    /**
     * {@code true}: with {@link #AUTO}, Prebake's window starts its steps at once. {@code false} (default): it waits
     * until the player presses Start (or Play now, to start the game as usual this time). Without the window (no
     * display, or a Java without AWT) there is nothing to press, and the steps start at once.
     */
    static final String AUTO_START = "prebake.autoStartBaking";
    /**
     * {@code true}: compile the game to machine code (a GraalVM native executable). Not available at launch yet: the
     * agent says so and starts the game on the JVM. {@code prebake native} builds one for a Fabric dedicated server, by
     * hand. Default {@code false}.
     */
    static final String NATIVE = "prebake.native";
    /**
     * Mixins the bake leaves out, for Mixin to apply as the game loads (Fabric): Mixin configs
     * ({@code examplemod.mixins.json}) or mixin classes, separated by commas. For mod developers: the jars that hold
     * them are not baked, so building them again needs no new bake. Prebake's window has a box for the list, which
     * this property takes the place of. See {@code prebake.runtime.LiveMixins}.
     */
    static final String IGNORE_MIXINS = LiveMixins.PROPERTY;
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

    static boolean autoStart() {
        return flag(AUTO_START);
    }

    static boolean nativeRequested() {
        return flag(NATIVE);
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

    private static boolean flag(String key) {
        return Boolean.parseBoolean(System.getProperty(key, "false").trim());
    }

    private static String value(String key, String fallback) {
        return System.getProperty(key, fallback).trim().toLowerCase(Locale.ROOT);
    }
}
