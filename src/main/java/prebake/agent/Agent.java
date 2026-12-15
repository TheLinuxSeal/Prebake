package prebake.agent;

import java.lang.instrument.Instrumentation;

import prebake.baker.DefinedClassRecorder;

/**
 * The Java agent in prebake.jar ({@code Premain-Class}).
 *
 * <ul>
 *   <li>{@code -javaagent:prebake.jar}, added to a Fabric launch: before Fabric starts, {@link LaunchHook} runs
 *       the baked game if the bake matches this launch, or else lets Fabric start as usual and bakes when the game
 *       exits.</li>
 *   <li>{@code -javaagent:prebake.jar=bake}: the bake JVM, which records classes defined while baking
 *       ({@link DefinedClassRecorder}).</li>
 * </ul>
 */
public final class Agent {
    static final String BAKE_ARGUMENT = "bake";

    private Agent() {
    }

    public static void premain(String arguments, Instrumentation instrumentation) {
        if (BAKE_ARGUMENT.equals(arguments)) {
            DefinedClassRecorder.install(instrumentation);
            return;
        }

        try {
            Log.init();

            if (!Settings.enabled()) {
                Log.info("disabled (-D" + Settings.ENABLED + "=false); the game starts with Fabric as usual");
                return;
            }

            instrumentation.addTransformer(new KnotMainPatcher(instrumentation), false);
        } catch (Throwable t) {
            Log.warn("cannot install the launch hook; the game starts with Fabric as usual", t);
        }
    }
}
