package loader_mixer.proto.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import loader_mixer.proto.ClientSide;
import net.minecraft.client.Minecraft;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.ReloadableResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Minecraft.class)
abstract class MinecraftMixin {
    /** Minecraft keeps the resource manager that NeoForge's mods got in their constructors. */
    @WrapOperation(method = "<init>", at = @At(value = "NEW", target = "(Lnet/minecraft/server/packs/PackType;)Lnet/minecraft/server/packs/resources/ReloadableResourceManager;"))
    private ReloadableResourceManager loader_mixer$early(PackType type, Operation<ReloadableResourceManager> original) {
        ReloadableResourceManager early = ClientSide.resourceManager();
        return early != null ? early : original.call(type);
    }
}
