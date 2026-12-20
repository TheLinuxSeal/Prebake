package prebake.modlist;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * A loader that leaves Minecraft mostly as it is, such as Fabric or Quilt, so it can run in the game of a
 * {@link BaseLoader}. There can be several. While baking, it makes its mods fit that game; in a baked launch, it starts
 * them.
 *
 * <p>It does not know which loader is the base.
 */
public interface GuestLoader extends LoaderPlugin {
    /** The APIs that mods find here, by name. Only one guest can provide each, as their classes have the same names. */
    Set<String> provides();

    /** While baking, after {@link #describe}: makes the jars that a baked launch loads. Without them, it starts as before. */
    void prepare(BaseLoader base, ModList list) throws IOException, ReflectiveOperationException;

    /** In a baked launch, before any loader looks for mods: whether the bake has all that this loader needs. */
    boolean isReady(ModList list);

    /** The jars in the mods folder that made this loader's mods run so far, and that the base loader must leave out now. */
    List<Path> replaced(ModList list);

    /** Its mods as they are in the mods folder: the base loader cannot read them, and does not have to warn about that. */
    List<Path> originals(ModList list);

    /** This loader's mods, in the base loader's form. */
    List<Path> mods(ModList list);

    /** The loader itself, which the game has to load, and what it needs. */
    List<Path> libraries(ModList list);

    /** Once the game's classes can be loaded, and before one of them is: mods can already ask questions then. */
    void load(BaseLoader.Game game) throws ReflectiveOperationException;

    /** Right before the game starts. */
    void beforeGame() throws ReflectiveOperationException;

    /**
     * While the game starts, when mods can add their content.
     *
     * @param game Minecraft's main object, or null if there is none yet, as on a server
     */
    void start(Object game) throws ReflectiveOperationException;
}
