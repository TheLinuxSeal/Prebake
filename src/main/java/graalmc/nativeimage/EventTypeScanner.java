package graalmc.nativeimage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Finds Fabric API event listener interfaces on a class path: the type arguments of {@code Event<...>} in generic
 * signatures (fields such as {@code public static final Event<ServerTickEvents.EndTick> END_SERVER_TICK}, methods
 * returning events, maps of events). Signatures are UTF-8 constants in the class file, so this searches the bytes
 * and needs no bytecode library.
 */
final class EventTypeScanner {
    private static final byte[] MARKER = "Lnet/fabricmc/fabric/api/event/Event<".getBytes(StandardCharsets.UTF_8);

    private EventTypeScanner() {
    }

    /** Binary names ({@code a.b.C$D}) of the listener types found. */
    static Set<String> scan(Iterable<Path> classPath) throws IOException {
        Set<String> types = new TreeSet<>();

        for (Path entry : classPath) {
            if (Files.isDirectory(entry)) {
                try (Stream<Path> files = Files.walk(entry)) {
                    for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                        scanClass(Files.readAllBytes(file), types);
                    }
                }
            } else if (Files.isRegularFile(entry)) {
                try (ZipFile zip = new ZipFile(entry.toFile())) {
                    for (ZipEntry e : java.util.Collections.list(zip.entries())) {
                        if (!e.getName().endsWith(".class")) continue;

                        try (InputStream in = zip.getInputStream(e)) {
                            scanClass(in.readAllBytes(), types);
                        }
                    }
                } catch (java.util.zip.ZipException e) {
                    // not a jar
                }
            }
        }

        return types;
    }

    static void scanClass(byte[] bytes, Set<String> out) {
        for (int i = indexOf(bytes, 0); i >= 0; i = indexOf(bytes, i + 1)) {
            String type = typeArgument(bytes, i + MARKER.length);
            if (type != null) out.add(type);
        }
    }

    /** The class of the type signature starting at {@code start} ({@code Lpkg/Name$Inner;} or generic), else null. */
    static String typeArgument(byte[] bytes, int start) {
        int i = start;
        if (i < bytes.length && (bytes[i] == '+' || bytes[i] == '-')) i++; // wildcard bounds
        if (i >= bytes.length || bytes[i] != 'L') return null; // type variable, wildcard or array

        StringBuilder name = new StringBuilder();

        for (i++; i < bytes.length; i++) {
            byte b = bytes[i];
            if (b == ';' || b == '<') break;
            if (b <= ' ' || b == '>') return null;
            name.append(b == '/' ? '.' : (char) b);
        }

        // An inner class of a generic outer is written Outer<...>.Inner; such listener types are not worth handling.
        return name.isEmpty() ? null : name.toString();
    }

    private static int indexOf(byte[] bytes, int from) {
        outer:
        for (int i = from; i <= bytes.length - MARKER.length; i++) {
            for (int j = 0; j < MARKER.length; j++) {
                if (bytes[i + j] != MARKER[j]) continue outer;
            }

            return i;
        }

        return -1;
    }
}
