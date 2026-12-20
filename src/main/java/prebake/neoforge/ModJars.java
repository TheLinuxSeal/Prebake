package prebake.neoforge;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import prebake.agent.Log;
import prebake.util.Json;

/** The mods in the jars of a mods folder, and in the jars inside them, whether they are loaded or not. */
final class ModJars {
    static final String FABRIC = "Fabric";
    static final String NEOFORGE = "NeoForge";

    /**
     * A mod as its jar declares it. A jar for both loaders is listed for NeoForge only, which is how it is loaded.
     *
     * @param jar  the jar's file name
     * @param outer the jar in the mods folder that it is inside of, or null if it is there itself
     */
    record Mod(String id, String version, String loader, String jar, String outer, Set<String> classes) {
        String where() {
            return outer == null ? jar : jar + " inside " + outer;
        }
    }

    private static final Pattern MODS_TABLE = Pattern.compile("(?m)^\\s*\\[\\[\\s*mods\\s*]]([^\\[]*(?:\\[(?!\\[)[^\\[]*)*)");
    private static final Pattern TOML_STRING = Pattern.compile("(?m)^\\s*(modId|version)\\s*=\\s*[\"']([^\"']*)[\"']");

    private ModJars() {
    }

    /** Mod IDs that only differ in {@code -} and {@code _}: NeoForge allows no dashes, so ports replace them. */
    static String normalized(String id) {
        return id.toLowerCase(Locale.ROOT).replace('-', '_');
    }

    static List<Mod> read(Path modsFolder) {
        if (!Files.isDirectory(modsFolder)) return List.of();
        List<Path> jars;

        try (Stream<Path> files = Files.list(modsFolder)) {
            jars = files.filter(file -> file.getFileName().toString().endsWith(".jar") && Files.isRegularFile(file)).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        return jars.parallelStream().flatMap(jar -> {
            List<Mod> mods = new ArrayList<>();

            try (ZipFile zip = new ZipFile(jar.toFile())) {
                Contents contents = new Contents();

                for (ZipEntry entry : Collections.list(zip.entries())) {
                    contents.add(entry.getName(), () -> {
                        try (InputStream in = zip.getInputStream(entry)) {
                            return in.readAllBytes();
                        }
                    });
                }

                contents.addTo(mods, jar.getFileName().toString(), null);
            } catch (IOException | RuntimeException e) {
                Log.warn("cannot read " + jar + "; the report leaves it out", e);
            }

            return mods.stream();
        }).toList();
    }

    private interface Bytes {
        byte[] read() throws IOException;
    }

    /** What matters in a jar. Reads only the entries it needs. */
    private static final class Contents {
        private final Set<String> classes = new HashSet<>();
        private final Map<String, byte[]> inner = new HashMap<>();
        private String fabric, neoForge, manifest = "";

        void add(String path, Bytes bytes) throws IOException {
            if (NeoForgeBake.isClassEntry(path)) {
                classes.add(path.substring(0, path.length() - ".class".length()).replace('/', '.'));
            } else if (path.endsWith(".jar")) {
                inner.put(path, bytes.read());
            } else if (path.equals("fabric.mod.json")) {
                fabric = new String(bytes.read(), StandardCharsets.UTF_8);
            } else if (path.equals("META-INF/neoforge.mods.toml")) {
                neoForge = new String(bytes.read(), StandardCharsets.UTF_8);
            } else if (path.equals("META-INF/MANIFEST.MF")) {
                manifest = new String(bytes.read(), StandardCharsets.UTF_8);
            }
        }

        void addTo(List<Mod> mods, String name, String outer) throws IOException {
            if (neoForge != null) {
                for (String[] mod : modsToml(neoForge, manifest)) mods.add(new Mod(mod[0], mod[1], NEOFORGE, name, outer, classes));
            } else if (fabric != null) {
                Object json = json(fabric);
                String id = Json.string(json, "id");
                if (id != null) mods.add(new Mod(id, String.valueOf(Json.string(json, "version")), FABRIC, name, outer, classes));
            }

            for (Map.Entry<String, byte[]> entry : inner.entrySet()) {
                Contents contents = new Contents();

                try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(entry.getValue()))) {
                    for (ZipEntry file = zip.getNextEntry(); file != null; file = zip.getNextEntry()) contents.add(file.getName(), zip::readAllBytes);
                }

                contents.addTo(mods, entry.getKey().substring(entry.getKey().lastIndexOf('/') + 1), outer == null ? name : outer);
            }
        }
    }

    /** Fabric Loader also accepts raw line breaks in strings, which some mods have in their description. */
    private static Object json(String text) {
        try {
            return Json.parse(text);
        } catch (RuntimeException e) {
            return Json.parse(text.replaceAll("[\\r\\n\\t]+", " "));
        }
    }

    /** {@code {id, version}} of each {@code [[mods]]} table: all this needs from the file. */
    static List<String[]> modsToml(String toml, String manifest) {
        List<String[]> mods = new ArrayList<>();
        Matcher table = MODS_TABLE.matcher(toml);

        while (table.find()) {
            String id = null, version = "?";
            Matcher value = TOML_STRING.matcher(table.group(1));

            while (value.find()) {
                if (value.group(1).equals("modId")) {
                    if (id == null) id = value.group(2);
                } else if (version.equals("?")) {
                    version = value.group(2);
                }
            }

            if (version.contains("${file.jarVersion}")) {
                Matcher jarVersion = Pattern.compile("(?m)^Implementation-Version: *(\\S+)").matcher(manifest);
                version = jarVersion.find() ? jarVersion.group(1) : "?";
            }

            if (id != null) mods.add(new String[] {id, version});
        }

        return mods;
    }
}
