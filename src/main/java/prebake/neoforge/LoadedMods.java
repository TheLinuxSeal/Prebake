package prebake.neoforge;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import prebake.agent.Log;

/** The mods FML loaded and the problems it found, read by reflection: FML is in a module layer of its own. */
final class LoadedMods {
    /**
     * A mod file. Those of Fabric mods are made by Sinytra Connector.
     *
     * @param module the module that has its classes
     * @param ids    the mods in it
     * @param file   the jar, as in {@link ModJars.Mod#where}
     */
    record Mod(String module, List<String> ids, String name, String version, boolean fabric, String file) {
        String loader() {
            return fabric ? ModJars.FABRIC : ModJars.NEOFORGE;
        }

        @Override
        public String toString() {
            return name + " " + version;
        }
    }

    /**
     * A problem that FML or Connector found, such as a missing mod or a version that does not fit.
     *
     * @param kind the same for problems that only differ in the mod
     */
    record Problem(boolean error, String kind, String text) {
    }

    private final ClassLoader loader;
    private final Instrumentation instrumentation;
    private final Map<String, Mod> byModule = new TreeMap<>();
    private final Collection<Problem> problems = new LinkedHashSet<>();
    private Path gameDir = Path.of("").toAbsolutePath();

    private LoadedMods(ClassLoader loader, Instrumentation instrumentation) {
        this.loader = loader;
        this.instrumentation = instrumentation;
    }

    /** Reads what there is. What cannot be read, in an FML this does not know, is left out of the report. */
    static LoadedMods read(ClassLoader loader, Instrumentation instrumentation) {
        LoadedMods mods = new LoadedMods(loader, instrumentation);

        try {
            mods.gameDir = (Path) mods.callStatic("net.neoforged.fml.loading.FMLLoader", "getGamePath");
            Object list = mods.callStatic("net.neoforged.fml.loading.LoadingModList", "get");
            Method isFabric = mods.connector("isConnectorMod", String.class);

            for (Object file : (List<?>) mods.call(list, "getModFiles")) mods.add(file, isFabric);
            for (Object issue : (List<?>) mods.call(list, "getModLoadingIssues")) mods.addProblem(issue);

            Method exceptions = mods.connector("getLoadingExceptions");
            if (exceptions != null) for (Object issue : (List<?>) exceptions.invoke(null)) mods.addProblem(issue);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.warn("cannot read FML's list of mods; the report names modules instead", e);
        }

        return mods;
    }

    /** For tests. */
    static LoadedMods of(List<Mod> mods, List<Problem> problems) {
        LoadedMods loaded = new LoadedMods(null, null);
        for (Mod mod : mods) loaded.byModule.put(mod.module, mod);
        loaded.problems.addAll(problems);
        return loaded;
    }

    Path folder() {
        return gameDir.resolve("mods");
    }

    Collection<Mod> all() {
        return byModule.values();
    }

    /** The mod whose classes are in this module, or null for Minecraft's libraries and the like. */
    Mod in(String module) {
        return module == null ? null : byModule.get(module);
    }

    Collection<Problem> problems() {
        return problems;
    }

    private void add(Object file, Method isFabric) throws ReflectiveOperationException {
        List<String> ids = new ArrayList<>();
        String name = null;

        for (Object mod : (List<?>) call(file, "getMods")) {
            ids.add((String) call(mod, "getModId"));
            if (name == null) name = (String) call(mod, "getDisplayName");
        }

        if (ids.isEmpty()) return;
        Object modFile = call(file, "getFile");
        boolean fabric = isFabric != null && (Boolean) isFabric.invoke(null, ids.getFirst());
        Mod mod = new Mod((String) call(file, "moduleName"), List.copyOf(ids), name, (String) call(file, "versionString"), fabric,
                originalFile((String) call(modFile, "getFileName")));
        byModule.put(mod.module, mod);
    }

    /**
     * Connector converts Fabric's jars: {@code a.jar} becomes {@code a_mapped_moj_1.21.1.jar}, and {@code b.jar} inside
     * of it becomes {@code a$b_mapped_moj_1.21.1.jar}.
     */
    static String originalFile(String name) {
        String original = name.replaceFirst("_mapped_moj_[^_]*\\.jar$", ".jar");
        int outer = original.equals(name) ? -1 : original.indexOf('$');
        return outer < 0 ? original : original.substring(outer + 1) + " inside " + original.substring(0, outer) + ".jar";
    }

    private void addProblem(Object issue) throws ReflectiveOperationException {
        Method translate = find("net.neoforged.fml.i18n.FMLTranslations").getMethod("translateIssueEnglish", issue.getClass());
        String text = ((String) translate.invoke(null, issue)).replaceAll("§.", "").strip();
        problems.add(new Problem(String.valueOf(call(issue, "severity")).equals("ERROR"), (String) call(issue, "translationKey"), text));
    }

    /** A static method of Connector's, or null without Connector. */
    private Method connector(String name, Class<?>... parameters) throws ReflectiveOperationException {
        try {
            Method method = find("org.sinytra.connector.ConnectorEarlyLoader").getMethod(name, parameters);
            NeoForgeBake.openTo(instrumentation, method.getDeclaringClass());
            method.setAccessible(true);
            return method;
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    private Class<?> find(String name) throws ClassNotFoundException {
        return Class.forName(name, true, loader);
    }

    private Object callStatic(String className, String method) throws ReflectiveOperationException {
        return invoke(find(className).getMethod(method), null);
    }

    private Object call(Object owner, String method) throws ReflectiveOperationException {
        return invoke(owner.getClass().getMethod(method), owner);
    }

    private Object invoke(Method method, Object owner) throws ReflectiveOperationException {
        NeoForgeBake.openTo(instrumentation, method.getDeclaringClass());
        method.setAccessible(true);

        try {
            return method.invoke(owner);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            throw e;
        }
    }
}
