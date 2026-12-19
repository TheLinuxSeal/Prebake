package loader_mixer.proto.mixin;

import java.util.Set;

import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.registries.RegistryManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(RegistryManager.class)
public interface RegistryManagerAccess {
    @Accessor("pendingModdedRegistries") static Set<ResourceLocation> loader_mixer$getPendingModdedRegistries() { throw new AssertionError(); }
    @Accessor("pendingModdedRegistries") static void loader_mixer$setPendingModdedRegistries(Set<ResourceLocation> keys) { throw new AssertionError(); }
    @Accessor("vanillaRegistryKeys") static void loader_mixer$setVanillaRegistryKeys(Set<ResourceLocation> keys) { throw new AssertionError(); }
}
