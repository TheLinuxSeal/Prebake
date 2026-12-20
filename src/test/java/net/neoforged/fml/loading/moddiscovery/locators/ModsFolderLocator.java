package net.neoforged.fml.loading.moddiscovery.locators;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}. */
public class ModsFolderLocator {
    public void findCandidates(ILaunchContext context, IDiscoveryPipeline pipeline) {
        try (Stream<Path> files = Files.list(FMLPaths.MODSDIR.get())) {
            List<Path> jars = files.sorted().toList();
            for (Path jar : jars) if (context.addLocated(jar)) pipeline.readModFile(() -> jar, ModFileDiscoveryAttributes.DEFAULT);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
