package prebake.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

class LiveMixinsTest {
    @TempDir
    Path dir;

    @Test
    void theBakeTellsTheLaunchWhatToApply() throws IOException {
        Path overlay = Files.createFile(dir.resolve("overlay.jar"));
        Path mod = Files.createFile(dir.resolve("devmod.jar"));
        LiveMixins.Names names = LiveMixins.Names.parse("devmod.mixins.json, com.example.mixin.FooMixin");

        LiveMixins.write(dir, names, List.of("devmod.mixins.json", "other.mixins.json"), List.of(overlay, mod, dir.resolve("gone.jar")));
        LiveMixins.Launch launch = LiveMixins.Launch.read(dir);

        assertNotNull(launch);
        assertEquals(names, launch.names());
        assertEquals(List.of("devmod.mixins.json", "other.mixins.json"), launch.configs());
        assertEquals(Set.of(overlay.toRealPath(), mod.toRealPath()), launch.gameSources());

        LiveMixins.write(dir, LiveMixins.Names.EMPTY, List.of(), List.of());
        assertFalse(Files.exists(dir.resolve(LiveMixins.FILE)));
        assertNull(LiveMixins.Launch.read(dir));
    }

    @Test
    void mixinsTargetListGoesThroughTheHook() throws Exception {
        byte[] original;

        try (InputStream in = ClassLoader.getSystemResourceAsStream(LiveMixinsAgent.DECLARED_TARGET + ".class")) {
            assertNotNull(in, "Mixin is on the test class path");
            original = in.readAllBytes();
        }

        byte[] patched = LiveMixinsAgent.patch(original);
        assertNotNull(patched);

        ClassNode node = new ClassNode();
        new ClassReader(patched).accept(node, 0);
        MethodNode of = node.methods.stream().filter(method -> method.name.equals("of")).findFirst().orElseThrow();
        int returns = 0;
        int hooks = 0;

        AbstractInsnNode first = of.instructions.getFirst();
        while (first.getOpcode() < 0) first = first.getNext();
        assertEquals(Opcodes.ALOAD, first.getOpcode());
        assertTrue(first.getNext() instanceof MethodInsnNode m && m.name.equals("enter"), "enter(info) first");

        for (AbstractInsnNode insn : of.instructions) {
            if (insn.getOpcode() == Opcodes.ARETURN) {
                returns++;
                // ... hook(result), then the cast back, right before each return.
                AbstractInsnNode call = insn.getPrevious().getPrevious();
                assertTrue(call instanceof MethodInsnNode m && m.owner.equals("prebake/runtime/LiveMixins")
                        && m.name.equals("declaredTarget"), "hook before return " + returns);
                hooks++;
            }
        }

        assertTrue(returns >= 2, "returns: " + returns);
        assertEquals(returns, hooks);

        // The JVM's verifier accepts it (it checks the stack map frames, which the patch must keep valid).
        ClassLoader loader = new ClassLoader(LiveMixinsTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(LiveMixinsAgent.DECLARED_TARGET.replace('/', '.'))) return super.loadClass(name, resolve);

                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : defineClass(name, patched, 0, patched.length);
                }
            }
        };
        Class<?> declaredTarget = Class.forName(LiveMixinsAgent.DECLARED_TARGET.replace('/', '.'), true, loader);
        assertEquals(loader, declaredTarget.getClassLoader());

        // A Mixin without that method is left alone, and the agent says it is not supported.
        assertNull(LiveMixinsAgent.patch(readClass(LiveMixinsTest.class)));
    }

    @Test
    void withNoListEveryTargetStays() {
        Object target = new Object();
        assertTrue(LiveMixins.declaredTarget(target, null) == target);
        assertNull(LiveMixins.declaredTarget(null, null));
    }

    private static byte[] readClass(Class<?> cls) throws IOException {
        try (InputStream in = cls.getResourceAsStream(cls.getSimpleName() + ".class")) {
            return in.readAllBytes();
        }
    }
}
