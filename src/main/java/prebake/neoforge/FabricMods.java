package prebake.neoforge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import prebake.modlist.LoaderPlugin;
import prebake.modlist.ModList;
import prebake.util.Json;

/**
 * Fabric's part of the {@link ModList}, on NeoForge: Sinytra Connector finds these mods, converts them, and keeps the
 * converted jars. Only this class knows about it.
 */
final class FabricMods implements LoaderPlugin {
    static final String LOADER = "fabric";
    /** {@code a.jar} becomes {@code a_mapped_moj_1.21.1.jar}, and {@code b.jar} in it {@code a$b_mapped_moj_1.21.1.jar}. */
    private static final Pattern CONVERTED = Pattern.compile("(.*)_mapped_moj_[^_]*\\.jar");

    private final ModFiles files;
    private List<Path> found = List.of();
    private final List<Object> added = new ArrayList<>();

    FabricMods(ModFiles files) {
        this.files = files;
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
        return list.entries().stream().filter(entry -> entry.loader().equals(LOADER) && entry.outer() == null)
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
