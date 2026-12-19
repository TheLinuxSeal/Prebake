package loader_mixer.proto.mixin;

import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceKey;
import net.neoforged.neoforge.registries.RegisterEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(RegisterEvent.class)
public interface RegisterEventAccess {
    @Invoker("<init>")
    static RegisterEvent loader_mixer$create(ResourceKey<? extends Registry<?>> key, Registry<?> registry) { throw new AssertionError(); }
}
