package prebake.guest.fabric;

import java.util.ArrayList;
import java.util.List;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import net.fabricmc.loader.api.metadata.ModMetadata;

/** The mod in {@link FabricInGameTest}, which loads it with the original Fabric Loader. */
public final class TestMod implements PreLaunchEntrypoint, ModInitializer, ClientModInitializer {
    public static final List<String> CALLS = new ArrayList<>();
    private static final List<String> FABRICS_OWN = List.of("java", "fabricloader", "mixinextras");

    @Override
    public void onPreLaunch() {
        CALLS.add("preLaunch");
    }

    @Override
    @SuppressWarnings("deprecation") // mods use it
    public void onInitialize() {
        CALLS.add("main " + FabricLoader.getInstance().getGameInstance());
    }

    @Override
    public void onInitializeClient() {
        CALLS.add("client");
    }

    /** What mods can ask Fabric Loader. Called from the test, which has other classes with these names. */
    public static List<String> answers() {
        FabricLoader loader = FabricLoader.getInstance();
        ModMetadata other = loader.getModContainer("other-mod").orElseThrow().getMetadata();
        return List.of("other_mod " + loader.isModLoaded("other_mod"), "other-mod " + loader.isModLoaded("other-mod"), "nothing " + loader.isModLoaded("nothing"),
                "mods " + loader.getAllMods().stream().map(mod -> mod.getMetadata().getId()).filter(id -> !FABRICS_OWN.contains(id)).sorted().toList(),
                "version " + other.getVersion() + " by " + other.getAuthors().iterator().next().getName(), "icon " + other.getIconPath(64).orElseThrow(),
                "folder " + loader.getGameDir().getFileName(), "environment " + loader.getEnvironmentType(),
                "class " + loader.getMappingResolver().mapClassName("intermediary", "net.minecraft.class_1"));
    }
}
