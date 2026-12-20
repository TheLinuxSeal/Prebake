package net.neoforged.neoforgespi.language;

import net.neoforged.neoforgespi.locating.IModFile;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}. */
public interface IModFileInfo {
    IModFile getFile();
}
