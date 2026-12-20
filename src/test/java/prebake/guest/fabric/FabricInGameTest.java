package prebake.guest.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Starts a mod with the original Fabric Loader. It keeps itself in static fields, so each test has its own copy of it. */
class FabricInGameTest {
    @TempDir
    Path dir;
    private URLClassLoader game;

    @BeforeEach
    void createGame() throws IOException {
        List<URL> urls = new ArrayList<>();
        for (String path : System.getProperty("java.class.path").split(File.pathSeparator)) urls.add(Path.of(path).toUri().toURL());

        game = new URLClassLoader(urls.toArray(URL[]::new), getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.startsWith("net.fabricmc.") && !name.startsWith("prebake.guest.")) return super.loadClass(name, resolve);

                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : findClass(name);
                }
            }
        };
    }

    @AfterEach
    void close() throws IOException {
        game.close();
        System.clearProperty("fabric.mappingPath");
    }

    @Test
    void startsModsAndAnswersThem() throws Exception {
        Class<?> loader = load("\"minecraft\": \"1.21.1\", \"other-mod\": \">=2\", \"fabricloader\": \">=0.16\"");
        Class<?> mod = game.loadClass(TestMod.class.getName());
        Object calls = mod.getField("CALLS").get(null);
        assertEquals(List.of(), calls);
        loader.getMethod("beforeGame").invoke(null);
        assertEquals(List.of("preLaunch"), calls);
        loader.getMethod("start", Object.class).invoke(null, "the game");
        assertEquals(List.of("preLaunch", "main the game", "client"), calls);

        assertEquals(List.of("other_mod true", "other-mod true", "nothing false", "mods [minecraft, other_mod, test-mod]", "version 2.5 by Someone", "icon icon.png", "folder game",
                "environment CLIENT", "class net.minecraft.Thing"), mod.getMethod("answers").invoke(null));
    }

    @Test
    void saysWhatAModNeeds() {
        Throwable error = assertThrows(InvocationTargetException.class, () -> load("\"other-mod\": \">=3\"")).getCause();
        assertInstanceOf(RuntimeException.class, error);
        assertTrue(error.toString().contains("other-mod") || String.valueOf(error.getCause()).contains("other-mod"), error.toString());
    }

    private Class<?> load(String depends) throws Exception {
        Path names = Files.writeString(dir.resolve("names.tiny"), "v1\tofficial\tintermediary\tmojang\nCLASS\ta\tnet/minecraft/class_1\tnet/minecraft/Thing\n");
        Path jar = dir.resolve("test-mod.jar"), root = Files.createDirectories(dir.resolve("other")), folder = Files.createDirectories(dir.resolve("game"));

        try (OutputStream out = Files.newOutputStream(jar); ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("fabric.mod.json"));
            zip.write("""
                    {"schemaVersion": 1, "id": "test-mod", "version": "1.0.0", "depends": {%s},
                     "entrypoints": {"preLaunch": ["%2$s"], "main": ["%2$s"], "client": ["%2$s"]}}""".formatted(depends, TestMod.class.getName()).getBytes());
            zip.closeEntry();
        }

        List<Object[]> others = List.of(new Object[] {"minecraft", List.of(), "1.21.1", "Minecraft", "", null, null, root},
                new Object[] {"other_mod", List.of("other-mod"), "2.5", "Other", "", "Someone", "icon.png", root});
        Class<?> loader = game.loadClass(FabricInGame.class.getName());
        loader.getMethod("load", ClassLoader.class, boolean.class, String.class, Path.class, List.class, List.class, Path.class)
                .invoke(null, game, true, "1.21.1", folder, others, List.of(jar), names);
        return loader;
    }
}
