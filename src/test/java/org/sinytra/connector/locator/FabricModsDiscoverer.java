package org.sinytra.connector.locator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import net.neoforged.fml.loading.FMLPaths;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}. */
public final class FabricModsDiscoverer {
    private FabricModsDiscoverer() {
    }

    public static Stream<Path> scanFabricMods() throws IOException {
        FMLPaths.fabricSearches++;
        Path folder = FMLPaths.MODSDIR.get();
        if (!Files.isDirectory(folder)) return Stream.empty();
        return Files.list(folder).filter(file -> file.getFileName().toString().startsWith("fabric")).sorted();
    }
}
