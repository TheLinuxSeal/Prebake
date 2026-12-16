package prebake.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.sdl.SDLEvents;
import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.sdl.SDL_Event;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

class TrainingTest {
    /** Calls GLFW as a game does; patched as the hidden start patches it. */
    public static final class GameWindow {
        private GameWindow() {
        }

        public static long open() {
            return GLFW.glfwCreateWindow(854, 480, "Minecraft", 7L, 0L);
        }

        public static void show(long window) {
            GLFW.glfwShowWindow(window);
            GLFW.glfwFocusWindow(window);
        }

        public static void fullScreen(long window) {
            GLFW.glfwSetWindowMonitor(window, 9L, 0, 0, 1920, 1080, 60);
        }

        public static void vsync() {
            GLFW.glfwSwapInterval(1);
        }

        public static void frame() {
            GLFW.glfwPollEvents();
        }

        public static int unrelated(int a) {
            return a * 2;
        }
    }

    /** Calls SDL as Minecraft does from 26.1; patched as the hidden start patches it. */
    public static final class SdlGameWindow {
        private static final long SDL_WINDOW_FULLSCREEN = 0x1;
        private static final long SDL_WINDOW_OPENGL = 0x2;
        private static final long SDL_WINDOW_HIDDEN = 0x8;

        private SdlGameWindow() {
        }

        public static long open() {
            return SDLVideo.SDL_CreateWindow("Minecraft", 854, 480, SDL_WINDOW_OPENGL | SDL_WINDOW_FULLSCREEN);
        }

        /** A window that the game itself keeps hidden, as Minecraft 26.4's renderer does before its own. */
        public static long utility() {
            return SDLVideo.SDL_CreateWindow("Utility", 320, 480, SDL_WINDOW_OPENGL | SDL_WINDOW_HIDDEN) + 1;
        }

        /** Minecraft 26.4's own: created hidden, then shown. */
        public static boolean showHidden() {
            long window = SDLVideo.SDL_CreateWindow("Minecraft", 854, 480, SDL_WINDOW_OPENGL | SDL_WINDOW_HIDDEN | 0x20);
            return SDLVideo.SDL_ShowWindow(window);
        }

        public static boolean show(long window) {
            return SDLVideo.SDL_ShowWindow(window) & SDLVideo.SDL_SetWindowFullscreen(window, true);
        }

        public static void vsync() {
            SDLVideo.SDL_GL_SetSwapInterval(1);
        }

        /** Handles the events there are, as Minecraft's event loop does; returns how many. */
        public static int frame(SDL_Event event) {
            int events = 0;
            while (SDLEvents.SDL_PollEvent(event)) events++;
            return events;
        }
    }

    @BeforeEach
    void reset() {
        Training.reset();
        GLFW.CALLS.clear();
        SDLVideo.CALLS.clear();
        SDLEvents.pending = 0;
    }

    @Test
    void hiddenWindowUntilAskedThenClosedWhenLoaded() throws Exception {
        Class<?> game = patchedGameWindow();

        // Created invisible and windowed, though the game asked for a monitor (full screen would show it).
        assertEquals(GLFW.WINDOW, call(game, "open"));
        assertEquals(List.of("hint 20004 0", "create 854x480 Minecraft monitor 0"), takeCalls());

        call(game, "show", GLFW.WINDOW);
        call(game, "fullScreen", GLFW.WINDOW);
        call(game, "vsync");
        call(game, "frame");
        assertEquals(List.of("swap interval 0", "poll"), takeCalls());

        // The player asks to see it: shown at the next poll, on the thread that polls; GLFW calls go through again.
        Training.requestShow();
        call(game, "frame");
        assertEquals(List.of("poll", "show " + GLFW.WINDOW), takeCalls());
        call(game, "frame");
        call(game, "show", GLFW.WINDOW);
        call(game, "vsync");
        assertEquals(List.of("poll", "show " + GLFW.WINDOW, "focus " + GLFW.WINDOW, "swap interval 1"), takeCalls());

        // Loaded: the game is asked to close as if its window's close button was pressed, once.
        Training.requestClose();
        call(game, "frame");
        call(game, "frame");
        assertEquals(List.of("poll", "should close " + GLFW.WINDOW + " true", "poll"), takeCalls());
    }

    @Test
    void sdlWindowHiddenUntilAskedThenClosedWithAQuitEvent() throws Exception {
        Class<?> game = patched(SdlGameWindow.class);
        SDL_Event event = new SDL_Event();

        // Without a window, the game is stopped only after a long pause in class loading.
        assertTrue(!Training.stuckWithoutWindow(System.nanoTime() + Training.NO_SCREEN_QUIET_NANOS));
        assertTrue(Training.stuckWithoutWindow(System.nanoTime() + Training.NO_WINDOW_QUIET_NANOS));

        // A window the game creates hidden is not the one to show or watch, unless the game shows it.
        assertEquals(SDLVideo.WINDOW + 1, call(game, "utility"));
        assertEquals(List.of("create 320x480 Utility flags 0xa"), takeSdlCalls());
        assertNull(Training.loaded(System.nanoTime() + Training.NO_SCREEN_QUIET_NANOS), "no window yet");
        assertEquals(true, call(game, "showHidden"));
        assertEquals(List.of("create 854x480 Minecraft flags 0x2a"), takeSdlCalls());
        assertNotNull(Training.loaded(System.nanoTime() + Training.NO_SCREEN_QUIET_NANOS), "the shown window");
        assertTrue(!Training.stuckWithoutWindow(System.nanoTime() + Training.NO_WINDOW_QUIET_NANOS));
        Training.reset();

        // Created hidden (0x8) and not full screen (0x1), though the game asked for full screen.
        assertEquals(SDLVideo.WINDOW, call(game, "open"));
        assertEquals(List.of("create 854x480 Minecraft flags 0xa"), takeSdlCalls());

        // Skipped calls report success.
        assertEquals(true, call(game, "show", SDLVideo.WINDOW));
        call(game, "vsync");
        SDLEvents.pending = 1;
        assertEquals(1, call(game, "frame", event));
        assertEquals(List.of("swap interval 0", "poll", "poll"), takeSdlCalls());

        // The player asks to see it: shown at the next poll, on the thread that polls; SDL calls go through again.
        Training.requestShow();
        assertEquals(0, call(game, "frame", event));
        assertEquals(List.of("poll", "show " + SDLVideo.WINDOW, "raise " + SDLVideo.WINDOW), takeSdlCalls());
        call(game, "show", SDLVideo.WINDOW);
        assertEquals(List.of("show " + SDLVideo.WINDOW, "fullscreen " + SDLVideo.WINDOW + " true"), takeSdlCalls());

        // Loaded: a quit event (0x100) after the events SDL has, once.
        Training.requestClose();
        SDLEvents.pending = 1;
        assertEquals(2, call(game, "frame", event));
        assertEquals(0, call(game, "frame", event));
        assertEquals(List.of("poll", "poll", "put " + SDL_Event.ADDRESS + " 0x100", "poll", "poll"), takeSdlCalls());
    }

    @Test
    void firstScreenAfterTheWindowMeansLoadedOnceClassLoadingStops() throws Exception {
        Class<?> game = patchedGameWindow();
        Class<?> minecraft = minecraftStandIn();
        Object instance = minecraft.getConstructor().newInstance();
        Method setScreen = minecraft.getMethod("setScreen", minecraft.getClassLoader().loadClass("net.minecraft.client.gui.screens.Screen"));
        Object screen = minecraft.getClassLoader().loadClass("net.minecraft.client.gui.screens.Screen").getConstructor().newInstance();

        long now = System.nanoTime();
        assertNull(Training.loaded(now + Training.NO_SCREEN_QUIET_NANOS * 2), "no window yet");
        call(game, "open");
        setScreen.invoke(instance, (Object) null);
        assertNull(Training.loaded(System.nanoTime() + Training.QUIET_NANOS), "no screen yet");

        // A screen while the game may still be loading: it closes only after a longer pause in class loading.
        setScreen.invoke(instance, screen);
        Training.classDefined();
        assertNull(Training.loaded(System.nanoTime()), "still loading classes");
        assertNull(Training.loaded(System.nanoTime() + Training.QUIET_NANOS));
        String reason = Training.loaded(System.nanoTime() + Training.OTHER_SCREEN_QUIET_NANOS);
        assertNotNull(reason);
        assertTrue(reason.contains("net.minecraft.client.gui.screens.Screen"), reason);

        // The end of the loading screen (setOverlay(null)): a short pause is enough.
        Method setOverlay = minecraft.getMethod("setOverlay", minecraft.getClassLoader().loadClass("net.minecraft.client.gui.screens.Overlay"));
        setOverlay.invoke(instance, (Object) null);
        Training.classDefined();
        reason = Training.loaded(System.nanoTime() + Training.QUIET_NANOS);
        assertNotNull(reason);
        assertTrue(reason.contains("loading screen is gone"), reason);

        // The title screen (here a main menu mod's, which extends it): a short pause is enough.
        Object title = minecraft.getClassLoader().loadClass("com.example.MainMenu").getConstructor().newInstance();
        setScreen.invoke(instance, title);
        Training.classDefined();
        reason = Training.loaded(System.nanoTime() + Training.QUIET_NANOS);
        assertNotNull(reason);
        assertTrue(reason.contains("title screen (com.example.MainMenu"), reason);
    }

    @Test
    void onlyClassesThatCallGlfwOrAreMinecraftAreTouched() throws IOException {
        TrainingPatcher patcher = new TrainingPatcher();
        byte[] bytes = bytes(GameWindow.class);
        assertNotNull(patcher.transform(null, null, "com/example/GameWindow", null, null, bytes));
        assertNotNull(patcher.transform(null, null, "com/example/SdlGameWindow", null, null, bytes(SdlGameWindow.class)));
        assertNull(patcher.transform(null, null, internalName(GameWindow.class), null, null, bytes), "Prebake's own");
        assertNull(patcher.transform(null, null, "org/lwjgl/glfw/Callbacks", null, null, bytes), "LWJGL's own");
        assertNull(patcher.transform(null, null, internalName(TrainingTest.class), null, null, bytes(TrainingTest.class)));
        assertTrue(TrainingPatcher.contains("abcGLFWd".getBytes(), "GLFW".getBytes()));
        assertTrue(!TrainingPatcher.contains("GLF".getBytes(), "GLFW".getBytes()));
    }

    private static List<String> takeCalls() {
        List<String> calls = List.copyOf(GLFW.CALLS);
        GLFW.CALLS.clear();
        return calls;
    }

    private static List<String> takeSdlCalls() {
        List<String> calls = List.copyOf(SDLVideo.CALLS);
        SDLVideo.CALLS.clear();
        return calls;
    }

    private static Object call(Class<?> type, String name, Object... arguments) throws Exception {
        for (Method method : type.getMethods()) {
            if (method.getName().equals(name)) return method.invoke(null, arguments);
        }

        throw new NoSuchMethodException(name);
    }

    private static String internalName(Class<?> type) {
        return type.getName().replace('.', '/');
    }

    private static byte[] bytes(Class<?> type) throws IOException {
        try (InputStream in = type.getResourceAsStream(type.getName().substring(type.getName().lastIndexOf('.') + 1) + ".class")) {
            return in.readAllBytes();
        }
    }

    /** GameWindow patched, in a loader of its own; GLFW and Training come from the test's class path. */
    private static Class<?> patchedGameWindow() throws IOException, ClassNotFoundException {
        return patched(GameWindow.class);
    }

    private static Class<?> patched(Class<?> type) throws IOException, ClassNotFoundException {
        byte[] patched = TrainingPatches.patch(bytes(type), internalName(type));
        assertNotNull(patched);
        return new Loader(java.util.Map.of(type.getName(), patched)).loadClass(type.getName());
    }

    /** {@code net.minecraft.client.Minecraft} with an empty {@code setScreen}, patched, and a {@code Screen} class. */
    private static Class<?> minecraftStandIn() throws ClassNotFoundException {
        ClassWriter screen = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        screen.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/minecraft/client/gui/screens/Screen", null, "java/lang/Object", null);
        constructor(screen);
        screen.visitEnd();

        ClassWriter minecraft = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        minecraft.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/minecraft/client/Minecraft", null, "java/lang/Object", null);
        constructor(minecraft);
        MethodVisitor setScreen = minecraft.visitMethod(Opcodes.ACC_PUBLIC, "setScreen", "(Lnet/minecraft/client/gui/screens/Screen;)V", null, null);
        setScreen.visitCode();
        setScreen.visitInsn(Opcodes.RETURN);
        setScreen.visitMaxs(0, 2);
        setScreen.visitEnd();
        MethodVisitor setOverlay = minecraft.visitMethod(Opcodes.ACC_PUBLIC, "setOverlay", "(Lnet/minecraft/client/gui/screens/Overlay;)V", null, null);
        setOverlay.visitCode();
        setOverlay.visitInsn(Opcodes.RETURN);
        setOverlay.visitMaxs(0, 2);
        setOverlay.visitEnd();
        minecraft.visitEnd();

        byte[] patched = TrainingPatches.patch(minecraft.toByteArray(), "net/minecraft/client/Minecraft");
        assertNotNull(patched);
        return new Loader(java.util.Map.of("net.minecraft.client.Minecraft", patched,
                "net.minecraft.client.gui.screens.Screen", screen.toByteArray(),
                "net.minecraft.client.gui.screens.Overlay", subclass("net/minecraft/client/gui/screens/Overlay", "java/lang/Object"),
                "net.minecraft.client.gui.screens.TitleScreen", subclass("net/minecraft/client/gui/screens/TitleScreen", "net/minecraft/client/gui/screens/Screen"),
                "com.example.MainMenu", subclass("com/example/MainMenu", "net/minecraft/client/gui/screens/TitleScreen")))
                .loadClass("net.minecraft.client.Minecraft");
    }

    private static byte[] subclass(String name, String superName) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, superName, null);
        MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void constructor(ClassWriter writer) {
        MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
    }

    private static final class Loader extends ClassLoader {
        private final java.util.Map<String, byte[]> classes;

        Loader(java.util.Map<String, byte[]> classes) {
            super(TrainingTest.class.getClassLoader());
            this.classes = classes;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                byte[] bytes = classes.get(name);
                if (bytes == null) return super.loadClass(name, resolve);

                Class<?> loaded = findLoadedClass(name);
                return loaded != null ? loaded : defineClass(name, bytes, 0, bytes.length);
            }
        }
    }
}
