package prebake.crac.client.mixin;

import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimpleReloadInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import prebake.crac.client.EarlyReload;

/** The second reload starts with the state the early one's listeners shared (the atlases' pending stitch, ...). */
@Mixin(SimpleReloadInstance.class)
public class SharedStateHandoffMixin {
    @Redirect(method = "prepareTasks", at = @At(value = "NEW", target = "net/minecraft/server/packs/resources/PreparableReloadListener$SharedState"))
    private PreparableReloadListener.SharedState prebake$sharedState(ResourceManager manager) {
        PreparableReloadListener.SharedState state = new PreparableReloadListener.SharedState(manager);
        EarlyReload.sharedState(state);
        return state;
    }
}
