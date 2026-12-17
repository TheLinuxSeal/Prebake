package prebake.agent;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import prebake.baker.DefinedClassRecorder;
import prebake.neoforge.NeoForgeAgent;
import prebake.runtime.LiveMixins;
import prebake.runtime.LiveMixinsAgent;
import prebake.util.BakeFiles;

/**
 * The Java agent in prebake.jar ({@code Premain-Class}).
 *
 * <ul>
 *   <li>{@code -javaagent:prebake.jar}, added to a Fabric or NeoForge launch: before the loader starts,
 *       {@link LaunchHook} runs the baked game if the bake matches this launch, or else lets the loader start as
 *       usual and bakes when the game exits.</li>
 *   <li>{@code -javaagent:prebake.jar=--force-rebake}: the same, but this launch does not use the bake and bakes
 *       again when the game exits, for changes the fingerprint does not see (mod configuration files).</li>
 *   <li>{@code -javaagent:prebake.jar=bake}: the bake JVM, which records classes defined while baking
 *       ({@link DefinedClassRecorder}).</li>
 *   <li>{@code -javaagent:prebake.jar=training}: the baked game's hidden start, which saves the class data archive
 *       ({@link Training}).</li>
 * </ul>
 * On NeoForge, {@link NeoForgeAgent} handles the bake JVM's modes.
 */
public final class Agent {
    static final String BAKE_ARGUMENT = "bake";
    /** Fabric: the baked game's hidden start ({@link Training}); NeoForge's has {@code -Dprebake.training=true}. */
    static final String TRAINING = "training";
    /** Training runs for native executables ({@code PREBAKE_TRACE=1}): {@link TrainingClassRecorder}. */
    static final String NATIVE_TRAINING = "native-training";
    static final String FORCE_REBAKE = "--force-rebake";

    private Agent() {
    }

    public static void premain(String arguments, Instrumentation instrumentation) {
        boolean neoForge = NeoForgeAgent.isNeoForgeLaunch();
        Loader loader = neoForge ? Loader.NEOFORGE : Loader.FABRIC;

        if (!neoForge && BAKE_ARGUMENT.equals(arguments)) {
            DefinedClassRecorder.install(instrumentation);
            LiveMixinsAgent.install(instrumentation, false);
            return;
        }

        // A baked game whose bake left mixins for the launch (-Dprebake.ignoreMixins).
        if (!neoForge && LiveMixins.AGENT_ARGUMENT.equals(arguments)) {
            LiveMixinsAgent.install(instrumentation, true);
            return;
        }

        if (NATIVE_TRAINING.equals(arguments)) {
            String bakeDir = System.getProperty("prebake.bakeDir");
            boolean titleScreen = !neoForge && Training.active();
            if (bakeDir != null) {
                TrainingClassRecorder.install(instrumentation, Path.of(bakeDir).resolve(BakeFiles.DEFINED_CLASSES_DIR));
                markTitleScreenTraining(Path.of(bakeDir), titleScreen);
            }
            if (titleScreen) {
                Log.init();
                Training.install(instrumentation, "The game starts hidden for a training run up to the title screen. It "
                        + "closes when it has loaded; type " + Training.SHOW + " and Enter to see its window.");
            }
            return;
        }

        if (!neoForge && TRAINING.equals(arguments)) {
            Log.init();
            if (Training.active()) Training.install(instrumentation);
            return;
        }

        try {
            Log.init();
            if (neoForge && NeoForgeAgent.premain(arguments, instrumentation)) return;

            Options options = Options.parse(arguments);
            for (String unknown : options.unknown()) {
                Log.info("ignoring unknown option " + unknown + " (known: " + FORCE_REBAKE + ")");
            }

            if (!Settings.enabled()) {
                Log.info("disabled (-D" + Settings.ENABLED + "=false); " + loader.asUsual());
                return;
            }

            LaunchHook.forceRebake = options.forceRebake();
            // A launcher may start the game from its own main class (Prism Launcher does): then whichever loader's
            // main class gets loaded calls the hook.
            instrumentation.addTransformer(NeoForgeAgent.launchPatcher(instrumentation), false);
            if (!neoForge) instrumentation.addTransformer(new KnotMainPatcher(instrumentation), false);
        } catch (Throwable t) {
            Log.warn("cannot install the launch hook; " + loader.asUsual(), t);
        }
    }

    /**
     * Marks the native training data as coming from a run that stopped at the title screen
     * ({@link BakeFiles#TITLE_SCREEN_TRAINING}), or clears the mark for a run in which the player could go further.
     */
    static void markTitleScreenTraining(Path bakeDir, boolean titleScreen) {
        Path mark = bakeDir.resolve(BakeFiles.TITLE_SCREEN_TRAINING);

        try {
            if (titleScreen) {
                Files.createDirectories(mark.getParent());
                Files.writeString(mark, """
                        A training run (PREBAKE_TRACE=title) stopped at the title screen. prebake native adds what the
                        game needs beyond it. A PREBAKE_TRACE=1 run removes this file.
                        """, StandardCharsets.UTF_8);
            } else {
                Files.deleteIfExists(mark);
            }
        } catch (IOException e) {
            System.err.println("[prebake] cannot " + (titleScreen ? "write " : "delete ") + mark + ": " + e);
        }
    }

    /** The options after {@code -javaagent:prebake.jar=}, separated by commas. */
    record Options(boolean forceRebake, List<String> unknown) {
        static Options parse(String arguments) {
            boolean forceRebake = false;
            List<String> unknown = new ArrayList<>();

            if (arguments != null) {
                for (String option : arguments.split(",")) {
                    String name = option.trim();
                    if (name.isEmpty()) continue;

                    if (name.equals(FORCE_REBAKE) || name.equals(FORCE_REBAKE.substring(2))) {
                        forceRebake = true;
                    } else {
                        unknown.add(name);
                    }
                }
            }

            return new Options(forceRebake, List.copyOf(unknown));
        }
    }
}
