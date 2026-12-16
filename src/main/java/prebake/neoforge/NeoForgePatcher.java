package prebake.neoforge;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import prebake.agent.Log;

/**
 * Patches classes of NeoForge's loader as they are defined, so that they call the agent:
 * <ul>
 *   <li>BootstrapLauncher's {@code main}, the launch's main method, which starts by building the module layers: it
 *       first calls {@code prebake.agent.LaunchHook.neoForge(args)}, which decides whether to run the bake. In the
 *       agent's relaunch it takes its arguments from {@link Hooks#mainArguments} instead.</li>
 *   <li>in a bake, FML's {@code ImmediateWindowHandler.load}, which would open NeoForge's early loading window on a
 *       client: it is told the launch target is not a client one, as on a server.</li>
 *   <li>FML's {@code CommonLaunchHandler.runTarget}, which starts Minecraft's main class once ModLauncher and FML have
 *       set everything up: it first calls {@link Hooks#beforeTarget}, which bakes (and exits) in the bake JVM, and
 *       sets up Mixin config plugins in a baked launch.</li>
 *   <li>in a baked launch only, ModLauncher's {@code TransformingClassLoader.maybeTransformClassBytes}, which runs
 *       every game class through the transformers: it returns what {@link Hooks#classBytes} gives instead.</li>
 * </ul>
 *
 * <p>The patched code only uses {@code java.base} and reaches the hooks by reflection through the system class
 * loader, which has prebake.jar: these classes live in named modules (on the module path, or in ModLauncher's own
 * layers), which do not read the agent's unnamed module. Uses the ASM that NeoForge puts on the module path.
 */
final class NeoForgePatcher implements ClassFileTransformer {
    static final String BOOTSTRAP_LAUNCHER = "cpw/mods/bootstraplauncher/BootstrapLauncher";
    static final String LAUNCH_HANDLER = "net/neoforged/fml/loading/targets/CommonLaunchHandler";
    static final String CLASS_LOADER = "cpw/mods/modlauncher/TransformingClassLoader";
    static final String WINDOW_HANDLER = "net/neoforged/fml/loading/ImmediateWindowHandler";
    static final String LAUNCH_HOOK = "prebake.agent.LaunchHook";

    private static final String RUN_TARGET_DESCRIPTOR = "(Ljava/lang/String;[Ljava/lang/String;Ljava/lang/ModuleLayer;)V";
    private static final String TRANSFORM_METHOD = "maybeTransformClassBytes";
    private static final String TRANSFORM_DESCRIPTOR = "([BLjava/lang/String;Ljava/lang/String;)[B";
    private static final String HOOK_FIELD = "prebake$classBytes";
    private static final String FUNCTION = "java/util/function/BiFunction";

    /** What FML's early window handler is told the launch target is, in a bake. */
    static final String BAKE_LAUNCH_TARGET = "prebake-bake";
    private static final String LOGGING_METHOD = "overwriteLoggingConfiguration";
    private static final String LOGGING_DESCRIPTOR = "(Ljava/lang/ModuleLayer;)V";

    private final Instrumentation instrumentation;
    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    private final boolean keepLogging;
    private final boolean relaunched;

    private NeoForgePatcher(Instrumentation instrumentation, boolean keepLogging, boolean relaunched, String... classes) {
        this.instrumentation = instrumentation;
        this.keepLogging = keepLogging;
        this.relaunched = relaunched;
        pending.addAll(List.of(classes));
    }

    /** For a launch the agent decides on: BootstrapLauncher's main method. */
    static NeoForgePatcher launch(Instrumentation instrumentation) {
        return new NeoForgePatcher(instrumentation, false, false, BOOTSTRAP_LAUNCHER);
    }

    /**
     * For a bake: FML's launch handler, and its early window handler, so that a client bake opens no window. With
     * {@code keepLogging}, FML keeps the logging configuration the JVM started with, instead of putting its own in
     * place before Minecraft starts (which rotates the game's log files).
     */
    static NeoForgePatcher bake(Instrumentation instrumentation, boolean keepLogging) {
        return new NeoForgePatcher(instrumentation, keepLogging, false, LAUNCH_HANDLER, WINDOW_HANDLER);
    }

    /** For a baked launch: FML's launch handler and ModLauncher's class loader. */
    static NeoForgePatcher baked(Instrumentation instrumentation) {
        return new NeoForgePatcher(instrumentation, false, false, LAUNCH_HANDLER, CLASS_LOADER);
    }

    /** For the agent's relaunch of a baked launch: also BootstrapLauncher's main method, for the game arguments. */
    static NeoForgePatcher relaunched(Instrumentation instrumentation) {
        return new NeoForgePatcher(instrumentation, false, true, BOOTSTRAP_LAUNCHER, LAUNCH_HANDLER, CLASS_LOADER);
    }

    @Override
    public byte[] transform(Module module, ClassLoader loader, String className, Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (classBeingRedefined != null || className == null || !pending.remove(className)) return null;
        // Without a transformer, the JVM stops handing class bytes to Java (and class data sharing works fully).
        if (pending.isEmpty()) instrumentation.removeTransformer(this);

        try {
            return switch (className) {
                case BOOTSTRAP_LAUNCHER -> relaunched
                        ? patchMain(classfileBuffer, Hooks.class.getName(), "mainArguments", true)
                        : patchMain(classfileBuffer, LAUNCH_HOOK, "neoForge", false);
                case LAUNCH_HANDLER -> patchLaunchHandler(classfileBuffer, keepLogging);
                case WINDOW_HANDLER -> patchWindowHandler(classfileBuffer);
                default -> patchClassLoader(classfileBuffer);
            };
        } catch (Throwable t) {
            Hooks.patchFailed(className, t);
            return null;
        }
    }

    /**
     * Calls {@code hookClass.hookMethod(args)} first in {@code public static void main(String[] args)}; with
     * {@code replaceArgs}, as {@code args = (String[]) hookClass.hookMethod(args)}.
     */
    static byte[] patchMain(byte[] classFile, String hookClass, String hookMethod, boolean replaceArgs) {
        ClassReader reader = new ClassReader(classFile);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        boolean[] found = new boolean[1];

        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor visitor = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!name.equals("main") || !descriptor.equals("([Ljava/lang/String;)V") || (access & Opcodes.ACC_STATIC) == 0) {
                    return visitor;
                }

                found[0] = true;
                return new MethodVisitor(Opcodes.ASM9, visitor) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        loadMethod(this, hookClass, hookMethod, Type.getType(String[].class));
                        visitInsn(Opcodes.ACONST_NULL);
                        pushInt(this, 1);
                        visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
                        visitInsn(Opcodes.DUP);
                        pushInt(this, 0);
                        visitVarInsn(Opcodes.ALOAD, 0);
                        visitInsn(Opcodes.AASTORE);
                        visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke",
                                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);

                        if (replaceArgs) {
                            visitTypeInsn(Opcodes.CHECKCAST, "[Ljava/lang/String;");
                            visitVarInsn(Opcodes.ASTORE, 0);
                        } else {
                            visitInsn(Opcodes.POP);
                        }
                    }
                };
            }
        }, 0);

        if (!found[0]) throw new IllegalStateException("no static main([Ljava/lang/String;)V");
        return writer.toByteArray();
    }

    /**
     * Makes {@code static void load(String launchTarget, String[] arguments)} start with
     * {@code launchTarget = "prebake-bake"}: FML then takes its window provider that shows nothing, as for a server.
     */
    static byte[] patchWindowHandler(byte[] classFile) {
        ClassReader reader = new ClassReader(classFile);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        boolean[] found = new boolean[1];

        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor visitor = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!name.equals("load") || !descriptor.equals("(Ljava/lang/String;[Ljava/lang/String;)V")
                        || (access & Opcodes.ACC_STATIC) == 0) {
                    return visitor;
                }

                found[0] = true;
                return new MethodVisitor(Opcodes.ASM9, visitor) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        visitLdcInsn(BAKE_LAUNCH_TARGET);
                        visitVarInsn(Opcodes.ASTORE, 0);
                    }
                };
            }
        }, 0);

        if (!found[0]) throw new IllegalStateException("no static load(Ljava/lang/String;[Ljava/lang/String;)V");
        return writer.toByteArray();
    }

    /**
     * Calls {@code Hooks.beforeTarget(new Object[] {target, arguments, layer})} first in {@code runTarget}. With
     * {@code keepLogging}, also makes {@code overwriteLoggingConfiguration} return at once, if the class has it.
     */
    static byte[] patchLaunchHandler(byte[] classFile, boolean keepLogging) {
        ClassReader reader = new ClassReader(classFile);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        boolean[] found = new boolean[1];

        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor visitor = super.visitMethod(access, name, descriptor, signature, exceptions);

                if (keepLogging && name.equals(LOGGING_METHOD) && descriptor.equals(LOGGING_DESCRIPTOR)) {
                    // A new body that only returns; the old one is dropped (left behind a return, it would need frames).
                    visitor.visitCode();
                    visitor.visitInsn(Opcodes.RETURN);
                    visitor.visitMaxs(0, 0);
                    visitor.visitEnd();
                    return null;
                }

                if (!name.equals("runTarget") || !descriptor.equals(RUN_TARGET_DESCRIPTOR)) return visitor;

                found[0] = true;
                int first = (access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;

                return new MethodVisitor(Opcodes.ASM9, visitor) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        loadHookMethod(this, "beforeTarget", Type.getType(Object[].class));
                        visitInsn(Opcodes.ACONST_NULL);
                        pushInt(this, 1);
                        visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
                        visitInsn(Opcodes.DUP);
                        pushInt(this, 0);
                        pushInt(this, 3);
                        visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");

                        for (int i = 0; i < 3; i++) {
                            visitInsn(Opcodes.DUP);
                            pushInt(this, i);
                            visitVarInsn(Opcodes.ALOAD, first + i);
                            visitInsn(Opcodes.AASTORE);
                        }

                        visitInsn(Opcodes.AASTORE);
                        visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke",
                                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
                        visitInsn(Opcodes.POP);
                    }
                };
            }
        }, 0);

        if (!found[0]) throw new IllegalStateException("no runTarget" + RUN_TARGET_DESCRIPTOR);
        return writer.toByteArray();
    }

    /**
     * Adds a static field set from {@code Hooks.classBytes()} when the class initializes, and makes
     * {@code maybeTransformClassBytes} return {@code field.apply(name, bytes)} when the field is not null.
     */
    static byte[] patchClassLoader(byte[] classFile) {
        ClassReader reader = new ClassReader(classFile);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        boolean[] found = new boolean[2];

        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            private String owner;

            @Override
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                owner = name;
                super.visit(version, access, name, signature, superName, interfaces);
                super.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL | Opcodes.ACC_SYNTHETIC,
                        HOOK_FIELD, "L" + FUNCTION + ";", null, null).visitEnd();
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor visitor = super.visitMethod(access, name, descriptor, signature, exceptions);

                if (name.equals("<clinit>")) {
                    found[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, visitor) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            initHookField(this, owner);
                        }
                    };
                }

                if (!name.equals(TRANSFORM_METHOD) || !descriptor.equals(TRANSFORM_DESCRIPTOR) || (access & Opcodes.ACC_STATIC) != 0) {
                    return visitor;
                }

                found[1] = true;
                return new MethodVisitor(Opcodes.ASM9, visitor) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        Label original = new Label();
                        visitFieldInsn(Opcodes.GETSTATIC, owner, HOOK_FIELD, "L" + FUNCTION + ";");
                        visitJumpInsn(Opcodes.IFNULL, original);
                        visitFieldInsn(Opcodes.GETSTATIC, owner, HOOK_FIELD, "L" + FUNCTION + ";");
                        visitVarInsn(Opcodes.ALOAD, 2); // name
                        visitVarInsn(Opcodes.ALOAD, 1); // bytes
                        visitMethodInsn(Opcodes.INVOKEINTERFACE, FUNCTION, "apply",
                                "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
                        visitTypeInsn(Opcodes.CHECKCAST, "[B");
                        visitInsn(Opcodes.ARETURN);
                        visitLabel(original);
                        visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                    }
                };
            }

            @Override
            public void visitEnd() {
                if (!found[0]) {
                    found[0] = true;
                    MethodVisitor clinit = super.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
                    clinit.visitCode();
                    initHookField(clinit, owner);
                    clinit.visitInsn(Opcodes.RETURN);
                    clinit.visitMaxs(0, 0);
                    clinit.visitEnd();
                }

                super.visitEnd();
            }
        }, 0);

        if (!found[1]) throw new IllegalStateException("no " + TRANSFORM_METHOD + TRANSFORM_DESCRIPTOR);
        return writer.toByteArray();
    }

    /** {@code HOOK_FIELD = (BiFunction) Hooks.class.getMethod("classBytes").invoke(null)}, Hooks found by name. */
    private static void initHookField(MethodVisitor visitor, String owner) {
        loadHookMethod(visitor, "classBytes");
        visitor.visitInsn(Opcodes.ACONST_NULL);
        pushInt(visitor, 0);
        visitor.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        visitor.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
        visitor.visitTypeInsn(Opcodes.CHECKCAST, FUNCTION);
        visitor.visitFieldInsn(Opcodes.PUTSTATIC, owner, HOOK_FIELD, "L" + FUNCTION + ";");
    }

    /** Pushes {@code Class.forName(Hooks, true, systemLoader).getMethod(name, parameterTypes)}. */
    private static void loadHookMethod(MethodVisitor visitor, String name, Type... parameterTypes) {
        loadMethod(visitor, Hooks.class.getName(), name, parameterTypes);
    }

    /** Pushes {@code Class.forName(owner, true, systemLoader).getMethod(name, parameterTypes)}. */
    private static void loadMethod(MethodVisitor visitor, String owner, String name, Type... parameterTypes) {
        visitor.visitLdcInsn(owner);
        pushInt(visitor, 1);
        visitor.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/ClassLoader", "getSystemClassLoader", "()Ljava/lang/ClassLoader;", false);
        visitor.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class", "forName",
                "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;", false);
        visitor.visitLdcInsn(name);
        pushInt(visitor, parameterTypes.length);
        visitor.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");

        for (int i = 0; i < parameterTypes.length; i++) {
            visitor.visitInsn(Opcodes.DUP);
            pushInt(visitor, i);
            visitor.visitLdcInsn(parameterTypes[i]);
            visitor.visitInsn(Opcodes.AASTORE);
        }

        visitor.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getMethod",
                "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false);
    }

    private static void pushInt(MethodVisitor visitor, int value) {
        visitor.visitInsn(Opcodes.ICONST_0 + value); // only 0..5 here
    }

    static {
        Log.class.getName(); // fail early (in premain) if the agent's classes are not reachable
    }
}
