package prebake.cli;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a class file links to, read from its constant pool and member descriptors: the classes it names (as classes,
 * in descriptors of the members it declares or uses, in method types) and, separately, the types of its own fields.
 * Internal names ({@code a/b/C}), without arrays or primitives.
 *
 * @param name the class's internal name
 * @param supertypes its superclass (none for {@code java/lang/Object}) and interfaces
 * @param fieldTypes the classes that its own fields have as types
 * @param references every class it names, its own name, supertypes and field types included
 */
record ClassLinks(String name, String[] supertypes, String[] fieldTypes, String[] references) {
    private static final Pattern OBJECT_TYPE = Pattern.compile("L([^;<>]+);");

    /**
     * @param intern shares equal names between classes (a class path has a few hundred thousand of them)
     */
    static ClassLinks read(byte[] bytes, UnaryOperator<String> intern) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readInt() != 0xCAFEBABE) throw new IOException("not a class file");
        in.readUnsignedShort(); // minor
        in.readUnsignedShort(); // major
        int count = in.readUnsignedShort();
        String[] utf8 = new String[count];
        int[] classNameAt = new int[count]; // for class constants: the index of their name
        List<Integer> descriptors = new ArrayList<>(); // utf8 indexes of NameAndType and MethodType descriptors

        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();

            switch (tag) {
                case 1 -> utf8[i] = in.readUTF();
                case 7 -> classNameAt[i] = in.readUnsignedShort();
                case 12 -> {
                    in.readUnsignedShort();
                    descriptors.add(in.readUnsignedShort());
                }
                case 16 -> descriptors.add(in.readUnsignedShort());
                case 8, 19, 20 -> in.readUnsignedShort();
                case 15 -> {
                    in.readUnsignedByte();
                    in.readUnsignedShort();
                }
                case 3, 4, 9, 10, 11, 17, 18 -> in.readInt();
                case 5, 6 -> {
                    in.readLong();
                    i++; // takes two slots
                }
                default -> throw new IOException("unknown constant pool tag " + tag);
            }
        }

        in.readUnsignedShort(); // access
        String name = utf8[classNameAt[in.readUnsignedShort()]];
        if (name == null) throw new IOException("this_class is not a class constant");
        Set<String> references = new LinkedHashSet<>();
        for (int index : classNameAt) if (index != 0) addClass(utf8[index], references, intern);
        for (int index : descriptors) addTypes(utf8[index], references, intern);

        List<String> supertypes = new ArrayList<>();
        int superClass = in.readUnsignedShort();
        if (superClass != 0) supertypes.add(intern.apply(utf8[classNameAt[superClass]]));
        int interfaces = in.readUnsignedShort();
        for (int i = 0; i < interfaces; i++) supertypes.add(intern.apply(utf8[classNameAt[in.readUnsignedShort()]]));

        Set<String> fieldTypes = new LinkedHashSet<>();
        int fields = in.readUnsignedShort();
        for (int i = 0; i < fields; i++) addTypes(member(in, utf8), fieldTypes, intern);
        int methods = in.readUnsignedShort();
        for (int i = 0; i < methods; i++) addTypes(member(in, utf8), references, intern);
        references.addAll(fieldTypes);

        return new ClassLinks(intern.apply(name), supertypes.toArray(String[]::new), fieldTypes.toArray(String[]::new),
                references.toArray(String[]::new));
    }

    /** Reads a field or method and returns its descriptor. */
    private static String member(DataInputStream in, String[] utf8) throws IOException {
        in.readUnsignedShort(); // access
        in.readUnsignedShort(); // name
        String descriptor = utf8[in.readUnsignedShort()];
        int attributes = in.readUnsignedShort();

        for (int i = 0; i < attributes; i++) {
            in.readUnsignedShort();
            in.skipNBytes(Integer.toUnsignedLong(in.readInt()));
        }

        return descriptor;
    }

    private static void addClass(String name, Set<String> into, UnaryOperator<String> intern) {
        if (name == null) return;
        if (name.startsWith("[")) addTypes(name, into, intern);
        else into.add(intern.apply(name));
    }

    private static void addTypes(String descriptor, Set<String> into, UnaryOperator<String> intern) {
        if (descriptor == null) return;
        Matcher matcher = OBJECT_TYPE.matcher(descriptor);
        while (matcher.find()) into.add(intern.apply(matcher.group(1)));
    }
}
