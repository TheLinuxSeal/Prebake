package prebake.crac.client.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.main.GameConfig;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import prebake.crac.client.Times;

/** Marks the main steps of the Minecraft constructor. */
@Mixin(Minecraft.class)
public class MinecraftTimingMixin {
    @Inject(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/fabricmc/loader/impl/game/minecraft/Hooks;startClient(Ljava/io/File;Ljava/lang/Object;)V", remap = false))
    private void prebake$beforeMods(GameConfig config, CallbackInfo ci) { Times.mark("mods' entrypoints"); }

    @Inject(method = "<init>", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;initBackendSystem()Lnet/minecraft/util/TimeSource$NanoTimeSource;"))
    private void prebake$beforeBackend(GameConfig config, CallbackInfo ci) { Times.mark("GPU backend"); }

    @Inject(method = "<init>", at = @At(value = "NEW", target = "com/mojang/blaze3d/platform/Window"))
    private void prebake$beforeWindow(GameConfig config, CallbackInfo ci) { Times.mark("window"); }


    @Inject(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;<init>(Lnet/minecraft/client/Minecraft;Lnet/minecraft/client/renderer/FirstPersonHandsAndItemsRenderer;Lnet/minecraft/client/resources/model/ModelManager;Lnet/minecraft/client/renderer/item/ItemModelResolver;)V"))
    private void prebake$beforeGameRenderer(GameConfig config, CallbackInfo ci) { Times.mark("game renderer"); }

    @Inject(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/packs/resources/ReloadableResourceManager;createReload(Ljava/util/concurrent/Executor;Ljava/util/concurrent/Executor;Ljava/util/concurrent/CompletableFuture;Ljava/util/List;)Lnet/minecraft/server/packs/resources/ReloadInstance;"))
    private void prebake$beforeReload(GameConfig config, CallbackInfo ci) { Times.mark("createReload"); }

    @Inject(method = "<init>", at = @At("TAIL"))
    private void prebake$end(GameConfig config, CallbackInfo ci) { Times.mark("constructor done"); }

    @Inject(method = "onResourceLoadFinished", at = @At("HEAD"))
    private void prebake$loadFinished(net.minecraft.client.GameLoadCookie cookie, CallbackInfo ci) {
        Times.mark("resource load finished");
    }

    @Inject(method = "onGameLoadFinished", at = @At("HEAD"))
    private void prebake$gameLoadFinished(net.minecraft.client.GameLoadCookie cookie, CallbackInfo ci) {
        Times.mark("game load finished");
    }

    private static long prebake$lastStatus;

    @Inject(method = "runTick", at = @At("HEAD"))
    private void prebake$status(boolean advanceGameTime, CallbackInfo ci) {
        long now = System.currentTimeMillis();
        if (now - prebake$lastStatus < 5000) return;
        prebake$lastStatus = now;
        net.minecraft.client.Minecraft mc = (net.minecraft.client.Minecraft) (Object) this;
        Times.mark("status: screen " + (mc.gui.screen() == null ? "none" : mc.gui.screen().getClass().getSimpleName())
                + ", overlay " + (mc.gui.overlay() == null ? "none" : mc.gui.overlay().getClass().getSimpleName()) + ", loaded " + mc.isGameLoadFinished());
    }
}
