package cpw.mods.jarhandling;

import java.nio.file.Path;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}. */
public interface JarContents {
    Path getPrimaryPath();

    static JarContents of(Path path) {
        return () -> path;
    }
}
