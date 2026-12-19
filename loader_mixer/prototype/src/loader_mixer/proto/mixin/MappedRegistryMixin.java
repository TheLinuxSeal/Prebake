package loader_mixer.proto.mixin;

import java.util.Map;

import loader_mixer.proto.OnDemand;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Lookups in Minecraft's registries. NeoForge's get and getHolder resolve aliases first, which asks containsKey, so the
 * two containsKey methods see every lookup by name.
 */
@Mixin(MappedRegistry.class)
abstract class MappedRegistryMixin<T> {
    @Shadow @Final private Map<ResourceLocation, Holder.Reference<T>> byLocation;
    @Shadow public abstract ResourceKey<? extends Registry<T>> key();

    @Inject(method = "containsKey(Lnet/minecraft/resources/ResourceLocation;)Z", at = @At("HEAD"))
    private void loader_mixer$byName(ResourceLocation id, CallbackInfoReturnable<Boolean> cir) {
        if (OnDemand.active() && id != null && !byLocation.containsKey(id)) OnDemand.wanted(key(), id);
    }

    @Inject(method = "containsKey(Lnet/minecraft/resources/ResourceKey;)Z", at = @At("HEAD"))
    private void loader_mixer$byKey(ResourceKey<T> key, CallbackInfoReturnable<Boolean> cir) {
        if (OnDemand.active() && key != null && !byLocation.containsKey(key.location())) OnDemand.wanted(key(), key.location());
    }
}
