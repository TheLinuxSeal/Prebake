package prebake.runtime;

import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.mixin.transformer.throwables.IllegalClassLoadError;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.ModContainerImpl;
import net.fabricmc.loader.impl.transformer.FabricTransformer;
import net.fabricmc.loader.impl.util.LoaderUtil;
import net.fabricmc.loader.impl.util.log.Log;
import net.fabricmc.loader.impl.util.log.LogCategory;

import prebake.baker.ReferenceScanner;

/**
 * Mixins that a bake leaves out, for Mixin to apply at launch as Fabric does ({@value #PROPERTY}): for mod
 * developers who change their mixins often, and would otherwise wait for a bake after every change. Each entry names
 * a Mixin config ({@code examplemod.mixins.json}) or a mixin class ({@code com.example.mixin.FooMixin}).
 *
 * <p>A listed mixin makes the mod jar that holds it <em>live</em>: none of that jar's classes are baked, so a new build
 * of the jar needs no new bake, and at launch they load as Fabric loads them, with Fabric's transformations and every
 * mixin that targets them. A (mixin, target) pair is live when the mixin is listed or its target is in a live jar. The
 * bake applies every other pair, and the launch applies the live ones, on top of the baked classes. Both decide in
 * Mixin's own reading of a mixin's targets ({@code MixinInfo$DeclaredTarget.of}, which {@link LiveMixinsAgent}
 * patches to call {@link #declaredTarget}), so a mixin that a config plugin adds is decided like any other.
 *
 * <p>At launch Mixin gets only the configs that have live pairs, and Prebake's agent hands it each class of the game
 * as the JVM loads it, as Knot would ({@link LiveMixinsAgent}).
 */
public final class LiveMixins {
    public static final String PROPERTY = "prebake.ignoreMixins";
    /** In the bake output: the list, the configs Mixin gets at launch and the class path entries of the game. */
    public static final String FILE = "live-mixins.txt";
    /** The agent's argument in the baked game's JVM arguments. */
    public static final String AGENT_ARGUMENT = "live-mixins";

    private enum Mode { OFF, BAKE, LAUNCH }

    private static volatile Mode mode = Mode.OFF;
    private static volatile Names names = Names.EMPTY;
    private static volatile List<ModContainer> liveMods;
    private static volatile Set<Path> liveJars;
    private static volatile Field targetName;
    private static final Set<String> CONFIGS_WITH_LIVE_PAIRS = ConcurrentHashMap.newKeySet();
    private static final Map<String, Boolean> LIVE_CLASSES = new ConcurrentHashMap<>();
    /** The mixin whose declared target {@code DeclaredTarget.of} is reading, on this thread. */
    private static final ThreadLocal<Object> READING = new ThreadLocal<>();

    private LiveMixins() {
    }

    /** The entries of a list as given: names that end in {@code .json} are configs, the others mixin classes. */
    public record Names(SortedSet<String> configs, SortedSet<String> classes) {
        public static final Names EMPTY = new Names(new TreeSet<>(), new TreeSet<>());

        /** Entries separated by commas, semicolons or white space. A class may be written with slashes or {@code .class}. */
        public static Names parse(String value) {
            SortedSet<String> configs = new TreeSet<>();
            SortedSet<String> classes = new TreeSet<>();

            if (value != null) {
                for (String entry : value.trim().split("[\\s,;]+")) {
                    if (entry.isEmpty()) continue;

                    if (entry.endsWith(".json")) {
                        configs.add(entry);
                    } else {
                        String name = entry.endsWith(".class") ? entry.substring(0, entry.length() - ".class".length()) : entry;
                        classes.add(name.replace('/', '.'));
                    }
                }
            }

            return new Names(configs, classes);
        }

        public boolean isEmpty() {
            return configs.isEmpty() && classes.isEmpty();
        }

        /** The list in one form whatever the order and separators it was written with: sorted, comma-separated. */
        public String format() {
            List<String> all = new ArrayList<>(configs);
            all.addAll(classes);
            return String.join(",", all);
        }

        boolean listed(String config, String mixinClass) {
            return configs.contains(config) || classes.contains(mixinClass);
        }

        /** The class files of the listed classes, with the slashes of a jar. */
        public List<String> classFiles() {
            return classes.stream().map(name -> name.replace('.', '/') + ".class").toList();
        }
    }

    /** Called first by the patched {@code MixinInfo$DeclaredTarget.of(Object, MixinInfo)}, with the mixin. */
    public static void enter(Object mixinInfo) {
        READING.set(mixinInfo);
    }

    /**
     * Called by the patched {@code MixinInfo$DeclaredTarget.of} with the target it is about to return, or null: keeps
     * the target (returns it) or drops it (returns null). A bake keeps the pairs that are not live, a launch the live
     * ones; with no list, everything stays.
     */
    public static Object declaredTarget(Object target) {
        Object mixinInfo = READING.get();
        READING.remove();
        return declaredTarget(target, mixinInfo);
    }

    static Object declaredTarget(Object target, Object mixinInfo) {
        Mode current = mode;
        if (target == null || current == Mode.OFF) return target;

        IMixinInfo info = (IMixinInfo) mixinInfo;
        String config = info.getConfig().getName();
        boolean live = names.listed(config, info.getClassName()) || isLiveClass(targetName(target));
        if (live) CONFIGS_WITH_LIVE_PAIRS.add(config);
        return (current == Mode.BAKE) != live ? target : null;
    }

    private static String targetName(Object target) {
        try {
            Field field = targetName;

            if (field == null) {
                field = target.getClass().getDeclaredField("name");
                field.setAccessible(true);
                targetName = field;
            }

            return (String) field.get(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unsupported Mixin version: cannot read a mixin target's name", e);
        }
    }

    /** Whether a class is in a live jar: one that holds a listed config or mixin. */
    static boolean isLiveClass(String className) {
        List<ModContainer> mods = liveMods();
        if (mods.isEmpty()) return false;

        return LIVE_CLASSES.computeIfAbsent(className, name -> {
            String file = name.replace('.', '/') + ".class";

            for (ModContainer mod : mods) {
                if (mod.findPath(file).isPresent()) return true;
            }

            return false;
        });
    }

    /** The mods that hold a listed config or mixin class. Fabric Loader has found the mods by the time Mixin asks. */
    static List<ModContainer> liveMods() {
        List<ModContainer> result = liveMods;

        if (result == null) {
            List<ModContainer> found = new ArrayList<>();

            for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
                if (mod.getMetadata().getType().equals("builtin")) continue;
                if (holds(mod, names)) found.add(mod);
            }

            liveMods = result = List.copyOf(found);
        }

        return result;
    }

    private static boolean holds(ModContainer mod, Names list) {
        for (String config : list.configs()) {
            if (mod.findPath(config).isPresent()) return true;
        }

        for (String file : list.classFiles()) {
            if (mod.findPath(file).isPresent()) return true;
        }

        return false;
    }

    /** The jars of the live mods as Knot puts them on its class path, normalized. */
    public static Set<Path> liveJars() {
        Set<Path> result = liveJars;

        if (result == null) {
            Set<Path> found = new LinkedHashSet<>();

            for (ModContainer mod : liveMods()) {
                for (Path path : ((ModContainerImpl) mod).getCodeSourcePaths()) {
                    if (Files.exists(path)) found.add(LoaderUtil.normalizeExistingPath(path));
                }
            }

            liveJars = result = Set.copyOf(found);
        }

        return result;
    }

    // The bake

    /** Before Fabric starts in the bake JVM: what to leave out. Needs the bake agent ({@link LiveMixinsAgent}). */
    public static void startBake(Names list) {
        names = list;
        mode = list.isEmpty() ? Mode.OFF : Mode.BAKE;
        if (!list.isEmpty()) LiveMixinsAgent.requirePatch();
    }

    /** The configs that had live pairs, so far (after the bake: all of them). */
    public static Set<String> configsWithLivePairs() {
        return Set.copyOf(CONFIGS_WITH_LIVE_PAIRS);
    }

    /** Entries of the list that no mod holds: probably misspelled. */
    public static List<String> unmatched() {
        List<String> result = new ArrayList<>();
        Collection<ModContainer> mods = FabricLoader.getInstance().getAllMods();

        for (String config : names.configs()) {
            if (mods.stream().noneMatch(mod -> mod.findPath(config).isPresent())) result.add(config);
        }

        for (String name : names.classes()) {
            String file = name.replace('.', '/') + ".class";
            if (mods.stream().noneMatch(mod -> mod.findPath(file).isPresent())) result.add(name);
        }

        return result;
    }

    /**
     * Writes what the launch needs ({@value #FILE}), or deletes the file if nothing is left for it.
     *
     * @param configs     the configs Mixin gets at launch, in Mixin's order
     * @param gameSources the class path entries the launch hands to Mixin: the overlay and Knot's code sources
     */
    public static void write(Path outDir, Names list, List<String> configs, Collection<Path> gameSources) throws IOException {
        Path file = outDir.resolve(FILE);

        if (list.isEmpty()) {
            Files.deleteIfExists(file);
            return;
        }

        List<String> lines = new ArrayList<>();
        lines.add("# Mixins this bake left for the launch (-D" + PROPERTY + "): Mixin applies them as their targets load.");
        lines.add("mixins\t" + list.format());
        configs.forEach(config -> lines.add("config\t" + config));
        gameSources.forEach(source -> lines.add("source\t" + source));
        Files.write(file, lines, StandardCharsets.UTF_8);
    }

    // The launch

    /** What {@value #FILE} says. */
    public record Launch(Names names, List<String> configs, Set<Path> gameSources) {
        /** The bake's file, or null if the bake left nothing for the launch. */
        public static Launch read(Path bakeDir) throws IOException {
            Path file = bakeDir.resolve(FILE);
            if (!Files.exists(file)) return null;

            Names list = Names.EMPTY;
            List<String> configs = new ArrayList<>();
            Set<Path> sources = new LinkedHashSet<>();

            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                int tab = line.indexOf('\t');
                if (line.startsWith("#") || tab < 0) continue;
                String value = line.substring(tab + 1);

                switch (line.substring(0, tab)) {
                    case "mixins" -> list = Names.parse(value);
                    case "config" -> configs.add(value);
                    case "source" -> {
                        Path path = Path.of(value);
                        if (Files.exists(path)) sources.add(LoaderUtil.normalizeExistingPath(path));
                    }
                    default -> {
                    }
                }
            }

            return list.isEmpty() ? null : new Launch(list, List.copyOf(configs), Set.copyOf(sources));
        }
    }

    /** Before Mixin starts in the baked game: from now on, Mixin keeps only the live pairs. */
    public static void startLaunch(Launch launch) {
        names = launch.names();
        mode = Mode.LAUNCH;
        LiveMixinsAgent.requirePatch();
    }

    /**
     * Gives Mixin the configs with live pairs, as Fabric gives it every config ({@code FabricMixinBootstrap.init}):
     * between Mixin's start and Fabric's end of the bootstrap, each decorated with its mod.
     */
    public static void registerConfigs(Launch launch, EnvType envType) {
        for (String config : launch.configs()) Mixins.addConfiguration(config);

        Map<String, ModContainerImpl> owners = new HashMap<>();

        for (ModContainerImpl mod : FabricLoaderImpl.INSTANCE.getModsInternal()) {
            for (String config : mod.getMetadata().getMixinConfigs(envType)) {
                if (launch.configs().contains(config)) owners.putIfAbsent(config, mod);
            }
        }

        try {
            IMixinConfig.class.getMethod("decorate", String.class, Object.class);
        } catch (NoSuchMethodException e) {
            return; // an old Mixin, which Fabric does not decorate either
        }

        try {
            Method apply = Class.forName("net.fabricmc.loader.impl.launch.FabricMixinBootstrap$MixinConfigDecorator")
                    .getDeclaredMethod("apply", Map.class);
            apply.setAccessible(true);
            apply.invoke(null, owners);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unsupported Fabric Loader: cannot decorate the Mixin configs left for the launch", e);
        }
    }

    /**
     * From now on, hands each class of the game that the JVM loads to Mixin, after Fabric's transformations for the
     * classes of live jars. Call once the configs are registered and before the first mod class loads.
     *
     * @param substitutes original jar to the copy that stands in for it on the class path
     */
    public static void activate(Launch launch, EnvType envType, boolean development, ClassLoader loader,
            Map<Path, Path> substitutes) {
        Object active = MixinEnvironment.getCurrentEnvironment().getActiveTransformer();

        if (!(active instanceof IMixinTransformer transformer)) {
            throw new IllegalStateException("Mixin has no active transformer after its bootstrap (found " + active + ")");
        }

        Set<Path> jars = new LinkedHashSet<>();
        for (Path jar : liveJars()) jars.add(substitutes.getOrDefault(jar, jar));

        Log.info(LogCategory.MIXIN, "Applying the mixins left for the launch (-D%s=%s) from %d configs; classes of %s load unbaked",
                PROPERTY, launch.names().format(), launch.configs().size(),
                jars.stream().map(jar -> jar.getFileName().toString()).toList());
        LiveMixinsAgent.activate(new LaunchTransformer(transformer, envType, development, loader, launch.gameSources(), jars));
    }

    /**
     * The class as Knot hands it to Mixin: for a class of a live jar, after Fabric's transformations, which the bake
     * did not apply to it. Other classes on the class path are already in their final form.
     */
    public static byte[] preMixinBytes(String name, byte[] bytes, EnvType envType, boolean development) {
        if (mode != Mode.LAUNCH || !isLiveClass(name)) return bytes;
        return FabricTransformer.transform(development, envType, name, bytes);
    }

    /** Hands the classes of the game to Mixin as they load. Installed by {@link LiveMixinsAgent}. */
    private static final class LaunchTransformer implements ClassFileTransformer {
        /** Not a class file: makes the JVM fail to load a class that Mixin failed on, as Knot fails it. */
        private static final byte[] BROKEN = {0};

        private enum Kind { OTHER, BAKED, LIVE }

        private final IMixinTransformer mixin;
        private final EnvType envType;
        private final boolean development;
        private final ClassLoader loader;
        private final Set<Path> gameSources;
        private final Set<Path> liveJars;
        /** By protection domain, which the class loader keeps one of per class path entry (identity keys). */
        private final Map<ProtectionDomain, Kind> kinds = new ConcurrentHashMap<>();
        private final Set<String> generated = ConcurrentHashMap.newKeySet();
        private final Method defineClass;
        /** The classes the live configs target, once Mixin has prepared them; baked classes outside it skip Mixin. */
        private volatile Set<String> targets;

        LaunchTransformer(IMixinTransformer mixin, EnvType envType, boolean development, ClassLoader loader,
                Set<Path> gameSources, Set<Path> liveJars) {
            this.mixin = mixin;
            this.envType = envType;
            this.development = development;
            this.loader = loader;
            this.gameSources = gameSources;
            this.liveJars = liveJars;

            try {
                // Reachable because the baked game's JVM arguments open java.lang to the class path.
                defineClass = ClassLoader.class.getDeclaredMethod("defineClass", String.class, byte[].class, int.class,
                        int.class, ProtectionDomain.class);
                defineClass.setAccessible(true);
            } catch (ReflectiveOperationException | RuntimeException e) {
                throw new IllegalStateException("cannot define the classes Mixin generates (is java.lang open to the class path?)", e);
            }
        }

        @Override
        public byte[] transform(ClassLoader classLoader, String className, Class<?> classBeingRedefined,
                ProtectionDomain domain, byte[] bytes) {
            if (classLoader != loader || classBeingRedefined != null || className == null || domain == null) return null;

            Kind kind = kinds.computeIfAbsent(domain, this::kind);
            if (kind == Kind.OTHER) return null;

            String name = className.replace('/', '.');
            if (name.startsWith("org.apache.logging.log4j")) return null; // Knot never transforms Log4j

            // Knot hands every class to Mixin, which parses each one. Only the classes of live jars and the targets
            // of live mixins need it here: the others are baked, and no live mixin targets them.
            if (kind == Kind.BAKED) {
                Set<String> known = targets();
                if (known != null && !known.contains(name)) return null;
            }

            try {
                byte[] input = kind == Kind.LIVE ? FabricTransformer.transform(development, envType, name, bytes) : bytes;
                byte[] output = mixin.transformClassBytes(name, name, input);
                if (output == null) output = input;
                if (output != input) defineGenerated(output, domain);
                return output == bytes ? null : output;
            } catch (IllegalClassLoadError e) {
                // A class in a mixin package that no live mixin applied to: it loads as it is, as in a baked game.
                return null;
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError error) throw error;
                Log.error(LogCategory.MIXIN, "Mixin failed on %s, with the mixins left for the launch (-D%s); the class "
                        + "cannot load, as on Fabric", name, PROPERTY, t);
                return BROKEN;
            }
        }

        /**
         * What the live configs target, or null until Mixin has selected and prepared them, which it does on the
         * first class it is handed. Mixin internals: {@code MixinTransformer.processor}, {@code MixinProcessor.configs}.
         */
        private Set<String> targets() {
            Set<String> known = targets;
            if (known != null) return known;
            if (Mixins.getUnvisitedCount() > 0) return null;

            try {
                Set<String> found = new java.util.HashSet<>();

                for (Object config : (List<?>) field(field(mixin, "processor"), "configs")) {
                    for (String target : ((IMixinConfig) config).getTargets()) found.add(target.replace('/', '.'));
                }

                targets = known = Set.copyOf(found);
            } catch (ReflectiveOperationException | RuntimeException e) {
                // Then every class goes to Mixin, as on Knot.
                targets = known = null;
                Log.debug(LogCategory.MIXIN, "Cannot read what the live configs target (%s); handing every class to Mixin", e);
            }

            return known;
        }

        private static Object field(Object owner, String name) throws ReflectiveOperationException {
            Field field = owner.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(owner);
        }

        private Kind kind(ProtectionDomain domain) {
            CodeSource source = domain.getCodeSource();
            if (source == null || source.getLocation() == null) return Kind.OTHER;

            Path path;

            try {
                path = Path.of(source.getLocation().toURI());
                if (!Files.exists(path)) return Kind.OTHER;
                path = LoaderUtil.normalizeExistingPath(path);
            } catch (URISyntaxException | RuntimeException e) {
                return Kind.OTHER;
            }

            if (liveJars.contains(path)) return Kind.LIVE;
            return gameSources.contains(path) ? Kind.BAKED : Kind.OTHER;
        }

        /**
         * Mixin refers to classes that it makes on demand (synthetic inner classes of mixins, argument bundles),
         * which Knot asks it for when the JVM cannot find them. The application class loader cannot ask: define them
         * now, as the bake does ({@code Baker.collectGeneratedClasses}).
         */
        private void defineGenerated(byte[] transformed, ProtectionDomain domain) throws ReflectiveOperationException {
            Deque<byte[]> pending = new ArrayDeque<>();
            pending.push(transformed);
            UnaryOperator<String> file = reference -> reference.replace('.', '/') + ".class";

            while (!pending.isEmpty()) {
                for (String reference : ReferenceScanner.referencedClasses(pending.pop())) {
                    if (generated.contains(reference) || loader.getResource(file.apply(reference)) != null) continue;

                    byte[] bytes = mixin.generateClass(MixinEnvironment.getCurrentEnvironment(), reference);
                    if (bytes == null || !generated.add(reference)) continue;

                    defineClass.invoke(loader, reference, bytes, 0, bytes.length, domain);
                    pending.push(bytes);
                }
            }
        }
    }
}
