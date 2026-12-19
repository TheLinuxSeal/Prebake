package loader_mixer.proto.mixin;

import java.util.Optional;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import loader_mixer.proto.OnDemand;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceKey;
import net.neoforged.neoforge.registries.DeferredHolder;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = DeferredHolder.class, remap = false)
abstract class DeferredHolderMixin<R> {
    @Shadow @Final protected ResourceKey<R> key;
    @Shadow private Holder<R> holder;
    @Shadow protected abstract void bind(boolean throwOnMissingRegistry);

    /** The object itself is needed now. */
    @Inject(method = "value", at = @At("HEAD"))
    private void loader_mixer$value(CallbackInfoReturnable<?> cir) {
        if (!OnDemand.active() || holder != null) return;
        bind(false);
        if (holder == null) OnDemand.wanted(key.registryKey(), key.location());
    }

    /** Binding is tried whenever a holder is created or asked whether it is bound; that alone registers nothing. */
    @WrapOperation(method = "bind", at = @At(value = "INVOKE", target = "Lnet/minecraft/core/Registry;getHolder(Lnet/minecraft/resources/ResourceKey;)Ljava/util/Optional;"))
    private Optional<?> loader_mixer$bind(Registry<?> registry, ResourceKey<?> key, Operation<Optional<?>> original) {
        if (!OnDemand.active()) return original.call(registry, key);
        OnDemand.quiet(true);
        try {
            return original.call(registry, key);
        } finally {
            OnDemand.quiet(false);
        }
    }
}
