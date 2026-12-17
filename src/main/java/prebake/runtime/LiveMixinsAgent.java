package prebake.runtime;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * The agent's part of {@link LiveMixins}, in the bake JVM ({@code -javaagent:prebake.jar=bake}) and in a baked game
 * whose bake left mixins for the launch ({@code -javaagent:prebake.jar=live-mixins}). It refers to no Mixin or Fabric
 * class, because it runs before either is loaded.
 *
 * <p>It patches Mixin's {@code MixinInfo$DeclaredTarget.of}, which turns each target a mixin declares into the one
 * Mixin applies it to, or null to skip it, so that its result goes through {@link LiveMixins#declaredTarget}. At
 * launch it also hands every class the JVM loads to the transformer that {@link LiveMixins#activate} sets.
 */
public final class LiveMixinsAgent {
    static final String DECLARED_TARGET = "org/spongepowered/asm/mixin/transformer/MixinInfo$DeclaredTarget";
    private static final String MIXIN_INFO = "org/spongepowered/asm/mixin/transformer/MixinInfo";
    private static final String HOOK = "prebake/runtime/LiveMixins";

    private static volatile boolean installed;
    /** Null until Mixin's class loads; then "patched", or why it could not be. */
    private static volatile String patch;
    private static volatile ClassFileTransformer launch;

    private LiveMixinsAgent() {
    }

    /** From the agent's premain: patches Mixin when it loads, and at launch ({@code launch}) passes classes on. */
    public static void install(Instrumentation instrumentation, boolean launch) {
        instrumentation.addTransformer(new Patcher(instrumentation), false);
        if (launch) instrumentation.addTransformer(new Forwarder(), false);
        installed = true;
    }

    /** Whether the agent runs in this JVM for {@link LiveMixins}. */
    public static boolean installed() {
        return installed;
    }

    /** Loads Mixin's class now, so that it is patched, and fails if it could not be. */
    static void requirePatch() {
        if (!installed) {
            throw new IllegalStateException("-D" + LiveMixins.PROPERTY + " needs Prebake's agent in this JVM (-javaagent:prebake.jar="
                    + LiveMixins.AGENT_ARGUMENT + " for the game, =bake for a bake)");
        }

        try {
            Class.forName(DECLARED_TARGET.replace('/', '.'), false, ClassLoader.getSystemClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("Mixin is not on the class path", e);
        }

        if (!"patched".equals(patch)) {
            throw new IllegalStateException("-D" + LiveMixins.PROPERTY + " is not supported with this Mixin version: "
                    + (patch == null ? "its class was loaded before Prebake's agent started" : patch));
        }
    }

    static void activate(ClassFileTransformer transformer) {
        launch = transformer;
    }

    /**
     * The change to {@code DeclaredTarget.of(Object, MixinInfo info)}: first {@code LiveMixins.enter(info)}, and before each
     * return {@code result = (DeclaredTarget) LiveMixins.declaredTarget(result)}. The returns cannot load {@code info}
     * themselves: Mixin's stack map frames drop the parameters once they are no longer used.
     */
    static byte[] patch(byte[] classFile) {
        ClassNode node = new ClassNode();
        new ClassReader(classFile).accept(node, 0);
        String desc = "(Ljava/lang/Object;L" + MIXIN_INFO + ";)L" + DECLARED_TARGET + ";";
        boolean found = false;

        for (MethodNode method : node.methods) {
            if (!method.name.equals("of") || !method.desc.equals(desc) || (method.access & Opcodes.ACC_STATIC) == 0) continue;

            for (AbstractInsnNode insn : method.instructions.toArray()) {
                if (insn.getOpcode() != Opcodes.ARETURN) continue;

                InsnList call = new InsnList();
                call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "declaredTarget", "(Ljava/lang/Object;)Ljava/lang/Object;", false));
                call.add(new TypeInsnNode(Opcodes.CHECKCAST, DECLARED_TARGET));
                method.instructions.insertBefore(insn, call);
                found = true;
            }

            if (found) {
                // At the method's start, where the parameters are still all there. The method has no loop back to it.
                InsnList enter = new InsnList();
                enter.add(new VarInsnNode(Opcodes.ALOAD, 1));
                enter.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "enter", "(Ljava/lang/Object;)V", false));
                method.instructions.insert(enter);
            }
        }

        if (!found) return null;

        // No new branches: the method's stack map frames stay as they are; only the stack gets deeper.
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static final class Patcher implements ClassFileTransformer {
        private final Instrumentation instrumentation;

        Patcher(Instrumentation instrumentation) {
            this.instrumentation = instrumentation;
        }

        @Override
        public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                ProtectionDomain protectionDomain, byte[] classfileBuffer) {
            if (!DECLARED_TARGET.equals(className) || classBeingRedefined != null) return null;

            instrumentation.removeTransformer(this);

            if (loader != ClassLoader.getSystemClassLoader()) {
                patch = "Mixin is loaded by a class loader that cannot see prebake.jar";
                return null;
            }

            try {
                byte[] patched = patch(classfileBuffer);
                patch = patched != null ? "patched" : "its MixinInfo$DeclaredTarget.of has an unexpected form";
                return patched;
            } catch (Throwable t) {
                patch = "patching MixinInfo$DeclaredTarget failed: " + t;
                return null;
            }
        }
    }

    /** Passes each class to the launch's transformer once there is one. */
    private static final class Forwarder implements ClassFileTransformer {
        @Override
        public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                ProtectionDomain protectionDomain, byte[] classfileBuffer) throws java.lang.instrument.IllegalClassFormatException {
            ClassFileTransformer transformer = launch;
            return transformer == null ? null : transformer.transform(loader, className, classBeingRedefined, protectionDomain, classfileBuffer);
        }
    }
}
