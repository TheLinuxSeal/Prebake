package graalmc.cli;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * A dedicated-server install made by the Fabric installer
 * ({@code java -jar fabric-installer.jar server -downloadMinecraft ...}).
 *
 * <p>Layout: {@code fabric-server-launch.jar} whose manifest {@code Class-Path} lists Fabric Loader and its
 * libraries under {@code libraries/}, plus the vanilla server jar named by {@code fabric-server-launcher.properties}
 * ({@code server.jar} by default), plus {@code mods/}.
 *
 * @param dir             the server directory (absolute, normalized)
 * @param loaderClassPath Fabric Loader and its libraries, in manifest order
 * @param serverJar       the vanilla server jar (for 1.18+ this is Mojang's bundler jar)
 */
public record FabricServerInstall(Path dir, List<Path> loaderClassPath, Path serverJar) {
    public static final String LAUNCH_JAR = "fabric-server-launch.jar";
    public static final String LAUNCHER_PROPERTIES = "fabric-server-launcher.properties";

    public static FabricServerInstall open(Path dir) throws IOException {
        dir = dir.toAbsolutePath().normalize();

        if (!Files.isDirectory(dir)) {
            throw new IOException("server directory does not exist: " + dir);
        }

        Path launchJar = dir.resolve(LAUNCH_JAR);

        if (!Files.isRegularFile(launchJar)) {
            throw new IOException(dir + " is not a Fabric server install (no " + LAUNCH_JAR + "). Create one with: "
                    + "java -jar fabric-installer.jar server -dir <dir> -mcversion <version> -downloadMinecraft");
        }

        List<Path> loaderClassPath = readManifestClassPath(launchJar);
        Path serverJar = dir.resolve(readServerJarName(dir)).normalize();

        if (!Files.isRegularFile(serverJar)) {
            throw new IOException("vanilla server jar not found: " + serverJar
                    + " (download it, or re-run the Fabric installer with -downloadMinecraft)");
        }

        return new FabricServerInstall(dir, List.copyOf(loaderClassPath), serverJar);
    }

    static List<Path> readManifestClassPath(Path jar) throws IOException {
        Manifest manifest;

        try (JarFile jarFile = new JarFile(jar.toFile())) {
            manifest = jarFile.getManifest();
        }

        String classPath = manifest == null ? null : manifest.getMainAttributes().getValue(Attributes.Name.CLASS_PATH);

        if (classPath == null || classPath.isBlank()) {
            throw new IOException(jar + " has no Class-Path in its manifest; was it made by the Fabric installer?");
        }

        List<Path> result = new ArrayList<>();

        for (String entry : classPath.trim().split("\\s+")) {
            // Class-Path entries are URLs relative to the jar's directory.
            Path path = Path.of(jar.getParent().toUri().resolve(entry)).normalize();

            if (!Files.exists(path)) {
                throw new IOException("library listed in " + jar.getFileName() + " is missing: " + path);
            }

            result.add(path);
        }

        return result;
    }

    static String readServerJarName(Path dir) throws IOException {
        Path propertiesFile = dir.resolve(LAUNCHER_PROPERTIES);

        if (!Files.isRegularFile(propertiesFile)) {
            return "server.jar";
        }

        Properties properties = new Properties();

        try (Reader reader = Files.newBufferedReader(propertiesFile)) {
            properties.load(reader);
        }

        return properties.getProperty("serverJar", "server.jar");
    }
}
