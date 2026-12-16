package prebake.agent;

import java.lang.instrument.ClassFileTransformer;
import java.nio.charset.StandardCharsets;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.Set;

/**
 * The hidden start's class patcher ({@link Training}): sees every class the game defines, and has
 * {@link TrainingPatches} patch those that call GLFW or SDL, and Minecraft's main class. Classes it patches are not part of
 * the class data archive (the JVM leaves out classes an agent changed), so later launches get them unpatched.
 *
 * <p>This class must not use ASM, for the same reason as {@code prebake.neoforge.NeoForgePatcher}: the JVM loads it
 * in premain.
 */
final class TrainingPatcher implements ClassFileTransformer {
    /**
     * The classes with Minecraft's {@code setScreen}: its main class, in Mojang's names and in Fabric's intermediary
     * names, and from 26.4 its {@code Gui}.
     */
    static final Set<String> MINECRAFT = Set.of("net/minecraft/client/Minecraft", "net/minecraft/class_310", "net/minecraft/client/gui/Gui");
    private static final byte[] GLFW = TrainingPatches.GLFW_NAME.getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] SDL = TrainingPatches.SDL_PREFIX.getBytes(StandardCharsets.ISO_8859_1);
    private static final List<String> SKIPPED = List.of("java/", "javax/", "jdk/", "sun/", "com/sun/", "org/lwjgl/",
            "org/objectweb/asm/", "prebake/");

    @Override
    public byte[] transform(Module module, ClassLoader loader, String className, Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        Training.classDefined();
        if (classBeingRedefined != null || className == null) return null;

        for (String prefix : SKIPPED) {
            if (className.startsWith(prefix)) return null;
        }

        if (!MINECRAFT.contains(className) && !contains(classfileBuffer, GLFW) && !contains(classfileBuffer, SDL)) return null;

        try {
            return TrainingPatches.patch(classfileBuffer, className);
        } catch (Throwable t) {
            Log.warn("cannot patch " + className + " for the hidden start; its window may show", t);
            return null;
        }
    }

    static boolean contains(byte[] bytes, byte[] part) {
        outer:
        for (int i = 0, last = bytes.length - part.length; i <= last; i++) {
            for (int j = 0; j < part.length; j++) {
                if (bytes[i + j] != part[j]) continue outer;
            }

            return true;
        }

        return false;
    }
}
