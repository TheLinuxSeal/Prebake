package prebake.agent;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * The baked game's hidden first start ({@code -Dprebake.training=true}, with the agent), which {@link AutoBake} runs
 * before the player's own so that the JVM saves the class data archive when it exits. The JDK calls this a training
 * run.
 *
 * <p>The game's window stays hidden: {@link TrainingPatches} has the game's GLFW calls ask {@link #event} first. A line
 * {@value #SHOW} on standard input shows it, for a player who wants to see what the game does. Once the game has
 * shown its first screen (the title screen, or whatever a mod or a first start puts first) and has stopped loading
 * classes for a moment, it is asked to close, as if the player had closed its window, and the JVM saves the archive.
 * When standard input ends, the launch that started this game is gone, and the game stops at once.
 */
public final class Training {
    public static final String PROPERTY = "prebake.training";
    /** A line on standard input that shows the game's window. */
    public static final String SHOW = "show";

    /** After the title screen or the end of the loading screen, the game closes once it has loaded no class for this long... */
    static final long QUIET_NANOS = TimeUnit.SECONDS.toNanos(3);
    /**
     * ...and after another screen, this long: mods and NeoForge show screens while the game still loads (NeoForge
     * 1.21.1 a {@code GenericMessageScreen}), and only a pause in class loading says that loading is over.
     */
    static final long OTHER_SCREEN_QUIET_NANOS = TimeUnit.SECONDS.toNanos(10);
    /** Minecraft's title screen, in Mojang's names and in Fabric's intermediary names. */
    private static final java.util.Set<String> TITLE_SCREENS = java.util.Set.of("net.minecraft.client.gui.screens.TitleScreen",
            "net.minecraft.class_442");
    /**
     * ...or this long after the first screen at the latest, for a game in which something keeps loading classes. Long,
     * since a mod may show a screen while the game is still loading.
     */
    static final long SCREEN_NANOS = TimeUnit.SECONDS.toNanos(120);
    /** Without a screen that the agent recognizes, the game closes once it has loaded no class for this long. */
    static final long NO_SCREEN_QUIET_NANOS = TimeUnit.SECONDS.toNanos(30);
    /**
     * A game that has not opened its window is ended once it has loaded no class for this long: it is likely waiting
     * on an error message, which the player's own start then shows.
     */
    static final long NO_WINDOW_QUIET_NANOS = TimeUnit.SECONDS.toNanos(120);
    /** How long the game gets to close by itself before the JVM exits. */
    static final long CLOSE_NANOS = TimeUnit.SECONDS.toNanos(60);

    private static volatile boolean hidden = true;
    private static volatile boolean showRequested;
    private static volatile boolean closeRequested;
    /** Set with the first close request: screens from then on are the game shutting down. */
    private static volatile boolean closing;
    private static volatile long window;
    private static volatile long windowAt;
    private static volatile long screenAt;
    private static volatile String firstScreen;
    private static volatile boolean titleScreen;
    private static volatile boolean loadingScreenGone;
    private static volatile long lastClassAt = System.nanoTime();

    private Training() {
    }

    public static boolean active() {
        return Boolean.getBoolean(PROPERTY);
    }

    /** In premain: hides the game's window, and closes the game once it has loaded. */
    public static void install(Instrumentation instrumentation) {
        install(instrumentation, "The game starts hidden, so the JVM can save the class data archive. It closes when it has loaded.");
    }

    /** As {@link #install(Instrumentation)}, saying why with {@code message}. */
    public static void install(Instrumentation instrumentation, String message) {
        instrumentation.addTransformer(new TrainingPatcher(), false);
        daemon("prebake training control", Training::readControl);
        daemon("prebake training watch", Training::watch);
        Log.info(message);
    }

    static void classDefined() {
        lastClassAt = System.nanoTime();
    }

    /**
     * What the patched GLFW calls and Minecraft's {@code setScreen} ask or report ({@link TrainingPatches}), by
     * reflection: they live in other class loaders and modules.
     *
     * <ul>
     *   <li>{@code hidden}: 1 while the window is to stay hidden, else 0;</li>
     *   <li>{@code window}: the game's window was created ({@code argument}: its handle);</li>
     *   <li>{@code screen}: the game shows a screen ({@code argument}: the screen, or null);</li>
     *   <li>{@code show-now}, {@code close-now}: on the thread that polls window events, the window to show or to
     *       close now, or 0.</li>
     * </ul>
     */
    public static long event(String name, Object argument) {
        switch (name) {
            case "hidden" -> {
                return hidden ? 1 : 0;
            }
            case "window" -> {
                if (window == 0 && argument instanceof Long handle && handle != 0) {
                    window = handle;
                    windowAt = System.nanoTime();
                }

                return 0;
            }
            case "overlay" -> {
                if (argument == null && window != 0 && !loadingScreenGone) {
                    loadingScreenGone = true;
                    Log.info("The game's loading screen is gone, " + secondsSinceWindow() + " s after its window opened.");
                }

                return 0;
            }
            case "screen" -> {
                if (argument == null || window == 0 || closing) return 0;
                Log.info("The game shows " + argument.getClass().getName() + ", " + secondsSinceWindow() + " s after its window opened.");

                if (firstScreen == null) {
                    firstScreen = argument.getClass().getName();
                    screenAt = System.nanoTime();
                }

                if (!titleScreen && isTitleScreen(argument.getClass())) {
                    titleScreen = true;
                    firstScreen = argument.getClass().getName();
                }

                return 0;
            }
            case "show-now" -> {
                if (!showRequested || window == 0) return 0;
                showRequested = false;
                return window;
            }
            case "close-now" -> {
                if (!closeRequested || window == 0) return 0;
                closeRequested = false;
                return window;
            }
            default -> {
                return 0;
            }
        }
    }

    private static long secondsSinceWindow() {
        return TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - windowAt);
    }

    /** The title screen, or a mod's screen that extends it (main menu mods). */
    private static boolean isTitleScreen(Class<?> screen) {
        for (Class<?> type = screen; type != null; type = type.getSuperclass()) {
            if (TITLE_SCREENS.contains(type.getName())) return true;
        }

        return false;
    }

    /** For tests: back to the state of a new hidden start. */
    static void reset() {
        hidden = true;
        showRequested = false;
        closeRequested = false;
        closing = false;
        window = 0;
        windowAt = 0;
        screenAt = 0;
        firstScreen = null;
        titleScreen = false;
        loadingScreenGone = false;
        lastClassAt = System.nanoTime();
    }

    /** For tests: what a {@value #SHOW} line does. */
    static void requestShow() {
        hidden = false;
        showRequested = true;
    }

    /** For tests and {@link #watch}: has the game close its window at the next event poll. */
    static void requestClose() {
        closing = true;
        closeRequested = true;
    }

    static boolean stuckWithoutWindow(long now) {
        return window == 0 && now - lastClassAt >= NO_WINDOW_QUIET_NANOS;
    }

    /** Why the game is done loading, or null while it is not. */
    static String loaded(long now) {
        if (window == 0) return null;
        long quiet = now - lastClassAt;

        if (titleScreen || loadingScreenGone) {
            if (quiet >= QUIET_NANOS) {
                return (titleScreen ? "it shows the title screen (" + firstScreen + ")" : "its loading screen is gone")
                        + " and has loaded no class for " + TimeUnit.NANOSECONDS.toSeconds(quiet) + " s";
            }
        } else if (screenAt != 0) {
            if (quiet >= OTHER_SCREEN_QUIET_NANOS || now - screenAt >= SCREEN_NANOS) {
                return "it shows a screen (" + firstScreen + ") and has loaded no class for " + TimeUnit.NANOSECONDS.toSeconds(quiet) + " s";
            }
        } else if (quiet >= NO_SCREEN_QUIET_NANOS && now - windowAt >= NO_SCREEN_QUIET_NANOS) {
            return "it has loaded no classes for " + TimeUnit.NANOSECONDS.toSeconds(NO_SCREEN_QUIET_NANOS) + " s";
        }

        return null;
    }

    private static void watch() {
        String reason;

        while ((reason = loaded(System.nanoTime())) == null) {
            if (stuckWithoutWindow(System.nanoTime())) {
                Log.info("The game has not opened its window and has loaded no class for "
                        + TimeUnit.NANOSECONDS.toSeconds(NO_WINDOW_QUIET_NANOS) + " s: it may wait on an error message, "
                        + "which the game shows when it starts as usual. Stopping it.");
                // Not System.exit: no archive of a start that went wrong. The launch that started this game ends the
                // error message (a process of its own on Linux), now that it would come from nowhere.
                Runtime.getRuntime().halt(1);
            }

            sleep(250);
        }

        Log.info("The game has loaded: " + reason + ". Closing it.");
        requestClose();

        long asked = System.nanoTime();
        while (System.nanoTime() - asked < CLOSE_NANOS) sleep(1000);

        Log.info("The game did not close by itself; exiting.");
        System.exit(0); // the JVM still saves the archive
    }

    private static void readControl() {
        try (BufferedReader input = new BufferedReader(new InputStreamReader(new FileInputStream(FileDescriptor.in), StandardCharsets.UTF_8))) {
            String line;

            while ((line = input.readLine()) != null) {
                if (line.trim().equals(SHOW)) {
                    Log.info("Showing the game's window, as asked. It still closes when it has loaded.");
                    requestShow();
                }
            }
        } catch (IOException e) {
            // As at the end of input.
        }

        Log.info("The launch that started this game has ended; stopping the game.");
        Runtime.getRuntime().halt(1);
    }

    private static void daemon(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
