package prebake.modlist;

import java.io.IOException;

/**
 * What a mod loader adds to the {@linkplain ModList list of mods}. Each loader has its own way to find mods, to make
 * them fit the game, and to start them; the list has the result in the same form for all of them. Also where the loader
 * looks for mods, a plugin notes what it finds while baking, and gives that back to it in a baked launch.
 */
public interface LoaderPlugin {
    /** While baking, once every loader has found its mods: adds this loader's jars, in the order it loads them. */
    void describe(ModList.Builder list) throws IOException, ReflectiveOperationException;
}
