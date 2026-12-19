package loader_mixer.proto.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import loader_mixer.proto.OnDemand;
import net.neoforged.bus.api.Event;
import net.neoforged.neoforge.registries.GameData;
import net.neoforged.neoforge.registries.RegisterEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = GameData.class, remap = false)
abstract class GameDataMixin {
    /**
     * NeoForge registers each mod's content for each registry, except what was registered on demand. Wrapped, not
     * redirected: ModernFix redirects this call to show its progress, and only one redirect can win.
     */
    @WrapOperation(method = "postRegisterEvents", at = @At(value = "INVOKE", target = "Lnet/neoforged/fml/ModLoader;postEventWrapContainerInModOrder(Lnet/neoforged/bus/api/Event;)V"))
    private static void loader_mixer$postRest(Event event, Operation<Void> original) {
        if (!OnDemand.postRest((RegisterEvent) event)) original.call(event);
    }
}
