/*
 * Parts of this file are adapted from Fabric Loader's Knot (changed for Prebake):
 *
 * Copyright 2016 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package prebake.runtime;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

import org.spongepowered.asm.launch.MixinBootstrap;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.FormattedException;
import net.fabricmc.loader.impl.game.GameProvider;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import net.fabricmc.loader.impl.launch.knot.MixinServiceKnot;
import net.fabricmc.loader.impl.launch.knot.MixinServiceKnotBootstrap;
import net.fabricmc.loader.impl.util.LoaderUtil;
import net.fabricmc.loader.impl.util.log.Log;
import net.fabricmc.loader.impl.util.log.LogCategory;

/**
 * A {@code FabricLauncher} for baked output: Fabric Loader still discovers mods, runs entrypoints and serves its
 * API, but every class comes straight from the JVM's application class loader. There is no Knot class loader, no
 * class transformation and no Mixin bootstrap, because {@code prebake bake} already applied all of it.
 *
 * <p>This follows {@code Knot.init} step by step, minus the class loader and transformer setup. Keep the two in
 * sync when updating Fabric Loader.
 */
public final class BakedLauncher extends FabricLauncherBase {
    static final String BAKE_DIR_PROPERTY = "prebake.bakeDir";
    static final String ALLOW_INCOMPLETE_PROPERTY = "prebake.allowIncomplete";

    private final Map<String, Object> properties = new HashMap<>();
    private final EnvType envType;
    private final ClassLoader classLoader = BakedLauncher.class.getClassLoader();
    private final List<Path> classPath;
    private final Set<Path> classPathSet;
    private final Map<Path, Manifest> manifests = new ConcurrentHashMap<>();
    private final MethodHandle findLoadedClass = findLoadedClassHandle();
    /** Original jar to the copy that stands in for it on the class path (normalized paths). */
    private final Map<Path, Path> substitutes = new HashMap<>();
    private GameProvider provider;
    /** Mixins the bake left for the launch, or null ({@link LiveMixins}). */
    private LiveMixins.Launch live;

    public BakedLauncher(EnvType envType) {
        this.envType = envType;

        this.classPath = RuntimeClassPath.entries();
        this.classPathSet = new LinkedHashSet<>(classPath);
    }

    public void launch(String[] args) {
        setupUncaughtExceptionHandler();
        if (AgentLaunch.active()) AgentLaunch.start(bakeDir(), envType.name().toLowerCase(Locale.ROOT));

        try {
            init(args);
            provider.launch(classLoader);
        } catch (FormattedException e) {
            if (AgentLaunch.active()) AgentLaunch.bakeRejected(bakeDir());
            handleFormattedException(e);
        }
    }

    private void init(String[] args) {
        setProperties(properties);
        if (RuntimeClassPath.inNativeImage()) setNativeJavaHome();

        Path bakeDir = bakeDir();
        BakeManifest manifest = readManifest(bakeDir);
        readSubstitutes(bakeDir);
        live = readLiveMixins(bakeDir);

        provider = createGameProvider(args);
        Log.finishBuiltinConfig();
        Log.info(LogCategory.GAME_PROVIDER, "Loading %s %s with Fabric Loader %s (Prebake baked mode%s: no Knot, %s)",
                provider.getGameName(), provider.getRawGameVersion(), FabricLoaderImpl.VERSION,
                RuntimeClassPath.inNativeImage() ? ", native image" : "",
                live == null ? "no runtime Mixin" : "Mixin only for -D" + LiveMixins.PROPERTY);

        Thread.currentThread().setContextClassLoader(classLoader);

        FabricLoaderImpl loader = FabricLoaderImpl.INSTANCE;
        loader.setGameProvider(provider);
        provider.initialize(this);
        loader.load();
        loader.freeze();

        verifyModSet(manifest, loader);

        // Class tweakers were applied at bake time; they are loaded only because mods may query them.
        loader.loadClassTweakers();

        // Knot starts Mixin here (FabricMixinBootstrap.init, finishMixinBootstrapping), registers every mod's Mixin
        // configs and then creates the transformer its class loader calls. A baked launch starts Mixin the same way
        // but registers no configs and creates no transformer, so Mixin never transforms anything. It runs only
        // because mods and Mixin config plugins call its APIs (MixinService, MixinEnvironment, MixinExtras'
        // bootstrap). Fabric's Mixin service asks the current launcher for classes, so it works with this one; it
        // names itself "Launchwrapper/Fabric" in the log when the launcher is not Knot.
        System.setProperty("mixin.bootstrapService", MixinServiceKnotBootstrap.class.getName());
        System.setProperty("mixin.service", MixinServiceKnot.class.getName());
        MixinBootstrap.init();
        // Mixins the bake left for the launch: Mixin gets the configs they are in, as on Knot.
        if (live != null) LiveMixins.registerConfigs(live, envType);
        finishMixinBootstrapping();

        provider.unlockClassPath(this);

        // On Knot, the first class transformation (at the latest, a preLaunch entrypoint class) makes Mixin create
        // the config plugins and call their setup hooks. Some mods initialize there.
        setUpMixinPlugins(bakeDir);
        // From here on, classes go through Mixin for the mixins left for the launch, which sets up those configs'
        // plugins itself.
        if (live != null) LiveMixins.activate(live, envType, isDevelopment(), classLoader, substitutes);

        try {
            loader.invokeEntrypoints("preLaunch", PreLaunchEntrypoint.class, PreLaunchEntrypoint::onPreLaunch);
        } catch (RuntimeException e) {
            throw FormattedException.ofLocalized("exception.initializerFailure", e);
        }
    }

    private void setUpMixinPlugins(Path bakeDir) {
        List<MixinPlugins.Config> configs;

        try {
            configs = MixinPlugins.read(bakeDir);
        } catch (IOException e) {
            throw new FormattedException("Prebake: cannot read bake output", e);
        }

        if (live != null) configs = configs.stream().filter(config -> !live.configs().contains(config.name())).toList();

        for (MixinPlugins.Failure failure : MixinPlugins.setUp(configs, classLoader)) {
            Log.error(LogCategory.MIXIN, "Mixin config plugin %s of %s failed in %s; the mod may not work",
                    failure.config().pluginClass(), failure.config().name(), failure.step(), failure.error());
        }

        Log.debug(LogCategory.MIXIN, "Set up %d Mixin config plugins as Mixin would", MixinPlugins.pluginCount(configs));
    }

    /**
     * A native image has no Java home, but Fabric Loader registers the runtime as the builtin {@code java} mod with
     * {@code java.home} as its location. The executable's directory is the closest equivalent.
     */
    private static void setNativeJavaHome() {
        if (System.getProperty("java.home") != null) return;

        Path home = ProcessHandle.current().info().command()
                .map(command -> Path.of(command).toAbsolutePath().getParent())
                .orElseGet(BakedLauncher::bakeDir);
        System.setProperty("java.home", home.toString());
    }

    private static Path bakeDir() {
        String value = System.getProperty(BAKE_DIR_PROPERTY);

        if (value == null) {
            throw new FormattedException("Prebake: not a baked launch",
                    "-D%s is not set. Start the game with the run script that prebake bake wrote.", BAKE_DIR_PROPERTY);
        }

        return Path.of(value);
    }

    private static BakeManifest readManifest(Path bakeDir) {
        BakeManifest manifest;

        try {
            manifest = BakeManifest.read(bakeDir);
        } catch (IOException e) {
            throw new FormattedException("Prebake: cannot read bake output", e);
        }

        if (!manifest.complete() && !Boolean.getBoolean(ALLOW_INCOMPLETE_PROPERTY)) {
            throw new FormattedException("Prebake: incomplete bake",
                    "The bake in %s had transformation failures (see bake-report.txt), so classes may be missing their "
                    + "mixins. Fix them and bake again, or pass -D%s=true to start anyway.", bakeDir, ALLOW_INCOMPLETE_PROPERTY);
        }

        return manifest;
    }

    private static LiveMixins.Launch readLiveMixins(Path bakeDir) {
        LiveMixins.Launch launch;

        try {
            launch = LiveMixins.Launch.read(bakeDir);
        } catch (IOException e) {
            throw new FormattedException("Prebake: cannot read bake output", e);
        }

        if (launch == null) return null;

        if (RuntimeClassPath.inNativeImage()) {
            throw new FormattedException("Prebake: mixins left for the launch",
                    "The bake left mixins for the launch (-D%s), which a native executable cannot apply.", LiveMixins.PROPERTY);
        }

        try {
            LiveMixins.startLaunch(launch);
        } catch (IllegalStateException e) {
            throw new FormattedException("Prebake: mixins left for the launch",
                    "The bake left the mixins %s for the launch (-D%s), but they cannot be applied: %s. Start the game with "
                    + "the run script or arguments file that the bake wrote, or bake without -D%2$s.",
                    launch.names().format(), LiveMixins.PROPERTY, e.getMessage());
        }

        return launch;
    }

    private void readSubstitutes(Path bakeDir) {
        try {
            ClassPathSubstitutes.read(bakeDir).forEach((original, copy) -> {
                if (Files.exists(original) && Files.exists(copy)) {
                    substitutes.put(LoaderUtil.normalizeExistingPath(original), LoaderUtil.normalizeExistingPath(copy));
                }
            });
        } catch (IOException e) {
            throw new FormattedException("Prebake: cannot read bake output", e);
        }
    }

    private void verifyModSet(BakeManifest manifest, FabricLoaderImpl loader) {
        if (!manifest.side().equalsIgnoreCase(envType.name())) {
            throw new FormattedException("Prebake: wrong side",
                    "This output was baked for the %s, but is being launched as %s.", manifest.side(), envType.name().toLowerCase());
        }

        List<String> differences = manifest.diffMods(ModSet.of(loader.getAllMods()));

        if (!differences.isEmpty()) {
            throw new FormattedException("Prebake: mods changed since the bake",
                    "The baked classes were made for a different mod set:%n  %s%nRun prebake bake again.",
                    String.join("\n  ", differences));
        }
    }

    private GameProvider createGameProvider(String[] args) {
        List<String> tried = new ArrayList<>();

        for (GameProvider candidate : ServiceLoader.load(GameProvider.class, classLoader)) {
            if (!candidate.isEnabled()) continue;
            if (candidate.locateGame(this, args)) return candidate;
            tried.add(candidate.getGameName());
        }

        throw new FormattedException("Prebake: game not found",
                "No game provider could locate the game (tried: %s). Check the class path in the run script.", tried);
    }

    // FabricLauncher

    @Override
    public void addToClassPath(Path path, String... allowedPrefixes) {
        Path normalized = LoaderUtil.normalizeExistingPath(path);
        Path substitute = substitutes.get(normalized);

        if (!classPathSet.contains(normalized) && (substitute == null || !classPathSet.contains(substitute))) {
            // The application class loader cannot grow, and adding an untransformed jar would bypass the bake.
            throw new FormattedException("Prebake: unbaked code source",
                    "Fabric Loader wants to add %s to the class path, but it was not part of the bake. Run prebake bake again.", normalized);
        }
    }

    @Override
    public void setAllowedPrefixes(Path path, String... prefixes) {
        // Knot uses these to hide parts of jars from the game; with a flat class path everything is visible.
    }

    @Override
    public void setValidParentClassPath(Collection<Path> paths) {
        // Knot's class path isolation has no equivalent on a flat class path.
    }

    @Override
    public EnvType getEnvironmentType() {
        return envType;
    }

    @Override
    public boolean isClassLoaded(String name) {
        if (findLoadedClass == null) return false;

        try {
            return (Class<?>) findLoadedClass.invoke(classLoader, name) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public Class<?> loadIntoTarget(String name) throws ClassNotFoundException {
        return Class.forName(name, false, classLoader);
    }

    @Override
    public InputStream getResourceAsStream(String name) {
        return classLoader.getResourceAsStream(name);
    }

    @Override
    public ClassLoader getTargetClassLoader() {
        return classLoader;
    }

    @Override
    public byte[] getClassByteArray(String name, boolean runTransformers) throws IOException {
        // Classes on the class path are already in their final, transformed form.
        byte[] bytes;

        try (InputStream in = classLoader.getResourceAsStream(LoaderUtil.getClassFileName(name))) {
            bytes = in == null ? null : in.readAllBytes();
        }

        // Classes of jars with mixins left for the launch are not baked: Fabric's transformations, as on Knot.
        if (bytes != null && runTransformers && live != null) bytes = LiveMixins.preMixinBytes(name, bytes, envType, isDevelopment());
        return bytes;
    }

    @Override
    public Manifest getManifest(Path originPath) {
        return manifests.computeIfAbsent(originPath, BakedLauncher::readJarManifest);
    }

    @Override
    public String getEntrypoint() {
        return provider.getEntrypoint();
    }

    @Override
    public List<Path> getClassPath() {
        return classPath;
    }

    private static Manifest readJarManifest(Path origin) {
        try {
            if (Files.isDirectory(origin)) {
                Path file = origin.resolve(JarFile.MANIFEST_NAME);
                if (!Files.isRegularFile(file)) return null;

                try (InputStream in = Files.newInputStream(file)) {
                    return new Manifest(in);
                }
            }

            try (JarFile jar = new JarFile(origin.toFile())) {
                return jar.getManifest();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** {@code ClassLoader.findLoadedClass}, reachable when the run script opens java.lang to the class path. */
    private static MethodHandle findLoadedClassHandle() {
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(ClassLoader.class, MethodHandles.lookup());
            return lookup.findVirtual(ClassLoader.class, "findLoadedClass", MethodType.methodType(Class.class, String.class));
        } catch (ReflectiveOperationException | IllegalAccessError | SecurityException e) {
            return null;
        }
    }
}
