package prebake.neoforge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import prebake.agent.Log;
import prebake.modlist.BaseLoader;
import prebake.modlist.ModList;
import prebake.util.Json;

/**
 * NeoForge's part of the {@link ModList}. NeoForge reads every jar that is inside a mod into memory at each launch, and
 * the jars in those, to choose one version of each. A bake notes which ones it takes and unpacks them, so that a baked
 * launch only opens these files.
 *
 * <p>It is also the {@link BaseLoader} for other loaders' mods.
 */
final class NeoForgeMods implements BaseLoader {
    static final String LOADER = "neoforge";

    final ModFiles files;
    private final NeoForgeBakeFiles bake;

    /** While baking: the mods whose inner jars were looked for, and what was taken from them, in order. */
    private final Set<Object> outer = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<Object> outerInOrder = new ArrayList<>(), taken = new ArrayList<>();
    private final Map<Object, Inside> nested = new IdentityHashMap<>();
    private final Set<Path> copies = new HashSet<>();

    /** In a baked launch: where FML takes mods, while it looks for them. */
    private Object pipeline;

    private record Inside(Object outer, Path path) {
    }

    NeoForgeMods(ModFiles files, NeoForgeBakeFiles bake) {
        this.files = files;
        this.bake = bake;
    }

    Object record(List<?> mods, Object pipeline) {
        for (Object mod : mods) if (outer.add(mod)) outerInOrder.add(mod);
        return files.recording(pipeline, taken::add);
    }

    void opened(Object result, Object outer, Path path) {
        if (result instanceof Optional<?> file && file.isPresent()) nested.put(file.get(), new Inside(outer, path));
    }

    @Override
    public void describe(ModList.Builder list) throws IOException, ReflectiveOperationException {
        Set<Object> all = new LinkedHashSet<>(outerInOrder);
        all.addAll(taken);
        Set<Object> loaded = files.loaded();

        for (Object file : all) {
            String jar = jar(file, list), copy = nested.containsKey(file) ? list.path(unpack(nested.get(file))) : jar;
            List<String> classes = files.modClasses(file, bake.side);
            List<ModList.Mod> mods = files.mods(file);
            list.add(new ModList.Entry(LOADER, jar, copy, mods, classes.isEmpty() ? Map.of() : Map.of("mod", classes), mods.isEmpty() || loaded.contains(file)));
        }
    }

    private String jar(Object file, ModList.Builder list) throws ReflectiveOperationException {
        Inside inside = nested.get(file);
        return inside == null ? list.path(files.path(file)) : jar(inside.outer, list) + ModList.INSIDE + relative(inside.path);
    }

    private static String relative(Path path) {
        String text = path.toString().replace('\\', '/');
        return text.startsWith("/") ? text.substring(1) : text;
    }

    /** The file name stays as it is: NeoForge takes a library's name and version from it. */
    private Path unpack(Inside inside) throws IOException, ReflectiveOperationException {
        byte[] bytes = Files.readAllBytes(files.resource(inside.outer, inside.path.toString()));
        Path folder = bake.jars().resolve("jar-" + hash(bytes)), copy = folder.resolve(inside.path.getFileName().toString());
        copies.add(folder);
        if (Files.exists(copy) && Files.size(copy) == bytes.length) return copy;

        Files.createDirectories(folder);
        Path temp = folder.resolve("copy.tmp");
        Files.write(temp, bytes);
        return Files.move(temp, copy, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes), 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Copies that only an older bake used. Windows keeps the ones that a running game has open. */
    void deleteOldCopies() throws IOException {
        if (!Files.isDirectory(bake.jars())) return;

        try (Stream<Path> folders = Files.list(bake.jars())) {
            for (Path folder : folders.filter(folder -> !copies.contains(folder)).toList()) {
                try (Stream<Path> jars = Files.list(folder)) {
                    for (Path jar : jars.toList()) Files.delete(jar);
                    Files.delete(folder);
                } catch (IOException e) {
                    Log.warn("cannot delete " + folder + ", which is not needed any more", e);
                }
            }
        }
    }

    /**
     * Adds what NeoForge took from these mods while baking, and returns true. Returns false, and does nothing, if one of
     * the mods was not there then.
     */
    boolean giveBack(ModList list, List<?> mods, Object pipeline) throws ReflectiveOperationException {
        this.pipeline = pipeline;
        Map<String, String> jars = new HashMap<>();
        for (ModList.Entry entry : list.entries()) if (entry.loader().equals(LOADER)) jars.put(entry.file(), entry.jar());
        Map<String, Object> known = new HashMap<>();

        for (Object mod : mods) {
            String jar = jars.get(ModList.path(files.gameDir(), files.path(mod)));
            if (jar == null) {
                Log.info("NeoForge found " + files.path(mod) + ", which was not there in the bake");
                return false;
            }

            known.put(jar, mod);
        }

        List<ModList.Entry> wanted = list.entries().stream().filter(entry -> entry.loader().equals(LOADER) && isInside(entry.jar(), known.keySet())).toList();
        List<Object> contents = wanted.parallelStream().map(entry -> files.open(files.gameDir().resolve(entry.file()))).toList();
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < wanted.size(); i++) index.put(wanted.get(i).jar(), i);

        for (ModList.Entry entry : wanted) {
            if (read(entry.jar(), index, contents, known, pipeline) == null) return false;
        }

        for (ModList.Entry entry : wanted) files.add(pipeline, known.get(entry.jar()));
        return true;
    }

    @Override
    public Map<String, byte[]> metadata(GuestMod mod) {
        StringBuilder toml = new StringBuilder("modLoader = \"javafml\"\nloaderVersion = \"[1,)\"\nlicense = ").append(Json.quoted(mod.license()))
                .append("\n\n[[mods]]\nmodId = ").append(Json.quoted(mod.id())).append("\nversion = ").append(Json.quoted(mod.version()))
                .append("\ndisplayName = ").append(Json.quoted(mod.name())).append("\ndescription = ").append(Json.quoted(mod.description())).append('\n');
        if (mod.icon() != null) toml.append("logoFile = ").append(Json.quoted(mod.icon())).append('\n');

        if (!mod.custom().isEmpty()) {
            toml.append("\n[modproperties.").append(mod.id()).append("]\n");
            mod.custom().forEach((key, value) -> {
                if (value != null) toml.append(Json.quoted(key)).append(" = ").append(toml(value)).append('\n');
            });
        }

        return Map.of("META-INF/neoforge.mods.toml", toml.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** A value in one line. TOML has no null. */
    private static String toml(Object value) {
        return switch (value) {
            case Map<?, ?> map -> "{" + String.join(", ", map.entrySet().stream().filter(e -> e.getValue() != null)
                    .map(e -> Json.quoted((String) e.getKey()) + " = " + toml(e.getValue())).toList()) + "}";
            case List<?> list -> "[" + String.join(", ", list.stream().filter(Objects::nonNull).map(NeoForgeMods::toml).toList()) + "]";
            default -> Json.text(value);
        };
    }

    @Override
    public void add(List<Path> mods, List<Path> libraries) throws ReflectiveOperationException {
        List<Path> jars = Stream.concat(mods.stream(), libraries.stream()).toList();
        List<Object> contents = jars.parallelStream().map(files::open).toList();

        for (int i = 0; i < jars.size(); i++) {
            Object file = i < mods.size() ? files.read(pipeline, contents.get(i), null) : files.gameLibrary(contents.get(i));
            if (file == null) throw new IllegalStateException("NeoForge does not accept " + jars.get(i));
            files.add(pipeline, file);
        }
    }

    @Override
    public Game game(ClassLoader classes) throws ReflectiveOperationException {
        List<HostMod> mods = new ArrayList<>();

        for (Object file : files.loaded()) {
            for (Object info : files.infos(file)) {
                String id = (String) files.of(info, "getModId");
                Set<String> provides = new LinkedHashSet<>(files.provides(info));
                // NeoForge has no "-" in IDs, so a mod for several loaders can have another ID elsewhere.
                if (id.contains("_")) provides.add(id.replace('_', '-'));
                provides.remove(id);
                mods.add(new HostMod(id, List.copyOf(provides), String.valueOf(files.of(info, "getVersion")), (String) files.of(info, "getDisplayName"),
                        (String) files.of(info, "getDescription"), files.setting(info, "authors") instanceof String authors ? authors : null,
                        (String) files.of(info, "getLogoFile"), files.root(file)));
            }
        }

        return new Game(classes, bake.side.equals("client"), files.minecraftVersion(), files.gameDir(), mods);
    }

    private static boolean isInside(String jar, Set<String> outer) {
        for (int end = jar.lastIndexOf(ModList.INSIDE); end >= 0; end = jar.lastIndexOf(ModList.INSIDE, end - 1)) {
            if (outer.contains(jar.substring(0, end))) return true;
        }

        return false;
    }

    /**
     * Outer jars first, as FML wants to know the parent. One may not be in the list, because NeoForge took another version of
     * it. Then the next one around it is the parent: without any, FML does not accept a library.
     */
    private Object read(String jar, Map<String, Integer> index, List<Object> contents, Map<String, Object> known, Object pipeline)
            throws ReflectiveOperationException {
        Object file = known.get(jar);
        if (file != null || !index.containsKey(jar)) return file;
        Object outer = null;

        for (int end = jar.lastIndexOf(ModList.INSIDE); outer == null && end >= 0; end = jar.lastIndexOf(ModList.INSIDE, end - 1)) {
            outer = read(jar.substring(0, end), index, contents, known, pipeline);
        }

        file = files.read(pipeline, contents.get(index.get(jar)), outer);
        if (file != null) known.put(jar, file);
        return file;
    }
}
