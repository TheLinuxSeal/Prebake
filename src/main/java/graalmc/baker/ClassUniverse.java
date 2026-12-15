package graalmc.baker;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Every class name found in an ordered list of code sources (jars or directories), each mapped to the first
 * source that provides it, like a class loader searching its URLs in order.
 */
final class ClassUniverse {
    private static final String VERSIONS_PREFIX = "META-INF/versions/";

    private final Map<String, Path> firstSource = new LinkedHashMap<>();
    private final SortedMap<String, List<Path>> duplicates = new TreeMap<>();

    private ClassUniverse() {
    }

    static ClassUniverse scan(List<Path> codeSources, int javaFeatureVersion) throws IOException {
        ClassUniverse universe = new ClassUniverse();

        for (Path source : codeSources) {
            for (String name : classNames(source, javaFeatureVersion)) {
                Path previous = universe.firstSource.putIfAbsent(name, source);

                if (previous != null) {
                    universe.duplicates.computeIfAbsent(name, n -> new ArrayList<>(List.of(previous))).add(source);
                }
            }
        }

        return universe;
    }

    /** Class names in lookup order of their first source. */
    Map<String, Path> classes() {
        return Collections.unmodifiableMap(firstSource);
    }

    boolean contains(String name) {
        return firstSource.containsKey(name);
    }

    /** Classes present in more than one source; the first source in each list is the one that wins. */
    SortedMap<String, List<Path>> duplicates() {
        return Collections.unmodifiableSortedMap(duplicates);
    }

    static SortedSet<String> classNames(Path source, int javaFeatureVersion) throws IOException {
        SortedSet<String> names = new TreeSet<>();

        if (Files.isDirectory(source)) {
            try (Stream<Path> files = Files.walk(source)) {
                files.filter(Files::isRegularFile).forEach(file -> {
                    String entry = source.relativize(file).toString().replace(File.separatorChar, '/');
                    String name = classNameOf(entry, javaFeatureVersion);
                    if (name != null) names.add(name);
                });
            } catch (UncheckedIOException e) {
                throw e.getCause();
            }
        } else if (Files.isRegularFile(source)) {
            try (ZipFile zip = new ZipFile(source.toFile())) {
                Enumeration<? extends ZipEntry> entries = zip.entries();

                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (entry.isDirectory()) continue;

                    String name = classNameOf(entry.getName(), javaFeatureVersion);
                    if (name != null) names.add(name);
                }
            }
        }

        return names;
    }

    /**
     * Maps a jar entry to the binary name of the class it defines, or null if the entry is not a class a class
     * loader would define under that name. Versioned entries of multi-release jars count when their version is
     * not newer than the running JVM.
     */
    static String classNameOf(String entry, int javaFeatureVersion) {
        if (!entry.endsWith(".class")) return null;

        String path = entry;

        if (path.startsWith(VERSIONS_PREFIX)) {
            int slash = path.indexOf('/', VERSIONS_PREFIX.length());
            if (slash < 0) return null;

            int version;

            try {
                version = Integer.parseInt(path.substring(VERSIONS_PREFIX.length(), slash));
            } catch (NumberFormatException e) {
                return null;
            }

            if (version > javaFeatureVersion) return null;

            path = path.substring(slash + 1);
        } else if (path.startsWith("META-INF/")) {
            return null;
        }

        String base = path.substring(0, path.length() - ".class".length());

        if (base.isEmpty() || base.equals("module-info") || base.endsWith("/module-info")) return null;

        return base.replace('/', '.');
    }
}
