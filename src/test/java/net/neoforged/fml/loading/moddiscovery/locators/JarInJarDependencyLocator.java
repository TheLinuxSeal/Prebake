package net.neoforged.fml.loading.moddiscovery.locators;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFile;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}. */
public class JarInJarDependencyLocator {
    /** Takes every jar in {@code inner}, and the jars in those. Of {@code old-} ones, there is a newer version somewhere. */
    public void scanMods(List<IModFile> mods, IDiscoveryPipeline pipeline) {
        FMLPaths.nestedSearches++;
        lookInside(mods, pipeline);
    }

    private void lookInside(List<IModFile> mods, IDiscoveryPipeline pipeline) {
        for (IModFile mod : mods) {
            try (Stream<Path> jars = Files.list(mod.findResource("inner"))) {
                for (Path jar : jars.sorted().toList()) {
                    IModFile file = loadModFileFrom(mod, Path.of("inner", jar.getFileName().toString()), pipeline).orElseThrow();
                    lookInside(List.of(file), pipeline);
                    if (!jar.getFileName().toString().startsWith("old-")) pipeline.addModFile(file);
                }
            } catch (java.nio.file.NoSuchFileException e) {
                continue; // nothing inside
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    protected Optional<IModFile> loadModFileFrom(IModFile outer, Path path, IDiscoveryPipeline pipeline) {
        if (path.toString().isEmpty()) return Optional.empty();
        Path jar = outer.findResource(path.toString());
        return Optional.of(pipeline.readModFile(() -> jar, ModFileDiscoveryAttributes.DEFAULT.withParent(outer)));
    }
}
