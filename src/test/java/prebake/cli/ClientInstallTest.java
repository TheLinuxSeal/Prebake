package prebake.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientInstallTest {
    private static final ClientInstall.Os LINUX = new ClientInstall.Os("linux", "amd64", "6.8.0");
    private static final ClientInstall.Os WINDOWS = new ClientInstall.Os("windows", "amd64", "10.0.19045");

    /** Trimmed from Mojang's 26.4 version file and Fabric's profile for it. */
    private static final String VANILLA = """
            {
              "id": "1.0", "type": "release", "mainClass": "net.minecraft.client.main.Main",
              "assetIndex": {"id": "36"},
              "arguments": {
                "game": ["--username", "${auth_player_name}", "--version", "${version_name}", "--gameDir", "${game_directory}",
                         "--assetsDir", "${assets_root}", "--assetIndex", "${assets_index_name}", "--uuid", "${auth_uuid}",
                         "--accessToken", "${auth_access_token}", "--clientId", "${clientid}", "--xuid", "${auth_xuid}",
                         "--versionType", "${version_type}",
                         {"rules": [{"action": "allow", "features": {"is_demo_user": true}}], "value": "--demo"},
                         {"rules": [{"action": "allow", "features": {"has_custom_resolution": true}}],
                          "value": ["--width", "${resolution_width}", "--height", "${resolution_height}"]}],
                "jvm": [{"rules": [{"action": "allow", "os": {"name": "osx"}}], "value": ["-XstartOnFirstThread"]},
                        {"rules": [{"action": "allow", "os": {"arch": "x86"}}], "value": ["-Xss1M"]},
                        "-Djava.library.path=${natives_directory}/java", "-Dminecraft.launcher.brand=${launcher_name}",
                        "-cp", "${classpath}"],
                "default-user-jvm": [{"value": ["-XX:MaxRAMPercentage=25"]},
                        {"rules": [{"action": "allow", "os": {"name": "linux"}},
                                   {"action": "allow", "os": {"name": "windows", "versionRange": {"min": "10.0.17134"}}}],
                         "value": ["-XX:+UseZGC"]},
                        {"rules": [{"action": "allow", "os": {"name": "windows", "versionRange": {"max": "10.0.17134"}}}],
                         "value": ["-XX:+UseG1GC"]}]
              },
              "libraries": [
                {"name": "org.lwjgl:lwjgl:3.4.3", "downloads": {"artifact": {"path": "org/lwjgl/lwjgl/3.4.3/lwjgl-3.4.3.jar"}}},
                {"name": "org.lwjgl:lwjgl:3.4.3:natives-linux", "rules": [{"action": "allow", "os": {"name": "linux"}}],
                 "downloads": {"artifact": {"path": "org/lwjgl/lwjgl/3.4.3/lwjgl-3.4.3-natives-linux.jar"}}},
                {"name": "org.lwjgl:lwjgl:3.4.3:natives-windows", "rules": [{"action": "allow", "os": {"name": "windows"}}],
                 "downloads": {"artifact": {"path": "org/lwjgl/lwjgl/3.4.3/lwjgl-3.4.3-natives-windows.jar"}}},
                {"name": "org.ow2.asm:asm:9.0", "downloads": {"artifact": {"path": "org/ow2/asm/asm/9.0/asm-9.0.jar"}}}
              ]
            }
            """;

    private static final String FABRIC = """
            {
              "id": "fabric-1.0", "inheritsFrom": "1.0", "type": "release",
              "mainClass": "net.fabricmc.loader.impl.launch.knot.KnotClient",
              "arguments": {"game": [], "jvm": ["-DFabricMcEmu= net.minecraft.client.main.Main "]},
              "libraries": [
                {"name": "org.ow2.asm:asm:9.10.1", "url": "https://maven.fabricmc.net/"},
                {"name": "net.fabricmc:fabric-loader:0.20.1", "url": "https://maven.fabricmc.net/"}
              ]
            }
            """;

    @TempDir
    Path dir;

    @Test
    void resolvesAFabricProfileLikeTheLauncher() throws IOException {
        setUp();
        ClientInstall install = ClientInstall.open(dir, null, "Alex", LINUX);

        assertEquals("fabric-1.0", install.versionId(), "the only Fabric version is found");
        assertTrue(install.isFabric());
        assertEquals(dir.resolve("versions/1.0/1.0.jar"), install.clientJar());
        assertEquals(List.of(
                lib("org/ow2/asm/asm/9.10.1/asm-9.10.1.jar"), // the profile's own library wins over the inherited one
                lib("net/fabricmc/fabric-loader/0.20.1/fabric-loader-0.20.1.jar"),
                lib("org/lwjgl/lwjgl/3.4.3/lwjgl-3.4.3.jar"),
                lib("org/lwjgl/lwjgl/3.4.3/lwjgl-3.4.3-natives-linux.jar")), install.libraries());

        Path natives = dir.resolve("versions/fabric-1.0/natives");
        assertEquals(List.of("-Djava.library.path=" + natives + "/java", "-Dminecraft.launcher.brand=prebake",
                "-DFabricMcEmu= net.minecraft.client.main.Main "), install.jvmArgs());
        assertEquals(List.of("-XX:MaxRAMPercentage=25", "-XX:+UseZGC"), install.defaultJavaOpts());
        assertEquals(List.of("--username", "Alex", "--version", "fabric-1.0", "--gameDir", dir.toString(),
                "--assetsDir", dir.resolve("assets").toString(), "--assetIndex", "36",
                "--uuid", ClientInstall.offlineUuid("Alex"), "--accessToken", "0", "--versionType", "release"), install.gameArgs());
        assertEquals(1, install.warnings().size(), "the asset index is missing: " + install.warnings());
    }

    @Test
    void evaluatesRulesForTheCurrentOs() throws IOException {
        setUp();
        Files.createDirectories(dir.resolve("assets/indexes"));
        Files.writeString(dir.resolve("assets/indexes/36.json"), "{}");
        Files.createDirectories(lib("org/lwjgl/lwjgl/3.4.3").getParent());
        Files.writeString(lib("org/lwjgl/lwjgl/3.4.3/lwjgl-3.4.3-natives-windows.jar"), "");

        ClientInstall install = ClientInstall.open(dir, "fabric-1.0", "Alex", WINDOWS);

        assertTrue(install.libraries().contains(lib("org/lwjgl/lwjgl/3.4.3/lwjgl-3.4.3-natives-windows.jar")));
        assertFalse(install.libraries().contains(lib("org/lwjgl/lwjgl/3.4.3/lwjgl-3.4.3-natives-linux.jar")));
        assertEquals(List.of("-XX:MaxRAMPercentage=25", "-XX:+UseZGC"), install.defaultJavaOpts(), "Windows 10 1903 is past 17134");
        assertEquals(List.of(), install.warnings());
    }

    @Test
    void offlineUuidMatchesTheGame() {
        // UUIDUtil.createOfflinePlayerUUID("Notch")
        assertEquals("b50ad385829d3141a2167e7d7539ba7f", ClientInstall.offlineUuid("Notch"));
    }

    @Test
    void reportsWhatIsMissing() throws IOException {
        setUp();
        Files.delete(lib("net/fabricmc/fabric-loader/0.20.1/fabric-loader-0.20.1.jar"));

        IOException e = assertThrows(IOException.class, () -> ClientInstall.open(dir, null, "Alex", LINUX));
        assertTrue(e.getMessage().contains("net.fabricmc:fabric-loader:0.20.1 is missing"), e.getMessage());
        assertThrows(IOException.class, () -> ClientInstall.open(dir, null, "not a name", LINUX));
        assertThrows(IOException.class, () -> ClientInstall.open(dir, "../1.0", "Alex", LINUX));
    }

    private void setUp() throws IOException {
        write("versions/1.0/1.0.json", VANILLA);
        write("versions/1.0/1.0.jar", "");
        write("versions/fabric-1.0/fabric-1.0.json", FABRIC);

        for (String path : List.of("org/lwjgl/lwjgl/3.4.3/lwjgl-3.4.3.jar", "org/lwjgl/lwjgl/3.4.3/lwjgl-3.4.3-natives-linux.jar",
                "org/ow2/asm/asm/9.0/asm-9.0.jar", "org/ow2/asm/asm/9.10.1/asm-9.10.1.jar",
                "net/fabricmc/fabric-loader/0.20.1/fabric-loader-0.20.1.jar")) {
            write("libraries/" + path, "");
        }
    }

    private Path lib(String path) {
        return dir.resolve("libraries").resolve(path);
    }

    private void write(String path, String content) throws IOException {
        Path file = dir.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
