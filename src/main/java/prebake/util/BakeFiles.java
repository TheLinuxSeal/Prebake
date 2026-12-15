package prebake.util;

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

    /** Quotes a value for a POSIX shell. */
    public static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
