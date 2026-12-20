package prebake.neoforge;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import prebake.modlist.ModList;

/** FML's interface for mod files ({@code IModFile}, {@code IDiscoveryPipeline}), by reflection: it is in a module layer of its own. */
final class ModFiles {
    private static final Pattern OPENED_JAR = Pattern.compile("union:(/.*?)(?:%23\\d+)?!/");
    private static final String LOCATING = "net.neoforged.neoforgespi.locating.";

    private final ClassLoader loader;
    private final Class<?> modFile, pipeline, attributes, contents, modInfo;
    private final Path gameDir, modsFolder;

    ModFiles(ClassLoader loader) throws ReflectiveOperationException {
        this.loader = loader;
        modFile = find(LOCATING + "IModFile");
        pipeline = find(LOCATING + "IDiscoveryPipeline");
        attributes = find(LOCATING + "ModFileDiscoveryAttributes");
        contents = find("cpw.mods.jarhandling.JarContents");
        modInfo = find("net.neoforged.neoforgespi.language.IModInfo");
        Class<?> paths = find("net.neoforged.fml.loading.FMLPaths");
        gameDir = (Path) paths.getMethod("get").invoke(paths.getField("GAMEDIR").get(null));
        modsFolder = (Path) paths.getMethod("get").invoke(paths.getField("MODSDIR").get(null));
    }

    Path gameDir() {
        return gameDir;
    }

    Path modsFolder() {
        return modsFolder;
    }

    /** The jar, which is not a file on disk if it is inside another one. */
    Path path(Object file) throws ReflectiveOperationException {
        return onDisk((Path) call(modFile, "getFilePath", file));
    }

    /** Mods that other mods add can have the root of an opened jar as their path, {@code union:/a/b.jar%23123!/}. */
    static Path onDisk(Path path) {
        if (path.getFileSystem() == FileSystems.getDefault()) return path;
        Matcher jar = OPENED_JAR.matcher(path.toUri().toString());
        return jar.matches() ? Path.of(URI.create("file:" + jar.group(1))) : path;
    }

    Path resource(Object file, String path) throws ReflectiveOperationException {
        return (Path) invoke(modFile.getMethod("findResource", String[].class), file, (Object) new String[] {path});
    }

    List<ModList.Mod> mods(Object file) throws ReflectiveOperationException {
        List<ModList.Mod> mods = new ArrayList<>();

        for (Object info : (List<?>) call(modFile, "getModInfos", file)) {
            mods.add(new ModList.Mod((String) call(modInfo, "getModId", info), String.valueOf(call(modInfo, "getVersion", info))));
        }

        return mods;
    }

    /** The files with mods that FML loads. Only known once it has looked for all. */
    Set<Object> loaded() throws ReflectiveOperationException {
        Set<Object> files = Collections.newSetFromMap(new IdentityHashMap<>());
        Class<?> list = find("net.neoforged.fml.loading.LoadingModList"), info = find("net.neoforged.neoforgespi.language.IModFileInfo");
        for (Object file : (List<?>) call(list, "getModFiles", list.getMethod("get").invoke(null))) files.add(call(info, "getFile", file));
        return files;
    }

    /** The classes with {@code @Mod} that FML makes an instance of on this side. */
    List<String> modClasses(Object file, String side) throws ReflectiveOperationException {
        TreeSet<String> classes = new TreeSet<>();
        Object scan = call(modFile, "getScanResult", file);
        if (scan == null) return List.of();

        for (Object annotation : (Iterable<?>) call(scan.getClass(), "getAnnotations", scan)) {
            if (!String.valueOf(call(annotation.getClass(), "annotationType", annotation)).equals("Lnet/neoforged/fml/common/Mod;")) continue;
            Object sides = ((Map<?, ?>) call(annotation.getClass(), "annotationData", annotation)).get("dist");
            if (sides instanceof List<?> list && !list.isEmpty() && !hasSide(list, side)) continue;
            Object type = call(annotation.getClass(), "clazz", annotation);
            classes.add((String) call(type.getClass(), "getClassName", type));
        }

        return List.copyOf(classes);
    }

    private boolean hasSide(List<?> sides, String side) throws ReflectiveOperationException {
        for (Object value : sides) {
            if (((String) call(value.getClass(), "value", value)).toLowerCase(Locale.ROOT).contains(side)) return true;
        }

        return false;
    }

    /** {@code JarContents.of(file)}. Threads can do this at the same time. */
    Object open(Path file) {
        try {
            return invoke(contents.getMethod("of", Path.class), null, file);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Makes the mod file for a jar, or returns null if FML does not know what it is. Does not load it yet. */
    Object read(Object target, Object jar, Object outer) throws ReflectiveOperationException {
        Object from = attributes.getMethod("withParent", modFile).invoke(attributes.getField("DEFAULT").get(null), outer);
        return invoke(pipeline.getMethod("readModFile", contents, attributes), target, jar, from);
    }

    void add(Object target, Object file) throws ReflectiveOperationException {
        invoke(pipeline.getMethod("addModFile", modFile), target, file);
    }

    /** The same pipeline, which also tells what is added through it. */
    Object recording(Object target, Consumer<Object> added) {
        return Proxy.newProxyInstance(pipeline.getClassLoader(), new Class<?>[] {pipeline}, (proxy, method, arguments) -> {
            Object result;

            try {
                result = method.invoke(target, arguments);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }

            switch (method.getName()) {
                case "addModFile" -> {
                    if (Boolean.TRUE.equals(result)) added.accept(arguments[0]);
                }
                case "addPath", "addJarContent" -> ((Optional<?>) result).ifPresent(added);
                default -> { }
            }

            return result;
        });
    }

    private Class<?> find(String name) throws ClassNotFoundException {
        return Class.forName(name, true, loader);
    }

    private static Object call(Class<?> type, String method, Object owner) throws ReflectiveOperationException {
        return invoke(type.getMethod(method), owner);
    }

    private static Object invoke(Method method, Object owner, Object... arguments) throws ReflectiveOperationException {
        try {
            return method.invoke(owner, arguments);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            throw e;
        }
    }
}
