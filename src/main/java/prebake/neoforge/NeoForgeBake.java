package prebake.neoforge;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.instrument.Instrumentation;
import java.lang.module.ModuleReader;
import java.lang.module.ResolvedModule;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import prebake.agent.Log;
import prebake.baker.DefinedClassRecorder;
import prebake.baker.ReferenceScanner;
import prebake.runtime.MixinPlugins;
import prebake.util.BakeFiles;

/**
 * Bakes a NeoForge launch: runs in the launch's own JVM once ModLauncher and FML have set everything up, just before
 * Minecraft's main class would start ({@link Hooks#beforeTarget}). Every class of the game layer (Minecraft,
 * NeoForge, mods and their libraries) goes through ModLauncher's real transformation pipeline, as
 * {@code TransformingClassLoader} would load it: launch plugins (Mixin, FML's {@code RuntimeDistCleaner}, access
 * transformers, enum extension, Sinytra Connector's), coremods. Classes that change, and the classes Mixin
 * generates, go to {@code <side>-classes.zip}; classes ModLauncher refuses to load go to {@code <side>-rejected.txt}.
 *
 * <p>ModLauncher and Mixin live in module layers that prebake.jar's class loader does not see, so they are reached
 * through reflection.
 */
final class NeoForgeBake {
    private static final String TRANSFORMING_CLASS_LOADER = "cpw.mods.modlauncher.TransformingClassLoader";
    /** {@code ITransformerActivity.CLASSLOADING_REASON}: what the class loader passes when it defines a class. */
    private static final String CLASSLOADING = "classloading";
    private static final int PROGRESS_EVERY = 10_000;

    private final ModuleLayer layer;
    private final ClassLoader loader;
    private final Method transform;
    private final MixinAccess mixin;
    private final LoadedMods mods;
    private final ClientCode clientCode;
    private final MissingReferences references;
    private final CompletableFuture<List<ModJars.Mod>> jars;

    private final SortedMap<String, byte[]> overlay = new TreeMap<>();
    private final SortedMap<String, NeoForgeBakeFiles.Rejection> rejected = new TreeMap<>();
    private final SortedMap<String, String> failures = new TreeMap<>();
    /** Classes a mixin failed to apply to; they fail the same way at runtime. */
    private final SortedMap<String, String> mixinErrors = new TreeMap<>();
    private final SortedSet<String> generated = new TreeSet<>();
    private final SortedSet<String> definedDuringBake = new TreeSet<>();
    private final SortedMap<String, SortedSet<String>> unresolved = new TreeMap<>();
    private final Map<String, String> universe = new TreeMap<>(); // class -> module
    private final SortedSet<String> emptyModules = new TreeSet<>();
    private int unchanged;

    private NeoForgeBake(ModuleLayer layer, String side, Instrumentation instrumentation) throws ReflectiveOperationException {
        this.layer = layer;
        clientCode = new ClientCode(side.equals("server"));
        references = new MissingReferences(clientCode);
        this.loader = layer.findLoader("minecraft");

        Class<?> loaderClass = loader.getClass();
        if (!loaderClass.getName().equals(TRANSFORMING_CLASS_LOADER)) {
            throw new IllegalStateException("Minecraft is loaded by " + loaderClass.getName() + ", not ModLauncher's " + TRANSFORMING_CLASS_LOADER);
        }

        openTo(instrumentation, loaderClass);
        transform = loaderClass.getDeclaredMethod("buildTransformedClassNodeFor", String.class, String.class);
        transform.setAccessible(true);
        mixin = new MixinAccess(loader, instrumentation);
        mods = LoadedMods.read(loader, instrumentation);
        jars = CompletableFuture.supplyAsync(() -> ModJars.read(mods.folder()));
    }

    /** Bakes, writes the bake to {@code dir} and returns the exit status for the bake JVM. */
    static int run(Path dir, String side, String target, ModuleLayer layer, Instrumentation instrumentation) {
        long start = System.nanoTime();
        Log.info("baking NeoForge (" + side + ", before " + target + ") into " + dir);

        try {
            // The JVM's class data archive of the old bake: it would hold classes this bake may change.
            for (String file : BakeFiles.cacheFiles(side)) BakeFiles.deleteIfExists(dir.resolve(file));
            ModSearch.deleteList(new NeoForgeBakeFiles(dir, side));
            NeoForgeBake bake = new NeoForgeBake(layer, side, instrumentation);
            bake.bakeAll();
            bake.collectGeneratedClasses();
            bake.keepClassesLoadedDuringBake();

            List<MixinPlugins.Config> configs = bake.mixin.configs();
            ModReport modReport = bake.modReport();
            long millis = (System.nanoTime() - start) / 1_000_000;
            bake.write(new NeoForgeBakeFiles(dir, side), configs, modReport, millis);
            // FML stops with an error screen if a mod has a problem, and then has to find it again.
            if (bake.mods.problems().stream().noneMatch(LoadedMods.Problem::error)) ModSearch.write();

            Log.info(String.format("baked %,d classes in %.1f s: %,d changed, %,d generated, %,d refused, %,d failed (report: %s)",
                    bake.universe.size(), millis / 1000.0, bake.overlay.size() - bake.generated.size() - bake.definedDuringBake.size(),
                    bake.generated.size() + bake.definedDuringBake.size(), bake.rejected.size(), bake.failures.size(),
                    new NeoForgeBakeFiles(dir, side).report()));
            if (modReport != null) Log.info(modReport.summary());
            return bake.failures.isEmpty() ? 0 : 1;
        } catch (Throwable t) {
            Log.warn("the NeoForge bake failed", t);
            t.printStackTrace();
            return 1;
        }
    }

    private void bakeAll() throws IOException {
        List<ResolvedModule> modules = layer.configuration().modules().stream()
                .filter(module -> layer.findLoader(module.name()) == loader)
                .sorted((a, b) -> a.name().compareTo(b.name()))
                .toList();

        for (ResolvedModule module : modules) {
            LoadedMods.Mod mod = mods.in(module.name());
            boolean checkReferences = mod != null && !mod.ids().contains("minecraft") && !mod.ids().contains("neoforge");

            try (ModuleReader reader = module.reference().open()) {
                List<String> entries = entries(module, reader);
                if (entries.isEmpty()) emptyModules.add(module.name());

                for (String entry : entries) {
                    if (!isClassEntry(entry)) continue;

                    String name = entry.substring(0, entry.length() - ".class".length()).replace('/', '.');
                    if (universe.putIfAbsent(name, module.name()) != null) continue; // a package lives in one module

                    byte[] raw;
                    try (InputStream in = reader.open(entry).orElseThrow()) {
                        raw = in.readAllBytes();
                    }

                    bakeClass(name, raw);
                    if (checkReferences) references.addLater(module.name(), name, raw);

                    if (universe.size() % PROGRESS_EVERY == 0) Log.info(String.format("%,d classes", universe.size()));
                }
            }
        }
    }

    /**
     * The module's entries, sorted. NeoForge's module readers (securejarhandler's) cannot list, but every module's
     * location is the root of a path in JarJarFileSystems' union file system, which can be walked.
     */
    private static List<String> entries(ResolvedModule module, ModuleReader reader) throws IOException {
        Stream<String> listed = reader.list();

        if (listed == null) {
            // No location: Mixin's "mixin_synthetic" module, whose classes Mixin generates when they are loaded.
            Optional<URI> location = module.reference().location();
            if (location.isEmpty()) return List.of();

            Path root = Path.of(location.get());
            if (!Files.exists(root)) return List.of(); // placeholders, like Sinytra Connector's "~nonexistent"

            try (Stream<Path> paths = Files.walk(root)) {
                listed = paths.filter(Files::isRegularFile).map(path -> root.relativize(path).toString().replace('\\', '/')).toList().stream();
            }
        }

        try (Stream<String> entries = listed) {
            return entries.sorted().toList();
        }
    }

    static boolean isClassEntry(String entry) {
        return entry.endsWith(".class") && !entry.startsWith("META-INF/") && !entry.endsWith("module-info.class");
    }

    private void bakeClass(String name, byte[] raw) {
        byte[] transformed;

        try {
            transformed = (byte[]) transform.invoke(loader, name, CLASSLOADING);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof VirtualMachineError error) throw error;

            NeoForgeBakeFiles.Rejection rejection = rejection(name, cause);

            if (rejection == null) {
                failures.put(name, stackTrace(cause));
            } else {
                rejected.put(name, rejection);
                if (isMixinError(cause)) mixinErrors.put(name, rootMessage(cause));
            }

            // Mixin skips every later class, silently, if its error handling itself failed (MixinProcessor.errorState).
            if (mixin.inErrorState()) throw new IllegalStateException("Mixin is in its error state after " + name, cause);
            return;
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }

        if (Arrays.equals(raw, transformed)) {
            unchanged++;
        } else {
            overlay.put(name, transformed);
        }
    }

    /**
     * What ModLauncher refuses to load, as it would refuse it in a launch without Prebake: other-side classes, mixin
     * classes, and classes a mixin fails to apply to (Mixin throws; on a server, typically client compat code that
     * nothing loads there). Null for anything else, which makes the bake fail.
     */
    static NeoForgeBakeFiles.Rejection rejection(String name, Throwable cause) {
        String message = String.valueOf(cause.getMessage());

        // Mixin's ModLauncher service refuses classes of mixin packages.
        if (cause instanceof NoClassDefFoundError && message.equals(name + " is invalid")) {
            return new NeoForgeBakeFiles.Rejection(true, message);
        }

        // Mixin refuses mixin classes ("Illegal classload request for <class>. Mixin is defined in <config> ..."),
        // wrapped in a MixinTransformerError when it notices while applying.
        Throwable root = root(cause);
        if (root.getClass().getName().equals("org.spongepowered.asm.mixin.transformer.throwables.IllegalClassLoadError")) {
            return new NeoForgeBakeFiles.Rejection(true, String.valueOf(root.getMessage()));
        }

        // FML's RuntimeDistCleaner: "Attempted to load class <class> for invalid dist <dist>"
        if (cause.getClass() == RuntimeException.class && message.startsWith("Attempted to load class ") && message.contains(" for invalid dist ")) {
            return new NeoForgeBakeFiles.Rejection(false, message);
        }

        if (isMixinError(cause)) return new NeoForgeBakeFiles.Rejection(true, message + ": " + rootMessage(cause));
        return null;
    }

    /** A mixin that failed to apply (as opposed to a mixin class being loaded). */
    static boolean isMixinError(Throwable cause) {
        return cause instanceof Error && cause.getClass().getName().startsWith("org.spongepowered.asm.mixin.")
                && !root(cause).getClass().getName().endsWith(".IllegalClassLoadError");
    }

    private static Throwable root(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return root;
    }

    private static String rootMessage(Throwable t) {
        Throwable root = root(t);
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }

    /**
     * Transformed code can refer to classes that are in no jar: Mixin generates some on demand, and mixin tooling such
     * as MixinExtras defines others while applying mixins. Follows references out of every changed class until closed.
     */
    private void collectGeneratedClasses() {
        Deque<String> pending = new ArrayDeque<>(overlay.keySet());

        while (!pending.isEmpty()) {
            String referrer = pending.pop();

            for (String reference : ReferenceScanner.referencedClasses(overlay.get(referrer))) {
                if (universe.containsKey(reference) || overlay.containsKey(reference) || rejected.containsKey(reference)) continue;

                SortedSet<String> knownUnresolved = unresolved.get(reference);
                if (knownUnresolved != null) {
                    knownUnresolved.add(referrer);
                    continue;
                }

                byte[] bytes = mixin.generateClass(reference);

                if (bytes != null) {
                    generated.add(reference);
                } else {
                    // Loading may define it (Mixin generates some classes when the loader asks for them); either way,
                    // a class the game's loader defined without a jar was made in this JVM: by mixin tooling, or Mixin.
                    boolean exists = exists(reference);
                    bytes = DefinedClassRecorder.get(reference);

                    if (bytes == null || !definedByGameLoader(reference)) {
                        if (!exists) unresolved.computeIfAbsent(reference, r -> new TreeSet<>()).add(referrer);
                        continue; // else it is outside the game layer: JDK, ModLauncher's layers
                    }

                    definedDuringBake.add(reference);
                }

                overlay.put(reference, bytes);
                pending.push(reference);
            }
        }
    }

    /**
     * Mixin config plugins load their classes while the bake runs, before Mixin knows their packages: a plugin class
     * in its own mixin package loads fine then, but Mixin refuses it when the bake transforms it later. Whatever this
     * JVM did load from the game layer is loadable at runtime too.
     */
    private void keepClassesLoadedDuringBake() {
        for (String name : List.copyOf(rejected.keySet())) {
            if (!rejected.get(name).error()) continue;

            byte[] defined = DefinedClassRecorder.get(name);
            // Loading a class this JVM already defined returns it; any other mixin class is refused again.
            if (defined == null || !exists(name)) continue;

            rejected.remove(name);
            overlay.put(name, defined);
        }
    }

    private boolean exists(String name) {
        try {
            Class.forName(name, false, loader);
            return true;
        } catch (ClassNotFoundException | LinkageError | RuntimeException e) {
            return false;
        }
    }

    private boolean definedByGameLoader(String name) {
        try {
            return Class.forName(name, false, loader).getClassLoader() == loader;
        } catch (ClassNotFoundException | LinkageError | RuntimeException e) {
            return false;
        }
    }

    /** What does not fit together in this set of mods. Null if the report itself fails, which is no reason to fail the bake. */
    private ModReport modReport() {
        try {
            ModReport report = new ModReport(mods, universe, jars.join(), MixinProblems.all(), mixinErrors, clientCode);
            report.findMissing(references, this::classFiles);
            return report;
        } catch (RuntimeException e) {
            Log.warn("cannot check if the mods fit together; the bake is not affected", e);
            return null;
        }
    }

    /**
     * The class as the game would load it, and as it is in its jar: FML removes what is only for the other side. Null if
     * there is no such class, and empty if there is, but not how it would be: it cannot be read, or a mixin breaks it. One
     * that the game refuses to load counts as there.
     */
    private List<byte[]> classFiles(String name) {
        if (mixinErrors.containsKey(name)) return List.of();
        List<byte[]> files = new ArrayList<>();
        byte[] changed = overlay.get(name);
        if (changed != null) files.add(changed);
        String path = name.replace('.', '/') + ".class";

        try (InputStream in = loader.getResourceAsStream(path)) {
            if (in != null) files.add(in.readAllBytes());
            if (!files.isEmpty() || universe.containsKey(name)) return files;

            // Not in the game layer: FML's layers and the JDK, whose class loaders find a class, but not always its file.
            Class<?> type = Class.forName(name, false, loader);

            try (InputStream file = type.getModule().getResourceAsStream(path)) {
                return file == null ? files : List.of(file.readAllBytes());
            }
        } catch (ClassNotFoundException e) {
            return null;
        } catch (IOException | LinkageError | RuntimeException e) {
            return files; // it is there, but cannot be read
        }
    }

    private void write(NeoForgeBakeFiles files, List<MixinPlugins.Config> configs, ModReport modReport, long millis) throws IOException {
        Files.createDirectories(files.dir);
        files.writeRejected(rejected);
        MixinPlugins.write(files.dir, configs);
        writeZip(files.classes(), overlay);
        NeoForgeBakeFiles.write(files.report(), report(configs, modReport, millis));
    }

    /** Stored, not compressed: the baked launch reads every entry, and reading is all the work it saves. */
    private static void writeZip(Path target, SortedMap<String, byte[]> classes) throws IOException {
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");

        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(temp))) {
            out.setMethod(ZipOutputStream.STORED);

            for (Map.Entry<String, byte[]> entry : classes.entrySet()) {
                byte[] bytes = entry.getValue();
                ZipEntry zipEntry = new ZipEntry(entry.getKey().replace('.', '/') + ".class");
                CRC32 crc = new CRC32();
                crc.update(bytes);
                zipEntry.setSize(bytes.length);
                zipEntry.setCompressedSize(bytes.length);
                zipEntry.setCrc(crc.getValue());
                zipEntry.setTime(0);
                out.putNextEntry(zipEntry);
                out.write(bytes);
                out.closeEntry();
            }
        }

        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private String report(List<MixinPlugins.Config> configs, ModReport modReport, long millis) {
        StringBuilder text = new StringBuilder("Prebake bake report\n===================\n\n");
        text.append(modReport == null ? "The mods were not checked because of an error in Prebake, which is in the log.\n" : modReport.text());
        text.append("\nDetails of the bake\n===================\n\n");
        text.append(String.format("NeoForge bake in %.1f s%n", millis / 1000.0));
        text.append(String.format("classes in the game layer: %,d (%,d unchanged, %,d changed)%n", universe.size(), unchanged,
                overlay.size() - generated.size() - definedDuringBake.size()));
        text.append(String.format("generated by Mixin: %,d; defined during the bake: %,d%n", generated.size(), definedDuringBake.size()));
        text.append(String.format("Mixin configs: %,d (%,d with a plugin)%n", configs.size(), MixinPlugins.pluginCount(configs)));
        section(text, "modules without files", emptyModules);
        text.append(String.format("%n== mixins that fail to apply (%,d): these classes fail to load as without Prebake ==%n", mixinErrors.size()));
        mixinErrors.forEach((name, message) -> text.append(name).append(": ").append(message).append('\n'));
        section(text, "refused by ModLauncher (other side, mixin classes, failed mixins)", rejected.keySet());
        section(text, "defined during the bake", definedDuringBake);
        section(text, "generated by Mixin", generated);

        text.append(String.format("%n== unresolved references (%,d): referenced from changed classes, found nowhere ==%n", unresolved.size()));
        unresolved.forEach((name, referrers) -> text.append(name).append("  <-  ").append(String.join(", ", referrers)).append('\n'));

        text.append(String.format("%n== failures (%,d) ==%n", failures.size()));
        failures.forEach((name, trace) -> text.append(name).append('\n').append(trace).append('\n'));
        return text.toString();
    }

    private static void section(StringBuilder text, String title, Collection<String> names) {
        text.append(String.format("%n== %s (%,d) ==%n", title, names.size()));
        names.forEach(name -> text.append(name).append('\n'));
    }

    private static String stackTrace(Throwable t) {
        StringWriter out = new StringWriter();
        t.printStackTrace(new PrintWriter(out));
        return out.toString();
    }

    /** Opens the package of {@code type} to this class's module, for reflection on non-public members. */
    static void openTo(Instrumentation instrumentation, Class<?> type) {
        Module module = type.getModule();
        Module self = NeoForgeBake.class.getModule();
        if (!module.isNamed() || module.isOpen(type.getPackageName(), self)) return;
        instrumentation.redefineModule(module, Set.of(), Map.of(), Map.of(type.getPackageName(), Set.of(self)), Set.of(), Map.of());
    }

    /** Mixin internals, by reflection: the active transformer, its selected configs, synthetic classes. */
    static final class MixinAccess {
        private final Object environment;
        private final Object transformer;
        private final Method generateClass;
        private final Instrumentation instrumentation;
        private final ClassLoader loader;

        MixinAccess(ClassLoader loader, Instrumentation instrumentation) throws ReflectiveOperationException {
            this.loader = loader;
            this.instrumentation = instrumentation;
            Class<?> environmentClass = Class.forName("org.spongepowered.asm.mixin.MixinEnvironment", true, loader);
            environment = environmentClass.getMethod("getCurrentEnvironment").invoke(null);
            transformer = environmentClass.getMethod("getActiveTransformer").invoke(environment);
            if (transformer == null) throw new IllegalStateException("Mixin has no active transformer");
            Class<?> transformerInterface = Class.forName("org.spongepowered.asm.mixin.transformer.IMixinTransformer", false, loader);
            generateClass = transformerInterface.getMethod("generateClass", environmentClass, String.class);
        }

        /** {@code MixinProcessor.errorState}: set while Mixin handles an error, and left set if that fails. */
        boolean inErrorState() {
            try {
                return (Boolean) readField(readField(transformer, "processor"), "errorState");
            } catch (ReflectiveOperationException | ClassCastException e) {
                throw new IllegalStateException("Unsupported Mixin version: cannot read MixinProcessor.errorState", e);
            }
        }

        byte[] generateClass(String name) {
            try {
                return (byte[]) generateClass.invoke(transformer, environment, name);
            } catch (InvocationTargetException e) {
                return null;
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }

        /**
         * The configs Mixin selected, in its order ({@code MixinTransformer.processor},
         * {@code MixinProcessor.configs}), as {@link MixinPlugins} records them for the baked launch.
         */
        List<MixinPlugins.Config> configs() throws ReflectiveOperationException {
            Object processor = readField(transformer, "processor");
            Class<?> configInterface = Class.forName("org.spongepowered.asm.mixin.extensibility.IMixinConfig", false, loader);
            Method getName = configInterface.getMethod("getName");
            Method getPlugin = configInterface.getMethod("getPlugin");
            Method getMixinPackage = configInterface.getMethod("getMixinPackage");
            Method getTargets = configInterface.getMethod("getTargets");
            List<MixinPlugins.Config> result = new ArrayList<>();

            for (Object config : (List<?>) readField(processor, "configs")) {
                Object plugin = getPlugin.invoke(config);
                @SuppressWarnings("unchecked")
                Set<String> targets = (Set<String>) getTargets.invoke(config);
                result.add(new MixinPlugins.Config((String) getName.invoke(config), plugin == null ? null : plugin.getClass().getName(),
                        MixinPlugins.Config.onLoadPackage((String) getMixinPackage.invoke(config)), List.copyOf(targets)));
            }

            return result;
        }

        private Object readField(Object owner, String name) throws ReflectiveOperationException {
            Field field = owner.getClass().getDeclaredField(name);
            openTo(instrumentation, owner.getClass());
            field.setAccessible(true);
            return field.get(owner);
        }
    }
}
