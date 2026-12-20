package prebake.neoforge;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

/** Makes {@code java.lang.module.Resolver} ask {@link ModuleGraph} which modules it has to look at. */
final class ModuleGraphPatches {
    private static final String MAP = "java/util/Map";

    private ModuleGraphPatches() {
    }

    /**
     * Two loops change. In {@code makeGraph}, the one over the sets of modules that each module reads:
     * {@code for (Set reads : graph.values())} gets {@code ModuleGraph.unfinished(graph)}. In
     * {@code checkExportSuppliers}, the one over all modules, {@code for (Map.Entry e : graph.entrySet())}, gets
     * {@code ModuleGraph.unchecked(graph)}.
     *
     * @return null if {@code makeGraph} has no such loop, as in newer Java versions
     */
    static byte[] patch(byte[] classFile) {
        ClassNode type = new ClassNode();
        new ClassReader(classFile).accept(type, 0);
        boolean graph = false, check = false;

        for (MethodNode method : type.methods) {
            if (method.name.equals("makeGraph")) graph = replace(method, "values", "java/util/Set", "unfinished", "java/util/Collection");
            if (method.name.equals("checkExportSuppliers")) check = replace(method, "entrySet", "java/util/Map$Entry", "unchecked", "java/util/Set");
        }

        if (!graph) return null;
        if (!check) throw new IllegalStateException("no loop over the modules in checkExportSuppliers");
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(writer);
        return writer.toByteArray();
    }

    /** Replaces {@code map.call()}, if the method casts what it contains to {@code element}. */
    private static boolean replace(MethodNode method, String call, String element, String hook, String result) {
        for (AbstractInsnNode instruction : method.instructions) {
            if (!(instruction instanceof MethodInsnNode found) || !found.owner.equals(MAP) || !found.name.equals(call)) continue;
            AbstractInsnNode next = found.getNext();
            while (next != null && next.getOpcode() != Opcodes.CHECKCAST) next = next.getNext();
            if (next == null || !((TypeInsnNode) next).desc.equals(element)) continue;

            // map -> method, null, {map}
            MethodNode code = new MethodNode();
            NeoForgePatches.loadMethod(code, ModuleGraph.class.getName(), hook, Type.getType(Object.class));
            code.visitInsn(Opcodes.SWAP);
            code.visitInsn(Opcodes.ACONST_NULL);
            code.visitInsn(Opcodes.SWAP);
            NeoForgePatches.pushInt(code, 1);
            code.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
            code.visitInsn(Opcodes.DUP_X1);
            code.visitInsn(Opcodes.SWAP);
            NeoForgePatches.pushInt(code, 0);
            code.visitInsn(Opcodes.SWAP);
            code.visitInsn(Opcodes.AASTORE);
            code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
            code.visitTypeInsn(Opcodes.CHECKCAST, result);
            InsnList instructions = code.instructions;
            method.instructions.insert(found, instructions);
            method.instructions.remove(found);
            return true;
        }

        return false;
    }
}
