package net.neoforged.neoforgespi.language;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}. */
public interface IModInfo {
    String getModId();

    Object getVersion();
}
