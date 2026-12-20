package net.neoforged.fml.loading;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import cpw.mods.modlauncher.api.NamedPath;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}: every jar has services. */
public class ModDirTransformerDiscoverer {
    public List<NamedPath> candidates(Path gameDir) throws IOException {
        try (Stream<Path> jars = Files.list(gameDir.resolve("mods"))) {
            return jars.sorted().map(jar -> new NamedPath(jar.getFileName().toString(), jar)).toList();
        }
    }

    public List<NamedPath> candidates(Path gameDir, String launchTarget) throws IOException {
        return launchTarget.isEmpty() ? List.of() : candidates(gameDir);
    }
}
