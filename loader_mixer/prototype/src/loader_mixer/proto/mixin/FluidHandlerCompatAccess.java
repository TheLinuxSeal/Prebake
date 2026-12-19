package loader_mixer.proto.mixin;

import org.sinytra.connector.mod.compat.FluidHandlerCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = FluidHandlerCompat.class, remap = false)
public interface FluidHandlerCompatAccess {
    @Invoker("initFabricFluidTypes") static void loader_mixer$initFabricFluidTypes() { throw new AssertionError(); }
}
