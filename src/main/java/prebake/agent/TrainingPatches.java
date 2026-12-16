package prebake.agent;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Patches for the hidden start ({@link Training}), with the ASM of the game's own class path or module path.
 *
 * <p>Each call to one of the GLFW functions (Minecraft up to 26.0) or SDL functions (from 26.1) below goes to a new
 * static method of the same class, with the same descriptor, that asks {@link Training#event} first:
 * <ul>
 *   <li>{@code glfwCreateWindow}, {@code SDL_CreateWindow}: while hidden, creates the window invisible and windowed,
 *       even when the game asked for full screen, which would show it. The window to watch and show is the first
 *       that GLFW creates, or with SDL the first that the game creates visible or shows: Minecraft 26.4 creates its
 *       windows hidden, a utility window first, and then shows its own;</li>
 *   <li>{@code glfwShowWindow}, {@code glfwFocusWindow}, {@code glfwRequestWindowAttention},
 *       {@code glfwSetWindowMonitor}, {@code SDL_ShowWindow}, {@code SDL_RaiseWindow}, {@code SDL_FlashWindow},
 *       {@code SDL_SetWindowFullscreen}: skipped while hidden;</li>
 *   <li>{@code glfwSwapInterval}, {@code SDL_GL_SetSwapInterval}: 0 while hidden, since a hidden window may never get
 *       to the next vertical blank;</li>
 *   <li>{@code glfwPollEvents}, {@code SDL_PollEvent}: afterwards show the window if asked, on the thread that handles
 *       its events, and close it: GLFW's "should close" flag, or for SDL a quit event once no other event is left.</li>
 * </ul>
 * Minecraft's {@code setScreen} and {@code setOverlay} report each screen and overlay first. The new code only uses
 * {@code java.base}, GLFW and SDL, and reaches {@code Training} by reflection through the system class loader: the
 * game's classes may be in named modules or class loaders that do not see the agent's classes. If that fails, the
 * window is not hidden.
 */
final class TrainingPatches {
    static final String GLFW_NAME = "org/lwjgl/glfw/GLFW";
    /** The prefix of LWJGL's SDL classes. */
    static final String SDL_PREFIX = "org/lwjgl/sdl/SDL";
    private static final String SDL_VIDEO = "org/lwjgl/sdl/SDLVideo";
    private static final String SDL_EVENTS = "org/lwjgl/sdl/SDLEvents";
    private static final long SDL_WINDOW_FULLSCREEN = 0x1;
    private static final long SDL_WINDOW_HIDDEN = 0x8;
    private static final int SDL_EVENT_QUIT = 0x100;
    static final String HOOK = "prebake$training";
    static final String HOOK_DESCRIPTOR = "(Ljava/lang/String;Ljava/lang/Object;)J";
    private static final int GLFW_VISIBLE = 0x00020004;

    private enum Kind { CREATE, SDL_CREATE, SDL_SHOW, UNLESS_HIDDEN, SWAP_INTERVAL, POLL, SDL_POLL }

    private record Call(String owner, String name, String descriptor, Kind kind) {
    }

    private static final List<Call> CALLS = List.of(
            new Call(GLFW_NAME, "glfwCreateWindow", "(IILjava/lang/CharSequence;JJ)J", Kind.CREATE),
            new Call(GLFW_NAME, "glfwCreateWindow", "(IILjava/nio/ByteBuffer;JJ)J", Kind.CREATE),
            new Call(GLFW_NAME, "glfwShowWindow", "(J)V", Kind.UNLESS_HIDDEN),
            new Call(GLFW_NAME, "glfwFocusWindow", "(J)V", Kind.UNLESS_HIDDEN),
            new Call(GLFW_NAME, "glfwRequestWindowAttention", "(J)V", Kind.UNLESS_HIDDEN),
            new Call(GLFW_NAME, "glfwSetWindowMonitor", "(JJIIIII)V", Kind.UNLESS_HIDDEN),
            new Call(GLFW_NAME, "glfwSwapInterval", "(I)V", Kind.SWAP_INTERVAL),
            new Call(GLFW_NAME, "glfwPollEvents", "()V", Kind.POLL),
            new Call(SDL_VIDEO, "SDL_CreateWindow", "(Ljava/lang/CharSequence;IIJ)J", Kind.SDL_CREATE),
            new Call(SDL_VIDEO, "SDL_CreateWindow", "(Ljava/nio/ByteBuffer;IIJ)J", Kind.SDL_CREATE),
            new Call(SDL_VIDEO, "SDL_ShowWindow", "(J)Z", Kind.SDL_SHOW),
            new Call(SDL_VIDEO, "SDL_RaiseWindow", "(J)Z", Kind.UNLESS_HIDDEN),
            new Call(SDL_VIDEO, "SDL_FlashWindow", "(JI)Z", Kind.UNLESS_HIDDEN),
            new Call(SDL_VIDEO, "SDL_SetWindowFullscreen", "(JZ)Z", Kind.UNLESS_HIDDEN),
            new Call(SDL_VIDEO, "SDL_GL_SetSwapInterval", "(I)Z", Kind.SWAP_INTERVAL),
            new Call(SDL_EVENTS, "SDL_PollEvent", "(Lorg/lwjgl/sdl/SDL_Event;)Z", Kind.SDL_POLL));

    /**
     * Minecraft's {@code setScreen} and {@code setOverlay} (which gets null when the loading screen is gone), by class:
     * Mojang's names (NeoForge, Fabric from 26.1), Fabric's intermediary names, then Mojang's names from 26.4.
     */
    private static final Map<String, List<String>> REPORTED = Map.of(
            "net/minecraft/client/Minecraft", List.of("setScreen(Lnet/minecraft/client/gui/screens/Screen;)V",
                    "setOverlay(Lnet/minecraft/client/gui/screens/Overlay;)V"),
            "net/minecraft/class_310", List.of("method_1507(Lnet/minecraft/class_437;)V", "method_18502(Lnet/minecraft/class_4071;)V"),
            // From 26.4, Gui has them.
            "net/minecraft/client/gui/Gui", List.of("setScreen(Lnet/minecraft/client/gui/screens/Screen;)V",
                    "setOverlay(Lnet/minecraft/client/gui/screens/Overlay;)V"));
    private static final List<String> EVENTS = List.of("screen", "overlay");

    private TrainingPatches() {
    }

    /** The patched class, or null if it needs no patch. */
    static byte[] patch(byte[] bytes, String className) {
        ClassReader reader = new ClassReader(bytes);
        int major = reader.readUnsignedShort(6);
        // The new methods have stack map frames, which need Java 7's class format; interfaces are left alone.
        if ((reader.getAccess() & Opcodes.ACC_INTERFACE) != 0 || major < Opcodes.V1_8) return null;

        ClassWriter writer = new ClassWriter(reader, 0);
        List<String> reported = REPORTED.getOrDefault(className, List.of());
        Set<Integer> used = new TreeSet<>();
        boolean[] screenHooked = {false};

        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                int event = (access & Opcodes.ACC_STATIC) == 0 ? reported.indexOf(name + descriptor) : -1;
                boolean screen = event >= 0;

                return new MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        if (!screen) return;

                        screenHooked[0] = true;
                        super.visitLdcInsn(EVENTS.get(event));
                        super.visitVarInsn(Opcodes.ALOAD, 1);
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, className, HOOK, HOOK_DESCRIPTOR, false);
                        super.visitInsn(Opcodes.POP2);
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC) {
                            for (int i = 0; i < CALLS.size(); i++) {
                                Call call = CALLS.get(i);

                                if (call.owner.equals(owner) && call.name.equals(name) && call.descriptor.equals(descriptor)) {
                                    used.add(i);
                                    // Same descriptor, so the stack and the frames stay as they are.
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, className, wrapper(i), descriptor, false);
                                    return;
                                }
                            }
                        }

                        super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                    }

                    @Override
                    public void visitMaxs(int maxStack, int maxLocals) {
                        super.visitMaxs(screen ? Math.max(maxStack, 2) : maxStack, maxLocals);
                    }
                };
            }

            @Override
            public void visitEnd() {
                if (screenHooked[0] || !used.isEmpty()) {
                    for (int i : used) addWrapper(cv, className, wrapper(i), CALLS.get(i));
                    addHook(cv);
                }

                super.visitEnd();
            }
        }, 0);

        return screenHooked[0] || !used.isEmpty() ? writer.toByteArray() : null;
    }

    private static String wrapper(int call) {
        return "prebake$" + CALLS.get(call).name + "$" + call;
    }

    /**
     * {@code static long prebake$training(String event, Object argument)}: {@code Training.event(event, argument)},
     * by reflection through the system class loader, or 0 if that fails.
     */
    private static void addHook(ClassVisitor cv) {
        MethodVisitor mv = cv.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, HOOK, HOOK_DESCRIPTOR, null, null);
        Label start = new Label();
        Label end = new Label();
        Label failed = new Label();

        mv.visitCode();
        mv.visitTryCatchBlock(start, end, failed, "java/lang/Throwable");
        mv.visitLabel(start);
        mv.visitLdcInsn(Training.class.getName());
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/ClassLoader", "getSystemClassLoader", "()Ljava/lang/ClassLoader;", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class", "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;", false);
        mv.visitLdcInsn("event");
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
        store(mv, 0, () -> mv.visitLdcInsn(Type.getType(String.class)));
        store(mv, 1, () -> mv.visitLdcInsn(Type.getType(Object.class)));
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getMethod", "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        store(mv, 0, () -> mv.visitVarInsn(Opcodes.ALOAD, 0));
        store(mv, 1, () -> mv.visitVarInsn(Opcodes.ALOAD, 1));
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Number");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "longValue", "()J", false);
        mv.visitLabel(end);
        mv.visitInsn(Opcodes.LRETURN);
        mv.visitLabel(failed);
        mv.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/Throwable"});
        mv.visitInsn(Opcodes.POP);
        mv.visitInsn(Opcodes.LCONST_0);
        mv.visitInsn(Opcodes.LRETURN);
        mv.visitMaxs(6, 2);
        mv.visitEnd();
    }

    /** {@code array[index] = value} with the array on the stack, which stays there. */
    private static void store(MethodVisitor mv, int index, Runnable value) {
        mv.visitInsn(Opcodes.DUP);
        mv.visitInsn(index == 0 ? Opcodes.ICONST_0 : Opcodes.ICONST_1);
        value.run();
        mv.visitInsn(Opcodes.AASTORE);
    }

    private static void addWrapper(ClassVisitor cv, String owner, String name, Call call) {
        MethodVisitor mv = cv.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, name, call.descriptor, null, null);
        int argumentSize = (Type.getArgumentsAndReturnSizes(call.descriptor) >> 2) - 1; // without "this"
        boolean returnsBoolean = Type.getReturnType(call.descriptor) == Type.BOOLEAN_TYPE;
        Label next = new Label();
        Label end = new Label();
        mv.visitCode();

        switch (call.kind) {
            case CREATE -> {
                // Locals: width 0, height 1, title 2, monitor 3, share 5, then the window 7.
                askHidden(mv, owner);
                mv.visitJumpInsn(Opcodes.IFEQ, next);
                mv.visitLdcInsn(GLFW_VISIBLE);
                mv.visitInsn(Opcodes.ICONST_0);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, GLFW_NAME, "glfwWindowHint", "(II)V", false);
                mv.visitInsn(Opcodes.LCONST_0);
                mv.visitVarInsn(Opcodes.LSTORE, 3);
                mv.visitLabel(next);
                mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                callOriginal(mv, call);
                reportWindow(mv, owner, 7);
                mv.visitMaxs(7, 9);
            }
            case SDL_CREATE -> {
                // Locals: title 0, width 1, height 2, flags 3, then whether the game wants it hidden 5, the window 6.
                // A window the game creates hidden is reported when the game shows it (SDL_SHOW), if ever.
                Label report = new Label();
                mv.visitVarInsn(Opcodes.LLOAD, 3);
                mv.visitLdcInsn(SDL_WINDOW_HIDDEN);
                mv.visitInsn(Opcodes.LAND);
                mv.visitInsn(Opcodes.LCONST_0);
                mv.visitInsn(Opcodes.LCMP);
                mv.visitVarInsn(Opcodes.ISTORE, 5);
                askHidden(mv, owner);
                mv.visitJumpInsn(Opcodes.IFEQ, next);
                mv.visitVarInsn(Opcodes.LLOAD, 3);
                mv.visitLdcInsn(SDL_WINDOW_HIDDEN);
                mv.visitInsn(Opcodes.LOR);
                mv.visitLdcInsn(~SDL_WINDOW_FULLSCREEN);
                mv.visitInsn(Opcodes.LAND);
                mv.visitVarInsn(Opcodes.LSTORE, 3);
                mv.visitLabel(next);
                mv.visitFrame(Opcodes.F_APPEND, 1, new Object[] {Opcodes.INTEGER}, 0, null);
                callOriginal(mv, call);
                mv.visitVarInsn(Opcodes.LSTORE, 6);
                mv.visitVarInsn(Opcodes.ILOAD, 5);
                mv.visitJumpInsn(Opcodes.IFEQ, report);
                mv.visitVarInsn(Opcodes.LLOAD, 6);
                mv.visitInsn(Opcodes.LRETURN);
                mv.visitLabel(report);
                mv.visitFrame(Opcodes.F_APPEND, 1, new Object[] {Opcodes.LONG}, 0, null);
                mv.visitVarInsn(Opcodes.LLOAD, 6);
                reportWindow(mv, owner, 6);
                mv.visitMaxs(6, 8);
            }
            case SDL_SHOW -> {
                // The window the game shows is the one players see; then as UNLESS_HIDDEN.
                mv.visitLdcInsn("window");
                mv.visitVarInsn(Opcodes.LLOAD, 0);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, HOOK, HOOK_DESCRIPTOR, false);
                mv.visitInsn(Opcodes.POP2);
                askHidden(mv, owner);
                mv.visitJumpInsn(Opcodes.IFNE, end);
                callOriginal(mv, call);
                mv.visitInsn(Opcodes.IRETURN);
                mv.visitLabel(end);
                mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                mv.visitInsn(Opcodes.ICONST_1);
                mv.visitInsn(Opcodes.IRETURN);
                mv.visitMaxs(4, 2);
            }
            case UNLESS_HIDDEN -> {
                // A skipped SDL call returns true, for success.
                askHidden(mv, owner);
                mv.visitJumpInsn(Opcodes.IFNE, end);
                callOriginal(mv, call);
                mv.visitInsn(returnsBoolean ? Opcodes.IRETURN : Opcodes.RETURN);
                mv.visitLabel(end);
                mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                if (returnsBoolean) mv.visitInsn(Opcodes.ICONST_1);
                mv.visitInsn(returnsBoolean ? Opcodes.IRETURN : Opcodes.RETURN);
                mv.visitMaxs(Math.max(4, argumentSize), argumentSize);
            }
            case SWAP_INTERVAL -> {
                askHidden(mv, owner);
                mv.visitJumpInsn(Opcodes.IFEQ, next);
                mv.visitInsn(Opcodes.ICONST_0);
                mv.visitVarInsn(Opcodes.ISTORE, 0);
                mv.visitLabel(next);
                mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                callOriginal(mv, call);
                mv.visitInsn(returnsBoolean ? Opcodes.IRETURN : Opcodes.RETURN);
                mv.visitMaxs(4, 1);
            }
            case POLL -> {
                callOriginal(mv, call);
                windowFor(mv, owner, "show-now", next);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, GLFW_NAME, "glfwShowWindow", "(J)V", false);
                mv.visitLabel(next);
                mv.visitFrame(Opcodes.F_APPEND, 1, new Object[] {Opcodes.LONG}, 0, null);
                windowFor(mv, owner, "close-now", end);
                mv.visitInsn(Opcodes.ICONST_1);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, GLFW_NAME, "glfwSetWindowShouldClose", "(JZ)V", false);
                mv.visitLabel(end);
                mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                mv.visitInsn(Opcodes.RETURN);
                mv.visitMaxs(4, 2);
            }
            case SDL_POLL -> {
                // Locals: the event 0, the result 1, the window 2.
                callOriginal(mv, call);
                mv.visitVarInsn(Opcodes.ISTORE, 1);
                mv.visitLdcInsn("show-now");
                mv.visitInsn(Opcodes.ACONST_NULL);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, HOOK, HOOK_DESCRIPTOR, false);
                mv.visitVarInsn(Opcodes.LSTORE, 2);
                mv.visitVarInsn(Opcodes.LLOAD, 2);
                mv.visitInsn(Opcodes.LCONST_0);
                mv.visitInsn(Opcodes.LCMP);
                mv.visitJumpInsn(Opcodes.IFEQ, next);
                mv.visitVarInsn(Opcodes.LLOAD, 2);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, SDL_VIDEO, "SDL_ShowWindow", "(J)Z", false);
                mv.visitInsn(Opcodes.POP);
                mv.visitVarInsn(Opcodes.LLOAD, 2);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, SDL_VIDEO, "SDL_RaiseWindow", "(J)Z", false);
                mv.visitInsn(Opcodes.POP);
                mv.visitLabel(next);
                mv.visitFrame(Opcodes.F_APPEND, 2, new Object[] {Opcodes.INTEGER, Opcodes.LONG}, 0, null);
                // Only into an event SDL did not fill: no event is lost, and the quit event comes last.
                mv.visitVarInsn(Opcodes.ILOAD, 1);
                mv.visitJumpInsn(Opcodes.IFNE, end);
                mv.visitLdcInsn("close-now");
                mv.visitInsn(Opcodes.ACONST_NULL);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, HOOK, HOOK_DESCRIPTOR, false);
                mv.visitInsn(Opcodes.LCONST_0);
                mv.visitInsn(Opcodes.LCMP);
                mv.visitJumpInsn(Opcodes.IFEQ, end);
                mv.visitVarInsn(Opcodes.ALOAD, 0);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/lwjgl/sdl/SDL_Event", "address", "()J", false);
                mv.visitLdcInsn(SDL_EVENT_QUIT);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/lwjgl/system/MemoryUtil", "memPutInt", "(JI)V", false);
                mv.visitInsn(Opcodes.ICONST_1);
                mv.visitInsn(Opcodes.IRETURN);
                mv.visitLabel(end);
                mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                mv.visitVarInsn(Opcodes.ILOAD, 1);
                mv.visitInsn(Opcodes.IRETURN);
                mv.visitMaxs(4, 4);
            }
        }

        mv.visitEnd();
    }

    /** Pushes an int, non-zero while the window is to stay hidden. */
    private static void askHidden(MethodVisitor mv, String owner) {
        mv.visitLdcInsn("hidden");
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, HOOK, HOOK_DESCRIPTOR, false);
        mv.visitInsn(Opcodes.LCONST_0);
        mv.visitInsn(Opcodes.LCMP);
    }

    /** Asks for the window to act on into local 0, jumps to {@code none} if there is none, else pushes it. */
    private static void windowFor(MethodVisitor mv, String owner, String event, Label none) {
        mv.visitLdcInsn(event);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, HOOK, HOOK_DESCRIPTOR, false);
        mv.visitVarInsn(Opcodes.LSTORE, 0);
        mv.visitVarInsn(Opcodes.LLOAD, 0);
        mv.visitInsn(Opcodes.LCONST_0);
        mv.visitInsn(Opcodes.LCMP);
        mv.visitJumpInsn(Opcodes.IFEQ, none);
        mv.visitVarInsn(Opcodes.LLOAD, 0);
    }

    /** Stores the new window (on the stack) in {@code local}, reports it, and returns it. */
    private static void reportWindow(MethodVisitor mv, String owner, int local) {
        mv.visitVarInsn(Opcodes.LSTORE, local);
        mv.visitLdcInsn("window");
        mv.visitVarInsn(Opcodes.LLOAD, local);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, HOOK, HOOK_DESCRIPTOR, false);
        mv.visitInsn(Opcodes.POP2);
        mv.visitVarInsn(Opcodes.LLOAD, local);
        mv.visitInsn(Opcodes.LRETURN);
    }

    private static void callOriginal(MethodVisitor mv, Call call) {
        int local = 0;

        for (Type argument : Type.getArgumentTypes(call.descriptor)) {
            mv.visitVarInsn(argument.getOpcode(Opcodes.ILOAD), local);
            local += argument.getSize();
        }

        mv.visitMethodInsn(Opcodes.INVOKESTATIC, call.owner, call.name, call.descriptor, false);
    }
}
