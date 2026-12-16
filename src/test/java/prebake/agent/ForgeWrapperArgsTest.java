package prebake.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** NeoForge's JVM arguments for a launch that ForgeWrapper (Prism Launcher) started. */
class ForgeWrapperArgsTest {
    /** As in NeoForge 21.1's installer, plus a class path that the launch's own replaces. */
    private static final String VERSION_JSON = """
            {"id": "neoforge-21.1.268", "mainClass": "cpw.mods.bootstraplauncher.BootstrapLauncher",
             "arguments": {"game": ["--fml.neoForgeVersion", "21.1.268"],
              "jvm": ["-Djava.net.preferIPv6Addresses=system", "-DignoreList=client-extra,${version_name}.jar",
                      "-DlibraryDirectory=${library_directory}",
                      "-p", "${library_directory}/a/a.jar${classpath_separator}${library_directory}/b/b.jar",
                      "--add-modules", "ALL-MODULE-PATH", "-cp", "${classpath}",
                      "--add-opens", "java.base/java.lang.invoke=cpw.mods.securejarhandler",
                      {"rules": [], "value": "-Dskipped"}]}}
            """;
    private static final List<String> GAME_ARGS = List.of("--fml.neoForgeVersion", "21.1.268", "--fml.mcVersion", "1.21.1",
            "--launchTarget", "forgeclient");

    @TempDir
    Path dir;

    @AfterEach
    void clearProperties() {
        System.clearProperty(ForgeWrapperArgs.LIBRARY_DIRECTORY);
        System.clearProperty("ignoreList");
    }

    @Test
    void installerArgumentsAsForgeWrapperAppliedThem() throws IOException {
        Path libraries = dir.resolve("libraries");
        installer(libraries.resolve("net/neoforged/neoforge/21.1.268/neoforge-21.1.268-installer.jar"));
        System.setProperty(ForgeWrapperArgs.LIBRARY_DIRECTORY, libraries.toString());
        // ForgeWrapper adds its own jars to the installer's ignoreList.
        System.setProperty("ignoreList", "client-extra,minecraft-1.21.1-client.jar,NewLaunch.jar,ForgeWrapper-");

        List<String> args = ForgeWrapperArgs.of(GAME_ARGS);

        String separator = java.io.File.pathSeparator;
        assertEquals(List.of(
                "-Djava.net.preferIPv6Addresses=system",
                "-DignoreList=client-extra,minecraft-1.21.1-client.jar,NewLaunch.jar,ForgeWrapper-",
                "-DlibraryDirectory=" + libraries,
                "-p", libraries + "/a/a.jar" + separator + libraries + "/b/b.jar",
                "--add-modules", "ALL-MODULE-PATH",
                "--add-opens", "java.base/java.lang.invoke=cpw.mods.securejarhandler"), args);
        assertEquals(libraries + "/a/a.jar" + separator + libraries + "/b/b.jar", ForgeWrapperArgs.modulePath(args));
    }

    @Test
    void placeholdersAsForgeWrapperFillsThem() {
        List<String> args = ForgeWrapperArgs.of(List.of("-DprebakeTestUnset=${version_name}.jar"), arg -> arg.replace("${version_name}", "minecraft-1.21.1-client"));
        assertEquals(List.of("-DprebakeTestUnset=minecraft-1.21.1-client.jar"), args);
    }

    @Test
    void modulePathInEitherForm() {
        assertEquals("x.jar", ForgeWrapperArgs.modulePath(List.of("--module-path=x.jar")));
        assertEquals("y.jar", ForgeWrapperArgs.modulePath(List.of("--add-modules", "ALL-MODULE-PATH", "--module-path", "y.jar")));
        assertEquals("", ForgeWrapperArgs.modulePath(List.of("-cp", "z.jar")));
    }

    @Test
    void noForgeWrapperLaunchWithoutItsProperty() {
        IOException e = assertThrows(IOException.class, () -> ForgeWrapperArgs.of(GAME_ARGS));
        assertEquals(true, e.getMessage().contains("cannot repeat it"), e.getMessage());
    }

    @Test
    void missingInstallerSaysWhereItLooked() {
        System.setProperty(ForgeWrapperArgs.LIBRARY_DIRECTORY, dir.toString());
        IOException e = assertThrows(IOException.class, () -> ForgeWrapperArgs.of(GAME_ARGS));
        assertEquals(true, e.getMessage().contains("neoforge-21.1.268-installer.jar"), e.getMessage());
    }

    private static void installer(Path jar) throws IOException {
        Files.createDirectories(jar.getParent());

        try (OutputStream file = Files.newOutputStream(jar); ZipOutputStream zip = new ZipOutputStream(file)) {
            zip.putNextEntry(new ZipEntry("version.json"));
            zip.write(VERSION_JSON.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }
}
