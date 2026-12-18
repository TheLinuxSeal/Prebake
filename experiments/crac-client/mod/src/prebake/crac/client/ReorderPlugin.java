package prebake.crac.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Reorders the Minecraft constructor, once every mixin has been applied to it, from
 *   A (... options, mods' entrypoints) | B (GPU backend, device, window, input) | C (resource manager and listeners)
 *     | D (renderers, GUI, ..., the reload)
 * to
 *   A | C without RenderSystem.setupDefaultState | EarlyReload.beforeGpu | B | setupDefaultState | EarlyReload.afterGpu | D
 * B's locals 18-21 move to new slots, since C keeps values in 18 and 19 that D reads.
 */
public class ReorderPlugin implements IMixinConfigPlugin {
    private static final String MINECRAFT = "net.minecraft.client.Minecraft";
    private static final String HOOKS = "prebake/crac/client/EarlyReload";
    private static final String HOOK_DESC = "(Lnet/minecraft/client/Minecraft;)V";

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public boolean shouldApplyMixin(String targetClassName, String mixinClassName) { return true; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (!MINECRAFT.equals(targetClassName) || !mixinClassName.endsWith(".MinecraftTimingMixin")) return;
        MethodNode ctor = targetClass.methods.stream()
                .filter(m -> m.name.equals("<init>") && m.desc.equals("(Lnet/minecraft/client/main/GameConfig;)V"))
                .findFirst().orElseThrow();
        reorder(ctor);
    }

    static void reorder(MethodNode ctor) {
        InsnList insns = ctor.instructions;
        AbstractInsnNode backendLog = find(insns, n -> n instanceof LdcInsnNode ldc && "Backend library: {}".equals(ldc.cst));
        AbstractInsnNode logger = previousReal(backendLog);
        check(logger.getOpcode() == Opcodes.GETSTATIC, "no LOGGER before the backend log line");
        AbstractInsnNode bStart = withLeadingLabels(logger);

        AbstractInsnNode managerNew = find(insns, n -> isNew(n, "net/minecraft/server/packs/resources/ReloadableResourceManager"));
        AbstractInsnNode managerThis = previousReal(managerNew);
        check(managerThis instanceof VarInsnNode v && v.getOpcode() == Opcodes.ALOAD && v.var == 0, "no ALOAD 0 before new ReloadableResourceManager");
        AbstractInsnNode cStart = withLeadingLabels(managerThis);

        AbstractInsnNode dStart = withLeadingLabels(find(insns, n -> isNew(n, "net/minecraft/client/renderer/block/BlockModelResolver")));
        AbstractInsnNode setup = find(insns, n -> n instanceof MethodInsnNode m && m.owner.equals("com/mojang/blaze3d/systems/RenderSystem")
                && m.name.equals("setupDefaultState"));

        int b = insns.indexOf(bStart), c = insns.indexOf(cStart), s = insns.indexOf(setup), d = insns.indexOf(dStart);
        check(b < c && c < s && s < d, "unexpected order: B " + b + ", C " + c + ", setupDefaultState " + s + ", D " + d);

        List<AbstractInsnNode> gpu = new ArrayList<>();
        for (AbstractInsnNode n = bStart; n != cStart; n = n.getNext()) gpu.add(n);
        int base = ctor.maxLocals;
        for (AbstractInsnNode n : gpu) {
            if (n instanceof VarInsnNode v && v.var >= 18 && v.var <= 21) v.var = base + v.var - 18;
            if (n instanceof IincInsnNode i && i.var >= 18 && i.var <= 21) i.var = base + i.var - 18;
        }
        ctor.maxLocals = base + 4;

        for (AbstractInsnNode n : gpu) insns.remove(n);
        insns.remove(setup);
        InsnList moved = new InsnList();
        moved.add(new VarInsnNode(Opcodes.ALOAD, 0));
        moved.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "beforeGpu", HOOK_DESC, false));
        for (AbstractInsnNode n : gpu) moved.add(n);
        moved.add(setup);
        moved.add(new VarInsnNode(Opcodes.ALOAD, 0));
        moved.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "afterGpu", HOOK_DESC, false));
        // listeners whose constructors need the device: created and registered after it instead
        for (String[] needs : NEEDS_DEVICE) {
            List<AbstractInsnNode> statements = statementsFrom(insns, needs[0], needs[1]);
            for (AbstractInsnNode n : statements) insns.remove(n);
            for (AbstractInsnNode n : statements) moved.add(n);
        }
        insns.insertBefore(dStart, moved);
        // the moved ranges make the debug table wrong; frames are recomputed when the class is written
        ctor.localVariables = null;
        System.out.println("[prebake-crac] reordered the Minecraft constructor: " + gpu.size() + " nodes of GPU setup moved after the resource listeners");
    }

    /**
     * Statements that need the device, from this.x = new Type(...) through the first call of the given method,
     * as {type, method}: none now (ShaderManager's GPU buffer and FontManager's fallback font set wait for the device).
     */
    private static final List<String[]> NEEDS_DEVICE = List.of();

    private static List<AbstractInsnNode> statementsFrom(InsnList insns, String type, String lastCall) {
        AbstractInsnNode created = find(insns, n -> isNew(n, type));
        AbstractInsnNode self = previousReal(created);
        check(self instanceof VarInsnNode v && v.getOpcode() == Opcodes.ALOAD && v.var == 0, "no ALOAD 0 before new " + type);
        AbstractInsnNode start = withLeadingLabels(self);
        List<AbstractInsnNode> statements = new ArrayList<>();
        for (AbstractInsnNode n = start; n != null; n = n.getNext()) {
            statements.add(n);
            if (n instanceof MethodInsnNode m && m.name.equals(lastCall)) return statements;
        }
        throw new IllegalStateException("[prebake-crac] reorder: no " + lastCall + " after new " + type);
    }

    private static boolean isNew(AbstractInsnNode n, String type) {
        return n.getOpcode() == Opcodes.NEW && ((TypeInsnNode) n).desc.equals(type);
    }

    private static AbstractInsnNode find(InsnList insns, Predicate<AbstractInsnNode> test) {
        for (AbstractInsnNode n = insns.getFirst(); n != null; n = n.getNext()) if (test.test(n)) return n;
        throw new IllegalStateException("[prebake-crac] reorder: instruction not found");
    }

    private static boolean isPseudo(AbstractInsnNode n) {
        return n instanceof LabelNode || n instanceof LineNumberNode || n instanceof FrameNode;
    }

    private static AbstractInsnNode previousReal(AbstractInsnNode n) {
        AbstractInsnNode p = n.getPrevious();
        while (p != null && isPseudo(p)) p = p.getPrevious();
        return p;
    }

    private static AbstractInsnNode withLeadingLabels(AbstractInsnNode n) {
        while (n.getPrevious() != null && isPseudo(n.getPrevious())) n = n.getPrevious();
        return n;
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new IllegalStateException("[prebake-crac] reorder: " + message);
    }
}
