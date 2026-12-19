package loader_mixer.proto.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.server.packs.resources.ReloadableResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Minecraft.class)
public interface MinecraftAccess {
    @Mutable
    @Accessor("resourceManager")
    void loader_mixer$setResourceManager(ReloadableResourceManager manager);
}
