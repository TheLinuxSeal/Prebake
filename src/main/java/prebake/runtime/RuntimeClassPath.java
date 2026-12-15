package prebake.runtime;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import net.fabricmc.loader.impl.util.LoaderUtil;

/**
 * The class path of a baked launch, as files on disk.
 *
 * <p>On the JVM this is {@code java.class.path}. A native image has its classes compiled in and no class path, but
 * Fabric Loader still reads mod metadata, manifests and resources from the jars, and identifies jars by their
 * location. Its run script therefore passes the class path the image was built from as {@value #PROPERTY}.
 */
public final class RuntimeClassPath {
    public static final String PROPERTY = "prebake.classPath";

    private static volatile List<Path> entries;
    private static final Map<Path, Set<String>> JAR_CONTENTS = new ConcurrentHashMap<>();

    private RuntimeClassPath() {
    }

    /** The class path entries that exist, normalized, in class path order. */
    public static List<Path> entries() {
        List<Path> result = entries;

        if (result == null) {
            String value = System.getProperty(PROPERTY);
            if (value == null || value.isEmpty()) value = System.getProperty("java.class.path", "");

            List<Path> list = new ArrayList<>();

            for (String entry : value.split(File.pathSeparator)) {
                if (entry.isEmpty()) continue;
                Path path = Path.of(entry);
                if (Files.exists(path)) list.add(LoaderUtil.normalizeExistingPath(path));
            }

            entries = result = List.copyOf(list);
        }

        return result;
    }

    /** True in a native image at run time (the property that {@code ImageInfo} reads, without depending on it). */
    public static boolean inNativeImage() {
        return "runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode"));
    }

    /**
     * The first class path entry that contains {@code name}, a resource name such as {@code a/b/C.class}, as the
     * JVM's application class loader would find it; null if none does.
     */
    public static Path locate(String name) {
        if (name.startsWith("/")) name = name.substring(1);

        for (Path entry : entries()) {
            if (contains(entry, name)) return entry;
        }

        return null;
    }

    /** The class path entry that {@code cls} came from (a native image compiled it from that entry). */
    public static Path locateClass(Class<?> cls) {
        if (cls.isArray() || cls.isPrimitive() || cls.isHidden()) return null;
        return locate(cls.getName().replace('.', '/') + ".class");
    }

    private static boolean contains(Path entry, String name) {
        if (Files.isDirectory(entry)) return Files.isRegularFile(entry.resolve(name));
        return JAR_CONTENTS.computeIfAbsent(entry, RuntimeClassPath::readNames).contains(name);
    }

    private static Set<String> readNames(Path jar) {
        Set<String> names = new HashSet<>();

        try (ZipFile zip = new ZipFile(jar.toFile())) {
            zip.stream().filter(e -> !e.isDirectory()).map(ZipEntry::getName).forEach(name -> {
                names.add(name);

                // Multi-release jars: a class that only exists for newer Java versions still comes from this jar.
                if (name.startsWith("META-INF/versions/")) {
                    int slash = name.indexOf('/', "META-INF/versions/".length());
                    if (slash > 0) names.add(name.substring(slash + 1));
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read class path entry " + jar, e);
        }

        return names;
    }
}
