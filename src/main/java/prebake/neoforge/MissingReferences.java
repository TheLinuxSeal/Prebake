package prebake.neoforge;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Finds classes, methods and fields that a mod's code uses but that do not exist: typically a library in a version, or
 * in a loader's build, that the mod was not made for. The game only notices when that code runs.
 *
 * <p>References come from the constant pools, so they are exact, but nothing says whether the code ever runs. Mods
 * also carry code for mods that are not installed. The caller therefore only asks about a missing class if it knows
 * where it should be ({@link #find}).
 */
final class MissingReferences {
    /** A missing class ({@code member} null), or a missing method or field of a class that is there. */
    record Missing(String className, String member) implements Comparable<Missing> {
        boolean isMethod() {
            return member != null && member.indexOf('(') >= 0;
        }

        /** {@code name(Parameter, Types)} of a method, or the name of a field. */
        String memberName() {
            if (!isMethod()) return member.substring(0, member.indexOf(':'));
            int parameters = member.indexOf('(');
            return member.substring(0, parameters).replace("<init>", "new") + parameters(member.substring(parameters));
        }

        /** {@code (Type, int)} for {@code (Lsome/Type;I)V}. */
        static String parameters(String descriptor) {
            return Arrays.stream(Type.getArgumentTypes(descriptor))
                    .map(Type::getClassName)
                    .map(type -> type.substring(type.lastIndexOf('.') + 1).replace('$', '.'))
                    .collect(Collectors.joining(", ", "(", ")"));
        }

        @Override
        public int compareTo(Missing other) {
            int order = className.compareTo(other.className);
            return order != 0 ? order : String.valueOf(member).compareTo(String.valueOf(other.member));
        }
    }

    private record Members(Set<String> declared, List<String> supertypes) {
    }

    private enum Lookup { FOUND, MISSING, UNKNOWN }

    /** Stands for the supertypes of a class whose members are not known: there is no such class. */
    private static final String UNKNOWN = "?";
    /** Stands for a class that does not exist. */
    private static final Members NONE = new Members(Set.of(), List.of());
    /** How many class files can wait for {@link #addLater}, which bounds the memory they take. */
    private static final int WAITING = 1000;

    /** What each group (module) of classes refers to, and from which classes. */
    private final Map<String, Map<Missing, SortedSet<String>>> references = new TreeMap<>();
    private final Map<String, String> names = new ConcurrentHashMap<>(); // the same few names occur in every class
    private final Semaphore waiting = new Semaphore(WAITING);
    private final ClientCode clientCode;

    /** @param clientCode is told about every class, too */
    MissingReferences(ClientCode clientCode) {
        this.clientCode = clientCode;
    }

    /** As {@link #add}, on another thread. {@link #find} waits for it. */
    void addLater(String group, String className, byte[] classFile) {
        waiting.acquireUninterruptibly();

        CompletableFuture.runAsync(() -> {
            try {
                add(group, className, classFile);
            } finally {
                waiting.release();
            }
        });
    }

    /**
     * Notes everything {@code classFile} refers to outside the JDK. Except for a class with Fabric's names for
     * Minecraft's classes: that is the Fabric half of a jar for both loaders, which NeoForge never uses.
     */
    void add(String group, String className, byte[] classFile) {
        ClassReader reader;

        try {
            reader = new ClassReader(classFile);
        } catch (RuntimeException e) {
            return; // damaged, or a newer class file version than ASM knows
        }

        clientCode.add(className, classFile, reader);
        Set<Missing> found = new HashSet<>();
        char[] buffer = new char[reader.getMaxStringLength()];

        for (int i = 1; i < reader.getItemCount(); i++) {
            int offset = reader.getItem(i);
            if (offset == 0) continue; // the second half of a long or double

            Missing reference = switch (reader.readByte(offset - 1)) {
                case 7 -> new Missing(elementClass(reader.readUTF8(offset, buffer)), null);
                case 9, 10, 11 -> { // field, method, interface method: class, then name and type
                    int nameAndType = reader.getItem(reader.readUnsignedShort(offset + 2));
                    String owner = reader.readClass(offset, buffer);
                    String name = reader.readUTF8(nameAndType, buffer);
                    String type = reader.readUTF8(nameAndType + 2, buffer);
                    if (owner.startsWith("[")) yield new Missing(null, null); // clone() of an array
                    yield new Missing(elementClass(owner), name(type.startsWith("(") ? name + type : name + ":" + type));
                }
                default -> new Missing(null, null);
            };

            String target = reference.className;
            if (target == null || target.startsWith("java.") || reference.member == null && target.equals(className)) continue;
            if (target.startsWith("net.minecraft.class_")) return;
            found.add(reference);
        }

        synchronized (references) {
            Map<Missing, SortedSet<String>> of = references.computeIfAbsent(group, g -> new HashMap<>());
            for (Missing reference : found) of.computeIfAbsent(reference, r -> new TreeSet<>()).add(className);
        }
    }

    /** The class of an internal name or array descriptor, as {@code a.b.C}, or null for an array of primitives. */
    private String elementClass(String internalName) {
        if (internalName.startsWith("[")) {
            String element = internalName.substring(internalName.lastIndexOf('[') + 1);
            if (!element.startsWith("L")) return null;
            internalName = element.substring(1, element.length() - 1);
        }

        return name(internalName.replace('/', '.'));
    }

    private String name(String name) {
        return names.computeIfAbsent(name, n -> n);
    }

    /**
     * What is missing, for each group, with the classes that use it.
     *
     * @param bytes the class files of any class the game can load, which count together: the class has what is in one of
     *              them. Null if there is no such class, empty if there is, but nothing more is known. Called from
     *              several threads, as is {@code known}.
     * @param known whether the class belongs to something that is installed, so that it, and what is used of it, should
     *              be there
     */
    SortedMap<String, SortedMap<Missing, SortedSet<String>>> find(Function<String, List<byte[]>> bytes, Predicate<String> known) {
        waiting.acquireUninterruptibly(WAITING);
        waiting.release(WAITING);
        Map<String, Members> classes = new ConcurrentHashMap<>();
        Set<Missing> all = new HashSet<>();
        references.values().forEach(references -> all.addAll(references.keySet()));
        Set<Missing> missing = all.parallelStream().filter(reference -> isMissing(reference, classes, bytes, known)).collect(Collectors.toSet());
        SortedMap<String, SortedMap<Missing, SortedSet<String>>> result = new TreeMap<>();

        references.forEach((group, references) -> references.forEach((reference, users) -> {
            if (!missing.contains(reference)) return;
            users.removeIf(user -> isDataGenerator(user, classes, bytes) || user.equals(reference.className) && isMixin(user, bytes));
            if (!users.isEmpty()) result.computeIfAbsent(group, g -> new TreeMap<>()).put(reference, users);
        }));

        return result;
    }

    /** Mods make their recipe and tag files with such classes, which only run in the developer's copy of the game. */
    private static boolean isDataGenerator(String className, Map<String, Members> classes, Function<String, List<byte[]>> bytes) {
        Deque<String> pending = new ArrayDeque<>(List.of(className));
        Set<String> seen = new HashSet<>();

        while (!pending.isEmpty()) {
            String name = pending.pop();
            if (name.startsWith("net.minecraft.data.")) return true;
            if (!seen.add(name) || name.startsWith("java.")) continue;
            Members members = members(name, classes, bytes);
            if (members != null) pending.addAll(members.supertypes);
        }

        return false;
    }

    /** What a mixin uses of itself can also be in its target, which Mixin checks. */
    private static boolean isMixin(String className, Function<String, List<byte[]>> bytes) {
        List<byte[]> classFiles = bytes.apply(className);
        boolean[] mixin = new boolean[1];

        for (byte[] classFile : classFiles == null ? List.<byte[]>of() : classFiles) {
            new ClassReader(classFile).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                    mixin[0] |= descriptor.equals("Lorg/spongepowered/asm/mixin/Mixin;");
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }

        return mixin[0];
    }

    private static boolean isMissing(Missing reference, Map<String, Members> classes, Function<String, List<byte[]>> bytes, Predicate<String> known) {
        if (!known.test(reference.className)) return false;
        if (members(reference.className, classes, bytes) == null) return reference.member == null;
        return reference.member != null && lookUp(reference, classes, bytes) == Lookup.MISSING;
    }

    /** Looks for the member in the class and everything above it, as the JVM does. */
    private static Lookup lookUp(Missing reference, Map<String, Members> classes, Function<String, List<byte[]>> bytes) {
        Deque<String> pending = new ArrayDeque<>(List.of(reference.className));
        Set<String> seen = new HashSet<>();
        boolean complete = true;

        while (!pending.isEmpty()) {
            String name = pending.pop();
            if (!seen.add(name)) continue;
            Members members = members(name, classes, bytes);

            if (members == null) {
                complete = false;
            } else if (members.declared.contains(reference.member)) {
                return Lookup.FOUND;
            } else {
                members.supertypes.forEach(pending::add);
            }
        }

        return complete ? Lookup.MISSING : Lookup.UNKNOWN;
    }

    /** Null if there is no such class. */
    private static Members members(String className, Map<String, Members> classes, Function<String, List<byte[]>> bytes) {
        Members known = classes.get(className);
        if (known != null) return known == NONE ? null : known;
        List<byte[]> classFiles = bytes.apply(className);
        Members members = null;

        if (classFiles != null) {
            members = new Members(new HashSet<>(), new ArrayList<>());

            try {
                if (classFiles.isEmpty()) members.supertypes.add(UNKNOWN);
                for (byte[] classFile : classFiles) read(classFile, members);
            } catch (RuntimeException e) {
                members.supertypes.add(UNKNOWN); // as in add
            }
        }

        classes.put(className, members == null ? NONE : members);
        return members;
    }

    private static void read(byte[] classFile, Members members) {
        Set<String> declared = members.declared;
        ClassReader reader = new ClassReader(classFile);
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                declared.add(name + ":" + descriptor);
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                declared.add(name + descriptor);
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

        Stream.concat(Stream.ofNullable(reader.getSuperName()), Arrays.stream(reader.getInterfaces()))
                .map(name -> name.replace('/', '.'))
                .forEach(members.supertypes::add);
    }
}
