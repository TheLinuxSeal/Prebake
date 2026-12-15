package prebake.agent;

import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;

import prebake.baker.DefinedClassRecorder;

/**
 * The Java agent in prebake.jar ({@code Premain-Class}).
 *
 * <ul>
 *   <li>{@code -javaagent:prebake.jar}, added to a Fabric launch: before Fabric starts, {@link LaunchHook} runs
 *       the baked game if the bake matches this launch, or else lets Fabric start as usual and bakes when the game
 *       exits.</li>
 *   <li>{@code -javaagent:prebake.jar=--force-rebake}: the same, but this launch does not use the bake and bakes
 *       again when the game exits, for changes the fingerprint does not see (mod configuration files).</li>
 *   <li>{@code -javaagent:prebake.jar=bake}: the bake JVM, which records classes defined while baking
 *       ({@link DefinedClassRecorder}).</li>
 * </ul>
 */
public final class Agent {
    static final String BAKE_ARGUMENT = "bake";
    static final String FORCE_REBAKE = "--force-rebake";

    private Agent() {
    }

    public static void premain(String arguments, Instrumentation instrumentation) {
        if (BAKE_ARGUMENT.equals(arguments)) {
            DefinedClassRecorder.install(instrumentation);
            return;
        }

        try {
            Log.init();

            Options options = Options.parse(arguments);
            for (String unknown : options.unknown()) {
                Log.info("ignoring unknown option " + unknown + " (known: " + FORCE_REBAKE + ")");
            }

            if (!Settings.enabled()) {
                Log.info("disabled (-D" + Settings.ENABLED + "=false); the game starts with Fabric as usual");
                return;
            }

            LaunchHook.forceRebake = options.forceRebake();
            instrumentation.addTransformer(new KnotMainPatcher(instrumentation), false);
        } catch (Throwable t) {
            Log.warn("cannot install the launch hook; the game starts with Fabric as usual", t);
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
