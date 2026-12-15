package prebake.agent;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import prebake.util.ArgFiles;
import prebake.util.EncodedArgs;

/**
 * Starts the baked game in place of the Fabric launch: the launch's own Java and JVM arguments, the bake's argument
 * file (its class path) and the baked main class, with the game arguments in the environment
 * ({@link EncodedArgs}).
 *
 * <p>On Linux and macOS with Java 22+ the process is replaced ({@link NativeExec}). Elsewhere the baked game runs as
 * a child process and this JVM waits for it and exits with its status.
 */
final class Relauncher {
    /** Set on the baked game's JVM, so its launcher knows it was started by the agent. */
    static final String AGENT_PROPERTY = "prebake.agent";
    /** The process id of the launching JVM that waits for the baked game, which exits if it disappears. */
    static final String PARENT_ENV = "PREBAKE_PARENT_PID";
    /** Read by the JVM itself; their options are already part of the JVM arguments this passes on. */
    private static final List<String> JVM_OPTION_VARIABLES = List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS");

    private Relauncher() {
    }

    /** Class path entries in the bake's argument file that no longer exist; the baked game would not start. */
    static List<String> missingFiles(AgentFiles files) throws IOException {
        List<String> missing = new ArrayList<>();
        Path argsFile = files.argsFile();

        if (!Files.isRegularFile(argsFile)) return List.of(argsFile.toString());

        List<String> args = ArgFiles.parse(Files.readString(argsFile, StandardCharsets.UTF_8));
        int cp = args.indexOf("-cp");
        if (cp < 0 || cp + 1 >= args.size()) return List.of(argsFile + " (no class path)");

        for (String entry : args.get(cp + 1).split(File.pathSeparator)) {
            if (!entry.isEmpty() && !Files.exists(Path.of(entry))) missing.add(entry);
        }

        return missing;
    }

    /** Runs the baked game. Returns only if it could not be started; the launch then continues on Fabric. */
    static void run(LaunchInputs in, AgentFiles files) {
        boolean cache = Settings.cache() && Runtime.version().feature() >= 19;
        List<String> command = command(in, files, cache);
        Map<String, String> environment = environment(in);

        if (cache && !Files.exists(files.cdsArchive())) {
            Log.info("Starting the baked game. It saves a class data archive when it exits, which makes later starts faster.");
        } else {
            Log.info("Starting the baked game.");
        }

        if (!Settings.childOnly() && NativeExec.supported()) {
            try {
                NativeExec.exec(command, environment);
            } catch (Throwable t) {
                Log.warn("cannot replace this process with the baked game; starting it as a child process instead", t);
            }
        }

        runChild(in, command, environment);
    }

    static List<String> command(LaunchInputs in, AgentFiles files, boolean cache) {
        List<String> command = new ArrayList<>();
        command.add(in.javaCommand().toString());

        for (String arg : in.jvmArgs()) {
            if (!isOwnAgent(arg, in) && !(cache && isClassDataOption(arg)) && !arg.startsWith("-Djava.class.path=")) {
                command.add(arg);
            }
        }

        if (cache) {
            // The JVM saves the classes it loaded when it exits, and maps them on later starts. It checks the
            // archive itself and makes a new one when the JDK changes; a new bake deletes it (other class path).
            command.add("-XX:+AutoCreateSharedArchive");
            command.add("-XX:SharedArchiveFile=" + files.cdsArchive());
            // Lets the baked launcher check that the archive was used (jdk.internal.misc.CDS).
            command.add("--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED");
            // The JVM warns about every class it cannot archive (from signed jars, for example) and about options
            // that differ from the JDK's base archive; none of it needs the player's attention.
            command.add("-Xlog:cds*=off");
            if (Runtime.version().feature() >= 25) command.add("-Xlog:aot*=off");
        }

        command.add("@" + files.argsFile());
        command.add("-D" + AGENT_PROPERTY + "=true");
        command.add(in.client() ? "prebake.runtime.BakedClientMain" : "prebake.runtime.BakedServerMain");
        return command;
    }

    static Map<String, String> environment(LaunchInputs in) {
        Map<String, String> environment = new HashMap<>(System.getenv());
        JVM_OPTION_VARIABLES.forEach(environment::remove);
        environment.remove(PARENT_ENV);
        environment.put(EncodedArgs.ENV, EncodedArgs.encode(in.gameArgs()));
        return environment;
    }

    /** {@code -javaagent:<prebake.jar>[=options]}: the baked game must not run the agent again. */
    static boolean isOwnAgent(String arg, LaunchInputs in) {
        if (!arg.startsWith("-javaagent:")) return false;

        String value = arg.substring("-javaagent:".length());
        int options = value.indexOf('=');
        String jar = options >= 0 ? value.substring(0, options) : value;

        try {
            return in.workDir().resolve(jar).toAbsolutePath().normalize().equals(in.agentJar().toAbsolutePath().normalize());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The launcher's own class data or AOT cache options, which would conflict with the bake's archive. */
    static boolean isClassDataOption(String arg) {
        return arg.startsWith("-Xshare:")
                || arg.startsWith("-XX:SharedArchiveFile=")
                || arg.startsWith("-XX:ArchiveClassesAtExit=")
                || arg.equals("-XX:+AutoCreateSharedArchive")
                || arg.equals("-XX:-AutoCreateSharedArchive")
                || arg.startsWith("-XX:AOTCache=")
                || arg.startsWith("-XX:AOTCacheOutput=")
                || arg.startsWith("-XX:AOTConfiguration=")
                || arg.startsWith("-XX:AOTMode=");
    }

    private static void runChild(LaunchInputs in, List<String> command, Map<String, String> environment) {
        ProcessBuilder builder = new ProcessBuilder(command).directory(in.workDir().toFile()).inheritIO();
        builder.environment().clear();
        builder.environment().putAll(environment);
        builder.environment().put(PARENT_ENV, Long.toString(ProcessHandle.current().pid()));

        Process game;

        try {
            game = builder.start();
        } catch (IOException e) {
            Log.warn("cannot start the baked game; starting with Fabric as usual", e);
            return;
        }

        Signals.ignoreInterrupt();
        Signals.onTerminate(game::destroy);

        int status;

        while (true) {
            try {
                status = game.waitFor();
                break;
            } catch (InterruptedException e) {
                // Keep waiting: this JVM has nothing else to do.
            }
        }

        System.out.flush();
        System.exit(status);
    }
}
