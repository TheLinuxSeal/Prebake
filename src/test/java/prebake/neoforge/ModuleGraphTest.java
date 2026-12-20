package prebake.neoforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.module.Configuration;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReader;
import java.lang.module.ModuleReference;
import java.lang.module.ResolutionException;
import java.lang.module.ResolvedModule;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Java's own module resolution, with less repeated work. */
class ModuleGraphTest {
    @TempDir
    Path dir;

    @Test
    void onlyOtherModulesMayHaveToReadMore() {
        Map<ResolvedModule, Set<ResolvedModule>> graph = graph(resolve(automatic("a", "a.p"), automatic("b", "b.p"), explicit("c", "a")));
        Map<String, Set<ResolvedModule>> byName = byName(graph);
        graph.keySet().stream().filter(module -> !module.name().equals("c")).forEach(module -> graph.get(module).remove(module));

        Collection<?> unfinished = (Collection<?>) ModuleGraph.unfinished(graph);
        assertEquals(1, unfinished.size());
        assertSame(byName.get("c"), unfinished.iterator().next());
        assertTrue(names(byName.get("a")).containsAll(Set.of("a", "b", "c", "java.base")), byName.toString()); // as Java 21 has it
    }

    @Test
    void anAutomaticModuleThatDoesNotReadAllIsLeftToJava() {
        Map<ResolvedModule, Set<ResolvedModule>> graph = graph(resolve(automatic("a", "a.p"), automatic("b", "b.p"), explicit("c", "a")));
        byName(graph).get("a").removeIf(module -> module.name().equals("c"));

        assertEquals(3, ((Collection<?>) ModuleGraph.unfinished(graph)).size());
        assertEquals(graph.entrySet(), ModuleGraph.unchecked(graph));
    }

    @Test
    void checksAutomaticModulesOnce() {
        Map<ResolvedModule, Set<ResolvedModule>> graph = graph(resolve(automatic("a", "a.p"), automatic("b", "b.p"), explicit("c", "a")));
        Set<?> unchecked = (Set<?>) ModuleGraph.unchecked(graph);
        assertEquals(1, unchecked.size());
        assertEquals("c", ((ResolvedModule) ((Map.Entry<?, ?>) unchecked.iterator().next()).getKey()).name());
    }

    @Test
    void leavesAPackageInTwoModulesToJava() {
        ResolvedModule a = resolve(automatic("a", "same")).findModule("a").orElseThrow(), b = resolve(automatic("b", "same")).findModule("b").orElseThrow();
        Map<ResolvedModule, Set<ResolvedModule>> graph = new HashMap<>(Map.of(a, new HashSet<>(Set.of(b)), b, new HashSet<>(Set.of(a))));
        assertEquals(graph.entrySet(), ModuleGraph.unchecked(graph));
    }

    /** The two loops as they are in Java 21. */
    public static class Loops {
        public List<Object> makeGraph(Map<Object, Set<Object>> graph) {
            List<Object> found = new ArrayList<>();
            for (Object name : List.copyOf(graph.keySet())) found.add(name);
            found.clear();
            for (Set<Object> reads : graph.values()) found.add(reads);
            return found;
        }

        public List<Object> checkExportSuppliers(Map<Object, Set<Object>> graph) {
            List<Object> found = new ArrayList<>();
            for (Map.Entry<Object, Set<Object>> entry : graph.entrySet()) found.add(entry.getKey());
            return found;
        }
    }

    public static class NewerLoops {
        public void makeGraph(Map<Object, Set<Object>> graph) {
            for (Map.Entry<Object, Set<Object>> entry : graph.entrySet()) entry.getValue().clear();
        }
    }

    public static class OtherLoops extends Loops {
        @Override
        public List<Object> makeGraph(Map<Object, Set<Object>> graph) {
            for (Set<Object> reads : graph.values()) reads.clear();
            return List.of();
        }
    }

    @Test
    void patchesTheTwoLoops() throws Exception {
        byte[] patched = ModuleGraphPatches.patch(classFile(Loops.class));
        Class<?> type = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define() {
                return defineClass(Loops.class.getName(), patched, 0, patched.length);
            }
        }.define();
        Object loops = type.getConstructor().newInstance();
        Map<ResolvedModule, Set<ResolvedModule>> graph = graph(resolve(automatic("a", "a.p"), automatic("b", "b.p"), explicit("c", "a")));

        assertEquals(List.of(byName(graph).get("c")), type.getMethod("makeGraph", Map.class).invoke(loops, graph));
        List<?> checked = (List<?>) type.getMethod("checkExportSuppliers", Map.class).invoke(loops, graph);
        assertEquals(List.of("c"), checked.stream().map(module -> ((ResolvedModule) module).name()).toList());
    }

    @Test
    void leavesANewerJavaAloneAndFailsIfOnlyOneLoopIsThere() throws IOException {
        assertNull(ModuleGraphPatches.patch(classFile(NewerLoops.class)));
        assertThrows(IllegalStateException.class, () -> ModuleGraphPatches.patch(classFile(OtherLoops.class)));
    }

    @Test
    void patchesJava21() throws IOException {
        byte[] patched = ModuleGraphPatches.patch(classFile(Class.class.getClassLoader(), ModuleGraph.RESOLVER));
        int java = Runtime.version().feature();
        if (java == 21) assertNotNull(patched);
        if (java >= 25) assertNull(patched);
    }

    private static byte[] classFile(Class<?> type) throws IOException {
        return classFile(type.getClassLoader(), type.getName().replace('.', '/'));
    }

    private static byte[] classFile(ClassLoader loader, String name) throws IOException {
        try (InputStream in = loader == null ? Object.class.getResourceAsStream("/" + name + ".class") : loader.getResourceAsStream(name + ".class")) {
            return in.readAllBytes();
        }
    }

    /** In a JVM of its own, as the patch stays. From Java 25 on, nothing is patched. */
    @Test
    void javaGetsTheSameResult() throws Exception {
        Path agent = dir.resolve("agent.jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", PatchedJava.class.getName());
        manifest.getMainAttributes().putValue("Can-Retransform-Classes", "true");
        new JarOutputStream(Files.newOutputStream(agent), manifest).close();

        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-javaagent:" + agent,
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+BytecodeVerificationLocal", // checks Java's own classes, too
                "-cp", System.getProperty("java.class.path"), PatchedJava.class.getName()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        assertTrue(output.startsWith("same result"), output); // and no warning that the patch failed
    }

    /** Resolves modules before and after the patch. */
    static final class PatchedJava {
        private static Instrumentation instrumentation;

        public static void premain(String arguments, Instrumentation instrumentation) {
            PatchedJava.instrumentation = instrumentation;
        }

        public static void main(String[] args) {
            Map<String, Set<String>> before = result();
            String error = error();
            if (!instrumentation.isRetransformClassesSupported()) throw new AssertionError("cannot patch");
            ModuleGraph.speedUp(instrumentation);
            if (!before.equals(result())) throw new AssertionError("other modules are read");
            if (!error.equals(error())) throw new AssertionError("other error: " + error() + ", not " + error);
            System.out.println("same result, and the same error: " + error);
        }

        private static Map<String, Set<String>> result() {
            List<ModuleReference> modules = new ArrayList<>(List.of(explicit("x", "m1"), explicit("y", "x"), explicit("z")));
            for (int i = 0; i < 60; i++) modules.add(automatic("m" + i, "m" + i + ".p", "m" + i + ".q"));
            Configuration parent = resolve(modules.toArray(ModuleReference[]::new));
            Configuration child = parent.resolve(finder(automatic("n1", "n1.p"), automatic("n2", "n2.p"), explicit("w", "m2")), ModuleFinder.of(), Set.of("n1", "n2", "w"));
            Map<String, Set<String>> result = new TreeMap<>();
            for (Configuration configuration : List.of(parent, child)) configuration.modules().forEach(module -> result.put(module.name(), names(module.reads())));
            return result;
        }

        private static String error() {
            try {
                resolve(automatic("a", "a.p"), automatic("b", "same"), automatic("c", "same"));
                throw new AssertionError("no error for a package in two modules");
            } catch (ResolutionException e) {
                // Which modules it names depends on the order in a map.
                return e.getMessage().contains("package same") ? "two modules have package same" : e.getMessage();
            }
        }
    }

    private static Map<ResolvedModule, Set<ResolvedModule>> graph(Configuration configuration) {
        Map<ResolvedModule, Set<ResolvedModule>> graph = new HashMap<>();
        configuration.modules().forEach(module -> graph.put(module, new HashSet<>(module.reads())));
        return graph;
    }

    private static Map<String, Set<ResolvedModule>> byName(Map<ResolvedModule, Set<ResolvedModule>> graph) {
        Map<String, Set<ResolvedModule>> byName = new HashMap<>();
        graph.forEach((module, reads) -> byName.put(module.name(), reads));
        return byName;
    }

    private static Set<String> names(Set<ResolvedModule> modules) {
        Set<String> names = new TreeSet<>();
        modules.forEach(module -> names.add(module.name()));
        return names;
    }

    private static Configuration resolve(ModuleReference... modules) {
        Set<String> names = new HashSet<>();
        for (ModuleReference module : modules) names.add(module.descriptor().name());
        return ModuleLayer.boot().configuration().resolve(finder(modules), ModuleFinder.of(), names);
    }

    private static ModuleFinder finder(ModuleReference... modules) {
        return new ModuleFinder() {
            @Override
            public Optional<ModuleReference> find(String name) {
                return findAll().stream().filter(module -> module.descriptor().name().equals(name)).findFirst();
            }

            @Override
            public Set<ModuleReference> findAll() {
                return Set.of(modules);
            }
        };
    }

    private static ModuleReference automatic(String name, String... packages) {
        return new Reference(ModuleDescriptor.newAutomaticModule(name).packages(Set.of(packages)).build());
    }

    private static ModuleReference explicit(String name, String... requires) {
        ModuleDescriptor.Builder builder = ModuleDescriptor.newModule(name).exports(name + ".p").requires("java.base");
        for (String required : requires) builder.requires(required);
        return new Reference(builder.build());
    }

    private static final class Reference extends ModuleReference {
        Reference(ModuleDescriptor descriptor) {
            super(descriptor, null);
        }

        @Override
        public ModuleReader open() {
            throw new UnsupportedOperationException();
        }
    }
}
