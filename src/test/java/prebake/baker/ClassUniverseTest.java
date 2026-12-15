package prebake.baker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClassUniverseTest {
    @TempDir
    Path temp;

    @Test
    void classNameOfMapsOnlyLoadableClasses() {
        assertEquals("a.b.C", ClassUniverse.classNameOf("a/b/C.class", 25));
        assertEquals("a.b.C$Inner", ClassUniverse.classNameOf("a/b/C$Inner.class", 25));
        assertEquals("Top", ClassUniverse.classNameOf("Top.class", 25));
        assertEquals("a.b.package-info", ClassUniverse.classNameOf("a/b/package-info.class", 25));

        assertNull(ClassUniverse.classNameOf("a/b/c.txt", 25));
        assertNull(ClassUniverse.classNameOf("module-info.class", 25));
        assertNull(ClassUniverse.classNameOf("META-INF/versions/21/module-info.class", 25));
        assertNull(ClassUniverse.classNameOf("META-INF/Foo.class", 25));
    }

    @Test
    void multiReleaseEntriesCountUpToTheRunningVersion() {
        assertEquals("a.C", ClassUniverse.classNameOf("META-INF/versions/21/a/C.class", 25));
        assertEquals("a.C", ClassUniverse.classNameOf("META-INF/versions/25/a/C.class", 25));
        assertNull(ClassUniverse.classNameOf("META-INF/versions/26/a/C.class", 25));
        assertNull(ClassUniverse.classNameOf("META-INF/versions/x/a/C.class", 25));
    }

    @Test
    void firstSourceWinsAndDuplicatesAreRecorded() throws IOException {
        Path first = jar("first.jar", "a/Shared.class", "a/OnlyFirst.class", "assets/x.png");
        Path second = jar("second.jar", "a/Shared.class", "b/OnlySecond.class");
        Path dir = temp.resolve("classes");
        Files.createDirectories(dir.resolve("c"));
        Files.write(dir.resolve("c/InDir.class"), new byte[] {1});
        Files.write(dir.resolve("readme.txt"), new byte[] {1});

        ClassUniverse universe = ClassUniverse.scan(List.of(first, second, dir, temp.resolve("missing.jar")), 25);

        assertEquals(List.of("a.OnlyFirst", "a.Shared", "b.OnlySecond", "c.InDir"), List.copyOf(universe.classes().keySet()));
        assertEquals(first, universe.classes().get("a.Shared"));
        assertEquals(List.of(first, second), universe.duplicates().get("a.Shared"));
        assertEquals(1, universe.duplicates().size());
        assertTrue(universe.contains("c.InDir"));
        assertFalse(universe.contains("assets.x"));
    }

    private Path jar(String name, String... entries) throws IOException {
        Path path = temp.resolve(name);

        try (OutputStream file = Files.newOutputStream(path); ZipOutputStream zip = new ZipOutputStream(file)) {
            for (String entry : entries) {
                zip.putNextEntry(new ZipEntry(entry));
                zip.write(new byte[] {0});
                zip.closeEntry();
            }
        }

        return path;
    }
}
