package graalmc.baker;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Function;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import graalmc.runtime.MixinPlugins;

/**
 * Finds Mixin config plugins whose {@code preApply} or {@code postApply} do something. Mixin calls them while it
 * applies mixins to a class, which happens at bake time only; a baked launch does not call them again (see
 * {@link MixinPlugins}), so whatever they record or set up is missing at runtime.
 */
final class PluginHooks {
    private static final Set<String> HOOKS = Set.of("preApply", "postApply");
    private static final String HOOK_DESCRIPTOR = "(Ljava/lang/String;Lorg/objectweb/asm/tree/ClassNode;Ljava/lang/String;"
            + "Lorg/spongepowered/asm/mixin/extensibility/IMixinInfo;)V";

    private PluginHooks() {
    }

    /**
     * {@code plugin.hook} for every hook that does more than return, looked up through the plugin's superclasses.
     *
     * @param classBytes the class file of a class by binary name, or null if it is not available (JDK classes)
     */
    static SortedSet<String> withApplyWork(List<MixinPlugins.Config> configs, Function<String, byte[]> classBytes) throws IOException {
        SortedSet<String> result = new TreeSet<>();
        Set<String> plugins = new TreeSet<>();

        for (MixinPlugins.Config config : configs) {
            if (config.pluginClass() != null) plugins.add(config.pluginClass());
        }

        for (String plugin : plugins) {
            Set<String> pending = new TreeSet<>(HOOKS);

            for (String owner = plugin; owner != null && !pending.isEmpty(); ) {
                byte[] bytes = classBytes.apply(owner);
                if (bytes == null) break;

                ClassNode node = new ClassNode();
                new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

                for (MethodNode method : node.methods) {
                    if (pending.contains(method.name) && method.desc.equals(HOOK_DESCRIPTOR)) {
                        pending.remove(method.name);
                        if (doesWork(method)) result.add(plugin + "." + method.name);
                    }
                }

                owner = node.superName == null ? null : node.superName.replace('/', '.');
            }
        }

        return result;
    }

    /** False for an empty body (abstract, or just {@code return}). */
    private static boolean doesWork(MethodNode method) {
        if ((method.access & Opcodes.ACC_ABSTRACT) != 0 || method.instructions == null) return false;

        for (AbstractInsnNode insn : method.instructions) {
            if (insn.getOpcode() >= 0 && insn.getOpcode() != Opcodes.RETURN) return true;
        }

        return false;
    }
}
