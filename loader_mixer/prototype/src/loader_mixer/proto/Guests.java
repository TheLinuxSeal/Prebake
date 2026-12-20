package loader_mixer.proto;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** The loaders that Prebake runs in NeoForge's game, if it has them in its bake. Prebake is not a mod, so this is by reflection. */
public final class Guests {
    private static final Class<?> PREBAKE = prebake();

    private Guests() {}

    private static Class<?> prebake() {
        try {
            return Class.forName("prebake.neoforge.Hooks", true, ClassLoader.getSystemClassLoader());
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    public static boolean arePresent() {
        try {
            return PREBAKE != null && (boolean) PREBAKE.getMethod("hasGuests").invoke(null);
        } catch (ReflectiveOperationException e) {
            return false; // an older Prebake
        }
    }

    /** @param game Minecraft's main object, or null on a server */
    public static void start(Object game) {
        try {
            Method start = PREBAKE.getMethod("startGuests", Object.class);
            start.invoke(null, game);
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof RuntimeException cause ? cause : new IllegalStateException(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
