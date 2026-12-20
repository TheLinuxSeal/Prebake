package prebake.guest.fabric;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import net.fabricmc.loader.impl.game.GameProvider;
import net.fabricmc.loader.impl.game.patch.GameTransformer;
import net.fabricmc.loader.impl.launch.FabricLauncher;
import net.fabricmc.loader.impl.util.Arguments;

/** The game, for Fabric Loader: one that is found and started by someone else, and that has mods already. */
final class HostGame implements GameProvider {
    private final String version;
    private final Path gameDir;
    private final List<BuiltinMod> mods;
    private final Arguments arguments = new Arguments();

    HostGame(String version, Path gameDir, List<BuiltinMod> mods) {
        this.version = version;
        this.gameDir = gameDir;
        this.mods = mods;
    }

    @Override
    public String getGameId() {
        return "minecraft";
    }

    @Override
    public String getGameName() {
        return "Minecraft";
    }

    @Override
    public String getRawGameVersion() {
        return version;
    }

    @Override
    public String getNormalizedGameVersion() {
        return version;
    }

    @Override
    public Collection<BuiltinMod> getBuiltinMods() {
        return mods;
    }

    @Override
    public Path getLaunchDirectory() {
        return gameDir;
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public Arguments getArguments() {
        return arguments;
    }

    @Override
    public String[] getLaunchArguments(boolean sanitize) {
        return new String[0];
    }

    /** NeoForge uses Mojang's names. Fabric Loader would expect its own, as before Minecraft 26.1. */
    @Override
    public String getRuntimeNamespace(String defaultNamespace) {
        return "mojang";
    }

    @Override
    public boolean canOpenErrorGui() {
        return false;
    }

    // The rest is for Fabric Loader's own launcher.

    @Override
    public String getEntrypoint() {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean requiresUrlClassLoader() {
        return false;
    }

    @Override
    public Set<BuiltinTransform> getBuiltinTransforms(String className) {
        return Set.of();
    }

    @Override
    public boolean locateGame(FabricLauncher launcher, String[] args) {
        return true;
    }

    @Override
    public void initialize(FabricLauncher launcher) {
    }

    @Override
    public GameTransformer getEntrypointTransformer() {
        throw new UnsupportedOperationException();
    }

    @Override
    public void unlockClassPath(FabricLauncher launcher) {
    }

    @Override
    public void launch(ClassLoader loader) {
        throw new UnsupportedOperationException();
    }
}
