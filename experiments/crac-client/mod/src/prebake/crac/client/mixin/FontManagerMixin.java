package prebake.crac.client.mixin;

import java.util.List;
import java.util.Set;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.gui.font.FontManager;
import net.minecraft.client.gui.font.FontSet;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import prebake.crac.client.EarlyReload;

/** The fallback font set stitches its glyphs into a GPU texture: without a device yet, EarlyReload.afterGpu makes it. */
@Mixin(FontManager.class)
public class FontManagerMixin {
    @SuppressWarnings("rawtypes")
    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/font/FontManager;createFontSet(Lnet/minecraft/resources/Identifier;Ljava/util/List;Ljava/util/Set;)Lnet/minecraft/client/gui/font/FontSet;"))
    private FontSet prebake$missingFontSet(FontManager manager, Identifier id, List providers, Set options) {
        if (RenderSystem.tryGetDevice() != null) return ((FontManagerAccess) manager).prebake$createFontSet(id, providers, options);
        EarlyReload.deferMissingFontSet(manager, id, providers, options);
        return null;
    }
}
