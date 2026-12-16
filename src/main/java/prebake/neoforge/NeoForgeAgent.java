package prebake.neoforge;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import prebake.agent.BakeRecord;
import prebake.agent.Log;
import prebake.agent.Training;
import prebake.baker.DefinedClassRecorder;
import prebake.runtime.MixinPlugins;

/**
 * The agent on a NeoForge launch (NeoForge 21.x for Minecraft 1.21.1: BootstrapLauncher, ModLauncher 11, FML 4).
 *
 * <p>With {@code -javaagent:prebake.jar} alone, {@code prebake.agent.LaunchHook} decides at BootstrapLauncher's main
 * method, as for Fabric: run the bake ({@link #startBaked}, or the same launch again with the class data archive in
 * {@link #BAKED} mode), or start as usual and bake in the background after the game exits ({@link #BACKGROUND_BAKE}).
 *
 * <p>Modes, after {@code -javaagent:prebake.jar=}:
 * <ul>
 *   <li>{@code bake}: starts NeoForge as usual, bakes just before Minecraft would start, and exits
 *       ({@link NeoForgeBake}).</li>
 *   <li>{@code baked}: starts NeoForge with the bake standing in for ModLauncher's transformers ({@link BakedClasses}),
 *       and without Mixin.</li>
 *   <li>{@code background-bake}: {@code bake}, started by the agent, which also records the result for the next
 *       launch.</li>
 * </ul>
 * The bake directory is {@code -Dprebake.dir}, or {@code .prebake} in the working directory.
 */
public final class NeoForgeAgent {
    public static final String BAKE = "bake";
    public static final String BAKED = "baked";
    public static final String BACKGROUND_BAKE = "background-bake";
    public static final String MAIN_CLASS = "cpw.mods.bootstraplauncher.BootstrapLauncher";
    /** The side, for a launch whose arguments are not on its command line (the agent's relaunch). */
    public static final String SIDE_PROPERTY = "prebake.side";

    private static volatile Instrumentation instrumentation;

    private NeoForgeAgent() {
    }

    /** Whether this JVM runs NeoForge's BootstrapLauncher, which every NeoForge 21.x launch starts with. */
    public static boolean isNeoForgeLaunch() {
        String command = System.getProperty("sun.java.command", "");
        return command.equals(MAIN_CLASS) || command.startsWith(MAIN_CLASS + " ");
    }

    /** {@code client} or {@code server}: {@value #SIDE_PROPERTY}, else from {@code --launchTarget} (forgeclient, ...). */
    public static String side() {
        String side = System.getProperty(SIDE_PROPERTY);
        if ("client".equals(side) || "server".equals(side)) return side;

        String[] words = System.getProperty("sun.java.command", "").split(" ");

        for (int i = 0; i + 1 < words.length; i++) {
            if (words[i].equals("--launchTarget")) {
                return words[i + 1].toLowerCase(Locale.ROOT).contains("server") ? "server" : "client";
            }
        }

        return "client";
    }

    static Path bakeDir() {
        String dir = System.getProperty("prebake.dir");
        return Path.of(dir != null ? dir : ".prebake").toAbsolutePath().normalize();
    }

    /** Handles the modes above and returns true, or returns false for the caller to set up the launch hook. */
    public static boolean premain(String arguments, Instrumentation instrumentation) {
        NeoForgeAgent.instrumentation = instrumentation;
        Path dir = bakeDir();
        String side = side();

        switch (arguments == null ? "" : arguments.trim()) {
            case BAKE -> {
                bake(dir, side, null);
                return true;
            }
            case BACKGROUND_BAKE -> {
                backgroundBake(dir, side);
                return true;
            }
            case BAKED -> {
                List<String> missing = missingBakeFiles(dir, side);

                if (!missing.isEmpty()) {
                    Log.warn("no NeoForge bake in " + dir + " (missing " + missing.getFirst() + "); NeoForge starts as usual", null);
                    return true;
                }

                if (Boolean.getBoolean("prebake.agent")) {
                    // Started by the agent's launch hook, which already said so, with the game arguments in the
                    // environment. Its hidden start keeps the console logging it was given, away from the game's log
                    // files.
                    boolean training = Training.active();
                    if (training) Training.install(instrumentation);
                    Hooks.setUp(Hooks.Mode.BAKED, dir, side, instrumentation);
                    instrumentation.addTransformer(NeoForgePatcher.relaunched(instrumentation, training), false);
                } else {
                    Log.info("starting NeoForge with the bake in " + dir);
                    startBaked(dir, side);
                }

                return true;
            }
            default -> {
                return false;
            }
        }
    }

    /** Patches BootstrapLauncher's main method to call {@code prebake.agent.LaunchHook.neoForge}. */
    public static ClassFileTransformer launchPatcher(Instrumentation instrumentation) {
        NeoForgeAgent.instrumentation = instrumentation;
        return NeoForgePatcher.launch(instrumentation);
    }

    /** Sets this JVM up to run the bake; NeoForge must not have loaded its transforming class loader yet. */
    public static void startBaked(Path dir, String side) {
        Hooks.setUp(Hooks.Mode.BAKED, dir, side, instrumentation);
        instrumentation.addTransformer(NeoForgePatcher.baked(instrumentation), false);
    }

    /** The files of a bake that are not there; the bake can run if there are none. */
    public static List<String> missingBakeFiles(Path dir, String side) {
        NeoForgeBakeFiles files = new NeoForgeBakeFiles(dir, side);
        List<String> missing = new ArrayList<>();

        for (Path file : List.of(files.classes(), files.rejected(), dir.resolve(MixinPlugins.FILE_NAME))) {
            if (!Files.isRegularFile(file)) missing.add(file.toString());
        }

        return missing;
    }

    /**
     * The bake JVM: records the classes defined while baking, and bakes at FML's launch handler. With a
     * {@code fingerprint}, also records the result for the agent ({@link Hooks#beforeTarget}).
     */
    private static void bake(Path dir, String side, String fingerprint) {
        DefinedClassRecorder.install(instrumentation);
        Hooks.setUp(Hooks.Mode.BAKE, dir, side, instrumentation);
        Hooks.recordFor(fingerprint);
        // The background bake logs to bake.log only (see prebake.agent.BackgroundBake), and FML must not change that.
        instrumentation.addTransformer(NeoForgePatcher.bake(instrumentation, fingerprint != null), false);
    }

    /**
     * The background bake: takes the fingerprint of the launch as of the start, so that mods changed while baking
     * make the next launch bake again. If NeoForge stops before it gets to bake, the bake failed.
     */
    private static void backgroundBake(Path dir, String side) {
        Log.info("bake started at " + Instant.now());
        String fingerprint;

        try {
            fingerprint = BakeRecord.fingerprint(dir);
        } catch (Exception e) {
            Log.warn("cannot read the launch this bake is for; baking without recording the result", e);
            fingerprint = null;
        }

        bake(dir, side, fingerprint);

        if (fingerprint != null) {
            String failed = fingerprint;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                // Runs only on an exit before the bake: after it, Hooks halts the JVM, which skips shutdown hooks.
                Log.info("NeoForge stopped before it would start Minecraft, so there was nothing to bake");
                Hooks.record(dir, failed, 1);
            }, "prebake bake result"));
        }
    }
}
