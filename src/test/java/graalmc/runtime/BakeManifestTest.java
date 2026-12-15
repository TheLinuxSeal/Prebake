package graalmc.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BakeManifestTest {
    @TempDir
    Path temp;

    @Test
    void roundTripsAndIsReproducible() throws IOException {
        BakeManifest manifest = new BakeManifest(true, "server", new TreeMap<>(Map.of(
                "minecraft", "26.4",
                "fabric-api", "0.140.0+26.4",
                "weird", "1.0 with spaces=and:colons")));

        manifest.write(temp);
        String first = Files.readString(temp.resolve(BakeManifest.FILE_NAME));
        manifest.write(temp);

        assertEquals(first, Files.readString(temp.resolve(BakeManifest.FILE_NAME)), "no timestamps or hash order");
        assertEquals(manifest, BakeManifest.read(temp));
    }

    @Test
    void reportsAddedRemovedAndChangedMods() {
        BakeManifest manifest = new BakeManifest(true, "server", new TreeMap<>(Map.of("a", "1", "b", "1", "c", "1")));

        assertTrue(manifest.diffMods(Map.of("a", "1", "b", "1", "c", "1")).isEmpty());
        assertEquals(List.of("removed: a 1", "changed: b 1 -> 2", "added: d 1"),
                manifest.diffMods(Map.of("b", "2", "c", "1", "d", "1")));
    }

    @Test
    void rejectsUnknownFormat() throws IOException {
        Files.writeString(temp.resolve(BakeManifest.FILE_NAME), "format=999\ncomplete=true\nside=server\n");
        assertThrows(IOException.class, () -> BakeManifest.read(temp));
    }

    @Test
    void incompleteFlagSurvives() throws IOException {
        new BakeManifest(false, "server", new TreeMap<>()).write(temp);
        assertFalse(BakeManifest.read(temp).complete());
    }
}
