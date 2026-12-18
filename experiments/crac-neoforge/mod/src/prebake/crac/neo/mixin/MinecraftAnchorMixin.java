package prebake.crac.neo.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.main.GameConfig;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import prebake.crac.neo.Times;

/** Gives MovePlugin its call on Minecraft, and marks the end of the constructor. */
@Mixin(Minecraft.class)
public class MinecraftAnchorMixin {
    @Inject(method = "<init>", at = @At("TAIL"))
    private void prebake$constructed(GameConfig config, CallbackInfo ci) {
        Times.mark("constructor done");
    }
}
