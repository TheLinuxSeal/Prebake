package prebake.modlist;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * A loader that the game runs on, such as NeoForge. There is exactly one: Forge and NeoForge both change hundreds of
 * Minecraft's classes, each in its own way. Any number of {@link GuestLoader}s can add their mods to it.
 *
 * <p>It knows nothing about the guests, only that their mods come as jars in its own form.
 */
public interface BaseLoader extends LoaderPlugin {
    /**
     * While baking: the files that make a jar with this mod one of its own.
     *
     * @return path in the jar, and content
     */
    Map<String, byte[]> metadata(GuestMod mod);

    /** In a baked launch, while it looks for mods: loads these too, and the libraries with the game, not with the loader. */
    void add(List<Path> mods, List<Path> libraries) throws IOException, ReflectiveOperationException;

    /** In a baked launch, once it has found all mods. */
    Game game(ClassLoader classes) throws ReflectiveOperationException;

    /**
     * A guest's mod, as the base loader shows it.
     *
     * @param id     in the form that the base loader allows
     * @param icon   a path in the jar, or null
     * @param custom what the mod says about itself for other mods, as {@link prebake.util.Json} reads it
     */
    record GuestMod(String id, String version, String name, String description, String license, String icon, Map<String, Object> custom) {
    }

    /**
     * What a guest has to know about the game.
     *
     * @param classes loads Minecraft and all mods
     * @param version Minecraft's
     * @param mods    all that the base loader has, also Minecraft and the guests' mods
     */
    record Game(ClassLoader classes, boolean client, String version, Path folder, List<HostMod> mods) {
    }

    /**
     * @param provides other IDs that the mod can be found with
     * @param authors  as one text, or null
     * @param icon     a path in {@code root}, or null
     * @param root     the folder with its files, which can be inside a jar
     */
    record HostMod(String id, List<String> provides, String version, String name, String description, String authors, String icon, Path root) {
    }
}
