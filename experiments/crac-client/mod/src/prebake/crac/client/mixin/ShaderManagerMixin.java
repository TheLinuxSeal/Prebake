package prebake.crac.client.mixin;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import prebake.crac.client.EarlyReload;

/**
 * Before the GPU device exists: the post-chain projection buffer is created in EarlyReload.afterGpu, and a reload
 * only loads the shader sources and configs (loadConfigs, on the background executor); the rest of it (the
 * compilation context, the pipeline builder, compiling, the barrier, applying) runs once the device is there,
 * with the configs already loaded.
 */
@Mixin(ShaderManager.class)
public class ShaderManagerMixin {
    @Unique
    private CompletableFuture<ShaderManager.Configs> prebake$configs;

    @Redirect(method = "<init>", at = @At(value = "NEW", target = "net/minecraft/client/renderer/ProjectionMatrixBuffer"))
    private ProjectionMatrixBuffer prebake$buffer(String label) {
        if (RenderSystem.tryGetDevice() != null) return new ProjectionMatrixBuffer(label);
        EarlyReload.deferProjectionBuffer((ShaderManager) (Object) this, label);
        // Mixin refuses null here and the real constructor needs the device: an unconstructed placeholder, never used
        try {
            java.lang.reflect.Field unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            unsafe.setAccessible(true);
            return (ProjectionMatrixBuffer) ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(ProjectionMatrixBuffer.class);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Inject(method = "reload", at = @At("HEAD"), cancellable = true)
    private void prebake$loadBeforeGpu(PreparableReloadListener.SharedState state, Executor background,
            PreparableReloadListener.PreparationBarrier barrier, Executor game, CallbackInfoReturnable<CompletableFuture<Void>> cir) {
        if (RenderSystem.tryGetDevice() != null) return;
        ResourceManager resources = state.resourceManager();
        CompletableFuture<ShaderManager.Configs> configs = CompletableFuture.supplyAsync(() -> ShaderManagerAccess.prebake$loadConfigs(resources), background);
        prebake$configs = configs;
        ShaderManager self = (ShaderManager) (Object) this;
        EarlyReload.deferredListener(self, configs);
        cir.setReturnValue(EarlyReload.gpuReady().thenCompose(ready -> self.reload(state, background, barrier, game)));
    }

    @Redirect(method = "reload", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<?> prebake$loadedConfigs(Supplier<?> load, Executor executor) {
        CompletableFuture<?> configs = prebake$configs;
        prebake$configs = null;
        return configs != null ? configs : CompletableFuture.supplyAsync(load, executor);
    }
}
