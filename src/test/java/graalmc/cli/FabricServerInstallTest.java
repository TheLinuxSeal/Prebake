package graalmc.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FabricServerInstallTest {
    @TempDir
    Path temp;

    @Test
    void readsLoaderClassPathAndServerJar() throws IOException {
        Path dir = temp.resolve("my server");
        Files.createDirectories(dir.resolve("libraries/net/fabricmc"));
        Files.createFile(dir.resolve("libraries/net/fabricmc/fabric-loader.jar"));
        Files.createFile(dir.resolve("libraries/sponge mixin.jar"));
        Files.createFile(dir.resolve("custom-server.jar"));
        Files.writeString(dir.resolve(FabricServerInstall.LAUNCHER_PROPERTIES), "serverJar=custom-server.jar\n");
        launchJar(dir, "libraries/net/fabricmc/fabric-loader.jar libraries/sponge%20mixin.jar");

        FabricServerInstall install = FabricServerInstall.open(dir);

        assertEquals(List.of(
                dir.resolve("libraries/net/fabricmc/fabric-loader.jar"),
                dir.resolve("libraries/sponge mixin.jar")), install.loaderClassPath());
        assertEquals(dir.resolve("custom-server.jar"), install.serverJar());
    }

    @Test
    void defaultsToServerJar() throws IOException {
        Files.createFile(temp.resolve("server.jar"));
        Files.createDirectories(temp.resolve("libraries"));
        Files.createFile(temp.resolve("libraries/a.jar"));
        launchJar(temp, "libraries/a.jar");

        assertEquals(temp.resolve("server.jar"), FabricServerInstall.open(temp).serverJar());
    }

    @Test
    void explainsWhatIsMissing() throws IOException {
        IOException notInstall = assertThrows(IOException.class, () -> FabricServerInstall.open(temp));
        assertTrue(notInstall.getMessage().contains("fabric-installer"), notInstall.getMessage());

        launchJar(temp, "libraries/gone.jar");
        IOException missingLib = assertThrows(IOException.class, () -> FabricServerInstall.open(temp));
        assertTrue(missingLib.getMessage().contains("gone.jar"), missingLib.getMessage());
    }

    private static void launchJar(Path dir, String classPath) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, classPath);

        try (OutputStream out = Files.newOutputStream(dir.resolve(FabricServerInstall.LAUNCH_JAR));
             JarOutputStream jar = new JarOutputStream(out, manifest)) {
            jar.flush();
        }
    }
}
