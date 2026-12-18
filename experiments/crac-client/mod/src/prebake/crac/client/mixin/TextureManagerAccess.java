package prebake.crac.client.mixin;

import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureResources;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(TextureManager.class)
public interface TextureManagerAccess {
    @Mutable
    @Accessor("missingTexture")
    void prebake$setMissingTexture(TextureResources texture);
}
