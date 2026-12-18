package prebake.crac.neo;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Routes the window code's GLFW hints through {@link GlVersion}: in each method that sets GLFW_CONTEXT_VERSION_MAJOR,
 * every GLFW.glfwWindowHint call goes to GlVersion.windowHint, and GlVersion.hintsSet is called after the last one.
 */
final class WindowHints {
    private static final String GLFW = "org/lwjgl/glfw/GLFW";
    private static final String TARGET = "prebake/crac/neo/GlVersion";
    private static final int CONTEXT_VERSION_MAJOR = 0x22002;

    private WindowHints() {}

    /** A message saying what was changed. */
    static String apply(ClassNode c) {
        StringBuilder done = new StringBuilder();
        for (MethodNode m : c.methods) {
            boolean versionHint = false;
            for (AbstractInsnNode n : m.instructions) {
                if (n instanceof LdcInsnNode ldc && Integer.valueOf(CONTEXT_VERSION_MAJOR).equals(ldc.cst)) versionHint = true;
            }
            if (!versionHint) continue;
            MethodInsnNode last = null;
            int calls = 0;
            for (AbstractInsnNode n : m.instructions) {
                if (n instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC && call.owner.equals(GLFW)
                        && call.name.equals("glfwWindowHint") && call.desc.equals("(II)V")) {
                    call.owner = TARGET;
                    call.name = "windowHint";
                    last = call;
                    calls++;
                }
            }
            if (last == null) continue;
            m.instructions.insert(last, new MethodInsnNode(Opcodes.INVOKESTATIC, TARGET, "hintsSet", "()V", false));
            done.append(done.isEmpty() ? "" : ", ").append(m.name).append(" (").append(calls).append(" hints)");
        }
        String simpleName = c.name.substring(c.name.lastIndexOf('/') + 1);
        return done.isEmpty() ? "no OpenGL version hint in " + simpleName + ": a restored game gets the version the game asks for"
                : "OpenGL version hints in " + simpleName + "." + done + " go through the prototype";
    }
}
