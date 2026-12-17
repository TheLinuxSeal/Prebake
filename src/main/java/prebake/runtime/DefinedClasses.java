package prebake.runtime;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Classes that mods generate and define from bytes while the game runs, for native executables, which cannot define
 * classes at run time.
 *
 * <p>Sodium, for example, generates a vertex serializer class for each pair of vertex formats it converts between,
 * and defines it with {@link MethodHandles.Lookup#defineClass}. A training run ({@code PREBAKE_TRACE=1}) records
 * those classes ({@code prebake.agent.TrainingClassRecorder}); {@code prebake native} compiles them into the
 * executable with an index of their SHA-256 hashes; and in the executable, {@code Lookup.defineClass} hands out the
 * compiled class when the bytes are the ones recorded.
 */
public final class DefinedClasses {
    /** The index resource in the image: one line per class, {@code <binary name> <sha-256 of its bytes>}. */
    public static final String INDEX = "META-INF/prebake/defined-classes.txt";

    private static volatile Map<String, String> index;

    private DefinedClasses() {
    }

    /** {@link MethodHandles.Lookup#defineClass} in a native executable. */
    public static Class<?> define(MethodHandles.Lookup lookup, byte[] bytes) throws IllegalAccessException {
        if ((lookup.lookupModes() & MethodHandles.Lookup.PACKAGE) == 0) {
            throw new IllegalAccessException("Lookup does not have PACKAGE access: " + lookup);
        }

        String name;

        try {
            name = binaryName(bytes);
        } catch (IOException e) {
            throw new ClassFormatError("cannot read the name of the class to define: " + e.getMessage());
        }

        String expected = index().get(name);
        String actual = sha256(bytes);

        if (!actual.equals(expected)) {
            throw new LinkageError("Prebake: " + lookup.lookupClass().getName() + " defines the class " + name
                    + " at run time, which this native executable " + (expected == null
                    ? "did not see in its training runs"
                    : "saw with other contents in its training runs")
                    + ", and native executables cannot define new classes. Do another training run of the baked game"
                    + " (PREBAKE_TRACE=1) that gets this far, then build the executable again with prebake native.");
        }

        try {
            return Class.forName(name, false, lookup.lookupClass().getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new LinkageError("Prebake: " + name + " is in the defined-class index but not in this executable", e);
        }
    }

    private static Map<String, String> index() {
        Map<String, String> loaded = index;
        if (loaded != null) return loaded;

        try (InputStream in = DefinedClasses.class.getClassLoader().getResourceAsStream(INDEX)) {
            loaded = in == null ? Map.of() : readIndex(in);
        } catch (IOException e) {
            loaded = Map.of();
        }

        return index = loaded;
    }

    static Map<String, String> readIndex(InputStream in) throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));

        for (String line; (line = reader.readLine()) != null; ) {
            line = line.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;

            int space = line.indexOf(' ');
            if (space > 0) entries.put(line.substring(0, space), line.substring(space + 1).strip());
        }

        return entries;
    }

    /** One index line. */
    public static String indexLine(String binaryName, byte[] bytes) {
        return binaryName + " " + sha256(bytes);
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The binary name ({@code a.b.C$D}) of the class in a class file. */
    public static String binaryName(byte[] bytes) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readInt() != 0xCAFEBABE) throw new IOException("not a class file");
        in.readUnsignedShort(); // minor version
        in.readUnsignedShort(); // major version

        int count = in.readUnsignedShort();
        String[] utf8 = new String[count];
        int[] classNames = new int[count];

        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();

            switch (tag) {
                case 1 -> utf8[i] = in.readUTF(); // Utf8, in the class file's modified UTF-8
                case 7 -> classNames[i] = in.readUnsignedShort(); // Class
                case 8, 16, 19, 20 -> in.skipNBytes(2); // String, MethodType, Module, Package
                case 15 -> in.skipNBytes(3); // MethodHandle
                case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4); // Integer, Float, refs, NameAndType, (Invoke)Dynamic
                case 5, 6 -> { // Long, Double: two slots
                    in.skipNBytes(8);
                    i++;
                }
                default -> throw new IOException("unknown constant pool tag " + tag + " at entry " + i);
            }
        }

        in.readUnsignedShort(); // access flags
        int thisClass = in.readUnsignedShort();
        String name = thisClass > 0 && thisClass < count ? utf8[classNames[thisClass]] : null;
        if (name == null) throw new IOException("no this_class entry");
        return name.replace('/', '.');
    }
}
