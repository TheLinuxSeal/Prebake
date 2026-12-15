package prebake.agent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/**
 * Makes Knot's main classes call {@link LaunchHook} first. Every Fabric launch goes through one of them, whether
 * the launcher names it as the main class or calls it from its own (Prism Launcher's {@code EntryPoint}), and it
 * receives the real game arguments, which some launchers pass on standard input rather than the command line.
 */
final class KnotMainPatcher implements ClassFileTransformer {
    static final String CLIENT = "net/fabricmc/loader/impl/launch/knot/KnotClient";
    static final String SERVER = "net/fabricmc/loader/impl/launch/knot/KnotServer";
    static final String HOOK = "prebake/agent/LaunchHook";

    private final Instrumentation instrumentation;
    private volatile boolean done;

    KnotMainPatcher(Instrumentation instrumentation) {
        this.instrumentation = instrumentation;
    }

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (done || classBeingRedefined != null || className == null) return null;

        String hook = className.equals(CLIENT) ? "client" : className.equals(SERVER) ? "server" : null;
        if (hook == null) return null;

        done = true;
        // Only one Knot main class runs per JVM; without a transformer, the JVM stops handing class bytes to Java.
        instrumentation.removeTransformer(this);

        try {
            if (!seesHook(loader)) {
                Log.warn("Fabric is loaded by a class loader that cannot see prebake.jar; starting with Fabric as usual", null);
                return null;
            }

            byte[] patched = MainPatch.insertCall(classfileBuffer, HOOK, hook);
            if (patched == null) Log.warn("unexpected layout of " + className + "; starting with Fabric as usual", null);
            return patched;
        } catch (Throwable t) {
            Log.warn("cannot patch " + className + "; starting with Fabric as usual", t);
            return null;
        }
    }

    /** The patched class resolves the hook through its own loader; the agent jar is on the system class path. */
    private static boolean seesHook(ClassLoader loader) {
        ClassLoader system = ClassLoader.getSystemClassLoader();

        for (ClassLoader current = loader; current != null; current = current.getParent()) {
            if (current == system) return true;
        }

        return false;
    }
}
