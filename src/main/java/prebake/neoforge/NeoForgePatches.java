package prebake.neoforge;

import static prebake.neoforge.NeoForgePatcher.RUN_TARGET_DESCRIPTOR;
import static prebake.neoforge.NeoForgePatcher.TRANSFORM_METHOD;
import static prebake.neoforge.NeoForgePatcher.TRANSFORM_DESCRIPTOR;
import static prebake.neoforge.NeoForgePatcher.HOOK_FIELD;
import static prebake.neoforge.NeoForgePatcher.FUNCTION;
import static prebake.neoforge.NeoForgePatcher.BAKE_LAUNCH_TARGET;
import static prebake.neoforge.NeoForgePatcher.LOGGING_METHOD;
import static prebake.neoforge.NeoForgePatcher.LOGGING_DESCRIPTOR;
import static prebake.neoforge.NeoForgePatcher.MIXIN_PROCESSOR;
import static prebake.neoforge.NeoForgePatcher.MIXIN_INFO;
import static prebake.neoforge.NeoForgePatcher.INJECTION_INFO;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * The class file changes of {@link NeoForgePatcher}, made with the ASM that NeoForge puts on the module path. Only
 * loaded once the first of those classes is defined: by then ForgeWrapper, if it starts the launch, has made ASM a
 * module.
 */
final class NeoForgePatches {
    private NeoForgePatches() {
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
     * {@code maybeTransformClassBytes} return {@code field.apply(this, new Object[] {name, bytes})} when the field is
     * not null.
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
                        visitVarInsn(Opcodes.ALOAD, 0); // this class loader
                        pushInt(this, 2);
                        visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
                        visitInsn(Opcodes.DUP);
                        pushInt(this, 0);
                        visitVarInsn(Opcodes.ALOAD, 2); // name
                        visitInsn(Opcodes.AASTORE);
                        visitInsn(Opcodes.DUP);
                        pushInt(this, 1);
                        visitVarInsn(Opcodes.ALOAD, 1); // bytes
                        visitInsn(Opcodes.AASTORE);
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

    /**
     * Makes the method where Mixin notices a problem first call a method of {@link MixinProblems}, with the values it
     * needs as an {@code Object[]}.
     */
    static byte[] patchMixin(String className, byte[] classFile) {
        return switch (className) {
            case MIXIN_PROCESSOR -> callFirst(classFile, "handleMixinError", "(Ljava/lang/String;L", "failed", (visitor, i) ->
                    visitor.visitVarInsn(Opcodes.ALOAD, 1 + i)); // target class or config, exception
            case MIXIN_INFO -> callFirst(classFile, "handleTargetError", "(Ljava/lang/String;", "noTarget", (visitor, i) ->
                    visitor.visitVarInsn(Opcodes.ALOAD, i)); // this, message
            case INJECTION_INFO -> callFirst(classFile, "postInject", "()V", "injected", (visitor, i) -> {
                visitor.visitVarInsn(Opcodes.ALOAD, 0);
                if (i == 0) return;
                visitor.visitFieldInsn(Opcodes.GETFIELD, INJECTION_INFO, i == 1 ? "injectedCallbackCount" : "requiredCallbackCount", "I");
                visitor.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
            });
            default -> throw new IllegalArgumentException(className);
        };
    }

    /** Pushes the hook's argument {@code index}. */
    private interface Argument {
        void push(MethodVisitor visitor, int index);
    }

    private static byte[] callFirst(byte[] classFile, String method, String descriptorStart, String hook, Argument argument) {
        ClassReader reader = new ClassReader(classFile);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        boolean[] found = new boolean[1];
        int arguments = hook.equals("injected") ? 3 : 2;

        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor visitor = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!name.equals(method) || !descriptor.startsWith(descriptorStart) || (access & Opcodes.ACC_STATIC) != 0) return visitor;

                found[0] = true;
                return new MethodVisitor(Opcodes.ASM9, visitor) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        loadMethod(this, MixinProblems.class.getName(), hook, Type.getType(Object[].class));
                        visitInsn(Opcodes.ACONST_NULL);
                        pushInt(this, 1);
                        visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
                        visitInsn(Opcodes.DUP);
                        pushInt(this, 0);
                        pushInt(this, arguments);
                        visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");

                        for (int i = 0; i < arguments; i++) {
                            visitInsn(Opcodes.DUP);
                            pushInt(this, i);
                            argument.push(this, i);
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

        if (!found[0]) throw new IllegalStateException("no " + method + descriptorStart + "...");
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
}
