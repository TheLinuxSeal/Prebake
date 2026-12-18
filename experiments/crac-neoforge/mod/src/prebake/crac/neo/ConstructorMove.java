package prebake.crac.neo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

/**
 * Moves a loader's mod loading in front of the game window, in Minecraft's constructor, without any of Minecraft's
 * own names:
 * <ul>
 *   <li>mod loading is the statement that calls {@code ClientModLoader.begin} (NeoForge's or Forge's own class);</li>
 *   <li>the window starts at the first statement whose calls lead to LWJGL's {@code glfwInit} (or SDL's
 *       {@code SDL_Init}), found by following calls through the game's classes.</li>
 * </ul>
 * The statements mod loading reads from (fields of {@code this} written between the two) move along with it. The move
 * is refused, and the constructor left alone, if the moved statements and the ones they jump over write anything the
 * other reads or writes, if branches or exception handlers cross the moved range, or if the moved code stores locals.
 * A call to {@link Checkpoint#beforeWindow} goes in right after the moved statements, just before the window.
 */
public final class ConstructorMove {
    public static final String CHECKPOINT = "prebake/crac/neo/Checkpoint";

    private final Function<String, ClassNode> classes;
    private final Map<String, Boolean> reaches = new HashMap<>();
    private final Set<String> inProgress = new HashSet<>();
    private int budget = 50_000;
    private String path = "";

    /** @param classes class nodes by internal name, or null for a class that cannot be read */
    public ConstructorMove(Function<String, ClassNode> classes) {
        this.classes = classes;
    }

    public record Result(boolean moved, String message) {}

    private record Statement(int index, int start, int end, List<AbstractInsnNode> nodes, Set<String> reads, Set<String> writes,
                             boolean branches, boolean storesLocals) {}

    public Result apply(ClassNode owner) {
        MethodNode ctor = null;
        MethodInsnNode begin = null;
        for (MethodNode m : owner.methods) {
            if (!m.name.equals("<init>")) continue;
            for (AbstractInsnNode n : m.instructions) {
                if (n instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
                        && call.owner.endsWith("/ClientModLoader") && call.name.equals("begin")) {
                    ctor = m;
                    begin = call;
                }
            }
        }
        if (ctor == null) return modsLoadInMain() ? checkpointOnly(owner)
                : new Result(false, "neither Minecraft's constructor nor Main calls ClientModLoader.begin");

        List<Statement> statements;
        try {
            statements = statements(owner, ctor);
        } catch (AnalyzerException e) {
            return new Result(false, "cannot analyze the constructor: " + e.getMessage());
        }

        Statement modLoading = null;
        for (Statement s : statements) if (s.nodes.contains(begin)) modLoading = s;
        Statement window = window(owner, statements);
        String windowPath = this.windowPath;
        if (modLoading == null) return new Result(false, "ClientModLoader.begin is not a statement of its own");
        if (window == null) return new Result(false, "no statement of the constructor leads to glfwInit or SDL_Init");
        if (window.index > modLoading.index) {
            insertCheckpoint(ctor, window);
            return new Result(true, "mod loading already comes before the window (" + windowPath + "); checkpoint call inserted");
        }
        if (window == modLoading) return new Result(false, "the mod loading statement itself leads to the window: " + windowPath);

        List<Statement> between = statements.subList(window.index, modLoading.index);
        Set<Statement> moved = new LinkedHashSet<>();
        moved.add(modLoading);
        List<Statement> queue = new ArrayList<>(moved);
        while (!queue.isEmpty()) {
            Statement s = queue.removeLast();
            for (String read : s.reads) {
                for (int i = s.index - 1; i >= window.index; i--) {
                    Statement w = statements.get(i);
                    if (w.writes.contains(read)) {
                        if (moved.add(w)) queue.add(w);
                        break;
                    }
                }
            }
        }
        if (moved.contains(window)) return new Result(false, "mod loading reads what the window statement writes");

        List<Statement> order = new ArrayList<>(moved);
        order.sort((a, b) -> Integer.compare(a.index, b.index));
        for (Statement s : order) {
            if (s.branches) return new Result(false, "statement " + s.index + " to move has branches");
            if (s.storesLocals) return new Result(false, "statement " + s.index + " to move stores locals");
            for (Statement w : between) {
                if (moved.contains(w) || w.index > s.index) continue;
                String clash = clash(w, s);
                if (clash != null) return new Result(false, "statement " + s.index + " and statement " + w.index + " it would jump over both use " + clash);
            }
        }

        InsnList insns = ctor.instructions;
        AbstractInsnNode at = firstReal(window);
        String crossing = crossing(ctor, window.start, insns.indexOf(at), modLoading.end, order);
        if (crossing != null) return new Result(false, crossing);

        InsnList copy = new InsnList();
        int nodes = 0;
        for (Statement s : order) {
            for (AbstractInsnNode n : s.nodes) {
                if (n instanceof LineNumberNode line) {
                    LabelNode label = new LabelNode();
                    copy.add(label);
                    copy.add(new LineNumberNode(line.line, label));
                    insns.remove(n);
                } else if (!(n instanceof LabelNode) && !(n instanceof FrameNode)) {
                    insns.remove(n);
                    copy.add(n);
                    nodes++;
                }
            }
        }
        copy.add(new MethodInsnNode(Opcodes.INVOKESTATIC, CHECKPOINT, "beforeWindow", "()V", false));
        insns.insertBefore(at, copy);
        return new Result(true, "moved " + order.size() + " statement(s) of mod loading (" + nodes + " instructions) over "
                + (between.size() - order.size() + 1) + " statement(s) of window setup, in front of " + windowPath);
    }

    private String windowPath;

    /** The first statement whose calls lead to glfwInit or SDL_Init, or null; its call path goes to windowPath. */
    private Statement window(ClassNode owner, List<Statement> statements) {
        for (Statement s : statements) {
            for (AbstractInsnNode n : s.nodes) {
                if (n instanceof MethodInsnNode call && reaches(owner, call)) {
                    windowPath = describe(call) + path;
                    return s;
                }
            }
        }
        return null;
    }

    /**
     * Newer NeoForge (seen in 21.11 and 26.4) constructs the mods in Minecraft's Main, before Minecraft itself: then only the
     * checkpoint call is needed, in front of the window.
     */
    private boolean modsLoadInMain() {
        ClassNode main = classes.apply("net/minecraft/client/main/Main");
        if (main == null) return false;
        for (MethodNode m : main.methods) {
            if (!m.name.equals("main") || !m.desc.equals("([Ljava/lang/String;)V")) continue;
            boolean begun = false;
            for (AbstractInsnNode n : m.instructions) {
                if (n instanceof MethodInsnNode call && call.owner.endsWith("/ClientModLoader") && call.name.equals("begin")) begun = true;
                if (n.getOpcode() == Opcodes.NEW && ((org.objectweb.asm.tree.TypeInsnNode) n).desc.equals("net/minecraft/client/Minecraft")) return begun;
            }
        }
        return false;
    }

    private Result checkpointOnly(ClassNode owner) {
        for (MethodNode m : owner.methods) {
            if (!m.name.equals("<init>")) continue;
            try {
                Statement window = window(owner, statements(owner, m));
                if (window == null) continue;
                insertCheckpoint(m, window);
                return new Result(true, "mods load in Main before Minecraft is constructed; checkpoint call inserted in front of " + windowPath);
            } catch (AnalyzerException e) {
                return new Result(false, "cannot analyze the constructor: " + e.getMessage());
            }
        }
        return new Result(false, "mods load in Main, but no constructor statement leads to glfwInit or SDL_Init");
    }

    private void insertCheckpoint(MethodNode ctor, Statement window) {
        ctor.instructions.insertBefore(firstReal(window), new MethodInsnNode(Opcodes.INVOKESTATIC, CHECKPOINT, "beforeWindow", "()V", false));
    }

    /** Field and local uses both statements make that moving one past the other would change, or null. */
    private static String clash(Statement earlier, Statement later) {
        for (String k : earlier.writes) if (later.reads.contains(k) || later.writes.contains(k)) return k;
        for (String k : later.writes) if (earlier.reads.contains(k)) return k;
        return null;
    }

    /** Why branches or exception handlers forbid the move, or null. */
    private static String crossing(MethodNode ctor, int regionStart, int entry, int regionEnd, List<Statement> moved) {
        // Jumps into the range may only land on the window statement's leading labels (the moved code goes after
        // them), and jumps inside it may not leave it: either would make the moved statements run on another path.
        InsnList insns = ctor.instructions;
        for (AbstractInsnNode n : insns) {
            int from = insns.indexOf(n);
            boolean inside = from >= regionStart && from < regionEnd;
            for (LabelNode target : targets(n)) {
                int to = insns.indexOf(target);
                boolean targetInside = to > entry && to < regionEnd;
                if (inside != targetInside) {
                    return "a jump from " + from + " to " + to + " crosses the range " + regionStart + ".." + regionEnd;
                }
            }
        }
        for (TryCatchBlockNode t : ctor.tryCatchBlocks) {
            int s = insns.indexOf(t.start), e = insns.indexOf(t.end), h = insns.indexOf(t.handler);
            boolean inside = s >= regionStart && e <= regionEnd && h >= regionStart && h < regionEnd;
            boolean outside = (e <= regionStart || s >= regionEnd) && (h < regionStart || h >= regionEnd);
            if (!inside && !outside) return "an exception handler (" + s + ".." + e + " -> " + h + ") crosses the range";
            if (s <= entry && e > entry) return "an exception handler (" + s + ".." + e + ") covers the window statement's start";
            for (Statement m : moved) {
                if (s < m.end && e > m.start) return "an exception handler covers statement " + m.index + " to move";
            }
        }
        return null;
    }

    private static List<LabelNode> targets(AbstractInsnNode n) {
        if (n instanceof JumpInsnNode j) return List.of(j.label);
        List<LabelNode> all = new ArrayList<>();
        if (n instanceof TableSwitchInsnNode t) { all.add(t.dflt); all.addAll(t.labels); }
        if (n instanceof LookupSwitchInsnNode l) { all.add(l.dflt); all.addAll(l.labels); }
        return all;
    }

    private static AbstractInsnNode firstReal(Statement s) {
        for (AbstractInsnNode n : s.nodes) if (n.getOpcode() >= 0) return n;
        throw new IllegalStateException("statement " + s.index + " has no instruction");
    }

    /** The constructor's statements: from one point where the operand stack is empty to the next. */
    private List<Statement> statements(ClassNode owner, MethodNode ctor) throws AnalyzerException {
        int maxStack = ctor.maxStack;
        Frame<BasicValue>[] frames;
        try {
            ctor.maxStack = Math.max(maxStack, 64);
            frames = new Analyzer<>(new BasicInterpreter()).analyze(owner.name, ctor);
        } finally {
            ctor.maxStack = maxStack;
        }
        InsnList insns = ctor.instructions;
        List<Integer> starts = new ArrayList<>();
        for (int i = 0; i < insns.size(); i++) {
            AbstractInsnNode n = insns.get(i);
            if (n.getOpcode() < 0 || frames[i] == null || frames[i].getStackSize() != 0) continue;
            int lead = i;
            while (lead > 0 && insns.get(lead - 1).getOpcode() < 0) lead--;
            if (starts.isEmpty() || starts.getLast() < lead) starts.add(lead);
        }
        List<Statement> statements = new ArrayList<>();
        Map<String, Set<String>[]> methodUses = new HashMap<>();
        for (int k = 0; k < starts.size(); k++) {
            int start = starts.get(k), end = k + 1 < starts.size() ? starts.get(k + 1) : insns.size();
            List<AbstractInsnNode> nodes = new ArrayList<>();
            Set<String> reads = new HashSet<>(), writes = new HashSet<>();
            boolean branches = false, stores = false;
            for (int i = start; i < end; i++) {
                AbstractInsnNode n = insns.get(i);
                nodes.add(n);
                if (!targets(n).isEmpty() || n.getOpcode() == Opcodes.ATHROW || (n.getOpcode() >= Opcodes.IRETURN && n.getOpcode() <= Opcodes.RETURN)) branches = true;
                if (n instanceof VarInsnNode v && v.getOpcode() >= Opcodes.ISTORE && v.getOpcode() <= Opcodes.ASTORE) stores = true;
                if (n instanceof IincInsnNode) stores = true;
                uses(owner, n, reads, writes, methodUses, new HashSet<>());
            }
            statements.add(new Statement(k, start, end, nodes, reads, writes, branches, stores));
        }
        return statements;
    }

    /** Fields and locals an instruction reads and writes, following calls to the class's own methods. */
    private static void uses(ClassNode owner, AbstractInsnNode n, Set<String> reads, Set<String> writes,
                             Map<String, Set<String>[]> memo, Set<String> visiting) {
        if (n instanceof FieldInsnNode f) {
            String key = (f.getOpcode() == Opcodes.GETSTATIC || f.getOpcode() == Opcodes.PUTSTATIC ? f.owner + "." : "this.") + f.name;
            if (f.getOpcode() == Opcodes.GETFIELD && !f.owner.equals(owner.name)) return;
            if (f.getOpcode() == Opcodes.PUTFIELD && !f.owner.equals(owner.name)) return;
            if (f.getOpcode() == Opcodes.GETFIELD || f.getOpcode() == Opcodes.GETSTATIC) reads.add(key); else writes.add(key);
        } else if (n instanceof VarInsnNode v) {
            if (v.getOpcode() >= Opcodes.ISTORE && v.getOpcode() <= Opcodes.ASTORE) writes.add("local " + v.var); else reads.add("local " + v.var);
        } else if (n instanceof IincInsnNode i) {
            reads.add("local " + i.var);
            writes.add("local " + i.var);
        } else if (n instanceof MethodInsnNode call && call.owner.equals(owner.name) && !call.name.equals("<init>")) {
            String key = call.name + call.desc;
            Set<String>[] known = memo.get(key);
            if (known == null && visiting.add(key)) {
                Set<String> r = new HashSet<>(), w = new HashSet<>();
                for (MethodNode m : owner.methods) {
                    if (!(m.name + m.desc).equals(key)) continue;
                    for (AbstractInsnNode inner : m.instructions) {
                        if (inner instanceof VarInsnNode || inner instanceof IincInsnNode) continue; // the callee's own locals
                        uses(owner, inner, r, w, memo, visiting);
                    }
                }
                @SuppressWarnings("unchecked") Set<String>[] pair = new Set[] {r, w};
                known = pair;
                memo.put(key, known);
            }
            if (known != null) {
                reads.addAll(known[0]);
                writes.addAll(known[1]);
            }
        }
    }

    /** Whether a call leads to glfwInit or SDL_Init, following calls through the game's classes. */
    private boolean reaches(ClassNode self, MethodInsnNode call) {
        path = "";
        return reaches(self, call.owner, call.name, call.desc, call.getOpcode() == Opcodes.INVOKESTATIC, 0);
    }

    private boolean reaches(ClassNode self, String owner, String name, String desc, boolean isStatic, int depth) {
        if (isWindowInit(owner, name)) return true;
        if (skipped(owner) || depth > 12 || budget <= 0) return false;
        for (String c = owner; c != null; ) {
            ClassNode node = c.equals(self.name) ? self : classes.apply(c);
            if (node == null) return false;
            for (MethodNode m : node.methods) {
                if (!m.name.equals(name) || !m.desc.equals(desc)) continue;
                String key = c + "." + name + desc;
                Boolean known = reaches.get(key);
                if (known != null) return known;
                if (!inProgress.add(key)) return false;
                budget--;
                boolean found = false;
                for (AbstractInsnNode n : m.instructions) {
                    if (n instanceof MethodInsnNode inner && n.getOpcode() != Opcodes.INVOKEINTERFACE
                            && reaches(self, inner.owner, inner.name, inner.desc, inner.getOpcode() == Opcodes.INVOKESTATIC, depth + 1)) {
                        path = " -> " + describe(inner) + path;
                        found = true;
                        break;
                    }
                }
                inProgress.remove(key);
                reaches.put(key, found);
                return found;
            }
            if (isStatic || name.equals("<init>")) return false;
            c = node.superName;
        }
        return false;
    }

    private static boolean isWindowInit(String owner, String name) {
        return (owner.equals("org/lwjgl/glfw/GLFW") && name.equals("glfwInit"))
                || (owner.equals("org/lwjgl/sdl/SDLInit") && name.startsWith("SDL_Init"));
    }

    private static boolean skipped(String owner) {
        return owner.startsWith("java/") || owner.startsWith("javax/") || owner.startsWith("jdk/") || owner.startsWith("sun/")
                || owner.startsWith("com/sun/") || owner.startsWith("org/lwjgl/") || owner.startsWith("org/slf4j/")
                || owner.startsWith("org/apache/logging/") || owner.startsWith("com/google/") || owner.startsWith("it/unimi/")
                || owner.startsWith("org/objectweb/") || owner.startsWith("org/spongepowered/") || owner.startsWith("[");
    }

    private static String describe(MethodInsnNode call) {
        return call.owner.substring(call.owner.lastIndexOf('/') + 1) + "." + call.name;
    }
}
