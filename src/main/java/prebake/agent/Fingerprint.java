package prebake.agent;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import prebake.runtime.LiveMixins;
import prebake.util.Json;

/**
 * What a bake was made from, cheap enough to compute on every launch: prebake.jar, the Java runtime, the class
 * path and the loader's libraries, the mods and the loader's settings, with each file's size and modification time.
 *
 * <p>The agent runs the baked game only if the fingerprint of the launch equals the one stored with the bake, so it
 * never starts a bake that the baked launcher would reject for a changed mod set. Mod configuration files are not
 * part of it: one that turns a mod's mixins on or off needs a new bake by hand (delete the bake directory).
 *
 * <p>A mod jar that holds mixins left for the launch ({@link LiveMixins}) is not baked; it counts only by what the bake
 * took from it ({@link #liveState}), so that a developer's new build of it needs no new bake.
 *
 * <p>One line per input, {@code kind<TAB>value[<TAB>state]}.
 */
final class Fingerprint {
    static final String FORMAT = "prebake-fingerprint\t1";

    private Fingerprint() {
    }

    static String compute(LaunchInputs in) {
        List<String> lines = new ArrayList<>();
        lines.add(FORMAT);
        if (in.loader() != Loader.FABRIC) lines.add("loader\t" + in.loader().name().toLowerCase(Locale.ROOT));
        lines.add(line("prebake", in.agentJar()));
        lines.add("java\t" + in.javaHome() + "\t" + in.javaVersion());
        lines.add("side\t" + in.side());
        lines.add("gameDir\t" + in.gameDir());
        in.properties().forEach((key, value) -> lines.add("property\t" + key + "=" + value));

        LiveMixins.Names liveMixins = LiveMixins.Names.parse(in.properties().get(LiveMixins.PROPERTY));
        for (String entry : in.classPath()) lines.add(line("classpath", in.workDir().resolve(entry)));
        for (String entry : in.libraries()) lines.add(line("library", in.workDir().resolve(entry)));
        for (Path mod : list(in.modsDir())) lines.add(modLine(mod, liveMixins));

        if (in.loader() == Loader.NEOFORGE) {
            // FML's own settings, which include dependency overrides. FML saves the file at every start, so its
            // content counts and not its time.
            lines.add(contentLine("file", in.gameDir().resolve("config").resolve("fml.toml")));
            // Which build the loader mixer prototype uses of a mod that is there for both loaders.
            Path loaderMixer = in.gameDir().resolve("config").resolve("loader_mixer.toml");
            if (Files.exists(loaderMixer)) lines.add(contentLine("file", loaderMixer));
            return String.join("\n", lines) + "\n";
        }

        // Fabric reads these besides the class path and the mods folder.
        for (String key : List.of("fabric.gameJarPath", "fabric.gameJarPath.client", "fabric.gameJarPath.server")) {
            for (String path : paths(in.properties().get(key))) lines.add(line("file", in.workDir().resolve(path)));
        }

        for (String path : paths(in.properties().get("fabric.addMods"))) {
            boolean listFile = path.startsWith("@");
            Path target = in.workDir().resolve(listFile ? path.substring(1) : path);
            lines.add(line("file", target));
            if (!listFile && Files.isDirectory(target)) list(target).forEach(mod -> lines.add(modLine(mod, liveMixins)));
        }

        lines.add(line("file", in.gameDir().resolve("config").resolve("fabric_loader_dependencies.json")));
        return String.join("\n", lines) + "\n";
    }

    /** A short, readable reason why {@code now} differs from {@code before}, for the log. */
    static String describeChange(String before, String now) {
        Set<String> old = new LinkedHashSet<>(before.lines().toList());
        Set<String> current = new LinkedHashSet<>(now.lines().toList());
        Map<String, String> oldByKey = new HashMap<>();
        for (String line : old) oldByKey.put(key(line), line);

        for (String line : current) {
            if (old.contains(line)) continue;
            String[] parts = line.split("\t", -1);
            boolean existed = oldByKey.containsKey(key(line));
            String what = parts.length > 1 ? fileName(parts[1]) : parts[0];

            return switch (parts[0]) {
                case "prebake-fingerprint" -> "Prebake's bake format changed";
                case "prebake" -> "prebake.jar changed";
                case "java" -> "the Java runtime changed";
                case "loader" -> "the mod loader changed";
                case "side", "gameDir" -> "the game directory changed";
                case "property" -> "the option " + parts[1].substring(0, Math.max(0, parts[1].indexOf('='))) + " changed";
                case "mod", "live" -> "mod " + what + (existed ? " changed" : " was added");
                case "classpath", "library" -> "game or loader library " + what + (existed ? " changed" : " was added");
                default -> what + " changed";
            };
        }

        for (String line : old) {
            if (current.contains(line)) continue;
            String[] parts = line.split("\t", -1);
            String what = parts.length > 1 ? fileName(parts[1]) : parts[0];
            return switch (parts[0]) {
                case "mod", "live" -> "mod " + what + " was removed";
                case "classpath", "library" -> "game or loader library " + what + " was removed";
                case "property" -> "the option " + parts[1].substring(0, Math.max(0, parts[1].indexOf('='))) + " was removed";
                case "loader" -> "the mod loader changed";
                default -> what + " changed";
            };
        }

        return "the bake changed";
    }

    /** Kind and value, without the state: identifies the same file across two fingerprints. */
    private static String key(String line) {
        String[] parts = line.split("\t", -1);
        if (parts.length < 2) return line;
        if (parts[0].equals("property")) return "property\t" + parts[1].substring(0, Math.max(0, parts[1].indexOf('=')));
        return parts[0] + "\t" + parts[1];
    }

    private static String fileName(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String modLine(Path mod, LiveMixins.Names liveMixins) {
        String state = liveMixins.isEmpty() ? null : liveState(mod, liveMixins);
        return state == null ? line("mod", mod) : "live\t" + mod.toAbsolutePath().normalize() + "\t" + state;
    }

    /**
     * For a mod jar that holds a listed config or mixin class, the state of what the bake took from it: its metadata,
     * Mixin configs and other files outside {@code assets/} and {@code data/} (access wideners, nested jars), and the
     * classes of the mixins (and config plugins) that the bake applied, by the checksums in the jar's directory.
     * Its other classes load from the jar at launch, and the listed configs and mixins apply there. Null if the jar
     * holds no listed name, or cannot be read.
     */
    static String liveState(Path jar, LiveMixins.Names liveMixins) {
        if (!jar.getFileName().toString().endsWith(".jar")) return null;

        try (ZipFile zip = new ZipFile(jar.toFile())) {
            boolean live = liveMixins.configs().stream().anyMatch(config -> zip.getEntry(config) != null)
                    || liveMixins.classFiles().stream().anyMatch(file -> zip.getEntry(file) != null);
            if (!live) return null;

            Set<String> bakedClasses = bakedMixinClasses(zip, liveMixins);
            List<String> watched = new ArrayList<>();

            for (ZipEntry entry : Collections.list(zip.entries())) {
                String name = entry.getName();
                if (!entry.isDirectory() && bakeUses(name, liveMixins, bakedClasses)) {
                    watched.add(name + " " + Long.toHexString(entry.getCrc()));
                }
            }

            Collections.sort(watched);
            CRC32 crc = new CRC32();
            for (String entry : watched) crc.update((entry + "\n").getBytes(StandardCharsets.UTF_8));
            return watched.size() + " files the bake used\tcrc " + Long.toHexString(crc.getValue());
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static boolean bakeUses(String name, LiveMixins.Names liveMixins, Set<String> bakedClasses) {
        if (name.endsWith(".class")) {
            if (bakedClasses.contains(name)) return true;
            int inner = name.indexOf('$');
            return inner > 0 && bakedClasses.contains(name.substring(0, inner) + ".class");
        }

        if (name.startsWith("assets/") || name.startsWith("data/")) return false;
        if (name.equalsIgnoreCase("META-INF/MANIFEST.MF")) return false; // some builds stamp it
        return !liveMixins.configs().contains(name);
    }

    /** The class files of the mixins and config plugins of the jar's configs that the bake applied. */
    private static Set<String> bakedMixinClasses(ZipFile zip, LiveMixins.Names liveMixins) throws IOException {
        Set<String> result = new HashSet<>();
        Object metadata = readJson(zip, "fabric.mod.json");
        if (metadata == null) return result;

        List<?> configs = Json.list(metadata, "mixins");
        if (configs == null) return result;

        for (Object entry : configs) {
            String name = entry instanceof String s ? s : Json.string(entry, "config");
            if (name == null || liveMixins.configs().contains(name)) continue;

            Object config = readJson(zip, name);
            if (config == null) continue;

            String pkg = Json.string(config, "package");
            String prefix = pkg == null || pkg.isEmpty() ? "" : pkg + ".";

            for (String key : List.of("mixins", "client", "server")) {
                List<?> mixins = Json.list(config, key);
                if (mixins == null) continue;

                for (Object mixin : mixins) {
                    if (!(mixin instanceof String simple)) continue;
                    String className = prefix + simple;
                    if (!liveMixins.classes().contains(className)) result.add(className.replace('.', '/') + ".class");
                }
            }

            String plugin = Json.string(config, "plugin");
            if (plugin != null) result.add(plugin.replace('.', '/') + ".class");
        }

        return result;
    }

    private static Object readJson(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) return null;

        try (var in = zip.getInputStream(entry)) {
            return Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            return null; // not JSON: the bake would have failed on it, and the next one will say why
        }
    }

    private static String line(String kind, Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        String state;

        try {
            BasicFileAttributes attributes = Files.readAttributes(absolute, BasicFileAttributes.class);
            state = attributes.isDirectory() ? "dir" : attributes.size() + "\t" + attributes.lastModifiedTime().toMillis();
        } catch (IOException e) {
            state = "missing";
        }

        return kind + "\t" + absolute + "\t" + state;
    }

    /** Like {@link #line}, with a hash of the file's content as its state: for a small file rewritten unchanged. */
    private static String contentLine(String kind, Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        String state;

        try {
            CRC32 crc = new CRC32();
            byte[] content = Files.readAllBytes(absolute);
            crc.update(content);
            state = content.length + "\tcrc " + Long.toHexString(crc.getValue());
        } catch (IOException e) {
            state = "missing";
        }

        return kind + "\t" + absolute + "\t" + state;
    }

    /** Regular, non-hidden files directly in {@code dir}, by name: the files the loader considers as mods. */
    private static List<Path> list(Path dir) {
        if (!Files.isDirectory(dir)) return List.of();

        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(Files::isRegularFile)
                    .filter(file -> !file.getFileName().toString().startsWith("."))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of(dir.resolve("<unreadable>"));
        }
    }

    private static List<String> paths(String value) {
        if (value == null || value.isEmpty()) return List.of();
        return Stream.of(value.split(File.pathSeparator)).filter(s -> !s.isEmpty()).toList();
    }
}
