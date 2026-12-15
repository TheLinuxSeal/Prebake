package prebake.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.objectweb.asm.Opcodes.*;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;

/**
 * Patched classes are defined in a fresh class loader and run, so the JVM's verifier checks the rewritten code,
 * stack map and tables.
 */
class MainPatchTest {
    private static final String HOOK = Hook.class.getName().replace('.', '/');

    /** Records calls from patched code. */
    public static final class Hook {
        static final List<String> CALLS = new ArrayList<>();
        static String[] args;

        public static void client(String[] received) {
            CALLS.add("hook");
            args = received;
        }

        public static void body() {
            CALLS.add("body");
        }
    }

    @BeforeEach
    void reset() {
        Hook.CALLS.clear();
        Hook.args = null;
    }

    /** Lengths around the 63-byte limit of compact stack map frame offsets. */
    static List<Integer> offsets() {
        List<Integer> result = new ArrayList<>();
        for (int i = 0; i <= 70; i++) result.add(i);
        return result;
    }

    @ParameterizedTest
    @MethodSource("offsets")
    void loopTargetAfterPadding(int padding) throws Exception {
        assertRuns(generate("Loop" + padding, mv -> {
            pad(mv, padding);
            Label loop = new Label();
            mv.visitLabel(loop); // a same_frame at offset `padding`, 0 included
            mv.visitFieldInsn(GETSTATIC, "gen/Loop" + padding, "counter", "I");
            mv.visitInsn(ICONST_1);
            mv.visitInsn(IADD);
            mv.visitInsn(DUP);
            mv.visitFieldInsn(PUTSTATIC, "gen/Loop" + padding, "counter", "I");
            mv.visitInsn(ICONST_3);
            mv.visitJumpInsn(IF_ICMPLT, loop);
            body(mv);
        }));
    }

    @ParameterizedTest
    @MethodSource("offsets")
    void exceptionHandlerAfterPadding(int padding) throws Exception {
        assertRuns(generate("Handler" + padding, mv -> {
            Label start = new Label();
            Label end = new Label();
            Label handler = new Label();
            mv.visitTryCatchBlock(start, end, handler, "java/lang/RuntimeException");
            mv.visitLabel(start);
            pad(mv, padding);
            mv.visitTypeInsn(NEW, "java/lang/RuntimeException");
            mv.visitInsn(DUP);
            mv.visitMethodInsn(INVOKESPECIAL, "java/lang/RuntimeException", "<init>", "()V", false);
            mv.visitInsn(ATHROW);
            mv.visitLabel(end);
            mv.visitLabel(handler); // a same_locals_1_stack_item frame
            mv.visitInsn(POP);
            body(mv);
        }));
    }

    @ParameterizedTest
    @MethodSource("offsets")
    void switchesKeepTheirAlignment(int padding) throws Exception {
        assertRuns(generate("Switch" + padding, mv -> {
            pad(mv, padding);
            Label a = new Label();
            Label b = new Label();
            Label done = new Label();
            mv.visitVarInsn(ALOAD, 0);
            mv.visitInsn(ARRAYLENGTH);
            mv.visitTableSwitchInsn(0, 1, done, a, b);
            mv.visitLabel(a);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitInsn(ARRAYLENGTH);
            mv.visitLookupSwitchInsn(done, new int[] {7}, new Label[] {b});
            mv.visitLabel(b);
            mv.visitLabel(done);
            body(mv);
        }));
    }

    @Test
    void debugTablesMove() throws Exception {
        byte[] patched = patch(generate("Debug", mv -> {
            Label start = new Label();
            Label later = new Label();
            Label end = new Label();
            mv.visitLabel(start);
            mv.visitLineNumber(10, start);
            mv.visitInsn(ICONST_5);
            mv.visitVarInsn(ISTORE, 1);
            mv.visitLabel(later);
            mv.visitLineNumber(11, later);
            body(mv, end);
            mv.visitLocalVariable("args", "[Ljava/lang/String;", null, start, end, 0);
            mv.visitLocalVariable("five", "I", null, later, end, 1);
        }));
        run("gen.Debug", patched);
        assertEquals(List.of("hook", "body"), Hook.CALLS);
    }

    @Test
    void fabricKnotMainClassesPassTheVerifier() throws Exception {
        for (String name : List.of(KnotMainPatcher.CLIENT, KnotMainPatcher.SERVER)) {
            byte[] original;

            try (InputStream in = MainPatchTest.class.getClassLoader().getResourceAsStream(name + ".class")) {
                assertNotNull(in, name);
                original = in.readAllBytes();
            }

            byte[] patched = MainPatch.insertCall(original, HOOK, "client");
            assertNotNull(patched, name);
            // Initializing links the class, which verifies it; main is not run (it would start Knot).
            Class.forName(name.replace('/', '.'), true, new SingleClassLoader(name.replace('/', '.'), patched));
        }
    }

    @Test
    void leavesClassesWithoutStaticMainAlone() {
        byte[] instanceMain = generateRaw("Instance", ACC_PUBLIC, mv -> body(mv));
        assertNull(MainPatch.insertCall(instanceMain, HOOK, "client"));
        assertNull(MainPatch.insertCall(new byte[] {1, 2, 3}, HOOK, "client"));
    }

    private static void assertRuns(byte[] cls) throws Exception {
        String name = new org.objectweb.asm.ClassReader(cls).getClassName().replace('/', '.');
        String[] args = {"--gameDir", "x"};
        run(name, patch(cls), args);
        assertEquals(List.of("hook", "body"), Hook.CALLS);
        assertArrayEquals(args, Hook.args);
    }

    private static byte[] patch(byte[] cls) {
        byte[] patched = MainPatch.insertCall(cls, HOOK, "client");
        assertNotNull(patched);
        return patched;
    }

    private static void run(String name, byte[] cls, String... args) throws Exception {
        Method main = new SingleClassLoader(name, cls).loadClass(name).getMethod("main", String[].class);
        main.invoke(null, (Object) args);
    }

    private static void pad(MethodVisitor mv, int bytes) {
        for (int i = 0; i < bytes; i++) mv.visitInsn(NOP);
    }

    private static void body(MethodVisitor mv) {
        body(mv, null);
    }

    private static void body(MethodVisitor mv, Label end) {
        mv.visitMethodInsn(INVOKESTATIC, HOOK, "body", "()V", false);
        mv.visitInsn(RETURN);
        if (end != null) mv.visitLabel(end);
    }

    private static byte[] generate(String simpleName, java.util.function.Consumer<MethodVisitor> code) {
        return generateRaw(simpleName, ACC_PUBLIC | ACC_STATIC, code);
    }

    private static byte[] generateRaw(String simpleName, int mainAccess, java.util.function.Consumer<MethodVisitor> code) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
            @Override
            protected String getCommonSuperClass(String a, String b) {
                return "java/lang/Object";
            }
        };
        String name = "gen/" + simpleName;
        cw.visit(V21, ACC_PUBLIC | ACC_SUPER, name, null, "java/lang/Object", null);
        cw.visitField(ACC_STATIC, "counter", "I", null, null).visitEnd();
        MethodVisitor mv = cw.visitMethod(mainAccess, "main", "([Ljava/lang/String;)V", null, null);
        mv.visitCode();
        code.accept(mv);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** Defines one class from bytes and delegates everything else to the test class loader. */
    private static final class SingleClassLoader extends ClassLoader {
        private final String name;
        private final byte[] bytes;

        SingleClassLoader(String name, byte[] bytes) {
            super(MainPatchTest.class.getClassLoader());
            this.name = name;
            this.bytes = bytes;
        }

        @Override
        protected Class<?> loadClass(String className, boolean resolve) throws ClassNotFoundException {
            if (!className.equals(name)) return super.loadClass(className, resolve);

            synchronized (getClassLoadingLock(className)) {
                Class<?> loaded = findLoadedClass(className);
                return loaded != null ? loaded : defineClass(className, bytes, 0, bytes.length);
            }
        }
    }
}
