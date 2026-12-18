package prebake.crac.neo;

import java.io.InputStream;
import java.util.List;
import java.util.Set;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.service.MixinService;

/**
 * Runs {@link ConstructorMove} on Minecraft and {@link WindowHints} on its window class once every mixin has been applied
 * to them (at bake time, under Prebake).
 */
public class MovePlugin implements IMixinConfigPlugin {
    private static int lookups, missing;

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public boolean shouldApplyMixin(String targetClassName, String mixinClassName) { return true; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (mixinClassName.endsWith(".WindowAnchorMixin")) {
            System.out.println("[prebake-crac] " + WindowHints.apply(targetClass));
            return;
        }
        if (!targetClassName.equals("net.minecraft.client.Minecraft")) return;
        long t = System.nanoTime();
        ConstructorMove.Result r = new ConstructorMove(MovePlugin::classNode).apply(targetClass);
        System.out.printf("[prebake-crac] %s%s (%d classes read, %d not found, %d ms)%n", r.moved() ? "" : "constructor left alone: ",
                r.message(), lookups, missing, (System.nanoTime() - t) / 1_000_000);
    }

    private static ClassNode classNode(String internalName) {
        lookups++;
        try {
            return MixinService.getService().getBytecodeProvider().getClassNode(internalName.replace('/', '.'), false);
        } catch (Exception | LinkageError e) {
            // fall through to the class loader
        }
        try (InputStream in = MovePlugin.class.getClassLoader().getResourceAsStream(internalName + ".class")) {
            if (in != null) {
                ClassNode node = new ClassNode();
                new ClassReader(in).accept(node, 0);
                return node;
            }
        } catch (Exception e) {
            // not found
        }
        missing++;
        return null;
    }
}
