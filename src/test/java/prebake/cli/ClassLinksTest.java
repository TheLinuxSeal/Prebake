package prebake.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

class ClassLinksTest {
    private static final String UPDATER = "java/util/concurrent/atomic/AtomicReferenceFieldUpdater";

    @TempDir
    Path temp;

    @Test
    void readsSupertypesFieldTypesAndReferences() throws IOException {
        ClassLinks links = ClassLinks.read(new Builder("a/Holder").extending("a/Base", "a/Marker")
                .field("[Lmissing/Lib;").field("I").field("Ljava/lang/String;")
                .calls("c/Helper", "run", "(Ld/Arg;)[Le/Result;").ldc(Long.MAX_VALUE).ldc(1.5).build(), UnaryOperator.identity());

        assertEquals("a/Holder", links.name());
        assertEquals(List.of("a/Base", "a/Marker"), List.of(links.supertypes()));
        assertEquals(List.of("missing/Lib", "java/lang/String"), List.of(links.fieldTypes()));
        Set<String> references = Set.of(links.references());
        for (String name : List.of("a/Holder", "a/Base", "a/Marker", "missing/Lib", "java/lang/String", "c/Helper", "d/Arg", "e/Result")) {
            assertTrue(references.contains(name), name + " in " + references);
        }
    }

    @Test
    void leavesOutFieldLookupsOnMissingTypesAndTheirUsers() throws IOException {
        Path jar = jar(
                // Uses a field updater on itself, and a field of its has a missing type: native-image fails on it.
                new Builder("a/Holder").field("Lmissing/Scheduler;").calls(UPDATER, "newUpdater", "()V"),
                // ...and so on whatever uses it, directly or not.
                new Builder("a/User").calls("a/Holder", "make", "()V"),
                new Builder("b/Caller").calls("a/User", "go", "()V"),
                // A field whose type cannot load (its superclass is missing) counts as missing too.
                new Builder("a/Sub").extending("missing/Base"),
                new Builder("a/Offsets").field("La/Sub;").calls("sun/misc/Unsafe", "objectFieldOffset", "()J"),
                // Missing types alone are fine: native-image compiles that code to fail at run time, as the JVM would.
                new Builder("a/Compat").field("Lmissing/Scheduler;").calls("missing/Api", "call", "()V"),
                new Builder("a/Main").calls("a/Compat", "init", "()V"),
                // Field updaters on complete classes are fine.
                new Builder("a/Counter").field("Ljava/lang/Object;").calls(UPDATER, "newUpdater", "()V"));

        NativeCommand.ClassPathScan scan = NativeCommand.ClassPathScan.of(jar.toString());

        assertEquals(Set.of("a/Holder", "a/User", "b/Caller", "a/Offsets"),
                NativeCommand.unbuildable(scan, NativeCommand.jdkPackages()));
    }

    private Path jar(Builder... classes) throws IOException {
        Path jar = temp.resolve("mod.jar");

        try (OutputStream file = Files.newOutputStream(jar); ZipOutputStream out = new ZipOutputStream(file)) {
            for (Builder c : classes) {
                out.putNextEntry(new ZipEntry(c.name + ".class"));
                out.write(c.build());
                out.closeEntry();
            }
        }

        return jar;
    }

    /** A class file with the given supertypes, fields and calls. */
    private static final class Builder {
        final String name;
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        final MethodVisitor code;
        int fields;
        String superName = "java/lang/Object";
        String[] interfaces = {};
        boolean started;

        Builder(String name) {
            this.name = name;
            writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, superName, null);
            code = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
            code.visitCode();
        }

        Builder extending(String superName, String... interfaces) {
            // build() writes them into the header.
            this.superName = superName;
            this.interfaces = interfaces;
            return this;
        }

        Builder field(String descriptor) {
            writer.visitField(Opcodes.ACC_PRIVATE, "f" + fields++, descriptor, null, null).visitEnd();
            return this;
        }

        Builder calls(String owner, String method, String descriptor) {
            code.visitMethodInsn(Opcodes.INVOKESTATIC, owner, method, descriptor, false);
            return this;
        }

        Builder ldc(Object constant) {
            code.visitLdcInsn(constant);
            return this;
        }

        byte[] build() {
            code.visitInsn(Opcodes.RETURN);
            code.visitMaxs(0, 0);
            code.visitEnd();
            writer.visitEnd();
            byte[] bytes = writer.toByteArray();
            if (superName.equals("java/lang/Object") && interfaces.length == 0) return bytes;

            // Supertypes other than Object: rewrite the header with ASM's ClassReader into a new writer.
            org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(bytes);
            ClassWriter rewritten = new ClassWriter(0);
            reader.accept(new org.objectweb.asm.ClassVisitor(Opcodes.ASM9, rewritten) {
                @Override
                public void visit(int version, int access, String n, String signature, String s, String[] i) {
                    super.visit(version, access, n, signature, superName, interfaces);
                }
            }, 0);
            return rewritten.toByteArray();
        }
    }
}
