package net.neoforged.fml.loading;

import java.nio.file.Path;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}. */
public enum FMLPaths {
    GAMEDIR, MODSDIR;

    public static volatile Path game;
    /** How often mods were looked for. The classes that do are loaded again with a patch, so they cannot count. */
    public static volatile int nestedSearches, fabricSearches;

    public Path get() {
        return this == GAMEDIR ? game : game.resolve("mods");
    }
}
