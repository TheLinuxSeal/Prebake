package prebake.crac.client.mixin;

import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.screens.Overlay;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import prebake.crac.client.Times;

@Mixin(Gui.class)
public class ScreenTimingMixin {
    @Inject(method = "setScreen", at = @At("HEAD"))
    private void prebake$screen(Screen screen, CallbackInfo ci) {
        Times.mark("screen: " + (screen == null ? "none" : screen.getClass().getName()));
    }

    @Inject(method = "setOverlay", at = @At("HEAD"))
    private void prebake$overlay(Overlay overlay, CallbackInfo ci) {
        Times.mark("overlay: " + (overlay == null ? "none" : overlay.getClass().getName()));
    }
}
