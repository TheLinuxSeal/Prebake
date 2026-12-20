package loader_mixer.proto.mixin;

import java.util.function.Consumer;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import loader_mixer.proto.ClientSide;
import loader_mixer.proto.Guests;
import loader_mixer.proto.Turns;
import net.fabricmc.loader.api.FabricLoader;
import net.neoforged.fml.loading.FMLEnvironment;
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

    /** If Prebake runs the original Fabric Loader, that starts its mods. Connector prepares the game for them as usual. */
    @WrapOperation(method = "load", at = @At(value = "INVOKE", target = "Lnet/fabricmc/loader/api/FabricLoader;invokeEntrypoints(Ljava/lang/String;Ljava/lang/Class;Ljava/util/function/Consumer;)V"))
    private static void loader_mixer$guests(FabricLoader loader, String when, Class<?> type, Consumer<?> invoker, Operation<Void> original) {
        if (!Guests.arePresent()) original.call(loader, when, type, invoker);
        else if (when.equals("main")) Guests.start(FMLEnvironment.dist.isClient() ? ClientSide.game() : null); // also "client" or "server"
    }
}
