package graalmc.runtime;

import java.io.IOException;
import java.io.Reader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;

/**
 * {@code classpath-substitutes.properties}: jars that the baked class path replaces with a copy (for example an
 * unsigned copy of a signed jar), so that when Fabric Loader adds the original, the launcher knows it is covered.
 */
public final class ClassPathSubstitutes {
    public static final String FILE_NAME = "classpath-substitutes.properties";

    private ClassPathSubstitutes() {
    }

    public static void write(Path dir, Map<Path, Path> originalToCopy) throws IOException {
        Properties properties = new Properties();
        originalToCopy.forEach((original, copy) -> properties.setProperty(original.toString(), copy.toString()));

        StringWriter writer = new StringWriter();
        properties.store(writer, null);
        String body = writer.toString().lines()
                .filter(line -> !line.startsWith("#"))
                .sorted()
                .collect(Collectors.joining("\n", "# original jar = copy on the baked class path. Written by graalmc bake.\n", "\n"));

        Files.writeString(dir.resolve(FILE_NAME), body, StandardCharsets.ISO_8859_1);
    }

    /** Original to copy; empty if the bake substituted nothing. */
    public static Map<Path, Path> read(Path dir) throws IOException {
        Path file = dir.resolve(FILE_NAME);
        Map<Path, Path> result = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) return result;

        Properties properties = new Properties();

        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
            properties.load(reader);
        }

        for (String original : properties.stringPropertyNames()) {
            result.put(Path.of(original), Path.of(properties.getProperty(original)));
        }

        return result;
    }
}
