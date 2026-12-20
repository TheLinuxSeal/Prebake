package prebake.guest.fabric;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.jar.Manifest;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;

/** In place of Fabric Loader's own launcher, Knot: the game's classes, with those of all mods, are in a class loader already. */
final class HostLauncher extends FabricLauncherBase {
    private final EnvType side;
    private final ClassLoader game;

    /** Makes it Fabric Loader's launcher. */
    HostLauncher(EnvType side, ClassLoader game) {
        this.side = side;
        this.game = game;
    }

    @Override
    public EnvType getEnvironmentType() {
        return side;
    }

    @Override
    public ClassLoader getTargetClassLoader() {
        return game;
    }

    @Override
    public Class<?> loadIntoTarget(String name) throws ClassNotFoundException {
        return game.loadClass(name);
    }

    @Override
    public InputStream getResourceAsStream(String name) {
        return game.getResourceAsStream(name);
    }

    @Override
    public byte[] getClassByteArray(String name, boolean runTransformers) throws IOException {
        try (InputStream in = game.getResourceAsStream(name.replace('.', '/') + ".class")) {
            return in == null ? null : in.readAllBytes();
        }
    }

    @Override
    public boolean isClassLoaded(String name) {
        return false;
    }

    @Override
    public void addToClassPath(Path path, String... allowedPrefixes) {
        // The base loader has these jars.
    }

    @Override
    public void setAllowedPrefixes(Path path, String... prefixes) {
    }

    @Override
    public void setValidParentClassPath(Collection<Path> paths) {
    }

    @Override
    public Manifest getManifest(Path originPath) {
        return null;
    }

    @Override
    public String getEntrypoint() {
        return null;
    }

    @Override
    public List<Path> getClassPath() {
        return List.of();
    }
}
