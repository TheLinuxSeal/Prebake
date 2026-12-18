package prebake.crac.client.mixin;

import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.server.packs.resources.ReloadableResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import prebake.crac.client.EarlyReload;

/** The constructor's reload would close the early reload's resources while that reload still runs. */
@Mixin(ReloadableResourceManager.class)
public class ReloadableResourceManagerMixin {
    @Redirect(method = "createReload", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/packs/resources/CloseableResourceManager;close()V"))
    private void prebake$close(CloseableResourceManager resources) {
        if (resources != EarlyReload.keepOpen) resources.close();
    }
}
