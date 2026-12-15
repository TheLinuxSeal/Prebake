package prebake.bench.mixin;

import net.minecraft.client.Minecraft;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import prebake.bench.Bench;

/** The frame hook: {@code runTick} runs once per frame, from the first loading screen on. */
@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Inject(method = "runTick", at = @At("HEAD"))
    private void prebakeBench$onFrame(boolean advanceGameTime, CallbackInfo ci) {
        Bench.onFrame((Minecraft) (Object) this);
    }
}
