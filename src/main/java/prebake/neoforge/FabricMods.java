package prebake.neoforge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import prebake.agent.Log;
import prebake.modlist.BaseLoader;
import prebake.modlist.GuestLoader;
import prebake.modlist.ModList;
import prebake.util.Json;

/**
 * Fabric's part of the {@link ModList}, on NeoForge: Sinytra Connector finds these mods, converts them, and keeps the
 * converted jars. Only this class knows about it.
 *
 * <p>As a {@link GuestLoader}, an experiment, it only needs Connector for that: a baked launch leaves out the jar with
 * Connector's loader part, and the original Fabric Loader starts the mods ({@code prebake.guest.fabric}, in a jar of its
 * own that the game loads). Connector's changes to Minecraft are in the bake, and its part in the game stays.
 */
final class FabricMods implements GuestLoader {
    static final String LOADER = "fabric";
    /** {@code -Dprebake.fabricLoader=fabric-loader.jar} in a bake makes baked launches use that jar. */
    static final String LOADER_PROPERTY = "prebake.fabricLoader";
    private static final String CONNECTOR = "connector", IN_GAME = "prebake.guest.fabric.FabricInGame";
    /** In Connector's loader part, what its part in the game uses. */
    private static final Pattern STILL_NEEDED = Pattern.compile("org/sinytra/connector/util/.*");
    /** What Minecraft's classes, methods and fields are called in Fabric's mods and in this game: some mods ask for that. */
    private static final String NAMES = "names.tiny";
    private static final Pattern SIGNATURE = Pattern.compile("META-INF/[^/]*\\.(SF|RSA|DSA|EC)");
    /** {@code a.jar} becomes {@code a_mapped_moj_1.21.1.jar}, and {@code b.jar} in it {@code a$b_mapped_moj_1.21.1.jar}. */
    private static final Pattern CONVERTED = Pattern.compile("(.*)_mapped_moj_[^_]*\\.jar");

    private final ModFiles files;
    private final NeoForgeBakeFiles bake;
    private List<Path> found = List.of();
    private final List<Object> added = new ArrayList<>();
    private Class<?> inGame;

    /** @param files null before FML is there */
    FabricMods(ModFiles files, NeoForgeBakeFiles bake) {
        this.files = files;
        this.bake = bake;
    }

    Object record(Object pipeline) {
        return files.recording(pipeline, added::add);
    }

    Stream<Path> found(Stream<Path> jars) {
        found = jars.toList();
        return found.stream();
    }

    /** The jars that {@link #found} had, in its order, which are the only ones Connector has to open. */
    Stream<Path> saved(ModList list) {
        return list.entries().stream().filter(FabricMods::isOriginal)
                .map(entry -> files.gameDir().resolve(entry.jar())).toList().stream();
    }

    @Override
    public void describe(ModList.Builder list) throws IOException, ReflectiveOperationException {
        Map<String, Path> converted = new LinkedHashMap<>();

        for (Object file : added) {
            Path path = files.path(file);
            Matcher name = path.getFileName() == null ? null : CONVERTED.matcher(path.getFileName().toString());
            if (name != null && name.matches()) converted.put(name.group(1), path);
        }

        // Also the ones that Connector leaves out, because it finds them again and decides again.
        for (Path jar : found) {
            Path own = converted.remove(withoutSuffix(jar.getFileName().toString()));
            add(list, list.path(jar), own == null ? jar : own, own != null);
        }

        for (Path jar : found) {
            String outer = withoutSuffix(jar.getFileName().toString()) + "$";
            Map<String, String> inner = null;

            for (String name : List.copyOf(converted.keySet())) {
                if (!name.startsWith(outer)) continue;
                if (inner == null) inner = jarsInside(jar);
                String file = name.substring(name.lastIndexOf('$') + 1);
                add(list, list.path(jar) + ModList.INSIDE + inner.getOrDefault(file, file + ".jar"), converted.remove(name), true);
            }
        }
    }

    @Override
    public Set<String> provides() {
        return Set.of("fabric-loader");
    }

    @Override
    public void prepare(BaseLoader base, ModList list) throws IOException, ReflectiveOperationException {
        String original = System.getProperty(LOADER_PROPERTY);
        Path connector = connector(list), target = bake.guest(LOADER), temp = target.resolveSibling(target.getFileName() + ".tmp");
        delete(target);
        if (original == null || connector == null) return;

        try {
            delete(temp);
            prepare(base, Path.of(original), files.gameDir().resolve(connector), temp);
            Files.move(temp, target);
        } finally {
            delete(temp);
        }
    }

    private void prepare(BaseLoader base, Path loader, Path connector, Path temp) throws IOException, ReflectiveOperationException {
        Path mods = Files.createDirectories(temp.resolve("mods")), libraries = Files.createDirectories(temp.resolve("libraries"));
        Set<String> ids = new HashSet<>();

        for (Object file : added) {
            Path path = files.path(file);
            if (path.getFileName() == null || !CONVERTED.matcher(path.getFileName().toString()).matches()) continue;
            List<Object> infos = files.infos(file);
            for (Object info : infos) ids.add((String) files.of(info, "getModId"));
            writeJar(base, file, infos, (infos.isEmpty() ? libraries : mods).resolve(path.getFileName().toString()));
        }

        Files.copy(loader, libraries.resolve(loader.getFileName().toString()));

        try (InputStream in = FabricMods.class.getResourceAsStream("/prebake/guest/fabric.jar")) {
            Files.copy(in, libraries.resolve("prebake-fabric.jar"));
        }

        try (ZipFile from = new ZipFile(connector.toFile());
                ZipOutputStream to = new ZipOutputStream(Files.newOutputStream(libraries.resolve("connector-util.jar")))) {
            for (ZipEntry entry : Collections.list(from.entries())) {
                if (!entry.isDirectory() && STILL_NEEDED.matcher(entry.getName()).matches()) add(to, entry.getName(), from.getInputStream(entry).readAllBytes());
            }

            ZipEntry names = from.getEntry("mappings/mappings.tiny");
            if (names != null) Files.copy(from.getInputStream(names), temp.resolve(NAMES));
        }

        check(base, temp, ids);
    }

    /** Whether Fabric Loader accepts the mods. Not in the game's class loader, where Connector's copy of it is now. */
    private void check(BaseLoader base, Path folder, Set<String> own) throws IOException, ReflectiveOperationException {
        List<URL> urls = new ArrayList<>();
        for (Path jar : jars(folder.resolve("libraries"))) urls.add(jar.toUri().toURL());
        for (Path jar : jars(folder.resolve("mods"))) urls.add(jar.toUri().toURL());

        try (URLClassLoader apart = new URLClassLoader(urls.toArray(URL[]::new), files.loader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.startsWith("net.fabricmc.") && !name.startsWith("prebake.guest.")) return super.loadClass(name, resolve);

                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : findClass(name);
                }
            }
        }) {
            List<Path> fabric = Stream.concat(jars(folder.resolve("mods")).stream(), jars(folder.resolve("libraries")).stream().filter(FabricMods::isConverted)).toList();
            loadMods(base.game(apart), own, fabric, folder.resolve(NAMES));
        }
    }

    private static boolean isConverted(Path jar) {
        return CONVERTED.matcher(jar.getFileName().toString()).matches();
    }

    /**
     * The jar as the game sees it now, with Connector's choice of packages that are in several jars, as one that the base
     * loader accepts. Jars inside are left out: they are converted too, or were not needed.
     */
    private void writeJar(BaseLoader base, Object file, List<Object> infos, Path target) throws IOException, ReflectiveOperationException {
        Path root = files.root(file);
        Map<String, byte[]> contents = new LinkedHashMap<>();

        try (Stream<Path> all = Files.walk(root)) {
            for (Path path : (Iterable<Path>) all::iterator) {
                String name = root.relativize(path).toString().replace('\\', '/');
                if (Files.isRegularFile(path) && !SIGNATURE.matcher(name).matches()) contents.put(name, Files.readAllBytes(path));
            }
        }

        removeMissingServices(contents);
        // FML also takes the jar's version from it. The rest of it is about signatures.
        byte[] manifest = contents.remove("META-INF/MANIFEST.MF");
        Object json = Map.of();

        if (contents.get("fabric.mod.json") instanceof byte[] metadata) {
            @SuppressWarnings("unchecked")
            Map<String, Object> editable = (Map<String, Object>) ModJars.json(new String(metadata, StandardCharsets.UTF_8));
            if (editable.remove("jars") instanceof List<?> inner) for (Object jar : inner) contents.remove(Json.string(jar, "file"));
            json = editable;
            contents.put("fabric.mod.json", Json.text(json).getBytes(StandardCharsets.UTF_8));
        }

        for (Object info : infos) {
            @SuppressWarnings("unchecked")
            Map<String, Object> custom = Json.get(json, "custom") instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
            contents.putAll(base.metadata(new BaseLoader.GuestMod((String) files.of(info, "getModId"), String.valueOf(files.of(info, "getVersion")),
                    (String) files.of(info, "getDisplayName"), (String) files.of(info, "getDescription"), files.license(file), (String) files.of(info, "getLogoFile"), custom)));
        }

        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(target))) {
            Manifest main = new Manifest(new ByteArrayInputStream(manifest == null ? new byte[0] : manifest));
            main.getEntries().clear();
            main.getMainAttributes().putIfAbsent(Attributes.Name.MANIFEST_VERSION, "1.0");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            main.write(bytes);
            add(zip, "META-INF/MANIFEST.MF", bytes.toByteArray());
            for (Map.Entry<String, byte[]> entry : contents.entrySet()) add(zip, entry.getKey(), entry.getValue());
        }
    }

    /** If a class was left out, because another jar has its package: for Java, a service would still put the package in this one. */
    static void removeMissingServices(Map<String, byte[]> contents) {
        for (String name : List.copyOf(contents.keySet())) {
            if (!name.startsWith("META-INF/services/") || name.indexOf('/', "META-INF/services/".length()) >= 0) continue;
            List<String> classes = new String(contents.get(name), StandardCharsets.UTF_8).lines().map(line -> line.replaceFirst("#.*", "").strip())
                    .filter(line -> contents.containsKey(line.replace('.', '/') + ".class")).toList();

            if (classes.isEmpty()) {
                contents.remove(name);
            } else {
                contents.put(name, (String.join("\n", classes) + "\n").getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private static void add(ZipOutputStream zip, String name, byte[] bytes) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(bytes);
        zip.closeEntry();
    }

    private static List<Path> jars(Path folder) {
        try (Stream<Path> jars = Files.list(folder)) {
            return jars.sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void delete(Path folder) throws IOException {
        if (!Files.isDirectory(folder)) return;

        try (Stream<Path> all = Files.walk(folder)) {
            for (Path path : all.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    /** The jar with Connector, or null. The mod with that ID is inside of it. */
    private static Path connector(ModList list) {
        return list.entries().stream().filter(entry -> entry.mods().stream().anyMatch(mod -> mod.id().equals(CONNECTOR)))
                .map(entry -> Path.of(entry.outermost())).findFirst().orElse(null);
    }

    @Override
    public boolean isReady(ModList list) {
        return connector(list) != null && Files.isDirectory(bake.guest(LOADER));
    }

    @Override
    public List<Path> replaced(ModList list) {
        return List.of(connector(list));
    }

    @Override
    public List<Path> originals(ModList list) {
        return list.entries().stream().filter(FabricMods::isOriginal).map(entry -> Path.of(entry.jar())).toList();
    }

    /** Also one that Connector left out. */
    private static boolean isOriginal(ModList.Entry entry) {
        return entry.loader().equals(LOADER) && entry.outer() == null;
    }

    /** What Connector adds to the game from inside its jar: the mod with its changes to Minecraft, and a library for those. */
    private List<Path> fromConnector(ModList list, boolean mods) {
        String inside = connector(list).toString().replace('\\', '/') + ModList.INSIDE;
        return list.entries().stream().filter(entry -> entry.jar().startsWith(inside) && entry.mods().isEmpty() != mods)
                .map(entry -> files.gameDir().resolve(entry.file())).toList();
    }

    @Override
    public List<Path> mods(ModList list) {
        return Stream.concat(fromConnector(list, true).stream(), jars(bake.guest(LOADER).resolve("mods")).stream()).toList();
    }

    @Override
    public List<Path> libraries(ModList list) {
        return Stream.concat(fromConnector(list, false).stream(), jars(bake.guest(LOADER).resolve("libraries")).stream()).toList();
    }

    @Override
    public void load(BaseLoader.Game game) throws ReflectiveOperationException {
        Set<Path> jars = new LinkedHashSet<>(jars(bake.guest(LOADER).resolve("mods")));
        jars(bake.guest(LOADER).resolve("libraries")).stream().filter(FabricMods::isConverted).forEach(jars::add);
        List<Object> infos = new ArrayList<>();
        Set<String> ids = new HashSet<>(), modules = new HashSet<>();

        for (Object file : files.loaded()) {
            if (!jars.contains(files.path(file))) continue;
            modules.add(files.module(file));

            for (Object info : files.infos(file)) {
                infos.add(info);
                ids.add((String) files.of(info, "getModId"));
            }
        }

        Class.forName("org.sinytra.connector.ConnectorEarlyLoader", true, game.classes()).getMethod("set", List.class, Set.class, Set.class)
                .invoke(null, infos, ids, modules);
        inGame = loadMods(game, ids, List.copyOf(jars), bake.guest(LOADER).resolve(NAMES));
    }

    /** @param own the IDs that the base loader has for Fabric's mods */
    private static Class<?> loadMods(BaseLoader.Game game, Set<String> own, List<Path> jars, Path names) throws ReflectiveOperationException {
        Map<String, Set<String>> aliases = aliases(game.folder());
        List<Object[]> others = new ArrayList<>();

        for (BaseLoader.HostMod mod : game.mods()) {
            if (own.contains(mod.id())) continue;
            Set<String> provides = new LinkedHashSet<>(mod.provides());
            provides.addAll(aliases.getOrDefault(mod.id(), Set.of()));
            others.add(new Object[] {mod.id(), List.copyOf(provides), mod.version(), mod.name(), mod.description(), mod.authors(), mod.icon(), mod.root()});
        }

        Class<?> inGame = Class.forName(IN_GAME, true, game.classes());
        call(inGame.getMethod("load", ClassLoader.class, boolean.class, String.class, Path.class, List.class, List.class, Path.class),
                game.classes(), game.client(), game.version(), game.folder(), others, jars, names);
        return inGame;
    }

    /** Some mods have another ID on each loader. Connector has a setting for that, which starts with the ones it knows. */
    static Map<String, Set<String>> aliases(Path gameDir) {
        Path file = gameDir.resolve("config/connector.json");
        if (!Files.exists(file)) return Map.of();
        Map<String, Set<String>> aliases = new HashMap<>();

        try {
            if (Json.get(Json.parse(Files.readString(file)), "globalModAliases") instanceof Map<?, ?> all) {
                all.forEach((id, others) -> aliases.put((String) id, (others instanceof List<?> list ? list : List.of(others)).stream()
                        .map(String::valueOf).collect(Collectors.toCollection(LinkedHashSet::new))));
            }
        } catch (IOException | IllegalArgumentException e) {
            Log.warn("cannot read " + file + ", so Fabric mods only find other mods by their own IDs", e);
        }

        return aliases;
    }

    @Override
    public void beforeGame() throws ReflectiveOperationException {
        call(inGame.getMethod("beforeGame"));
    }

    @Override
    public void start(Object game) throws ReflectiveOperationException {
        call(inGame.getMethod("start", Object.class), game);
    }

    /** With the mod's or Fabric Loader's own exception, if there is one. */
    private static void call(Method method, Object... arguments) throws ReflectiveOperationException {
        try {
            method.invoke(null, arguments);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            if (e.getCause() instanceof Error cause) throw cause;
            throw e;
        }
    }

    private static String withoutSuffix(String name) {
        return name.substring(0, name.length() - ".jar".length());
    }

    /** File name to path. A jar deeper inside is not found, and listed with its name only. */
    private static Map<String, String> jarsInside(Path jar) throws IOException {
        Map<String, String> jars = new HashMap<>();

        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (ZipEntry entry : Collections.list(zip.entries())) {
                String path = entry.getName();
                if (path.endsWith(".jar")) jars.put(withoutSuffix(path.substring(path.lastIndexOf('/') + 1)), path);
            }
        }

        return jars;
    }

    private static void add(ModList.Builder list, String jar, Path file, boolean loaded) throws IOException {
        List<ModList.Mod> mods = List.of();
        Map<String, List<String>> start = Map.of();

        try (ZipFile zip = new ZipFile(file.toFile())) {
            ZipEntry metadata = zip.getEntry("fabric.mod.json");

            if (metadata != null) {
                Object json = ModJars.json(new String(zip.getInputStream(metadata).readAllBytes(), StandardCharsets.UTF_8));
                mods = List.of(new ModList.Mod(Json.string(json, "id"), String.valueOf(Json.get(json, "version"))));
                start = entrypoints(json);
            }
        }

        list.add(new ModList.Entry(LOADER, jar, list.path(file), mods, start, loaded));
    }

    /** An entrypoint is a class or {@code class::member}, either as text or as the {@code value} of an object. */
    static Map<String, List<String>> entrypoints(Object json) {
        Map<String, List<String>> start = new LinkedHashMap<>();

        if (Json.get(json, "entrypoints") instanceof Map<?, ?> all) {
            all.forEach((when, values) -> {
                List<String> classes = (values instanceof List<?> list ? list : List.of(values)).stream()
                        .map(value -> value instanceof String text ? text : Json.string(value, "value")).filter(value -> value != null).toList();
                if (!classes.isEmpty()) start.put((String) when, classes);
            });
        }

        return start;
    }
}
