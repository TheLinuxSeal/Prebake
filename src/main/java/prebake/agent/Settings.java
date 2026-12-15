package prebake.agent;

import java.nio.file.Path;
import java.util.Locale;

/**
 * The agent's options, as system properties so they can go next to {@code -javaagent:prebake.jar} in a launcher's
 * JVM arguments.
 */
final class Settings {
    /** {@code false}: the agent does nothing, and the game starts with Fabric as usual. */
    static final String ENABLED = "prebake.enabled";
    /** {@code auto} (default): keep the JVM's class data archive of the baked game; {@code off}: do not. */
    static final String CACHE = "prebake.cache";
    /** {@code auto} (default): replace the launching process where possible; {@code child}: always start a new one. */
    static final String RELAUNCH = "prebake.relaunch";
    /** Where the bake is kept. Default: {@code .prebake} in the game directory. */
    static final String DIR = "prebake.dir";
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
