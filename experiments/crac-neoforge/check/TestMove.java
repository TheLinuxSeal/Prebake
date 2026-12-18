import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import prebake.crac.neo.ConstructorMove;
import prebake.crac.neo.WindowHintsCheck;

/**
 * TestMove <jar>...: runs the move on net/minecraft/client/Minecraft from the first jar that has it, verifies it, prints
 * the calls in order; then the OpenGL version hint rewrite on the window class, verified.
 */
public class TestMove {
    public static void main(String[] args) throws Exception {
        List<ZipFile> jars = new ArrayList<>();
        for (String a : args) jars.add(new ZipFile(Path.of(a).toFile()));
        java.util.function.Function<String, ClassNode> lookup = name -> {
            for (ZipFile z : jars) {
                var e = z.getEntry(name + ".class");
                if (e == null) continue;
                try (var in = z.getInputStream(e)) {
                    ClassNode n = new ClassNode();
                    new ClassReader(in).accept(n, 0);
                    return n;
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
            return null;
        };
        ClassNode mc = lookup.apply("net/minecraft/client/Minecraft");
        long t = System.nanoTime();
        ConstructorMove.Result r = new ConstructorMove(lookup).apply(mc);
        System.out.printf("%s: %s (%d ms)%n", r.moved() ? "moved" : "refused", r.message(), (System.nanoTime() - t) / 1_000_000);
        for (MethodNode m : mc.methods) {
            if (!m.name.equals("<init>")) continue;
            new Analyzer<>(new BasicVerifier()).analyze(mc.name, m);
            System.out.println("verified " + m.name + m.desc);
            boolean on = false;
            for (AbstractInsnNode n : m.instructions) {
                if (n instanceof MethodInsnNode c) {
                    if (c.name.equals("<init>") && c.owner.endsWith("/Options")) on = true;
                    if (on) System.out.println("  " + c.owner.substring(c.owner.lastIndexOf('/') + 1) + "." + c.name);
                    if (c.owner.endsWith("/MainTarget")) on = false;
                }
            }
        }
        ClassNode window = lookup.apply("com/mojang/blaze3d/platform/Window");
        if (window == null) {
            System.out.println("no com/mojang/blaze3d/platform/Window");
            return;
        }
        System.out.println(WindowHintsCheck.apply(window));
        for (MethodNode m : window.methods) {
            if (m.instructions.size() > 0) new Analyzer<>(new BasicVerifier()).analyze(window.name, m);
        }
        System.out.println("verified " + window.name);
    }
}
