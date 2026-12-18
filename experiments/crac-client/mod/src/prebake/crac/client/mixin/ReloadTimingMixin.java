package prebake.crac.client.mixin;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimpleReloadInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import prebake.crac.client.Times;

/** Logs when each reload listener reaches the preparation barrier, and when the whole reload is done. */
@Mixin(SimpleReloadInstance.class)
public class ReloadTimingMixin {
    @org.spongepowered.asm.mixin.Shadow @org.spongepowered.asm.mixin.Final private int listenerCount;

    @Inject(method = "prepareTasks", at = @At("HEAD"))
    private void prebake$start(CallbackInfoReturnable<CompletableFuture<?>> cir) {
        Times.mark("reload starts, " + listenerCount + " listeners");
    }

    @Inject(method = "prepareTasks", at = @At("RETURN"))
    private void prebake$done(CallbackInfoReturnable<CompletableFuture<?>> cir) {
        cir.getReturnValue().thenRun(() -> Times.mark("reload done"));
    }

    @Inject(method = "createBarrierForListener", at = @At("RETURN"), cancellable = true)
    private void prebake$timeBarrier(PreparableReloadListener listener, CompletableFuture<?> previous, Executor game,
            CallbackInfoReturnable<PreparableReloadListener.PreparationBarrier> cir) {
        PreparableReloadListener.PreparationBarrier barrier = cir.getReturnValue();
        Object reload = this;
        prebake.crac.client.EarlyReload.listener(reload, listener);
        cir.setReturnValue(new PreparableReloadListener.PreparationBarrier() {
            @Override
            public <T> CompletableFuture<T> wait(T value) {
                Times.mark("prepared: " + listener.getName());
                prebake.crac.client.EarlyReload.prepared(reload, listener);
                return barrier.wait(value).thenApply(v -> {
                    return v;
                });
            }
        });
    }
}
