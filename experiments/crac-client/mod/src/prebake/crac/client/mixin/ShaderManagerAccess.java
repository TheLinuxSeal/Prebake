package prebake.crac.client.mixin;

import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.server.packs.resources.ResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ShaderManager.class)
public interface ShaderManagerAccess {
    @Mutable
    @Accessor("postChainProjectionMatrixBuffer")
    void prebake$setPostChainProjectionMatrixBuffer(ProjectionMatrixBuffer buffer);

    @Invoker("loadConfigs")
    static ShaderManager.Configs prebake$loadConfigs(ResourceManager manager) {
        throw new AssertionError();
    }
}
