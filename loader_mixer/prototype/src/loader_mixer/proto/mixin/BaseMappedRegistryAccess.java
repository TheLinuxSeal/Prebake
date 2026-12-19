package loader_mixer.proto.mixin;

import net.neoforged.neoforge.registries.BaseMappedRegistry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(BaseMappedRegistry.class)
public interface BaseMappedRegistryAccess {
    @Invoker("unfreeze") void loader_mixer$unfreeze();
}
