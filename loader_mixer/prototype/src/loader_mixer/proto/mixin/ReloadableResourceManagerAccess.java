package loader_mixer.proto.mixin;

import java.util.List;

import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ReloadableResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ReloadableResourceManager.class)
public interface ReloadableResourceManagerAccess {
    @Accessor("listeners")
    List<PreparableReloadListener> loader_mixer$listeners();
}
