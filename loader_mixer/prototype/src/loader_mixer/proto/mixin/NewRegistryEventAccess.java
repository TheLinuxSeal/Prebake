package loader_mixer.proto.mixin;

import net.neoforged.neoforge.registries.NewRegistryEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(NewRegistryEvent.class)
public interface NewRegistryEventAccess {
    @Invoker("<init>") static NewRegistryEvent loader_mixer$create() { throw new AssertionError(); }
    @Invoker("fill") void loader_mixer$fill();
}
