package prebake.baker;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Java agent for the bake JVM ({@code -javaagent:prebake.jar=bake}) that keeps the bytes of every class defined while
 * baking.
 *
 * <p>Some mixin tooling defines classes while mixins are applied instead of shipping them; MixinExtras, for
 * example, generates its {@code LocalRef} implementations for {@code @Local} captures. Such classes exist in no
 * jar, so the baker takes them from here when transformed code refers to them.
 */
public final class DefinedClassRecorder implements ClassFileTransformer {
    private static final Map<String, byte[]> DEFINED = new ConcurrentHashMap<>();
    private static volatile boolean installed;

    private DefinedClassRecorder() {
    }

    /** Called by {@code prebake.agent.Agent} in the bake JVM ({@code -javaagent:prebake.jar=bake}). */
    public static void install(Instrumentation instrumentation) {
        instrumentation.addTransformer(new DefinedClassRecorder(), false);
        installed = true;
    }

    static boolean installed() {
        return installed;
    }

    /** Bytes of a class defined in this JVM by a non-JDK class loader, or null. */
    public static byte[] get(String binaryName) {
        return DEFINED.get(binaryName);
    }

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (className != null
                && classBeingRedefined == null
                && loader != null
                && loader != ClassLoader.getPlatformClassLoader()) {
            DEFINED.putIfAbsent(className.replace('/', '.'), classfileBuffer);
        }

        return null; // never changes anything
    }
}
