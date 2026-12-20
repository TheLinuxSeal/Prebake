package net.neoforged.neoforgespi.locating;

import cpw.mods.jarhandling.JarContents;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}. */
public interface IDiscoveryPipeline {
    IModFile readModFile(JarContents contents, ModFileDiscoveryAttributes attributes);

    boolean addModFile(IModFile file);
}
