package prebake.neoforge;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import prebake.agent.Log;
import prebake.modlist.GuestLoader;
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
    /** {@code -Dprebake.guests=false} makes a baked launch leave other loaders' mods to what starts them without a bake. */
    static final String GUESTS_PROPERTY = "prebake.guests";
    private static final String NESTED_JARS = "net.neoforged.fml.loading.moddiscovery.locators.JarInJarDependencyLocator";

    private static volatile ModSearch current;

    private final NeoForgeBakeFiles files;
    private final boolean baking;
    private NeoForgeMods neoForge;
    private FabricMods fabric;
    private ModList saved;
    /** The loaders that run in NeoForge's game in this launch, instead of through Connector. */
    private List<GuestLoader> guests = List.of();

    private ModSearch(NeoForgeBakeFiles files, boolean baking) {
        this.files = files;
        this.baking = baking;
    }

    static void setUp(Path bakeDir, String side, boolean baking) {
        current = baking || !"false".equals(System.getProperty(PROPERTY)) ? new ModSearch(new NeoForgeBakeFiles(bakeDir, side), baking) : null;
    }

    /** Whether the bake has a loader that runs in NeoForge's game. */
    static boolean hasGuests() {
        ModSearch search = current;
        return search != null && !search.baking && !"false".equals(System.getProperty(GUESTS_PROPERTY)) && Files.isDirectory(search.files.guest(FabricMods.LOADER));
    }

    /**
     * Before anything else looks for mods: which jars in the mods folder have services for the loader. Leaves out those that
     * a guest replaces, so from here on, the guest has to run.
     *
     * @param call {@code {the jars, as a list of NamedPath, the game directory}}
     */
    public static Object services(Object[] call) {
        List<?> found = (List<?>) call[0];
        ModSearch search = current;
        if (search == null || found.isEmpty() || !hasGuests()) return found;

        try {
            ModList list = ModList.read(search.files.modList());
            GuestLoader fabric = new FabricMods(null, search.files);
            Path gameDir = ((Path) call[1]).toAbsolutePath();
            if (!list.isCurrent(gameDir.resolve("mods")) || !fabric.isReady(list)) return found;
            Set<Path> replaced = fabric.replaced(list).stream().map(jar -> gameDir.resolve(jar).normalize()).collect(Collectors.toSet());
            List<Object> kept = new ArrayList<>();

            for (Object jar : found) {
                Path[] paths = (Path[]) jar.getClass().getMethod("paths").invoke(jar);
                if (!replaced.contains(paths[0].toAbsolutePath().normalize())) kept.add(jar);
            }

            if (kept.size() < found.size()) search.guests = List.of(fabric);
            return kept;
        } catch (Throwable t) {
            Log.warn("cannot run other loaders in NeoForge's game; they start as they do without a bake", t);
            return found;
        }
    }

    /**
     * FML is about to look into the mods folder: tells it which jars are not for it.
     *
     * @param call {@code {the ILaunchContext}}
     */
    public static Object modsFolder(Object[] call) {
        ModSearch search = current;
        if (search == null || search.guests.isEmpty()) return null;

        try {
            search.start(call[0]);
            if (search.saved == null) throw new IllegalStateException("the mods folder changed since the start");

            for (GuestLoader guest : search.guests) {
                for (Path jar : Stream.concat(guest.replaced(search.saved).stream(), guest.originals(search.saved).stream()).toList()) {
                    search.neoForge.files.setLocated(call[0], search.neoForge.files.gameDir().resolve(jar));
                }
            }

            return null;
        } catch (ReflectiveOperationException | IOException | RuntimeException e) {
            throw search.failed(e);
        }
    }

    /** Only a call from FML says which of its module layers it is in. */
    private synchronized void start(Object modFileSystem) throws ReflectiveOperationException, IOException {
        if (neoForge != null) return;
        ModFiles access = new ModFiles(modFileSystem.getClass().getClassLoader());
        neoForge = new NeoForgeMods(access, files);
        fabric = new FabricMods(access, files);
        if (!guests.isEmpty()) guests = List.of(fabric);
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

            boolean done = nested && search.saved != null && search.neoForge.giveBack(search.saved, mods, pipeline);

            // A locator can also ask for the jars in its own one, before all mods are there.
            if (nested && !search.guests.isEmpty() && search.neoForge.files.hasGame(mods)) {
                if (!done) throw new IllegalStateException("the mods are not the ones that were baked");
                for (GuestLoader guest : search.guests) search.neoForge.add(guest.mods(search.saved), guest.libraries(search.saved));
            }

            return done ? null : pipeline;
        } catch (Throwable t) {
            if (!search.guests.isEmpty()) throw search.failed(t);
            Log.warn("cannot use the list of mods; NeoForge looks for them itself", t);
            current = null;
            return pipeline;
        }
    }

    /** The jar that would start these mods is left out already, and the game would not have them. */
    private IllegalStateException failed(Throwable cause) {
        return new IllegalStateException("Prebake cannot run Fabric Loader in NeoForge's game. Start with -D" + GUESTS_PROPERTY + "=false to run the mods as before.", cause);
    }

    /** All mods are found, and the game's classes can be loaded. */
    static void loadGuests(ClassLoader gameLoader) {
        ModSearch search = current;
        if (search == null) return;

        for (GuestLoader guest : search.guests) {
            try {
                guest.load(search.neoForge.game(gameLoader));
            } catch (ReflectiveOperationException | RuntimeException e) {
                throw search.failed(e);
            }
        }
    }

    /** Right before Minecraft starts. */
    static void beforeGame() {
        ModSearch search = current;
        if (search == null) return;

        for (GuestLoader guest : search.guests) {
            try {
                guest.beforeGame();
            } catch (ReflectiveOperationException e) {
                throw search.failed(e);
            }
        }
    }

    static boolean runsGuests() {
        ModSearch search = current;
        return search != null && !search.guests.isEmpty();
    }

    /** When mods can add their content. */
    static void startGuests(Object game) {
        ModSearch search = current;
        if (search == null) return;

        for (GuestLoader guest : search.guests) {
            try {
                guest.start(game);
            } catch (ReflectiveOperationException e) {
                throw search.failed(e);
            }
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
            ModList built = list.build(search.neoForge.files.modsFolder());
            built.write(search.files.modList());
            search.neoForge.deleteOldCopies();
            search.prepare(search.fabric, built);
        } catch (IOException | ReflectiveOperationException | RuntimeException e) {
            Log.warn("cannot save the list of mods; baked launches look for them again", e);
        }
    }

    private void prepare(GuestLoader guest, ModList list) {
        try {
            guest.prepare(neoForge, list);
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.warn("cannot get " + guest.provides() + " ready for NeoForge's game; its mods start as without a bake", e);
        }
    }

    /** Before a bake: its list would be for the old bake. */
    static void deleteList(NeoForgeBakeFiles files) {
        try {
            Files.deleteIfExists(files.modList());
            FabricMods.delete(files.guest(FabricMods.LOADER));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
