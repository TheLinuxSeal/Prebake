package prebake.neoforge;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Knows which classes are for the client, when baking a server. Mods have the same jar for both, so on a server many of
 * their classes use something that is not there, and that is normal.
 *
 * <p>Names and annotations do not tell: servers load some classes that are called or marked as the client's.
 */
final class ClientCode {
    /** The packages that only the client has. The server has no class in them, from Minecraft 1.21.1 to 26.4. */
    private static final List<String> PACKAGES = List.of("net/minecraft/client/", "net/minecraft/realms/", "com/mojang/blaze3d/",
            "com/mojang/realmsclient/", "com/mojang/renderpearl/");

    /**
     * @param supertypes what the class extends and implements
     * @param targets    the classes it is for, if it is a mixin
     * @param uses       whether it mentions a class that only the client has
     */
    private record Known(List<String> supertypes, List<String> targets, boolean uses) {
    }

    private final boolean server;
    private final Map<String, Known> types = new ConcurrentHashMap<>();

    /** @param server false for a client, where this says no to everything */
    ClientCode(boolean server) {
        this.server = server;
    }

    /** Notes a class. Can be called from several threads. */
    void add(String className, byte[] classFile, ClassReader reader) {
        if (!server) return;
        List<String> supertypes = Stream.concat(Stream.ofNullable(reader.getSuperName()), Arrays.stream(reader.getInterfaces()))
                .filter(name -> !name.startsWith("java/")).map(name -> name.replace('/', '.')).toList();
        String constants = new String(classFile, 0, reader.header, StandardCharsets.ISO_8859_1);
        types.put(className, new Known(supertypes, mixinTargets(reader), PACKAGES.stream().anyMatch(constants::contains)));
    }

    /** Whether a server can never load the class: only the client has it, or something it extends, or what the mixin is for. */
    boolean isClientOnly(String className) {
        return server && isClientOnly(className, new HashSet<>());
    }

    /** @param asking the classes that led to this one: a damaged mod could have a circle */
    private boolean isClientOnly(String className, Set<String> asking) {
        String path = className.replace('.', '/');
        if (PACKAGES.stream().anyMatch(path::startsWith)) return true;
        Known type = types.get(className);
        if (type == null || !asking.add(className)) return false;
        boolean clientOnly = type.supertypes.stream().anyMatch(name -> isClientOnly(name, asking))
                || !type.targets.isEmpty() && type.targets.stream().allMatch(name -> isClientOnly(name, asking));
        asking.remove(className);
        return clientOnly;
    }

    /** Whether the class mentions classes that only the client has. A server may still load it, and not run that part. */
    boolean usesClient(String className) {
        Known type = types.get(className);
        return type != null && type.uses;
    }

    private static List<String> mixinTargets(ClassReader reader) {
        List<String> targets = new ArrayList<>();

        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                if (!descriptor.equals("Lorg/spongepowered/asm/mixin/Mixin;")) return null;

                return new AnnotationVisitor(Opcodes.ASM9) {
                    @Override
                    public AnnotationVisitor visitArray(String name) {
                        if (!Set.of("value", "targets").contains(name)) return null;

                        return new AnnotationVisitor(Opcodes.ASM9) {
                            @Override
                            public void visit(String unnamed, Object target) {
                                targets.add(target instanceof Type type ? type.getClassName() : target.toString().replace('/', '.'));
                            }
                        };
                    }
                };
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

        return targets;
    }
}
