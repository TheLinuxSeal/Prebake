package loader_mixer.proto.mixin;

import java.util.Set;

import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.registries.GameData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = GameData.class, remap = false)
public interface GameDataAccess {
    @Invoker("getRegistrationOrder")
    static Set<ResourceLocation> loader_mixer$order() {
        throw new AssertionError();
    }
}
