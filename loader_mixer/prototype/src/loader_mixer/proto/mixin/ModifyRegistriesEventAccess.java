package loader_mixer.proto.mixin;

import net.neoforged.neoforge.registries.ModifyRegistriesEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ModifyRegistriesEvent.class)
public interface ModifyRegistriesEventAccess {
    @Invoker("<init>") static ModifyRegistriesEvent loader_mixer$create() { throw new AssertionError(); }
}
