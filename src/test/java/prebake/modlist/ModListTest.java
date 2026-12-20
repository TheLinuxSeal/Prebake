package prebake.modlist;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import prebake.modlist.ModList.Entry;
import prebake.modlist.ModList.Mod;

class ModListTest {
    @TempDir
    Path dir;

    @Test
    void isReadBackAsWritten() throws IOException {
        Path mods = Files.createDirectory(dir.resolve("mods"));
        Files.writeString(mods.resolve("a \"b\" \\ é.jar"), "x");
        ModList.Builder builder = new ModList.Builder(dir);
        builder.add(new Entry("one", builder.path(mods.resolve("a.jar")), "mods/a.jar", List.of(new Mod("a", "1.0"), new Mod("b", "2")),
                Map.of("start", List.of("a.A", "a.B")), true));
        builder.add(new Entry("two", "mods/a.jar!/in/b.jar!/c.jar", "copies/c.jar", List.of(), Map.of(), false));
        builder.add(new Entry("two", "mods/a.jar", "other.jar", List.of(), Map.of(), true)); // loaded by the first
        ModList list = builder.build(mods);
        list.write(dir.resolve("list.json"));

        assertEquals(list, ModList.read(dir.resolve("list.json")));
        assertEquals(2, list.entries().size());
        assertEquals("mods/a.jar", list.entries().get(1).outermost());
        assertEquals("mods/a.jar!/in/b.jar", list.entries().get(1).outer());
        assertNull(list.entries().get(0).outer());
    }

    @Test
    void isOnlyForTheSameModsFolder() throws IOException {
        Path mods = Files.createDirectory(dir.resolve("mods")), jar = Files.writeString(mods.resolve("a.jar"), "x");
        Files.setLastModifiedTime(jar, FileTime.fromMillis(1_000_000));
        ModList list = new ModList.Builder(dir).build(mods);
        assertTrue(list.isCurrent(mods));

        Files.setLastModifiedTime(jar, FileTime.fromMillis(2_000_000));
        assertFalse(list.isCurrent(mods));
        Files.setLastModifiedTime(jar, FileTime.fromMillis(1_000_000));
        assertTrue(list.isCurrent(mods));

        Files.writeString(mods.resolve("b.jar"), "y");
        assertFalse(list.isCurrent(mods));
    }

    @Test
    void filesOutsideTheGameDirectoryKeepTheirPath() {
        assertEquals("mods/a.jar", ModList.path(dir, dir.resolve("mods/a.jar")));
        assertEquals(dir.resolve("b.jar").toAbsolutePath().toString().replace('\\', '/'), ModList.path(dir.resolve("game"), dir.resolve("b.jar")));
    }

    @Test
    void refusesAnotherFormat() throws IOException {
        assertThrows(IOException.class, () -> ModList.read(Files.writeString(dir.resolve("list.json"), "{\"format\": 2}")));
        assertThrows(IOException.class, () -> ModList.read(Files.writeString(dir.resolve("list.json"), "{\"format\": 1, \"folder\": [{}]}")));
    }
}
