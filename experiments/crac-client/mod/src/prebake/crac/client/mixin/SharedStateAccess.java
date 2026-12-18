package prebake.crac.client.mixin;

import java.util.Map;

import net.minecraft.server.packs.resources.PreparableReloadListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(PreparableReloadListener.SharedState.class)
public interface SharedStateAccess {
    @Accessor("state")
    Map<PreparableReloadListener.StateKey<?>, Object> prebake$state();
}
