package net.neoforged.neoforgespi;

import java.nio.file.Path;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}. */
public interface ILaunchContext {
    boolean addLocated(Path path);
}
