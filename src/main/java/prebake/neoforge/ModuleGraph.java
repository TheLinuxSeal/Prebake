package prebake.neoforge;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ResolvedModule;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import prebake.agent.Log;

/**
 * Spares Java work that it repeats for every mod when it connects the mods as modules. NeoForge makes a module of each
 * jar, and almost all are automatic modules, which read every other module. With a few hundred of them, two steps in
 * {@code java.lang.module.Resolver} take a second, at every launch:
 * <ul>
 *   <li>Java looks at what each module reads, and what those make others read, until nothing is new. For an automatic
 *       module there is never anything new ({@link #unfinished}).</li>
 *   <li>For each module, it checks that all it reads have different names and packages. For automatic modules, that is the
 *       same check every time ({@link #unchecked}).</li>
 * </ul>
 *
 * <p>The result is the same. Where something is not as expected, Java does all of it. Java 25 leaves out the automatic
 * modules of the first step by itself, and the second one alone makes no measurable difference, so it stays as it is.
 */
public final class ModuleGraph {
    /** {@code -Dprebake.moduleGraph=false} leaves Java as it is. */
    static final String PROPERTY = "prebake.moduleGraph";
    static final String RESOLVER = "java/lang/module/Resolver";

    private static final int DOES_IT_ITSELF = 25;

    private ModuleGraph() {
    }

    /** Patches Java's class, which is in use since the JVM started. Needs NeoForge's ASM. */
    static void speedUp(Instrumentation instrumentation) {
        if (Runtime.version().feature() >= DOES_IT_ITSELF) return;
        if (instrumentation == null || "false".equals(System.getProperty(PROPERTY)) || !instrumentation.isRetransformClassesSupported()) return;
        Throwable[] failure = new Throwable[1];

        ClassFileTransformer patcher = new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> type, ProtectionDomain domain, byte[] classFile) {
                if (!RESOLVER.equals(className)) return null;

                try {
                    return ModuleGraphPatches.patch(classFile);
                } catch (Throwable t) {
                    failure[0] = t; // the JVM would ignore it
                    return null;
                }
            }
        };

        try {
            instrumentation.addTransformer(patcher, true);
            instrumentation.retransformClasses(Class.forName(RESOLVER.replace('/', '.'), false, null));
        } catch (Throwable t) {
            failure[0] = t;
        } finally {
            instrumentation.removeTransformer(patcher);
        }

        if (failure[0] != null) Log.warn("cannot spare Java work with the mods' modules; the game takes a little longer to start", failure[0]);
    }

    /**
     * For {@code Resolver.makeGraph}, each time that it goes through all modules: what those read that may have to read
     * more. The others get what they would: an automatic module reads itself if there is another one.
     *
     * @param graph the modules, with what each reads so far
     */
    public static Object unfinished(Object graph) {
        Map<ResolvedModule, Set<ResolvedModule>> reads = reads(graph);

        try {
            List<ResolvedModule> automatic = automatic(reads);
            if (automatic.isEmpty()) return reads.values();
            for (ResolvedModule module : automatic) reads.get(module).add(module);
            List<Set<ResolvedModule>> others = new ArrayList<>();
            reads.forEach((module, read) -> {
                if (!isAutomatic(module)) others.add(read);
            });
            return others;
        } catch (RuntimeException e) {
            return reads.values();
        }
    }

    /**
     * For {@code Resolver.checkExportSuppliers}: the modules that it still has to check. All, if any name or package occurs
     * twice: that can be an error, which Java then finds.
     *
     * @param graph the modules, with all that each reads
     */
    public static Object unchecked(Object graph) {
        Map<ResolvedModule, Set<ResolvedModule>> reads = reads(graph);

        try {
            List<ResolvedModule> automatic = automatic(reads);
            if (automatic.isEmpty()) return reads.entrySet();
            Set<ResolvedModule> all = new HashSet<>(reads.get(automatic.get(0)));
            all.add(automatic.get(0));
            Set<String> names = new HashSet<>(), packages = new HashSet<>();

            for (ResolvedModule module : all) {
                ModuleDescriptor descriptor = module.reference().descriptor();
                if (!names.add(descriptor.name())) return reads.entrySet();

                for (String name : descriptor.packages()) {
                    if (!packages.add(name)) return reads.entrySet();
                }
            }

            Map<ResolvedModule, Set<ResolvedModule>> others = new LinkedHashMap<>();
            reads.forEach((module, read) -> {
                if (!isAutomatic(module)) others.put(module, read);
            });
            return others.entrySet();
        } catch (RuntimeException e) {
            return reads.entrySet();
        }
    }

    /** The automatic modules, if there are several and each reads all modules there are, and else none. */
    private static List<ResolvedModule> automatic(Map<ResolvedModule, Set<ResolvedModule>> reads) {
        List<ResolvedModule> automatic = reads.keySet().stream().filter(ModuleGraph::isAutomatic).toList();
        if (automatic.size() < 2) return List.of();
        Set<ResolvedModule> all = new HashSet<>(reads.keySet());
        reads.values().forEach(all::addAll);

        for (ResolvedModule module : automatic) {
            Set<ResolvedModule> read = reads.get(module);
            if (read.size() + (read.contains(module) ? 0 : 1) != all.size()) return List.of();
        }

        return automatic;
    }

    private static boolean isAutomatic(ResolvedModule module) {
        return module.reference().descriptor().isAutomatic();
    }

    @SuppressWarnings("unchecked")
    private static Map<ResolvedModule, Set<ResolvedModule>> reads(Object graph) {
        return (Map<ResolvedModule, Set<ResolvedModule>>) graph;
    }
}
