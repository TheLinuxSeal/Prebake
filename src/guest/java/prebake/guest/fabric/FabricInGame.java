package prebake.guest.fabric;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.game.GameProvider;
import net.fabricmc.loader.impl.util.SystemProperties;
import net.fabricmc.loader.impl.util.log.Log;

/**
 * Fabric Loader in a game that another loader starts. It is the original one, without its launcher: it reads its mods,
 * checks what they need, answers their questions, and starts them.
 *
 * <p>This package is in the game's class loader, next to Fabric Loader, so others only call it by reflection.
 */
public final class FabricInGame {
    private static EnvType side;

    private FabricInGame() {
    }

    /**
     * Reads the mods and gets them ready, as Fabric Loader does before the game starts.
     *
     * @param hostMods {@code {ID, other IDs, version, name, description, authors, icon, root}} of each mod of the base loader
     * @param jars     the Fabric mods, also those that were inside others
     * @param names    the names of Minecraft's code for Fabric mods and in this game, in Fabric's format
     */
    public static void load(ClassLoader game, boolean client, String version, Path gameDir, List<Object[]> hostMods, List<Path> jars, Path names) throws IOException {
        side = client ? EnvType.CLIENT : EnvType.SERVER;
        Log.init(new HostLog());
        List<GameProvider.BuiltinMod> builtin = new ArrayList<>();
        Set<String> ids = new HashSet<>(), others = new HashSet<>();
        for (Object[] mod : hostMods) ids.add((String) mod[0]);

        for (Object[] mod : hostMods) {
            builtin.add(hostMod((String) mod[0], mod));
            // Another ID is a mod of its own, until Fabric Loader has checked what the mods need.
            for (Object id : (List<?>) mod[1]) if (!ids.contains(id) && others.add((String) id)) builtin.add(hostMod((String) id, mod));
        }

        System.setProperty(SystemProperties.MAPPING_PATH, names.toString()); // read when the first mod asks
        new HostLauncher(side, game);
        FabricLoaderImpl loader = FabricLoaderImpl.INSTANCE;
        loader.setGameProvider(new HostGame(version, gameDir, builtin));
        // Its settings for where mods are: none in the folder, where they are not converted, but all in a list.
        Path folder = Files.createTempDirectory("prebake-fabric"), list = folder.resolve("mods.txt"), none = Files.createDirectory(folder.resolve("none"));

        try {
            Files.write(list, jars.stream().map(jar -> jar.toAbsolutePath().toString()).toList());
            System.setProperty(SystemProperties.ADD_MODS, "@" + list);
            System.setProperty(SystemProperties.MODS_FOLDER, none.toString());
            loader.load();
            loader.getModsInternal().removeIf(mod -> others.contains(mod.getMetadata().getId())); // can still be found by the ID
            loader.freeze();
        } finally {
            System.clearProperty(SystemProperties.ADD_MODS);
            System.clearProperty(SystemProperties.MODS_FOLDER);
            Files.deleteIfExists(list);
            Files.deleteIfExists(none);
            Files.deleteIfExists(folder);
        }
    }

    private static GameProvider.BuiltinMod hostMod(String id, Object[] mod) {
        return new GameProvider.BuiltinMod(List.of((Path) mod[7]), HostMod.of(id, (String) mod[2], (String) mod[3], (String) mod[4], (String) mod[5], (String) mod[6]));
    }

    /** Before Minecraft's main class is loaded. */
    public static void beforeGame() {
        FabricLoaderImpl.INSTANCE.invokeEntrypoints("preLaunch", PreLaunchEntrypoint.class, PreLaunchEntrypoint::onPreLaunch);
    }

    /** When the game's own content is there and mods can add theirs. */
    public static void start(Object game) {
        FabricLoaderImpl loader = FabricLoaderImpl.INSTANCE;
        loader.prepareModInit(loader.getGameDir(), game);
        loader.invokeEntrypoints("main", ModInitializer.class, ModInitializer::onInitialize);

        if (side == EnvType.CLIENT) {
            loader.invokeEntrypoints("client", ClientModInitializer.class, ClientModInitializer::onInitializeClient);
        } else {
            loader.invokeEntrypoints("server", DedicatedServerModInitializer.class, DedicatedServerModInitializer::onInitializeServer);
        }
    }
}
