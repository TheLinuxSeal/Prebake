package loader_mixer.proto.mixin;

import net.neoforged.neoforge.registries.DataPackRegistryEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(DataPackRegistryEvent.NewRegistry.class)
public interface DataPackRegistryEventAccess {
    @Invoker("process") void loader_mixer$process();
}
