package net.neoforged.neoforgespi.locating;

import java.nio.file.Path;
import java.util.List;

import net.neoforged.neoforgespi.language.IModInfo;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}. */
public interface IModFile {
    Path getFilePath();

    Path findResource(String... path);

    List<IModInfo> getModInfos();

    Object getScanResult();
}
