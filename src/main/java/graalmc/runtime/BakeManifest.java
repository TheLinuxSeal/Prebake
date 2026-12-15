package graalmc.runtime;

import java.io.IOException;
import java.io.Reader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * {@code bake.properties}: what a bake was made from. The baked launcher compares it with what Fabric Loader
 * finds at startup and refuses to run stale output, because a baked overlay silently misses the mixins of any mod
 * added after the bake.
 *
 * @param complete whether every class transformed successfully
 * @param side     "server" or "client"
 * @param mods     mod id to version for every loaded mod except the {@code java} builtin
 */
public record BakeManifest(boolean complete, String side, SortedMap<String, String> mods) {
    public static final String FILE_NAME = "bake.properties";
    static final int FORMAT = 1;
    private static final String MOD_PREFIX = "mod.";

    public BakeManifest {
        mods = new TreeMap<>(mods);
    }

    public void write(Path dir) throws IOException {
        Properties properties = new Properties();
        properties.setProperty("format", Integer.toString(FORMAT));
        properties.setProperty("complete", Boolean.toString(complete));
        properties.setProperty("side", side);
        mods.forEach((id, version) -> properties.setProperty(MOD_PREFIX + id, version));

        // Properties.store adds a timestamp and uses hash order; strip and sort for reproducible output.
        StringWriter writer = new StringWriter();
        properties.store(writer, null);
        String body = writer.toString().lines()
                .filter(line -> !line.startsWith("#"))
                .sorted()
                .collect(Collectors.joining("\n", "# Written by graalmc bake. Do not edit.\n", "\n"));

        Files.writeString(dir.resolve(FILE_NAME), body, StandardCharsets.ISO_8859_1);
    }

    public static BakeManifest read(Path dir) throws IOException {
        Path file = dir.resolve(FILE_NAME);
        Properties properties = new Properties();

        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
            properties.load(reader);
        }

        String format = properties.getProperty("format");

        if (!Integer.toString(FORMAT).equals(format)) {
            throw new IOException(file + " has format " + format + ", expected " + FORMAT + "; re-run graalmc bake");
        }

        SortedMap<String, String> mods = new TreeMap<>();

        for (String key : properties.stringPropertyNames()) {
            if (key.startsWith(MOD_PREFIX)) mods.put(key.substring(MOD_PREFIX.length()), properties.getProperty(key));
        }

        return new BakeManifest(Boolean.parseBoolean(properties.getProperty("complete")), properties.getProperty("side"), mods);
    }

    /** Human-readable differences between the baked mod set and {@code current}; empty when they match. */
    public List<String> diffMods(Map<String, String> current) {
        List<String> differences = new ArrayList<>();

        for (Map.Entry<String, String> baked : mods.entrySet()) {
            String now = current.get(baked.getKey());

            if (now == null) {
                differences.add("removed: " + baked.getKey() + " " + baked.getValue());
            } else if (!now.equals(baked.getValue())) {
                differences.add("changed: " + baked.getKey() + " " + baked.getValue() + " -> " + now);
            }
        }

        for (Map.Entry<String, String> now : new TreeMap<>(current).entrySet()) {
            if (!mods.containsKey(now.getKey())) differences.add("added: " + now.getKey() + " " + now.getValue());
        }

        return differences;
    }
}
