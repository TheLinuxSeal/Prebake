package prebake.neoforge;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The classes of a NeoForge bake, standing in for ModLauncher's transformers in a baked launch: given a class name
 * and the bytes from its jar, returns the bytes ModLauncher would have produced (the baked copy if the class
 * changed, else the jar's), or throws what it would have thrown.
 */
final class BakedClasses implements BiFunction<String, byte[], byte[]> {
    private final ZipFile classes;
    private final Map<String, NeoForgeBakeFiles.Rejection> rejected;

    private BakedClasses(ZipFile classes, Map<String, NeoForgeBakeFiles.Rejection> rejected) {
        this.classes = classes;
        this.rejected = rejected;
    }

    static BakedClasses open(Path bakeDir, String side) throws IOException {
        NeoForgeBakeFiles files = new NeoForgeBakeFiles(bakeDir, side);
        Map<String, NeoForgeBakeFiles.Rejection> rejected = files.readRejected();
        return new BakedClasses(new ZipFile(files.classes().toFile()), rejected);
    }

    @Override
    public byte[] apply(String name, byte[] jarBytes) {
        NeoForgeBakeFiles.Rejection rejection = rejected.get(name);
        if (rejection != null) rejection.raise();

        ZipEntry entry = classes.getEntry(name.replace('.', '/') + ".class");
        if (entry == null) return jarBytes;

        try (InputStream in = classes.getInputStream(entry)) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the baked " + name, e);
        }
    }
}
