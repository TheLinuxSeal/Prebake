package prebake.neoforge;

import static prebake.neoforge.NeoForgePatches.loadMethod;
import static prebake.neoforge.NeoForgePatches.pushInt;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/** Makes the methods of FML and Connector that look for mods call {@link ModSearch}. */
final class ModSearchPatches {
    private static final String PIPELINE = "net/neoforged/neoforgespi/locating/IDiscoveryPipeline";
    private static final String SCAN = "(Ljava/util/List;L" + PIPELINE + ";)V";
    private static final String STREAM = "java/util/stream/Stream";

    private ModSearchPatches() {
    }

    /**
     * For a class that adds mods which other mods bring along. {@code scanMods(mods, pipeline)} starts with
     * {@code pipeline = ModSearch.scan({this, mods, pipeline})}, and returns at once if that is null. With
     * {@code nested}, {@code loadModFileFrom(outer, path, pipeline)} also ends with
     * {@code ModSearch.nested({result, outer, path})}.
     */
    static byte[] patchLocator(byte[] classFile, boolean nested) {
        return patch(classFile, nested ? 2 : 1, (name, descriptor, visitor) -> {
            if (name.equals("scanMods") && descriptor.equals(SCAN)) {
                return new MethodVisitor(Opcodes.ASM9, visitor) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        call(this, "scan", 3, i -> visitVarInsn(Opcodes.ALOAD, i));
                        Label original = new Label();
                        visitInsn(Opcodes.DUP);
                        visitJumpInsn(Opcodes.IFNONNULL, original);
                        visitInsn(Opcodes.POP);
                        visitInsn(Opcodes.RETURN);
                        visitLabel(original);
                        visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/Object"});
                        visitTypeInsn(Opcodes.CHECKCAST, PIPELINE);
                        visitVarInsn(Opcodes.ASTORE, 2);
                    }
                };
            }

            if (!nested || !name.equals("loadModFileFrom")) return null;
            return new MethodVisitor(Opcodes.ASM9, visitor) {
                @Override
                public void visitInsn(int opcode) {
                    if (opcode == Opcodes.ARETURN) {
                        callWithResult(this, "nested", 3, i -> super.visitVarInsn(Opcodes.ALOAD, i));
                        super.visitInsn(Opcodes.POP);
                    }

                    super.visitInsn(opcode);
                }
            };
        });
    }

    /**
     * For Connector's class that looks for Fabric mods in the mods folder. {@code static Stream<Path> scanFabricMods()}
     * returns {@code ModSearch.savedFabric({})} if that is not null, and else {@code ModSearch.foundFabric({result})}.
     */
    static byte[] patchFabricDiscoverer(byte[] classFile) {
        return patch(classFile, 1, (name, descriptor, visitor) -> !name.equals("scanFabricMods") || !descriptor.equals("()L" + STREAM + ";") ? null
                : new MethodVisitor(Opcodes.ASM9, visitor) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        call(this, "savedFabric", 0, i -> { });
                        Label original = new Label();
                        super.visitInsn(Opcodes.DUP);
                        visitJumpInsn(Opcodes.IFNULL, original);
                        visitTypeInsn(Opcodes.CHECKCAST, STREAM);
                        super.visitInsn(Opcodes.ARETURN);
                        visitLabel(original);
                        visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/Object"});
                        super.visitInsn(Opcodes.POP);
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.ARETURN) {
                            callWithResult(this, "foundFabric", 1, i -> { });
                            visitTypeInsn(Opcodes.CHECKCAST, STREAM);
                            super.visitInsn(Opcodes.SWAP);
                            super.visitInsn(Opcodes.POP); // the old result
                        }

                        super.visitInsn(opcode);
                    }
                });
    }

    /**
     * For FML's class that looks for jars with services for the loader in the mods folder: its methods
     * {@code List<NamedPath> candidates(Path gameDirectory, ...)} return {@code ModSearch.services({result, gameDirectory})}.
     */
    static byte[] patchServices(byte[] classFile) {
        return patch(classFile, 2, (name, descriptor, visitor) -> !name.equals("candidates") || !descriptor.startsWith("(Ljava/nio/file/Path;") ? null
                : new MethodVisitor(Opcodes.ASM9, visitor) {
                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.ARETURN) {
                            callWithResult(this, "services", 2, i -> super.visitVarInsn(Opcodes.ALOAD, i));
                            visitTypeInsn(Opcodes.CHECKCAST, "java/util/List");
                            super.visitInsn(Opcodes.SWAP);
                            super.visitInsn(Opcodes.POP); // the old result
                        }

                        super.visitInsn(opcode);
                    }
                });
    }

    /** For FML's class that reads the mods folder: {@code findCandidates(context, pipeline)} starts with {@code ModSearch.modsFolder({context})}. */
    static byte[] patchModsFolder(byte[] classFile) {
        return patch(classFile, 1, (name, descriptor, visitor) -> !name.equals("findCandidates") ? null : new MethodVisitor(Opcodes.ASM9, visitor) {
            @Override
            public void visitCode() {
                super.visitCode();
                call(this, "modsFolder", 1, i -> visitVarInsn(Opcodes.ALOAD, 1));
                visitInsn(Opcodes.POP);
            }
        });
    }

    private interface Methods {
        /** What changes the method, or null to keep it. */
        MethodVisitor visit(String name, String descriptor, MethodVisitor visitor);
    }

    private interface Argument {
        void push(int index);
    }

    private static byte[] patch(byte[] classFile, int expected, Methods methods) {
        ClassReader reader = new ClassReader(classFile);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        int[] found = new int[1];

        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor visitor = super.visitMethod(access, name, descriptor, signature, exceptions);
                MethodVisitor patched = (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_BRIDGE)) != 0 ? null : methods.visit(name, descriptor, visitor);
                if (patched != null) found[0]++;
                return patched == null ? visitor : patched;
            }
        }, 0);

        if (found[0] != expected) throw new IllegalStateException("the methods that look for mods are not as expected");
        return writer.toByteArray();
    }

    /** Pushes {@code ModSearch.hook(new Object[] {arguments})}. */
    private static void call(MethodVisitor visitor, String hook, int arguments, Argument argument) {
        loadMethod(visitor, ModSearch.class.getName(), hook, Type.getType(Object[].class));
        visitor.visitInsn(Opcodes.ACONST_NULL);
        pushInt(visitor, 1);
        visitor.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        visitor.visitInsn(Opcodes.DUP);
        pushInt(visitor, 0);
        pushInt(visitor, arguments);
        visitor.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");

        for (int i = 0; i < arguments; i++) {
            visitor.visitInsn(Opcodes.DUP);
            pushInt(visitor, i);
            argument.push(i);
            visitor.visitInsn(Opcodes.AASTORE);
        }

        visitor.visitInsn(Opcodes.AASTORE);
        visitor.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
    }

    /** As {@link #call}, with the value on top of the stack, which stays there below the result, as the first argument. */
    private static void callWithResult(MethodVisitor visitor, String hook, int arguments, Argument argument) {
        visitor.visitInsn(Opcodes.DUP);
        pushInt(visitor, arguments);
        visitor.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        visitor.visitInsn(Opcodes.DUP_X1);
        visitor.visitInsn(Opcodes.SWAP);
        pushInt(visitor, 0);
        visitor.visitInsn(Opcodes.SWAP);
        visitor.visitInsn(Opcodes.AASTORE); // result, {result}

        for (int i = 1; i < arguments; i++) {
            visitor.visitInsn(Opcodes.DUP);
            pushInt(visitor, i);
            argument.push(i);
            visitor.visitInsn(Opcodes.AASTORE);
        }

        pushInt(visitor, 1);
        visitor.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        visitor.visitInsn(Opcodes.DUP_X1);
        visitor.visitInsn(Opcodes.SWAP);
        pushInt(visitor, 0);
        visitor.visitInsn(Opcodes.SWAP);
        visitor.visitInsn(Opcodes.AASTORE); // result, {{result, ...}}
        loadMethod(visitor, ModSearch.class.getName(), hook, Type.getType(Object[].class));
        visitor.visitInsn(Opcodes.SWAP);
        visitor.visitInsn(Opcodes.ACONST_NULL);
        visitor.visitInsn(Opcodes.SWAP);
        visitor.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
    }
}
