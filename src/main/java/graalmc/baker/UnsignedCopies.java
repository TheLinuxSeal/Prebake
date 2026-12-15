package graalmc.baker;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Unsigned copies of signed jars.
 *
 * <p>The JVM requires every class of a package in one class loader to have the same signers. Knot sidesteps this
 * by defining classes without certificates. On the baked class path, a patched class from the (unsigned) overlay
 * would sit next to signed classes of the same package, and packages split across jars can mix signed and
 * unsigned ones (Fabric API's modules for 1.21.1 are signed and share packages); the JVM rejects both the first
 * time the second half of the package loads. Mojang also signs the server jar.
 *
 * <p>So every signed jar among Knot's code sources is replaced by an unsigned copy, which is what Knot does in
 * effect. Signed jars outside Knot (Fabric Loader and its libraries) stay as they are; {@link #splitPackages}
 * reports any package they share with the rest of the class path.
 */
final class UnsignedCopies {
    static final String DIR = "unsigned";

    private static final Pattern SIGNATURE_FILE = Pattern.compile("META-INF/(?:[^/]+\\.(?:SF|RSA|DSA|EC)|SIG-[^/]+)", Pattern.CASE_INSENSITIVE);

    private UnsignedCopies() {
    }

    /** Writes an unsigned copy of every signed jar among {@code codeSources}, and returns original to copy. */
    static Map<Path, Path> write(Path outDir, List<Path> codeSources) throws IOException {
        Map<Path, Path> copies = new LinkedHashMap<>();
        Path dir = outDir.resolve(DIR);

        for (Path source : codeSources) {
            if (!Files.isRegularFile(source) || !isSigned(source)) continue;

            Files.createDirectories(dir);
            Path copy = dir.resolve(shortHash(source.toString()) + "-" + source.getFileName());
            writeUnsigned(source, copy);
            copies.put(source, copy);
        }

        return copies;
    }

    static Set<String> packagesOf(Collection<String> classNames) {
        Set<String> packages = new TreeSet<>();

        for (String name : classNames) {
            int dot = name.lastIndexOf('.');
            packages.add(dot < 0 ? "" : name.substring(0, dot));
        }

        return packages;
    }

    static boolean isSignatureFile(String entryName) {
        return SIGNATURE_FILE.matcher(entryName).matches();
    }

    static boolean isSigned(Path jar) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();

            while (entries.hasMoreElements()) {
                if (isSignatureFile(entries.nextElement().getName())) return true;
            }
        }

        return false;
    }

    /**
     * Packages that a signed jar among {@code signedCandidates} shares with {@code otherClasses}. The JVM rejects the
     * second half of such a package when it loads, so each one is a likely crash.
     */
    static Set<String> splitPackages(List<Path> signedCandidates, Collection<String> otherClasses) throws IOException {
        Set<String> others = packagesOf(otherClasses);
        Set<String> split = new TreeSet<>();

        for (Path jar : signedCandidates) {
            if (!Files.isRegularFile(jar) || !isSigned(jar)) continue;

            Set<String> packages = packagesOf(ClassUniverse.classNames(jar, Runtime.version().feature()));
            packages.retainAll(others);
            packages.forEach(pkg -> split.add(pkg + " (" + jar.getFileName() + ")"));
        }

        return split;
    }

    /** Copies every entry except signature files; the manifest keeps its main attributes but loses entry digests. */
    static void writeUnsigned(Path source, Path target) throws IOException {
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");

        try (JarFile jar = new JarFile(source.toFile(), false);
             OutputStream file = Files.newOutputStream(temp);
             JarOutputStream out = new JarOutputStream(file)) {
            Manifest manifest = jar.getManifest();

            if (manifest != null) {
                Manifest stripped = new Manifest();
                stripped.getMainAttributes().putAll(manifest.getMainAttributes());

                ZipEntry manifestEntry = new ZipEntry(JarFile.MANIFEST_NAME);
                JarEntry original = jar.getJarEntry(JarFile.MANIFEST_NAME);
                if (original != null) manifestEntry.setLastModifiedTime(original.getLastModifiedTime());

                out.putNextEntry(manifestEntry);
                stripped.write(out);
                out.closeEntry();
            }

            Enumeration<JarEntry> entries = jar.entries();

            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();

                if (name.equalsIgnoreCase(JarFile.MANIFEST_NAME) || isSignatureFile(name)) continue;

                ZipEntry copy = new ZipEntry(name);
                if (entry.getLastModifiedTime() != null) copy.setLastModifiedTime(entry.getLastModifiedTime());
                out.putNextEntry(copy);

                if (!entry.isDirectory()) {
                    try (InputStream in = jar.getInputStream(entry)) {
                        in.transferTo(out);
                    }
                }

                out.closeEntry();
            }
        }

        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static String shortHash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
