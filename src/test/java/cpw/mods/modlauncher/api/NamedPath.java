package cpw.mods.modlauncher.api;

import java.nio.file.Path;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}. */
public record NamedPath(String name, Path... paths) {
}
