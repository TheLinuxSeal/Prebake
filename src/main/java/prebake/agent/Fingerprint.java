package prebake.agent;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * What a bake was made from, cheap enough to compute on every launch: prebake.jar, the Java runtime, the class
 * path and the loader's libraries, the mods and the loader's settings, with each file's size and modification time.
 *
 * <p>The agent runs the baked game only if the fingerprint of the launch equals the one stored with the bake, so it
 * never starts a bake that the baked launcher would reject for a changed mod set. Mod configuration files are not
 * part of it: one that turns a mod's mixins on or off needs a new bake by hand (delete the bake directory).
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

        for (String entry : in.classPath()) lines.add(line("classpath", in.workDir().resolve(entry)));
        for (String entry : in.libraries()) lines.add(line("library", in.workDir().resolve(entry)));
        for (Path mod : list(in.modsDir())) lines.add(line("mod", mod));

        if (in.loader() == Loader.NEOFORGE) {
            // FML's own settings, which include dependency overrides. FML saves the file at every start, so its
            // content counts and not its time.
            lines.add(contentLine("file", in.gameDir().resolve("config").resolve("fml.toml")));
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
            if (!listFile && Files.isDirectory(target)) list(target).forEach(mod -> lines.add(line("mod", mod)));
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
                case "mod" -> "mod " + what + (existed ? " changed" : " was added");
                case "classpath", "library" -> "game or loader library " + what + (existed ? " changed" : " was added");
                default -> what + " changed";
            };
        }

        for (String line : old) {
            if (current.contains(line)) continue;
            String[] parts = line.split("\t", -1);
            String what = parts.length > 1 ? fileName(parts[1]) : parts[0];
            return switch (parts[0]) {
                case "mod" -> "mod " + what + " was removed";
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
