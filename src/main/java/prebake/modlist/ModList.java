package prebake.modlist;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import prebake.util.Json;

/**
 * Every mod of a game and every jar with one, in one form for all loaders ({@code <side>-mods.json} in the bake
 * directory). Written while baking by one {@link LoaderPlugin} per loader, and used at a baked launch, which then does
 * not have to look for mods in jars inside jars again.
 *
 * @param folder  the jars in the mods folder as they were; the list is for nothing else
 * @param entries the jars, in the order their loaders found them
 */
public record ModList(Map<String, Stamp> folder, List<Entry> entries) {
    private static final int FORMAT = 1;
    /** Between a jar and the path of a jar inside it. */
    public static final String INSIDE = "!/";

    /** Enough to notice that a file was replaced. */
    public record Stamp(long size, long modified) {
    }

    public record Mod(String id, String version) {
    }

    /**
     * @param loader the loader whose mod it is
     * @param jar    where it comes from: a path in the game directory, and after each {@value #INSIDE} one in that jar
     * @param file   what the game loads: the same, or its copy that is unpacked or converted
     * @param mods   empty for a library
     * @param start  the classes that the loader calls to start the mods, by its name for the occasion
     * @param loaded false for a mod that the loader finds and then leaves out, for example because there is a newer one
     */
    public record Entry(String loader, String jar, String file, List<Mod> mods, Map<String, List<String>> start, boolean loaded) {
        /** The jar in the game directory that this is, or is inside of. */
        public String outermost() {
            int inside = jar.indexOf(INSIDE);
            return inside < 0 ? jar : jar.substring(0, inside);
        }

        /** The jar this is directly inside of, or null if it is in none. */
        public String outer() {
            int inside = jar.lastIndexOf(INSIDE);
            return inside < 0 ? null : jar.substring(0, inside);
        }
    }

    /** Collects the entries of all loaders. */
    public static final class Builder {
        private final Path gameDir;
        private final Map<String, Entry> entries = new LinkedHashMap<>();

        public Builder(Path gameDir) {
            this.gameDir = gameDir;
        }

        /** Every jar is listed once: the first loader to describe it loads it. */
        public void add(Entry entry) {
            entries.putIfAbsent(entry.jar, entry);
        }

        /** The file's path for the list. */
        public String path(Path file) {
            return ModList.path(gameDir, file);
        }

        public ModList build(Path modsFolder) throws IOException {
            return new ModList(stamps(modsFolder), List.copyOf(entries.values()));
        }
    }

    /** Relative to the game directory, if it is in there. */
    public static String path(Path gameDir, Path file) {
        Path absolute = file.toAbsolutePath().normalize(), base = gameDir.toAbsolutePath().normalize();
        return (absolute.startsWith(base) ? base.relativize(absolute) : absolute).toString().replace('\\', '/');
    }

    /** Whether the mods folder is still as it was while baking. */
    public boolean isCurrent(Path modsFolder) throws IOException {
        return folder.equals(stamps(modsFolder));
    }

    private static Map<String, Stamp> stamps(Path folder) throws IOException {
        Map<String, Stamp> stamps = new TreeMap<>();
        if (!Files.isDirectory(folder)) return stamps;

        try (Stream<Path> files = Files.list(folder)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
                String name = file.getFileName().toString();
                if (!attributes.isRegularFile() || !name.toLowerCase(Locale.ROOT).endsWith(".jar")) continue;
                stamps.put(name, new Stamp(attributes.size(), attributes.lastModifiedTime().toMillis()));
            }
        }

        return stamps;
    }

    public void write(Path target) throws IOException {
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(temp, json(), StandardCharsets.UTF_8);
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public static ModList read(Path list) throws IOException {
        try {
            Object json = Json.parse(Files.readString(list));
            if (!Long.valueOf(FORMAT).equals(Json.get(json, "format"))) throw new IOException(list + " is from another version of Prebake");
            Map<String, Stamp> folder = new TreeMap<>();

            for (Object stamp : Json.list(json, "folder")) {
                folder.put(Json.string(stamp, "name"), new Stamp((Long) Json.get(stamp, "size"), (Long) Json.get(stamp, "modified")));
            }

            List<Entry> entries = new ArrayList<>();

            for (Object entry : Json.list(json, "jars")) {
                List<Mod> mods = new ArrayList<>();
                for (Object mod : Json.list(entry, "mods")) mods.add(new Mod(Json.string(mod, "id"), Json.string(mod, "version")));
                Map<String, List<String>> start = new LinkedHashMap<>();

                if (Json.get(entry, "start") instanceof Map<?, ?> all) {
                    all.forEach((when, classes) -> start.put((String) when, ((List<?>) classes).stream().map(String.class::cast).toList()));
                }

                String jar = Json.string(entry, "jar"), file = Json.string(entry, "file");
                entries.add(new Entry(Json.string(entry, "loader"), jar, file == null ? jar : file, List.copyOf(mods), start,
                        !Boolean.FALSE.equals(Json.get(entry, "loaded"))));
            }

            return new ModList(folder, List.copyOf(entries));
        } catch (RuntimeException e) {
            throw new IOException("cannot read " + list, e);
        }
    }

    /** One line for each jar, to be readable. */
    private String json() {
        StringBuilder text = new StringBuilder("{\"format\": ").append(FORMAT).append(",\n\"folder\": [");
        String separator = "\n";

        for (Map.Entry<String, Stamp> file : folder.entrySet()) {
            text.append(separator).append("{\"name\": ").append(quoted(file.getKey())).append(", \"size\": ").append(file.getValue().size)
                    .append(", \"modified\": ").append(file.getValue().modified).append('}');
            separator = ",\n";
        }

        text.append("\n],\n\"jars\": [");
        separator = "\n";

        for (Entry entry : entries) {
            text.append(separator).append("{\"loader\": ").append(quoted(entry.loader)).append(", \"jar\": ").append(quoted(entry.jar));
            if (!entry.file.equals(entry.jar)) text.append(", \"file\": ").append(quoted(entry.file));

            if (!entry.mods.isEmpty()) {
                text.append(", \"mods\": [").append(String.join(", ", entry.mods.stream()
                        .map(mod -> "{\"id\": " + quoted(mod.id) + ", \"version\": " + quoted(mod.version) + "}").toList())).append(']');
            }

            if (!entry.start.isEmpty()) {
                text.append(", \"start\": {").append(String.join(", ", entry.start.entrySet().stream()
                        .map(start -> quoted(start.getKey()) + ": " + quoted(start.getValue())).toList())).append('}');
            }

            if (!entry.loaded) text.append(", \"loaded\": false");
            text.append('}');
            separator = ",\n";
        }

        return text.append("\n]}\n").toString();
    }

    private static String quoted(Collection<String> values) {
        return "[" + String.join(", ", values.stream().map(ModList::quoted).toList()) + "]";
    }

    private static String quoted(String value) {
        StringBuilder text = new StringBuilder("\"");

        for (char c : value.toCharArray()) {
            if (c == '"' || c == '\\') {
                text.append('\\').append(c);
            } else if (c < 0x20) {
                text.append(String.format("\\u%04x", (int) c));
            } else {
                text.append(c);
            }
        }

        return text.append('"').toString();
    }
}
