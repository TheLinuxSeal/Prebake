package loader_mixer.choice;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlFormat;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import loader_mixer.choice.Setting.Loader;

/**
 * A mod jar and the jars inside it.
 *
 * @param path   the file, or null inside another jar
 * @param loader null for a library that is no mod, or one that there is no choice about
 * @param ids    its mods, {@linkplain Setting#normalized normalized}
 */
record Jar(String name, Path path, Loader loader, List<String> ids, List<Jar> inner) {
    private static final String NEOFORGE_MOD = "META-INF/neoforge.mods.toml";
    private static final String FABRIC_MOD = "fabric.mod.json";
    private static final String NEOFORGE_JARS = "META-INF/jarjar";
    /** Connector's mark for the NeoForge metadata of a Fabric mod. */
    static final String PLACEHOLDER = "connector:placeholder";
    /** NeoForge comes with its own MixinExtras, and Connector with its own build of Fabric API. */
    private static final Set<String> NO_CHOICE = Set.of("fabric", "fabric_api", "fabricloader", "mixinextras");
    private static final String FABRIC_API_MODULE = "fabric-api:module-lifecycle";

    static Jar read(Path file, String side) throws IOException {
        return read(file, file, side);
    }

    /** Opens jars inside jars in place, so only the directory of each has to be read and not what is in it. */
    private static Jar read(Path file, Path outermost, String side) throws IOException {
        try (FileSystem zip = FileSystems.newFileSystem(file)) {
            Path neoForge = zip.getPath(NEOFORGE_MOD), fabric = zip.getPath(FABRIC_MOD), neoForgeJars = zip.getPath(NEOFORGE_JARS);
            String name = file.getFileName().toString();
            Path path = file == outermost ? file : null;

            // A jar for both loaders is a NeoForge mod: Connector leaves it alone.
            List<String> ids = Files.exists(neoForge) ? neoForgeIds(Files.readString(neoForge)) : List.of();
            JsonObject metadata = ids.isEmpty() && Files.exists(fabric) ? fabricMetadata(Files.readString(fabric)) : null;
            List<Path> jars = new ArrayList<>();

            if (metadata != null) {
                if (metadata.get("jars") instanceof JsonArray list) list.forEach(jar -> jars.add(zip.getPath(jar.getAsJsonObject().get("file").getAsString())));
            } else if (Files.isDirectory(neoForgeJars)) {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(neoForgeJars, "*.jar")) {
                    files.forEach(jars::add);
                }
            }

            List<Jar> inner = new ArrayList<>();
            for (Path jar : jars) if (Files.exists(jar)) inner.add(read(jar, outermost, side));
            if (!ids.isEmpty()) return new Jar(name, path, Loader.NEOFORGE, ids, inner);
            String id = metadata == null ? null : fabricId(metadata, side);
            return id == null ? new Jar(name, path, null, List.of(), inner) : new Jar(name, path, Loader.FABRIC, List.of(id), inner);
        }
    }

    /** The mods of a {@code neoforge.mods.toml}. Empty if it only stands in for a Fabric mod. */
    static List<String> neoForgeIds(String toml) {
        UnmodifiableConfig config = TomlFormat.instance().createParser().parse(toml);
        if (config.get("properties") instanceof UnmodifiableConfig properties && properties.contains(List.of(PLACEHOLDER))) return List.of();
        List<String> ids = new ArrayList<>();

        if (config.get("mods") instanceof List<?> mods) {
            for (Object mod : mods) {
                if (mod instanceof UnmodifiableConfig table && table.get("modId") instanceof String id) ids.add(Setting.normalized(id));
            }
        }

        return ids;
    }

    private static JsonObject fabricMetadata(String json) {
        return JsonParser.parseReader(new StringReader(json)).getAsJsonObject(); // allows raw line breaks, as Fabric does
    }

    /** Null for a mod that does not load here: one for the other side, or a part of Fabric API. */
    private static String fabricId(JsonObject json, String side) {
        String id = Setting.normalized(json.get("id").getAsString());
        if (NO_CHOICE.contains(id)) return null;
        if (json.get("custom") instanceof JsonObject custom && custom.has(FABRIC_API_MODULE)) return null;
        String environment = json.has("environment") && json.get("environment").isJsonPrimitive() ? json.get("environment").getAsString() : "*";
        return environment.equals("*") || environment.isEmpty() || environment.equals(side) ? id : null;
    }
}
