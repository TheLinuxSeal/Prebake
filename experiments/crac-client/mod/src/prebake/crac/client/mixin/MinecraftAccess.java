package prebake.crac.client.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.resources.ReloadableResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Minecraft.class)
public interface MinecraftAccess {
    @Accessor("resourceManager")
    ReloadableResourceManager prebake$resourceManager();

    @Accessor("resourcePackRepository")
    PackRepository prebake$resourcePackRepository();
}
