package prebake.agent;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import prebake.util.ArgFiles;

/**
 * Bakes after the game exits, in a separate JVM set up like the launch (same Java, JVM arguments, class path,
 * Fabric options and working directory). Its output goes to the bake directory's {@code bake.log}; the next launch
 * that finds a finished bake for the same fingerprint runs it.
 */
final class BackgroundBake {
    /** Values of these game arguments are secrets and are not needed to bake. */
    private static final List<String> SECRET_ARGS = List.of("--accessToken", "--clientId", "--xuid");

    private BackgroundBake() {
    }

    static void scheduleAtExit(LaunchInputs in, AgentFiles files) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                start(in, files);
            } catch (Throwable t) {
                Log.warn("cannot start the background bake", t);
            }
        }, "prebake bake at exit"));
    }

    static void start(LaunchInputs in, AgentFiles files) throws IOException {
        if (files.runningBake().isPresent()) return;

        Files.createDirectories(files.dir);
        // From here on the old bake (if any) is not used: it belongs to another fingerprint anyway.
        Files.deleteIfExists(files.file(AgentFiles.FINGERPRINT));
        in.write(files.file(AgentFiles.INPUTS));

        String agentJar = in.agentJar().toString();
        List<String> jvmArgs = new ArrayList<>(bakeJvmArgs(in.jvmArgs()));
        jvmArgs.add("-javaagent:" + agentJar + "=" + Agent.BAKE_ARGUMENT);

        // As in prebake bake: keeps Fabric from taking prebake.jar for a game library. Other Fabric options are
        // passed as the launch had them when Knot started, including those a launcher set at run time.
        String systemLibraries = in.properties().get("fabric.systemLibraries");
        jvmArgs.add("-Dfabric.systemLibraries=" + agentJar + (systemLibraries != null ? File.pathSeparator + systemLibraries : ""));

        for (Map.Entry<String, String> property : in.properties().entrySet()) {
            if (!property.getKey().equals("fabric.systemLibraries")) jvmArgs.add("-D" + property.getKey() + "=" + property.getValue());
        }

        jvmArgs.add("-cp");
        jvmArgs.add(agentJar + File.pathSeparator + String.join(File.pathSeparator, in.classPath()));
        Files.writeString(files.file(AgentFiles.BAKE_ARGS), ArgFiles.format(jvmArgs), StandardCharsets.UTF_8);

        List<String> command = new ArrayList<>();
        String setsid = setsid();
        if (setsid != null) command.add(setsid); // out of the terminal's session: closing it must not stop the bake
        command.add(in.javaCommand().toString());
        command.add("@" + files.file(AgentFiles.BAKE_ARGS));
        command.add("prebake.baker.AgentBakeMain");
        command.add("--out");
        command.add(files.dir.toString());
        command.add("--tool-jar");
        command.add(agentJar);
        command.add("--side");
        command.add(in.side());
        command.add("--no-run-script");
        command.add("--");
        command.addAll(withoutSecrets(in.gameArgs()));

        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(in.workDir().toFile()) // Fabric resolves mods/, config/ and .fabric/ against it
                .redirectErrorStream(true)
                .redirectOutput(files.file(AgentFiles.LOG).toFile())
                .redirectInput(ProcessBuilder.Redirect.from(new File(LaunchInputs.isWindows() ? "NUL" : "/dev/null")));
        List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS").forEach(builder.environment()::remove);

        Process bake = builder.start();
        files.lock(bake.toHandle());
        Log.info("Baking in the background (process " + bake.pid() + ", log: " + files.file(AgentFiles.LOG)
                + "); the next launch after it finishes starts faster.");
    }

    /**
     * The launch's JVM arguments without what would get in the way of a bake: other agents and debuggers (a
     * debugger's port would already be taken), class data options, and touching or reserving the whole heap up front.
     */
    static List<String> bakeJvmArgs(List<String> launchArgs) {
        List<String> result = new ArrayList<>();

        for (String arg : launchArgs) {
            if (arg.startsWith("-javaagent:") || arg.startsWith("-agentlib:") || arg.startsWith("-agentpath:")) continue;
            if (Relauncher.isClassDataOption(arg)) continue;
            if (arg.equals("-XX:+AlwaysPreTouch") || arg.startsWith("-Xms") || arg.startsWith("-XX:InitialHeapSize=")) continue;
            if (arg.startsWith("-Djava.class.path=")) continue;
            result.add(arg);
        }

        return result;
    }

    static List<String> withoutSecrets(List<String> args) {
        List<String> result = new ArrayList<>(args);

        for (int i = 0; i < result.size(); i++) {
            String arg = result.get(i);

            for (String secret : SECRET_ARGS) {
                if (arg.equals(secret) && i + 1 < result.size()) {
                    result.set(++i, "0");
                } else if (arg.startsWith(secret + "=")) {
                    result.set(i, secret + "=0");
                }
            }
        }

        return result;
    }

    private static String setsid() {
        if (LaunchInputs.isWindows()) return null;
        String path = System.getenv("PATH");
        if (path == null) return null;

        for (String dir : path.split(File.pathSeparator)) {
            Path candidate = Path.of(dir.isEmpty() ? "." : dir, "setsid");
            if (Files.isExecutable(candidate)) return candidate.toString();
        }

        return null;
    }
}
