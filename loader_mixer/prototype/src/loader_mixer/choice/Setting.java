package loader_mixer.choice;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.core.io.ParsingException;
import com.electronwill.nightconfig.toml.TomlFormat;

/**
 * Which build the player wants of a mod that is installed for both loaders: {@code config/loader_mixer.toml}, or
 * {@code -Dloader_mixer.prefer=...} for the default and {@code -Dloader_mixer.prefer.<mod ID>=...} for one mod, which
 * override the file. A choice for one mod always wins over a default.
 */
record Setting(Loader defaultLoader, Map<String, Loader> mods) {
    static final String FILE = "loader_mixer.toml";
    private static final String PROPERTY = "loader_mixer.prefer";
    private static final String DEFAULT_FILE = """
            # Which build to use of a mod that is installed for both NeoForge and Fabric: "neoforge" or "fabric".
            #
            # Careful with mods that add blocks or items: if the other build names them differently, they disappear from
            # your worlds. Make a backup first.
            [prefer]
            default = "neoforge"

            # Exceptions, by mod ID. For example:
            # cloth_config = "fabric"
            """;

    enum Loader {NEOFORGE, FABRIC}

    /** A setting that cannot be read. The game should not start: with the wrong build, worlds can lose content. */
    static final class Mistake extends Exception {
        Mistake(String message) {
            super(message);
        }
    }

    Loader of(String id) {
        return mods.getOrDefault(normalized(id), defaultLoader);
    }

    /** NeoForge allows no dashes in mod IDs, so Connector replaces them, as do mods ported to it. */
    static String normalized(String id) {
        return id.toLowerCase(Locale.ROOT).replace('-', '_');
    }

    /** Reads the setting, and writes the file if there is none. */
    static Setting read(Path configFolder, Properties properties) throws IOException, Mistake {
        Path file = configFolder.resolve(FILE);

        if (!Files.exists(file)) {
            Files.createDirectories(configFolder);
            Files.writeString(file, DEFAULT_FILE);
        }

        return parse(Files.readString(file), properties);
    }

    static Setting parse(String toml, Properties properties) throws Mistake {
        Loader defaultLoader = Loader.NEOFORGE;
        Map<String, Loader> mods = new TreeMap<>();
        Object prefer;

        try {
            prefer = TomlFormat.instance().createParser().parse(toml).get("prefer");
        } catch (ParsingException e) {
            throw new Mistake("config/" + FILE + " is not valid TOML: " + e.getMessage());
        }

        if (prefer instanceof UnmodifiableConfig table) {
            for (UnmodifiableConfig.Entry entry : table.entrySet()) {
                Loader loader = loader(entry.getValue(), "config/" + FILE + ", prefer." + entry.getKey());
                if (entry.getKey().equals("default")) defaultLoader = loader;
                else mods.put(normalized(entry.getKey()), loader);
            }
        } else if (prefer != null) {
            throw new Mistake("config/" + FILE + ": write [prefer] as a table, with default = \"neoforge\" below it");
        }

        for (String name : properties.stringPropertyNames()) {
            if (name.equals(PROPERTY)) defaultLoader = loader(properties.getProperty(name), "-D" + name);
            else if (name.startsWith(PROPERTY + ".")) mods.put(normalized(name.substring(PROPERTY.length() + 1)), loader(properties.getProperty(name), "-D" + name));
        }

        return new Setting(defaultLoader, mods);
    }

    private static Loader loader(Object value, String where) throws Mistake {
        for (Loader loader : Loader.values()) {
            if (loader.name().equalsIgnoreCase(String.valueOf(value).strip())) return loader;
        }

        throw new Mistake(where + " is \"" + value + "\", but has to be \"neoforge\" or \"fabric\"");
    }
}
