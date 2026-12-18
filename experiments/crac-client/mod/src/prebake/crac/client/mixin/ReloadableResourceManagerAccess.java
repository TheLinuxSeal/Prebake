package prebake.crac.client.mixin;

import java.util.List;

import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ReloadableResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ReloadableResourceManager.class)
public interface ReloadableResourceManagerAccess {
    @Accessor("resources")
    CloseableResourceManager prebake$resources();

    @Accessor("listeners")
    List<PreparableReloadListener> prebake$listeners();
}
