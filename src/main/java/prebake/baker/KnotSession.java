package prebake.baker;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.impl.launch.knot.Knot;

import prebake.runtime.MixinPlugins;

/**
 * A Knot instance that has been initialized but whose game was never launched: Fabric Loader has located the
 * game, discovered and resolved mods, loaded class tweakers and bootstrapped Mixin, exactly as for a real launch.
 *
 * <p>This is the only class that depends on Fabric Loader and Mixin internals. When a loader update breaks the
 * baker, the fix belongs here.
 *
 * <p>The transformation pipeline mirrors {@code KnotClassDelegate.getPostMixinClassByteArray} in Fabric Loader 0.20:
 * <ol>
 *   <li>{@link Knot#getClassByteArray(String, boolean) getClassByteArray(name, true)} runs the game provider's
 *       entrypoint patches, then {@code FabricTransformer} (class tweakers / access wideners, package access
 *       fixes, {@code @Environment} stripping);</li>
 *   <li>the Mixin transformer runs on the result.</li>
 * </ol>
 */
final class KnotSession {
    private final Knot knot;
    private final IMixinTransformer mixinTransformer;
    private final List<Path> codeSources;

    private KnotSession(Knot knot, IMixinTransformer mixinTransformer, List<Path> codeSources) {
        this.knot = knot;
        this.mixinTransformer = mixinTransformer;
        this.codeSources = codeSources;
    }

    /**
     * Runs Knot's initialization. Note that this invokes the mods' {@code preLaunch} entrypoints, as a real launch would.
     */
    static KnotSession start(EnvType envType, String[] gameArgs) {
        Knot knot = new Knot(envType);
        ClassLoader knotClassLoader = knot.init(gameArgs);

        Object transformer = MixinEnvironment.getCurrentEnvironment().getActiveTransformer();

        if (!(transformer instanceof IMixinTransformer mixinTransformer)) {
            throw new IllegalStateException("Mixin has no active transformer after Knot initialization (found " + transformer + ")");
        }

        // KnotClassLoader delegates resource lookup to a URLClassLoader parent that holds exactly the code sources
        // Knot added (game jars, game libraries, mods), in the order Knot added them. That order decides which
        // copy of a duplicated class wins, so the baked class path has to reproduce it.
        if (!(knotClassLoader.getParent() instanceof URLClassLoader urlLoader)) {
            throw new IllegalStateException("Unsupported Knot class loader layout (parent is "
                    + knotClassLoader.getParent() + "); this Fabric Loader version is not supported yet");
        }

        List<Path> codeSources = new ArrayList<>();

        for (URL url : urlLoader.getURLs()) {
            try {
                codeSources.add(Path.of(url.toURI()));
            } catch (URISyntaxException | IllegalArgumentException e) {
                throw new IllegalStateException("Knot code source is not a local file: " + url, e);
            }
        }

        return new KnotSession(knot, mixinTransformer, List.copyOf(codeSources));
    }

    /** Knot's code sources in class lookup order. */
    List<Path> codeSources() {
        return codeSources;
    }

    /** The jars making up the game as loaded, i.e. after Fabric remapped them (obfuscated versions before 26.1). */
    List<Path> gameJars() {
        ModContainer minecraft = FabricLoader.getInstance().getModContainer("minecraft")
                .orElseThrow(() -> new IllegalStateException("no 'minecraft' builtin mod; only Minecraft is supported"));
        return minecraft.getOrigin().getPaths();
    }

    /**
     * The game jars Fabric started from, before remapping: what {@code fabric.gameJarPath} must name on a later
     * launch, which then reuses Fabric's cached remapped jars. For unobfuscated versions this equals {@link #gameJars()}.
     */
    List<Path> inputGameJars() {
        // Published by MinecraftGameProvider for mods that remap code themselves.
        Object shared = FabricLoader.getInstance().getObjectShare().get("fabric-loader:inputGameJars");

        if (shared instanceof List<?> jars && !jars.isEmpty() && jars.stream().allMatch(Path.class::isInstance)) {
            return jars.stream().map(Path.class::cast).toList();
        }

        return gameJars();
    }

    Collection<ModContainer> mods() {
        return FabricLoader.getInstance().getAllMods();
    }

    /** The class exactly as stored in the first code source that has it, or null if there is none. */
    byte[] rawBytes(String name) throws IOException {
        return knot.getClassByteArray(name, false);
    }

    /**
     * The class after every Fabric transformation except Mixin.
     *
     * @throws EnvironmentStrippedException if the whole class is annotated for the other side
     */
    byte[] preMixinBytes(String name) throws IOException, EnvironmentStrippedException {
        try {
            return knot.getClassByteArray(name, true);
        } catch (RuntimeException e) {
            // FabricTransformer refuses classes that are entirely @Environment(<other side>).
            if (e.getMessage() != null && e.getMessage().startsWith("Cannot load class " + name + " in environment type")) {
                throw new EnvironmentStrippedException(e.getMessage());
            }

            throw e;
        }
    }

    /**
     * Applies Mixin to the pre-Mixin bytes. Returns the input unchanged when no mixin targets the class.
     *
     * <p>Throws {@code IllegalClassLoadError} for classes that are mixins themselves (they are never loaded at
     * runtime) and other {@code MixinError}s when applying fails. After a failure Mixin may enter an error state
     * in which it silently stops transforming, so any failure makes the whole bake invalid.
     */
    byte[] applyMixins(String name, byte[] preMixinBytes) {
        return mixinTransformer.transformClassBytes(name, name, preMixinBytes);
    }

    /** Asks Mixin to generate a synthetic class it referenced while transforming, or returns null. */
    byte[] generateClass(String name) {
        return mixinTransformer.generateClass(MixinEnvironment.getCurrentEnvironment(), name);
    }

    /** Every class some selected mixin config targets, in binary (dotted) form. Call after the bake. */
    Set<String> mixinTargets() {
        Set<String> targets = new TreeSet<>();

        for (IMixinConfig config : selectedConfigs()) {
            for (String target : config.getTargets()) {
                targets.add(target.replace('/', '.'));
            }
        }

        return targets;
    }

    /**
     * The configs Mixin selected and prepared, in its order. {@code Mixins.getConfigs()} only holds configs that are
     * still waiting: Mixin removes each one when it selects it, which happens at the first class transformation.
     * Mixin internals: {@code MixinTransformer.processor}, {@code MixinProcessor.configs}.
     */
    private List<IMixinConfig> selectedConfigs() {
        try {
            Object processor = readField(mixinTransformer, "processor");
            List<IMixinConfig> result = new ArrayList<>();

            for (Object config : (List<?>) readField(processor, "configs")) {
                result.add((IMixinConfig) config);
            }

            return result;
        } catch (ReflectiveOperationException | ClassCastException e) {
            throw new IllegalStateException("Unsupported Mixin version: cannot read the transformer's configs", e);
        }
    }

    private static Object readField(Object owner, String name) throws ReflectiveOperationException {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    /**
     * Every Mixin config with its plugin, in Mixin's order, as the baked launcher has to set them up again
     * (see {@link MixinPlugins}). Call after the bake: Mixin creates plugins when it first selects the configs.
     */
    List<MixinPlugins.Config> mixinConfigs() {
        List<MixinPlugins.Config> result = new ArrayList<>();

        for (IMixinConfig mixinConfig : selectedConfigs()) {
            IMixinConfigPlugin plugin = mixinConfig.getPlugin();
            result.add(new MixinPlugins.Config(mixinConfig.getName(), plugin == null ? null : plugin.getClass().getName(),
                    MixinPlugins.Config.onLoadPackage(mixinConfig.getMixinPackage()), List.copyOf(mixinConfig.getTargets())));
        }

        return result;
    }

    /** Mirrors {@code KnotClassDelegate.canTransformClass}: Knot never transforms Log4j. */
    static boolean isTransformable(String name) {
        return !name.startsWith("org.apache.logging.log4j");
    }

    static final class EnvironmentStrippedException extends Exception {
        private static final long serialVersionUID = 1L;

        EnvironmentStrippedException(String message) {
            super(message);
        }
    }
}
