package prebake.util;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Names inside a bake directory that more than one command needs. */
public final class BakeFiles {
    public static final String SERVER = "server";
    public static final String CLIENT = "client";

    /** Java argument file with the baked class path and system properties; the source of truth for both launches. */
    public static final String ARGS_FILE = argsFile(SERVER);
    public static final String RUN_SCRIPT = runScript(SERVER);
    /** A client bake also gets the same launch on Knot, for comparison (a server has fabric-server-launch.jar). */
    public static final String KNOT_CLIENT_ARGS_FILE = "client-knot.args";
    public static final String KNOT_CLIENT_RUN_SCRIPT = "run-client-knot.sh";
    /** Mixin configs and plugins, which the baked launcher sets up again (prebake.runtime.MixinPlugins). */
    public static final String MIXIN_PLUGINS = "mixin-plugins.txt";

    /** Everything {@code prebake native} reads and writes. */
    public static final String NATIVE_DIR = "native";
    /** Where {@code PREBAKE_TRACE=1} runs merge the native-image agent's findings. */
    public static final String AGENT_CONFIG_DIR = NATIVE_DIR + "/agent-config";
    /** Where {@code PREBAKE_TRACE=1} runs save the classes that mods generate while the game runs. */
    public static final String DEFINED_CLASSES_DIR = NATIVE_DIR + "/defined-classes";
    /**
     * Present after a {@code PREBAKE_TRACE=title} run of a client, which stops at the title screen, until a
     * {@code PREBAKE_TRACE=1} run: {@code prebake native} then adds what the game needs beyond the title screen.
     */
    public static final String TITLE_SCREEN_TRAINING = NATIVE_DIR + "/title-screen-training";
    public static final String NATIVE_RUN_SCRIPT = "run-native.sh";

    private BakeFiles() {
    }

    /** {@code server.args} or {@code client.args}. */
    public static String argsFile(String side) {
        return side + ".args";
    }

    /** {@code run-server.sh} or {@code run-client.sh}. */
    public static String runScript(String side) {
        return "run-" + side + ".sh";
    }

    /** The JDK AOT cache the run script records and uses: {@code server.aot} or {@code client.aot}. */
    public static String aotCache(String side) {
        return side + ".aot";
    }

    /**
     * The files the run script keeps next to the AOT cache: the stamp of what it was recorded with, and the cache
     * while the JDK is still writing it. A new bake deletes them along with the cache.
     */
    public static List<String> aotCacheFiles(String side) {
        return List.of(aotCache(side), aotCache(side) + ".stamp", aotCache(side) + ".tmp");
    }

    /**
     * The JVM's dynamic class data archive for the baked launch ({@code -XX:+AutoCreateSharedArchive}), which the
     * agent uses: {@code server.jsa} or {@code client.jsa}. It only matches the class path it was made for.
     */
    public static String cdsArchive(String side) {
        return side + ".jsa";
    }

    /**
     * How many launches in a row were to save the class data archive and did not ({@code client-archive-attempts.txt}):
     * the agent stops trying after a few.
     */
    public static String archiveAttempts(String side) {
        return side + "-archive-attempts.txt";
    }

    /** The class data caches of a bake, which a new bake deletes: they do not match its class path. */
    public static List<String> cacheFiles(String side) {
        List<String> files = new ArrayList<>(aotCacheFiles(side));
        files.add(cdsArchive(side));
        files.add(archiveAttempts(side));
        return List.copyOf(files);
    }

    /**
     * Deletes a file if it exists. The JVM makes its class data archives read-only, which Windows refuses to delete
     * until the attribute is cleared.
     */
    public static void deleteIfExists(Path file) throws IOException {
        try {
            Files.deleteIfExists(file);
        } catch (AccessDeniedException e) {
            try {
                Files.setAttribute(file, "dos:readonly", false);
            } catch (UnsupportedOperationException | IOException ignored) {
                throw e;
            }

            Files.deleteIfExists(file);
        }
    }

    /** Quotes a value for a POSIX shell. */
    public static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
