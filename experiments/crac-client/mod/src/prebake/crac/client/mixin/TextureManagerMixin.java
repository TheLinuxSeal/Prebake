package prebake.crac.client.mixin;

import java.util.function.Supplier;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureProvider;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import prebake.crac.client.EarlyReload;

/** Without a GPU device yet, the missing texture is left for EarlyReload.afterGpu to create and register. */
@Mixin(TextureManager.class)
public class TextureManagerMixin {
    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/texture/TextureResources;from2dImage(Ljava/util/function/Supplier;Lcom/mojang/blaze3d/platform/NativeImage;)Lnet/minecraft/client/renderer/texture/TextureResources;"))
    private TextureResources prebake$missingTexture(Supplier<String> label, NativeImage image) {
        if (RenderSystem.tryGetDevice() != null) return TextureResources.from2dImage(label, image);
        EarlyReload.deferMissingTexture((TextureManager) (Object) this);
        // a placeholder, never registered (see below); afterGpu replaces it with the real texture
        return new TextureResources(null, null, null);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/texture/TextureManager;registerProvider(Lnet/minecraft/resources/Identifier;Lnet/minecraft/client/renderer/texture/TextureProvider;)V"))
    private void prebake$register(TextureManager manager, Identifier id, TextureProvider provider) {
        if (RenderSystem.tryGetDevice() != null) manager.registerProvider(id, provider);
    }
}
