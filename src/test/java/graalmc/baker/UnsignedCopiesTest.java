package graalmc.baker;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UnsignedCopiesTest {
    @TempDir
    Path temp;

    @Test
    void recognizesSignatureFiles() {
        assertTrue(UnsignedCopies.isSignatureFile("META-INF/MOJANGCS.SF"));
        assertTrue(UnsignedCopies.isSignatureFile("META-INF/MOJANGCS.RSA"));
        assertTrue(UnsignedCopies.isSignatureFile("META-INF/x.ec"));
        assertTrue(UnsignedCopies.isSignatureFile("META-INF/SIG-FOO"));
        assertFalse(UnsignedCopies.isSignatureFile("META-INF/MANIFEST.MF"));
        assertFalse(UnsignedCopies.isSignatureFile("META-INF/services/a.SF"));
        assertFalse(UnsignedCopies.isSignatureFile("a/B.class"));
    }

    @Test
    void copiesEverySignedJarAndOnlySignedOnes() throws IOException {
        Path signedShared = jar("signed-shared.jar", true, "net/minecraft/server/Main.class", "assets/.mcassetsroot");
        // Signed, and shares no package with anything patched: must still be copied, or a package split with
        // another (copied) jar would mix signed and unsigned classes.
        Path signedOther = jar("signed-other.jar", true, "com/other/Thing.class");
        Path unsigned = jar("unsigned.jar", false, "net/minecraft/server/Other.class");

        Map<Path, Path> copies = UnsignedCopies.write(temp.resolve("out"), List.of(signedShared, signedOther, unsigned));

        assertEquals(List.of(signedShared, signedOther), List.copyOf(copies.keySet()));
        assertFalse(UnsignedCopies.isSigned(copies.get(signedOther)));
        Path copy = copies.get(signedShared);
        assertFalse(UnsignedCopies.isSigned(copy));

        try (JarFile jar = new JarFile(copy.toFile())) {
            Manifest manifest = jar.getManifest();
            assertEquals("net.minecraft.server.Main", manifest.getMainAttributes().getValue(Attributes.Name.MAIN_CLASS));
            assertTrue(manifest.getEntries().isEmpty(), "per-entry digests are dropped");
            assertArrayEquals(new byte[] {42}, jar.getInputStream(jar.getEntry("net/minecraft/server/Main.class")).readAllBytes());
            assertTrue(jar.getEntry("assets/.mcassetsroot") != null);
        }
    }

    @Test
    void reportsPackagesSplitBetweenSignedLibrariesAndTheGame() throws IOException {
        Path signedLib = jar("loader.jar", true, "net/fabricmc/api/EnvType.class", "net/fabricmc/loader/Impl.class");
        Path unsignedLib = jar("asm.jar", false, "org/objectweb/asm/ClassReader.class");

        assertEquals(Set.of("net.fabricmc.api (loader.jar)"), UnsignedCopies.splitPackages(List.of(signedLib, unsignedLib),
                List.of("net.fabricmc.api.ModInitializerShim", "org.objectweb.asm.Other", "net.minecraft.Main")));
        assertTrue(UnsignedCopies.splitPackages(List.of(signedLib), List.of("net.minecraft.Main")).isEmpty());
    }

    /** A jar that looks signed: entry digests in the manifest plus signature files (not a valid signature). */
    private Path jar(String name, boolean signed, String... entries) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "net.minecraft.server.Main");

        if (signed) {
            for (String entry : entries) {
                Attributes digest = new Attributes();
                digest.putValue("SHA-256-Digest", "AAAA");
                manifest.getEntries().put(entry, digest);
            }
        }

        Path path = temp.resolve(name);

        try (OutputStream file = Files.newOutputStream(path); JarOutputStream jar = new JarOutputStream(file, manifest)) {
            for (String entry : entries) {
                jar.putNextEntry(new ZipEntry(entry));
                jar.write(42);
                jar.closeEntry();
            }

            if (signed) {
                for (String sig : List.of("META-INF/TEST.SF", "META-INF/TEST.RSA")) {
                    jar.putNextEntry(new ZipEntry(sig));
                    jar.write(1);
                    jar.closeEntry();
                }
            }
        }

        return path;
    }
}
