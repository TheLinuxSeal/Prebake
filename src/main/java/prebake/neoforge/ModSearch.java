package prebake.neoforge;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import prebake.agent.Log;
import prebake.modlist.LoaderPlugin;
import prebake.modlist.ModList;

/**
 * Called where FML and Sinytra Connector look for mods ({@link ModSearchPatches}). While baking, notes what they find,
 * which becomes the {@link ModList}. In a baked launch, gives them what is in the list, if the mods folder is still the
 * same: then they do not have to look into every jar again, and into the jars inside those.
 *
 * <p>Nothing here may stop the game from starting: without a list, or if it does not fit, they look themselves.
 */
public final class ModSearch {
    /** {@code -Dprebake.modList=false} makes a baked launch look for mods as usual. */
    static final String PROPERTY = "prebake.modList";
    private static final String NESTED_JARS = "net.neoforged.fml.loading.moddiscovery.locators.JarInJarDependencyLocator";

    private static volatile ModSearch current;

    private final NeoForgeBakeFiles files;
    private final boolean baking;
    private NeoForgeMods neoForge;
    private FabricMods fabric;
    private ModList saved;

    private ModSearch(NeoForgeBakeFiles files, boolean baking) {
        this.files = files;
        this.baking = baking;
    }

    static void setUp(Path bakeDir, String side, boolean baking) {
        current = baking || !"false".equals(System.getProperty(PROPERTY)) ? new ModSearch(new NeoForgeBakeFiles(bakeDir, side), baking) : null;
    }

    /** Only a call from FML says which of its module layers it is in. */
    private synchronized void start(Object modFileSystem) throws ReflectiveOperationException, IOException {
        if (neoForge != null) return;
        ModFiles access = new ModFiles(modFileSystem.getClass().getClassLoader());
        neoForge = new NeoForgeMods(access, files);
        fabric = new FabricMods(access);
        if (baking || !Files.exists(files.modList())) return;
        ModList list = ModList.read(files.modList());

        if (list.isCurrent(access.modsFolder())) {
            saved = list;
        } else {
            Log.info("the mods folder changed since the bake, so NeoForge looks for mods itself");
        }
    }

    /**
     * Something that other mods bring along is looked for: jars inside NeoForge's mods, or Fabric mods.
     *
     * @param call the locator, the mods found so far, and where it puts what it finds
     * @return where to put it instead, or null if that is done
     */
    public static Object scan(Object[] call) {
        Hooks.beforeGameLayer();
        Object pipeline = call[2];
        ModSearch search = current;
        if (search == null) return pipeline;

        try {
            search.start(pipeline);
            boolean nested = call[0].getClass().getName().equals(NESTED_JARS);
            List<?> mods = (List<?>) call[1];

            if (search.baking) {
                return nested ? search.neoForge.record(mods, pipeline) : search.fabric.record(pipeline);
            }

            return nested && search.saved != null && search.neoForge.giveBack(search.saved, mods, pipeline) ? null : pipeline;
        } catch (Throwable t) {
            Log.warn("cannot use the list of mods; NeoForge looks for them itself", t);
            current = null;
            return pipeline;
        }
    }

    /** FML opened a jar that is inside of another: {@code {the new mod file in an Optional, the outer one, the path}}. */
    public static Object nested(Object[] call) {
        ModSearch search = current;
        if (search != null && search.baking) search.neoForge.opened(call[0], call[1], (Path) call[2]);
        return null;
    }

    /** The Fabric mods in the mods folder, or null if Connector has to look for them. */
    public static Object savedFabric(Object[] call) {
        ModSearch search = current;
        return search == null || search.saved == null ? null : search.fabric.saved(search.saved);
    }

    /** What Connector found in the mods folder. */
    public static Object foundFabric(Object[] call) {
        ModSearch search = current;
        @SuppressWarnings("unchecked")
        Stream<Path> found = (Stream<Path>) call[0];
        return search == null || !search.baking || search.fabric == null ? found : search.fabric.found(found);
    }

    /** At the end of a bake: writes the list. Without one, a baked launch looks for mods as usual. */
    static void write() {
        ModSearch search = current;
        if (search == null || !search.baking) return;

        try {
            if (search.neoForge == null) throw new IllegalStateException("FML did not look for mods as expected");
            ModList.Builder list = new ModList.Builder(search.neoForge.files.gameDir());
            for (LoaderPlugin plugin : List.of(search.neoForge, search.fabric)) plugin.describe(list);
            list.build(search.neoForge.files.modsFolder()).write(search.files.modList());
            search.neoForge.deleteOldCopies();
        } catch (IOException | ReflectiveOperationException | RuntimeException e) {
            Log.warn("cannot save the list of mods; baked launches look for them again", e);
        }
    }

    /** Before a bake: its list would be for the old bake. */
    static void deleteList(NeoForgeBakeFiles files) {
        try {
            Files.deleteIfExists(files.modList());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
