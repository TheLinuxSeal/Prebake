package prebake.agent;

import java.lang.reflect.Proxy;

/**
 * Signal handling for the launching JVM while it waits for the baked game as a child process. It goes through
 * reflection because {@code sun.misc.Signal} is unsupported API (still present in every JDK).
 */
final class Signals {
    private Signals() {
    }

    /**
     * Ctrl+C in a terminal reaches both processes. The child, the game, shuts down cleanly on it; the parent must not
     * exit before it, or the terminal would return to the prompt while the game is still saving.
     */
    static void ignoreInterrupt() {
        try {
            Class<?> signal = Class.forName("sun.misc.Signal");
            Class<?> handler = Class.forName("sun.misc.SignalHandler");
            Object ignore = handler.getField("SIG_IGN").get(null);
            signal.getMethod("handle", signal, handler).invoke(null, signal.getConstructor(String.class).newInstance("INT"), ignore);
        } catch (Throwable t) {
            // Not supported here; the parent then exits on Ctrl+C as before, and the child still stops.
        }
    }

    /** Runs {@code action} when this process is asked to terminate (SIGTERM), instead of exiting right away. */
    static void onTerminate(Runnable action) {
        try {
            Class<?> signal = Class.forName("sun.misc.Signal");
            Class<?> handler = Class.forName("sun.misc.SignalHandler");
            Object proxy = Proxy.newProxyInstance(Signals.class.getClassLoader(), new Class<?>[] {handler}, (self, method, args) ->
                    switch (method.getName()) {
                        case "handle" -> {
                            action.run();
                            yield null;
                        }
                        case "hashCode" -> System.identityHashCode(self);
                        case "equals" -> self == args[0];
                        default -> "prebake TERM handler";
                    });
            signal.getMethod("handle", signal, handler).invoke(null, signal.getConstructor(String.class).newInstance("TERM"), proxy);
        } catch (Throwable t) {
            // Not supported here (Windows has no SIGTERM); the child then outlives a terminated parent until its
            // watchdog notices.
        }
    }
}
