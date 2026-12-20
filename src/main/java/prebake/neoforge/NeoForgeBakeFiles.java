package prebake.neoforge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.SortedMap;

/** The files of a NeoForge bake in a bake directory, next to the agent's own ({@code fingerprint.txt}, ...). */
final class NeoForgeBakeFiles {
    final Path dir;
    final String side;

    NeoForgeBakeFiles(Path dir, String side) {
        this.dir = dir;
        this.side = side;
    }

    /** Every class whose bytes ModLauncher changes, and the classes Mixin generates, as {@code a/b/C.class}. */
    Path classes() {
        return dir.resolve(side + "-classes.zip");
    }

    /** Classes ModLauncher refuses to load, with what it throws. */
    Path rejected() {
        return dir.resolve(side + "-rejected.txt");
    }

    Path report() {
        return dir.resolve(side + "-bake-report.txt");
    }

    /** The {@link prebake.modlist.ModList}. */
    Path modList() {
        return dir.resolve(side + "-mods.json");
    }

    /** Copies of the jars that NeoForge loads from inside other jars. */
    Path jars() {
        return dir.resolve(side + "-jars");
    }

    /** The jars of a loader that runs as a guest in NeoForge's game, and of its mods. */
    Path guest(String loader) {
        return dir.resolve(side + "-" + loader);
    }

    /**
     * Why ModLauncher refuses a class: client-only classes on a server (FML's {@code RuntimeDistCleaner}), mixin
     * classes (Mixin), or a transformer failure.
     *
     * @param error true for an {@link Error} (Mixin's), false for a {@link RuntimeException}
     */
    record Rejection(boolean error, String message) {
        /** Throws what ModLauncher threw for the class during the bake (same type of throwable, same message). */
        void raise() {
            if (error) throw new NoClassDefFoundError(message);
            throw new RuntimeException(message);
        }
    }

    void writeRejected(SortedMap<String, Rejection> rejected) throws IOException {
        StringBuilder text = new StringBuilder("# <class>\\t<error|runtime>\\t<message>: classes ModLauncher refuses to load\n");

        for (Map.Entry<String, Rejection> entry : rejected.entrySet()) {
            text.append(entry.getKey()).append('\t')
                    .append(entry.getValue().error() ? "error" : "runtime").append('\t')
                    .append(entry.getValue().message().replaceAll("[\\t\\r\\n]+", " ")).append('\n');
        }

        write(rejected(), text.toString());
    }

    Map<String, Rejection> readRejected() throws IOException {
        Map<String, Rejection> result = new HashMap<>();

        for (String line : Files.readAllLines(rejected(), StandardCharsets.UTF_8)) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] parts = line.split("\t", 3);
            if (parts.length != 3) throw new IOException(rejected() + ": malformed line '" + line + "'");
            result.put(parts[0], new Rejection(parts[1].equals("error"), parts[2]));
        }

        return result;
    }

    static void write(Path target, String content) throws IOException {
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(temp, content, StandardCharsets.UTF_8);
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
