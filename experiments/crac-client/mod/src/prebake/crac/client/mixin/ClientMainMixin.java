package prebake.crac.client.mixin;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;

import com.mojang.datafixers.DSL;
import net.minecraft.CrashReport;
import net.minecraft.SharedConstants;
import net.minecraft.client.ClientBootstrap;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.util.datafix.DataFixers;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Prototype: with -Dprebake.crac=checkpoint, the client saves itself with CRaC at the start of its main method,
 * before Minecraft has looked at the launch arguments, after doing the work that does not depend on them: the
 * DataFixer and the vanilla and client bootstraps. A launch with -XX:CRaCRestoreFrom continues from there with the
 * arguments listed (one per line) in the file -Dprebake.crac.args names; main then calls the bootstraps again, which
 * do nothing the second time.
 *
 * As on the server: log4j is stopped across the checkpoint, CrashReport.preload (OSHI, which loads NVIDIA's NVML)
 * runs only after the restore, on a background thread, files mapped from java.io.tmpdir are saved for the restore
 * script to put back, and the restored process is renamed (Warp leaves it named "exe\n").
 */
@Mixin(net.minecraft.client.main.Main.class)
public class ClientMainMixin {
    private static volatile boolean restored;
    private static CompletableFuture<?> dataFixerOptimized;

    @ModifyVariable(method = "main", at = @At("HEAD"), argsOnly = true)
    private static String[] prebake$checkpoint(String[] args) {
        if (!"checkpoint".equals(System.getProperty("prebake.crac")) || restored) return args;

        long start = System.nanoTime();
        SharedConstants.tryDetectVersion();
        CompletableFuture<?> dataFixer = DataFixers.optimize(DataFixTypes.TYPES_FOR_LEVEL_LIST);
        Bootstrap.bootStrap();
        ClientBootstrap.bootstrap();
        dataFixer.join();
        dataFixerOptimized = dataFixer;
        System.out.printf("[prebake-crac] bootstraps and DataFixer took %d ms%n", (System.nanoTime() - start) / 1_000_000);

        prebake.crac.client.Checkpoint.run();
        restored = true;

        String argsFile = System.getProperty("prebake.crac.args");
        if (argsFile != null) {
            try {
                args = Files.readAllLines(Path.of(argsFile)).stream().filter(line -> !line.isEmpty()).toArray(String[]::new);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        System.out.printf("[prebake-crac] %d launch arguments%s%n", args.length, argsFile != null ? " from " + argsFile : " (the checkpoint's)");
        return args;
    }

    @Redirect(method = "main", at = @At(value = "INVOKE", target = "Lnet/minecraft/CrashReport;preload()V"))
    private static void prebake$preload() {
        if (prebake.crac.client.Checkpoint.restored) {
            prebake.crac.client.Checkpoint.backgroundPreload();
        } else if ("checkpoint-late".equals(prebake.crac.client.Checkpoint.mode())) {
            // OSHI would load NVIDIA's NVML (eventfds, pipes, CUDA threads) before the checkpoint
            prebake.crac.client.Checkpoint.preloadDeferred = true;
        } else {
            CrashReport.preload();
        }
    }

    @Redirect(method = "main", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/datafix/DataFixers;optimize(Ljava/util/Set;)Ljava/util/concurrent/CompletableFuture;"))
    private static CompletableFuture<?> prebake$optimize(Set<DSL.TypeReference> types) {
        return dataFixerOptimized != null ? dataFixerOptimized : DataFixers.optimize(types);
    }
}
