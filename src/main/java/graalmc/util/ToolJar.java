package graalmc.util;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;

/** Finds graalmc.jar itself, which the bake and baked runtime JVMs need on their class path. */
public final class ToolJar {
    private ToolJar() {
    }

    public static Path locate(Class<?> anchor) throws IOException, URISyntaxException {
        CodeSource codeSource = anchor.getProtectionDomain().getCodeSource();

        if (codeSource == null || codeSource.getLocation() == null) {
            throw new IOException("no code source for " + anchor.getName());
        }

        Path path = Path.of(codeSource.getLocation().toURI()).toAbsolutePath().normalize();

        if (!Files.isRegularFile(path)) {
            // A class directory would work for baking, but the JDK's AOT cache only accepts jars on the
            // class path, and the baked launch must stay cacheable.
            throw new IOException("graalmc must run from its jar (build it with ./gradlew jar), not from " + path);
        }

        return path;
    }
}
