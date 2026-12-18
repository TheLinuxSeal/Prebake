package prebake.agent;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jdk.jfr.FlightRecorder;
import jdk.jfr.Recording;

import prebake.neoforge.NeoForgeAgent;
import prebake.runtime.LiveMixins;
import prebake.util.ArgFiles;
import prebake.util.BakeFiles;
import prebake.util.CrashReporters;
import prebake.util.EncodedArgs;

/**
 * Starts the baked game in place of the Fabric launch: the launch's own Java and JVM arguments, the bake's argument
 * file (its class path) and the baked main class, with the game arguments in the environment
 * ({@link EncodedArgs}).
 *
 * <p>On Linux and macOS with Java 22+ the process is replaced ({@link NativeExec}). Elsewhere the baked game runs as
 * a child process and this JVM waits for it and exits with its status.
 *
 * <p>NeoForge's baked game is NeoForge's own launch with two of its classes patched, so it can run in the launching
 * JVM ({@link #runNeoForge}); it is started again only to add the class data archive.
 */
final class Relauncher {
    /** Set on the baked game's JVM, so its launcher knows it was started by the agent. */
    static final String AGENT_PROPERTY = "prebake.agent";
    /** The process id of the launching JVM that waits for the baked game, which exits if it disappears. */
    static final String PARENT_ENV = "PREBAKE_PARENT_PID";
    /** Read by the JVM itself; their options are already part of the JVM arguments this passes on. */
    private static final List<String> JVM_OPTION_VARIABLES = List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS");
    /** The first Java on which a NeoForge launch keeps a class data archive (see {@link #runNeoForge}). */
    static final int NEOFORGE_ARCHIVE_JAVA = 25;
    /** The first Java on which a Fabric launch keeps a class data archive ({@code -XX:+AutoCreateSharedArchive}). */
    static final int FABRIC_ARCHIVE_JAVA = 19;
    /**
     * The JVM saves no archive while an agent runs unless allowed to, and uses an archive saved that way only with
     * the same option.
     */
    static final List<String> AGENT_ARCHIVING = List.of("-XX:+UnlockDiagnosticVMOptions", "-XX:+AllowArchivingWithJavaAgent");
    /** Game arguments that make the game join a world or server at once, each with its value. */
    static final List<String> QUICK_PLAY_ARGS = List.of("--quickPlayPath", "--quickPlaySingleplayer",
            "--quickPlayMultiplayer", "--quickPlayRealms", "--server", "--port");
    /** Launches in a row that were to save the class data archive and did not, after which the agent stops trying. */
    static final int ARCHIVE_ATTEMPTS = 3;
    /**
     * Mods' exit watchdogs, which kill the game when it takes longer to exit than they allow, and the property that
     * sets their time, in seconds. Saving the class data archive at exit takes longer: about 10 s for a client with
     * a hundred NeoForge mods. Create: Steam 'n' Rails kills the client 8 s after it starts to exit when an NVIDIA
     * driver is loaded on Linux.
     */
    static final Map<String, String> EXIT_WATCHDOGS = Map.of("railways.shutdownWatchdogSeconds", "120");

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
        boolean cache = useArchive(files, FABRIC_ARCHIVE_JAVA, archivePaths(in), baseArchive(in));
        start(in, command(in, files, cache), environment(in), "starting with Fabric as usual");
    }

    /**
     * Runs the NeoForge bake: in a new JVM with the class data archive, or else in this one. Returns once this JVM
     * is set up to run it (no archive, or the new JVM cannot start); NeoForge then starts here as usual, with the bake
     * standing in for its class transformers.
     *
     * <p>The archive needs Java 25: Java 21 crashes on classes from a custom class loader in a dynamic archive when
     * it resolves their nest or enclosing class (JDK-8369021; adoptium-support#1520 has it on 21.0.8 and 21.0.11,
     * not on 25.0.3), and NeoForge loads every game class with ModLauncher's. On a 1.21.1 server, DataFixerUpper did
     * it while loading the spawn chunks.
     */
    static void runNeoForge(LaunchInputs in, AgentFiles files) throws IOException {
        if (useArchive(files, NEOFORGE_ARCHIVE_JAVA, archivePaths(in), baseArchive(in))) {
            start(in, neoForgeCommand(in, files), environment(in), "starting the baked game in this one, without the class data archive");
        }

        NeoForgeAgent.startBaked(files.dir, in.side());
    }

    /**
     * Whether the baked game runs with the class data archive (from Java {@code fromJava} on), and says how it starts.
     * A launch without the archive saves it when the game exits. If something stops the JVM before it has written
     * it (a mod's exit watchdog, a launcher that kills the game), the next launch tries again, up to
     * {@link #ARCHIVE_ATTEMPTS} launches in a row; then until the next bake, so that the game is not killed at every
     * exit. The JVM saves no archive when a directory with files is on its class or module path ({@code paths}), or
     * without its base archive ({@code baseArchive} false, see {@link #noBaseArchive}): there is none then.
     */
    static boolean useArchive(AgentFiles files, int fromJava, List<String> paths, boolean baseArchive) {
        if (!Settings.cache() || Runtime.version().feature() < fromJava) {
            Log.info("Starting the baked game.");
            return false;
        }

        String directory = nonEmptyDirectory(paths);
        if (directory != null) {
            Log.info("Starting the baked game, without a class data archive: the JVM saves none with a directory on "
                    + "the class or module path (" + directory + ").");
            return false;
        }

        if (!baseArchive) {
            Log.info("Starting the baked game, without a class data archive: this Java has no base archive for these JVM "
                    + "options (some JDKs have none for -XX:+UseZGC or -XX:+UseCompactObjectHeaders), and the JVM saves "
                    + "none without it.");
            return false;
        }

        String attemptsFile = BakeFiles.archiveAttempts(files.side);

        try {
            if (Files.exists(files.cdsArchive())) {
                Files.deleteIfExists(files.file(attemptsFile));
                Log.info("Starting the baked game.");
                return true;
            }

            int attempts = archiveAttempts(files.read(attemptsFile));
            if (attempts >= ARCHIVE_ATTEMPTS) {
                Log.info("Starting the baked game, without a class data archive: the game stopped before the JVM had "
                        + "saved it the last " + ARCHIVE_ATTEMPTS + " times. A new bake tries again.");
                return false;
            }

            Files.createDirectories(files.dir);
            files.write(attemptsFile, (attempts + 1) + "\n");
        } catch (IOException e) {
            Log.warn("cannot count the attempts to save the class data archive", e);
        }

        Log.info("Starting the baked game. It saves a class data archive when it exits, which makes later starts faster.");
        return true;
    }

    /** Where the JVM would look for the baked game's classes, as far as a directory there stops it saving an archive. */
    static List<String> archivePaths(LaunchInputs in) {
        if (in.loader() != Loader.NEOFORGE) return List.of(); // the bake's class path holds jars only

        List<String> paths = new ArrayList<>(in.classPath());
        String modulePath = System.getProperty("jdk.module.path", "");
        if (!modulePath.isEmpty()) paths.addAll(List.of(modulePath.split(File.pathSeparator)));
        return paths;
    }

    /**
     * Whether the baked game will save the class data archive when it next starts, as {@link #useArchive} decides,
     * without saying so or counting the attempt: it keeps one, and there is none yet. With {@code afterBake}, as it
     * will be after a new bake, which deletes the archive and the count of attempts.
     */
    static boolean archiveToSave(LaunchInputs in, AgentFiles files, boolean afterBake) {
        int fromJava = in.loader() == Loader.NEOFORGE ? NEOFORGE_ARCHIVE_JAVA : FABRIC_ARCHIVE_JAVA;
        if (!Settings.cache() || Runtime.version().feature() < fromJava || nonEmptyDirectory(archivePaths(in)) != null) return false;
        if (!baseArchive(in)) return false;
        if (afterBake) return true;

        try {
            return !Files.exists(files.cdsArchive())
                    && archiveAttempts(files.read(BakeFiles.archiveAttempts(files.side))) < ARCHIVE_ATTEMPTS;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Whether the JVM runs without its base class data archive although nothing in its options turned it off: the JDK
     * has none for these options (such as {@code -XX:+UseCompactObjectHeaders} on a JDK without
     * {@code classes_coh.jsa}). The baked game, on the same Java with the same options, cannot save an archive then.
     *
     * @param vmInfo {@code java.vm.info}, which says "sharing" when the base archive is in use
     */
    static boolean noBaseArchive(String vmInfo, List<String> jvmArgs) {
        return !vmInfo.contains("sharing") && jvmArgs.stream().noneMatch(Relauncher::isClassDataOption);
    }

    private static boolean baseArchive(LaunchInputs in) {
        return !noBaseArchive(System.getProperty("java.vm.info", ""), in.jvmArgs());
    }

    /** Counts an attempt to save the archive that {@link #useArchive} does not see: the hidden start's. */
    static void countArchiveAttempt(AgentFiles files) {
        String attemptsFile = BakeFiles.archiveAttempts(files.side);

        try {
            files.write(attemptsFile, (archiveAttempts(files.read(attemptsFile)) + 1) + "\n");
        } catch (IOException e) {
            Log.warn("cannot count the attempts to save the class data archive", e);
        }
    }

    /**
     * Whether the baked game can start hidden once to save the class data archive ({@link #trainingCommand}): on a
     * client. If its JVM refuses {@link #AGENT_ARCHIVING} (a Java without the option), it does not start, and the
     * player's game saves the archive at its exit as before.
     */
    static boolean trainingSupported(LaunchInputs in) {
        return in.client();
    }

    /**
     * Notes that the hidden start saved the archive with the agent running, on this Java: a Fabric launch then needs
     * {@link #AGENT_ARCHIVING} to use it (NeoForge's has it anyway).
     */
    static void archiveSavedWithAgent(LaunchInputs in, AgentFiles files) throws IOException {
        files.write(files.side + "-" + AgentFiles.ARCHIVE_AGENT, in.javaVersion() + "\n");
    }

    /** Whether {@link #archiveSavedWithAgent} was noted, on the same Java: a Java without the option fails to start. */
    static boolean archiveNeedsAgentOption(LaunchInputs in, AgentFiles files) {
        try {
            String java = files.read(files.side + "-" + AgentFiles.ARCHIVE_AGENT);
            return java != null && java.trim().equals(in.javaVersion());
        } catch (IOException e) {
            return false;
        }
    }

    /** The first of {@code paths} that is a directory with something in it, or null. */
    static String nonEmptyDirectory(List<String> paths) {
        for (String entry : paths) {
            if (entry.isEmpty()) continue;

            try (var children = Files.list(Path.of(entry))) {
                if (children.findAny().isPresent()) return entry;
            } catch (IOException | RuntimeException e) {
                // Not a directory, or not there.
            }
        }

        return null;
    }

    static int archiveAttempts(String content) {
        try {
            return content == null ? 0 : Integer.parseInt(content.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Replaces this process with {@code command}, or runs it as a child process. Returns only if neither works. */
    private static void start(LaunchInputs in, List<String> command, Map<String, String> environment, String fallback) {
        if (!Settings.childOnly() && NativeExec.supported()) {
            try {
                NativeExec.exec(command, environment);
            } catch (Throwable t) {
                Log.warn("cannot replace this process with the baked game; starting it as a child process instead", t);
            }
        }

        runChild(in, command, environment, fallback);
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
            addClassDataOptions(command, files);
            // The hidden start ran the agent. Once it is noted, so does every archive after it (the option goes in
            // the archive), until Java changes, which makes the JVM save a new one anyway.
            // So does a bake that leaves mixins for the launch: its arguments file starts an agent (LiveMixins).
            if (archiveNeedsAgentOption(in, files) || Files.exists(files.dir.resolve(LiveMixins.FILE))) {
                command.addAll(AGENT_ARCHIVING);
            }
            // Lets the baked launcher check that the archive was used (jdk.internal.misc.CDS).
            command.add("--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED");
        }

        command.add("@" + files.argsFile());
        command.add("-D" + AGENT_PROPERTY + "=true");
        command.add(in.client() ? "prebake.runtime.BakedClientMain" : "prebake.runtime.BakedServerMain");
        return command;
    }

    /**
     * NeoForge's launch again (same JVM arguments and main class) with the class data archive and the agent in baked
     * mode. The JVM arguments go in a file: NeoForge's module path and libraries alone are long, and may have come in
     * an argument file. The game arguments go in the environment ({@link #environment}), as for Fabric, and the
     * agent hands them to BootstrapLauncher's main method; it also needs the side before it sees them.
     */
    static List<String> neoForgeCommand(LaunchInputs in, AgentFiles files) throws IOException {
        return neoForgeCommand(in, files, List.of(), AgentFiles.RELAUNCH_ARGS);
    }

    /** {@link #neoForgeCommand}, with more JVM arguments (which replace the launch's logging configuration). */
    private static List<String> neoForgeCommand(LaunchInputs in, AgentFiles files, List<String> extraJvmArgs, String argsName)
            throws IOException {
        List<String> jvmArgs = new ArrayList<>();
        boolean ownLogging = extraJvmArgs.stream().anyMatch(Relauncher::isLoggingOption);

        for (String arg : in.jvmArgs()) {
            if (!isOwnAgent(arg, in) && !isClassDataOption(arg) && !arg.startsWith("-Djava.class.path=")
                    && !arg.startsWith("-D" + Settings.DIR + "=") && !(ownLogging && isLoggingOption(arg))) {
                jvmArgs.add(arg);
            }
        }

        addClassDataOptions(jvmArgs, files);
        // The agent only patches a few of NeoForge's classes, which the archive leaves out; every other class is
        // archived as NeoForge defines it.
        jvmArgs.addAll(AGENT_ARCHIVING);
        jvmArgs.addAll(extraJvmArgs);
        jvmArgs.add("-javaagent:" + in.agentJar() + "=" + NeoForgeAgent.BAKED);
        jvmArgs.add("-D" + Settings.DIR + "=" + files.dir);
        jvmArgs.add("-D" + NeoForgeAgent.SIDE_PROPERTY + "=" + in.side());
        jvmArgs.add("-D" + AGENT_PROPERTY + "=true");

        if (!in.classPath().isEmpty()) {
            jvmArgs.add("-cp");
            jvmArgs.add(String.join(File.pathSeparator, in.classPath()));
        }

        Path argsFile = files.file(in.side() + "-" + argsName);
        Files.createDirectories(files.dir);
        files.write(argsFile.getFileName().toString(), ArgFiles.format(jvmArgs));

        List<String> command = new ArrayList<>();
        command.add(in.javaCommand().toString());
        command.add("@" + argsFile);
        command.add(in.mainClass());
        return command;
    }

    /**
     * The baked game, started hidden once so that the JVM saves the class data archive at its exit, before the player's
     * own start ({@link AutoBake}): the baked game's command with the class data archive, the agent in
     * {@link Training} mode, and a logging configuration that leaves the game's log files alone and logs to the
     * console, which {@link AutoBake} keeps in a file of the bake directory.
     */
    static List<String> trainingCommand(LaunchInputs in, AgentFiles files) throws IOException {
        Files.createDirectories(files.dir);
        files.write(AgentFiles.LOG_CONFIG, BackgroundBake.BAKE_LOG_CONFIG);
        List<String> extra = List.of("-D" + Training.PROPERTY + "=true",
                "-Dlog4j2.configurationFile=" + files.file(AgentFiles.LOG_CONFIG));

        if (in.loader() == Loader.NEOFORGE) return neoForgeCommand(in, files, extra, AgentFiles.TRAINING_ARGS);

        List<String> command = new ArrayList<>(command(in, files, true));
        command.removeIf(arg -> isLoggingOption(arg) || AGENT_ARCHIVING.contains(arg));
        List<String> agent = new ArrayList<>(AGENT_ARCHIVING);
        agent.addAll(extra);
        agent.add("-javaagent:" + in.agentJar() + "=" + Agent.TRAINING);
        command.addAll(command.size() - 1, agent); // before the main class
        return command;
    }

    /**
     * The hidden start's environment: the game arguments without those that join a world or a server, and OpenAL's
     * silent output, so that the title screen's music does not play from nowhere.
     */
    static Map<String, String> trainingEnvironment(LaunchInputs in) {
        Map<String, String> environment = environment(in, withoutQuickPlay(in.gameArgs()));
        environment.put("ALSOFT_DRIVERS", "null");
        environment.put(PARENT_ENV, Long.toString(ProcessHandle.current().pid()));
        CrashReporters.turnOff(environment); // closing it is no crash
        return environment;
    }

    static List<String> withoutQuickPlay(List<String> gameArgs) {
        List<String> result = new ArrayList<>();

        for (int i = 0; i < gameArgs.size(); i++) {
            String arg = gameArgs.get(i);

            if (QUICK_PLAY_ARGS.contains(arg)) {
                i++; // and its value
            } else if (arg.equals("--fullscreen") || QUICK_PLAY_ARGS.stream().anyMatch(name -> arg.startsWith(name + "="))) {
                continue;
            } else {
                result.add(arg);
            }
        }

        return result;
    }

    static boolean isLoggingOption(String arg) {
        return arg.startsWith("-Dlog4j.configurationFile=") || arg.startsWith("-Dlog4j2.configurationFile=");
    }

    /**
     * The JVM saves the classes it loaded when it exits, and maps them on later starts. It checks the archive itself
     * and makes a new one when the JDK or the class path changes; a new bake deletes it. When this launch saves it,
     * mods' exit watchdogs get the time for it, unless the player set theirs ({@code command} holds the player's JVM
     * arguments).
     */
    static void addClassDataOptions(List<String> command, AgentFiles files) {
        if (!Files.exists(files.cdsArchive())) {
            EXIT_WATCHDOGS.forEach((property, seconds) -> {
                if (command.stream().noneMatch(arg -> arg.startsWith("-D" + property + "="))) {
                    command.add("-D" + property + "=" + seconds);
                }
            });
        }

        command.add("-XX:+AutoCreateSharedArchive");
        command.add("-XX:SharedArchiveFile=" + files.cdsArchive());
        // The JVM warns about every class it cannot archive (from signed jars, for example) and about options
        // that differ from the JDK's base archive; none of it needs the player's attention.
        command.add("-Xlog:cds*=off");
        if (Runtime.version().feature() >= 25) command.add("-Xlog:aot*=off");
    }

    static Map<String, String> environment(LaunchInputs in) {
        return environment(in, in.gameArgs());
    }

    private static Map<String, String> environment(LaunchInputs in, List<String> gameArgs) {
        Map<String, String> environment = new HashMap<>(System.getenv());
        JVM_OPTION_VARIABLES.forEach(environment::remove);
        environment.remove(PARENT_ENV);
        environment.put(EncodedArgs.ENV, EncodedArgs.encode(gameArgs));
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

    private static void runChild(LaunchInputs in, List<String> command, Map<String, String> environment, String fallback) {
        ProcessBuilder builder = new ProcessBuilder(command).directory(in.workDir().toFile()).inheritIO();
        builder.environment().clear();
        builder.environment().putAll(environment);
        builder.environment().put(PARENT_ENV, Long.toString(ProcessHandle.current().pid()));

        Process game;

        try {
            game = builder.start();
        } catch (IOException e) {
            Log.warn("cannot start the baked game; " + fallback, e);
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
        dropFlightRecordings();
        System.exit(status);
    }

    /**
     * The game JVM has the player's JVM options, so a flight recording the player started records the game there.
     * This JVM, which only waited for it, has the same recording: written at exit to the same file, it would replace
     * the game's. Clearing the destination first keeps {@code close} from writing it.
     */
    static void dropFlightRecordings() {
        if (ManagementFactory.getRuntimeMXBean().getInputArguments().stream().noneMatch(arg -> arg.startsWith("-XX:StartFlightRecording"))) {
            return;
        }

        try {
            for (Recording recording : FlightRecorder.getFlightRecorder().getRecordings()) {
                recording.setDestination(null);
                recording.setDumpOnExit(false);
                recording.close();
            }
        } catch (IOException | RuntimeException | LinkageError e) {
            Log.warn("cannot drop the launcher's own flight recording; the game's recording may be overwritten", e);
        }
    }
}
