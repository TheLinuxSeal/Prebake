package loader_mixer.proto.mixin;

import loader_mixer.proto.Turns;
import org.objectweb.asm.Opcodes;
import org.sinytra.connector.mod.ConnectorLoader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = ConnectorLoader.class, remap = false)
abstract class ConnectorLoaderMixin {
    /** After Connector's check for earlier errors, before it starts Fabric's mods. */
    @Inject(method = "load", at = @At(value = "FIELD", target = "Lorg/sinytra/connector/mod/ConnectorLoader;loading:Z", opcode = Opcodes.PUTSTATIC, ordinal = 0))
    private static void loader_mixer$before(CallbackInfo ci) {
        Turns.beforeFabric();
    }

    @Inject(method = "load", at = @At("TAIL"))
    private static void loader_mixer$after(CallbackInfo ci) {
        Turns.afterFabric();
    }
}
