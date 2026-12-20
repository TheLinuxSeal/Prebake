package loader_mixer.proto.mixin;

import java.util.concurrent.Executor;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import loader_mixer.proto.ProtoMod;
import loader_mixer.proto.Turns;
import net.neoforged.fml.ModLoadingException;
import net.neoforged.neoforge.internal.CommonModLoader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** NeoForge's own start: its first two steps may be done already. */
@Mixin(value = CommonModLoader.class, remap = false)
abstract class CommonModLoaderMixin {
    @WrapOperation(method = "begin", at = @At(value = "INVOKE", target = "Lnet/neoforged/fml/ModLoader;gatherAndInitializeMods(Ljava/util/concurrent/Executor;Ljava/util/concurrent/Executor;Ljava/lang/Runnable;)V"))
    private static void loader_mixer$construct(Executor sync, Executor parallel, Runnable tick, Operation<Void> original) {
        if (!Turns.constructed()) original.call(sync, parallel, tick);
    }

    @WrapOperation(method = "begin", at = @At(value = "INVOKE", target = "Lnet/neoforged/fml/ModLoader;runInitTask(Ljava/lang/String;Ljava/util/concurrent/Executor;Ljava/lang/Runnable;Ljava/lang/Runnable;)V"))
    private static void loader_mixer$log(String name, Executor sync, Runnable tick, Runnable task, Operation<Void> original) {
        try {
            original.call(name, sync, tick, task);
        } catch (ModLoadingException e) {
            Turns.logIssues(name, e.getIssues());
            throw e;
        }
    }

    @WrapOperation(method = "lambda$begin$0", at = @At(value = "INVOKE", target = "Lnet/neoforged/neoforge/registries/RegistryManager;postNewRegistryEvent()V"))
    private static void loader_mixer$registries(Operation<Void> original) {
        if (!Turns.finishRegistries()) original.call();
    }

    @Inject(method = "finish", at = @At("TAIL"))
    private static void loader_mixer$loaded(Executor sync, Executor parallel, CallbackInfo ci) {
        ProtoMod.loaded();
    }
}
