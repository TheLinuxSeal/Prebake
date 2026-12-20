package net.neoforged.fml.loading;

import java.util.List;

import net.neoforged.neoforgespi.language.IModFileInfo;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}. */
public final class LoadingModList {
    public static volatile List<IModFileInfo> files = List.of();

    private LoadingModList() {
    }

    public static LoadingModList get() {
        return new LoadingModList();
    }

    public List<IModFileInfo> getModFiles() {
        return files;
    }
}
