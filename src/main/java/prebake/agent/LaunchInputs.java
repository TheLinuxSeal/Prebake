package prebake.agent;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.management.ManagementFactory;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Stream;

import prebake.neoforge.NeoForgeAgent;
import prebake.util.ToolJar;

/**
 * A launch as the agent sees it when the loader's main method is called: Knot's for Fabric, BootstrapLauncher's
 * for NeoForge.
 *
 * @param loader      the mod loader
 * @param side        "client" or "server"
 * @param agentJar    prebake.jar
 * @param javaCommand the Java executable running this launch
 * @param javaHome    {@code java.home}
 * @param javaVersion {@code java.vm.version}: changes with every JDK update
 * @param workDir     the working directory
 * @param gameDir     the game directory ({@code --gameDir}, else the working directory, as for Fabric)
 * @param modsDir     where the loader looks for mods
 * @param classPath   {@code java.class.path} entries in order
 * @param libraries   NeoForge: its module path and {@code legacyClassPath} entries, and the Minecraft and NeoForge
 *                    jars it finds in the library directory; Fabric: none
 * @param properties  the system properties that change what the loader loads ({@code fabric.*} and {@code mixin.*} for
 *                    Fabric; some launchers set them at run time), and for NeoForge its {@code --fml.*} and
 *                    {@code --launchTarget} arguments
 * @param mainClass   the launch's main class (NeoForge's launch is repeated with it; not kept in {@link #write})
 * @param jvmArgs     the JVM's own arguments, and for a NeoForge launch through ForgeWrapper those it applied at run
 *                    time ({@link ForgeWrapperArgs}; not kept in {@link #write})
 * @param gameArgs    the arguments of the main method (not kept in {@link #write}: they may hold an access token)
 */
record LaunchInputs(Loader loader, String side, Path agentJar, Path javaCommand, String javaHome, String javaVersion,
                    Path workDir, Path gameDir, Path modsDir, List<String> classPath, List<String> libraries,
                    SortedMap<String, String> properties, String mainClass, List<String> jvmArgs, List<String> gameArgs) {
    /** NeoForge's system properties and arguments that change what it loads. */
    private static final List<String> NEOFORGE_PROPERTY_PREFIXES = List.of("fml.", "mixin.", "neoforge.", "forge.", "loader_mixer.prefer");
    private static final List<String> NEOFORGE_PROPERTIES = List.of("libraryDirectory", "ignoreList", "mergeModules");

    LaunchInputs {
        classPath = List.copyOf(classPath);
        libraries = List.copyOf(libraries);
        properties = new TreeMap<>(properties);
        jvmArgs = List.copyOf(jvmArgs);
        gameArgs = List.copyOf(gameArgs);
    }

    static LaunchInputs ofThisJvm(String side, String[] args) throws IOException {
        Path agentJar = locateAgentJar();
        Path javaHome = Path.of(System.getProperty("java.home"));
        Path workDir = Path.of("").toAbsolutePath();
        List<String> gameArgs = Arrays.asList(args);
        // Fabric's MinecraftGameProvider: --gameDir, else the working directory; mods in fabric.modsFolder or <gameDir>/mods.
        Path gameDir = workDir.resolve(argument(gameArgs, "--gameDir", ".")).toAbsolutePath().normalize();
        String modsFolder = System.getProperty("fabric.modsFolder");
        Path modsDir = modsFolder != null ? workDir.resolve(modsFolder).toAbsolutePath().normalize() : gameDir.resolve("mods");

        SortedMap<String, String> properties = new TreeMap<>();
        for (String key : System.getProperties().stringPropertyNames()) {
            if (key.startsWith("fabric.") || key.startsWith("mixin.")) properties.put(key, System.getProperty(key));
        }

        return new LaunchInputs(Loader.FABRIC, side, agentJar, javaCommand(javaHome), javaHome.toString(),
                System.getProperty("java.vm.version"), workDir, gameDir, modsDir, classPath(agentJar), List.of(), properties,
                "net.fabricmc.loader.impl.launch.knot.Knot", ManagementFactory.getRuntimeMXBean().getInputArguments(), gameArgs);
    }

    /**
     * A NeoForge launch, from the arguments of BootstrapLauncher's main method. NeoForge finds mods in
     * {@code <gameDir>/mods}, and Minecraft and itself in the library directory, from its {@code --fml.*}
     * arguments.
     */
    static LaunchInputs ofNeoForge(String[] args) throws IOException {
        Path agentJar = locateAgentJar();
        Path javaHome = Path.of(System.getProperty("java.home"));
        Path workDir = Path.of("").toAbsolutePath();
        List<String> gameArgs = Arrays.asList(args);
        String side = neoForgeSide(argument(gameArgs, "--launchTarget", ""));
        Path gameDir = workDir.resolve(argument(gameArgs, "--gameDir", ".")).toAbsolutePath().normalize();

        SortedMap<String, String> properties = new TreeMap<>();
        for (String key : System.getProperties().stringPropertyNames()) {
            if (NEOFORGE_PROPERTIES.contains(key) || NEOFORGE_PROPERTY_PREFIXES.stream().anyMatch(key::startsWith)) {
                properties.put(key, System.getProperty(key));
            }
        }

        for (int i = 0; i < gameArgs.size(); i++) {
            String arg = gameArgs.get(i);
            if (!arg.equals("--launchTarget") && !arg.startsWith("--fml.")) continue;
            int equals = arg.indexOf('=');
            if (equals > 0) {
                properties.put(arg.substring(0, equals), arg.substring(equals + 1));
            } else if (i + 1 < gameArgs.size()) {
                properties.put(arg, gameArgs.get(++i));
            }
        }

        List<String> jvmArgs = new ArrayList<>(ManagementFactory.getRuntimeMXBean().getInputArguments());
        List<String> modulePath = paths(System.getProperty("jdk.module.path"));

        if (modulePath.isEmpty()) {
            // Started through ForgeWrapper (Prism Launcher's NeoForge launch), which applied NeoForge's module path
            // and other JVM arguments at run time: the bake and the relaunch need them on their command line.
            List<String> wrapperArgs = ForgeWrapperArgs.of(gameArgs);
            jvmArgs.addAll(wrapperArgs);
            modulePath = paths(ForgeWrapperArgs.modulePath(wrapperArgs));
        }

        List<String> libraries = new ArrayList<>();
        libraries.addAll(modulePath);
        libraries.addAll(paths(System.getProperty("legacyClassPath")));
        libraries.addAll(neoForgeGameJars(workDir, properties, side));

        // The hook runs in BootstrapLauncher's main method, which a launcher may call from its own main class
        // (Prism Launcher's EntryPoint, through ForgeWrapper): the launch is repeated with BootstrapLauncher itself.
        return new LaunchInputs(Loader.NEOFORGE, side, agentJar, javaCommand(javaHome), javaHome.toString(),
                System.getProperty("java.vm.version"), workDir, gameDir, gameDir.resolve("mods"), classPath(agentJar),
                libraries, properties, NeoForgeAgent.MAIN_CLASS, jvmArgs, gameArgs);
    }

    /** {@code client} or {@code server}, from {@code --launchTarget} (forgeclient, forgeserver, ...). */
    static String neoForgeSide(String launchTarget) {
        return launchTarget.toLowerCase(Locale.ROOT).contains("server") ? "server" : "client";
    }

    /**
     * The jars in the library directory that FML takes Minecraft and NeoForge from (its production locators), for
     * the fingerprint: the files in {@code net/neoforged/neoforge/<version>} and
     * {@code net/minecraft/<side>/<Minecraft version>-<NeoForm version>}.
     */
    static List<String> neoForgeGameJars(Path workDir, Map<String, String> properties, String side) {
        String libraries = properties.get("libraryDirectory");
        String neoForge = properties.get("--fml.neoForgeVersion");
        String minecraft = properties.get("--fml.mcVersion");
        String neoForm = properties.get("--fml.neoFormVersion");
        if (libraries == null) return List.of();

        List<Path> dirs = new ArrayList<>();
        Path root = workDir.resolve(libraries);
        if (neoForge != null) dirs.add(root.resolve("net/neoforged/neoforge").resolve(neoForge));
        if (minecraft != null && neoForm != null) dirs.add(root.resolve("net/minecraft").resolve(side).resolve(minecraft + "-" + neoForm));

        List<String> result = new ArrayList<>();

        for (Path dir : dirs) {
            if (!Files.isDirectory(dir)) {
                result.add(dir.toString()); // shows up as missing
                continue;
            }

            try (Stream<Path> files = Files.list(dir)) {
                files.filter(file -> file.getFileName().toString().endsWith(".jar")).sorted().forEach(file -> result.add(file.toString()));
            } catch (IOException e) {
                result.add(dir.resolve("<unreadable>").toString());
            }
        }

        return result;
    }

    private static Path locateAgentJar() throws IOException {
        try {
            return ToolJar.locate(LaunchInputs.class);
        } catch (URISyntaxException e) {
            throw new IOException("cannot locate prebake.jar", e);
        }
    }

    private static Path javaCommand(Path javaHome) {
        return ProcessHandle.current().info().command().map(Path::of)
                .orElseGet(() -> javaHome.resolve("bin").resolve(isWindows() ? "java.exe" : "java"));
    }

    /** {@code java.class.path}, without prebake.jar: the JVM adds an agent's jar to it. */
    private static List<String> classPath(Path agentJar) {
        List<String> classPath = new ArrayList<>();

        for (String entry : paths(System.getProperty("java.class.path"))) {
            try {
                if (Path.of(entry).toAbsolutePath().normalize().equals(agentJar.toAbsolutePath().normalize())) continue;
            } catch (RuntimeException e) {
                // Not a path this platform understands: keep it.
            }

            classPath.add(entry);
        }

        return classPath;
    }

    private static List<String> paths(String value) {
        List<String> result = new ArrayList<>();
        if (value == null) return result;

        for (String entry : value.split(File.pathSeparator)) {
            if (!entry.isEmpty()) result.add(entry);
        }

        return result;
    }

    /** These inputs with a system property set to {@code value}, or without it if {@code value} is null. */
    LaunchInputs withProperty(String key, String value) {
        SortedMap<String, String> changed = new TreeMap<>(properties);
        if (value == null) {
            changed.remove(key);
        } else {
            changed.put(key, value);
        }

        return new LaunchInputs(loader, side, agentJar, javaCommand, javaHome, javaVersion, workDir, gameDir, modsDir,
                classPath, libraries, changed, mainClass, jvmArgs, gameArgs);
    }

    /** What the bake JVM needs to compute the same fingerprint. */
    void write(Path file) throws IOException {
        Properties out = new Properties();
        out.setProperty("loader", loader.name());
        out.setProperty("side", side);
        out.setProperty("agentJar", agentJar.toString());
        out.setProperty("javaCommand", javaCommand.toString());
        out.setProperty("javaHome", javaHome);
        out.setProperty("javaVersion", javaVersion);
        out.setProperty("workDir", workDir.toString());
        out.setProperty("gameDir", gameDir.toString());
        out.setProperty("modsDir", modsDir.toString());
        for (int i = 0; i < classPath.size(); i++) out.setProperty("classPath." + i, classPath.get(i));
        for (int i = 0; i < libraries.size(); i++) out.setProperty("library." + i, libraries.get(i));
        properties.forEach((key, value) -> out.setProperty("property." + key, value));

        try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            out.store(writer, "Written by the prebake agent for the background bake");
        }
    }

    static LaunchInputs read(Path file) throws IOException {
        Properties in = new Properties();

        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            in.load(reader);
        }

        List<String> classPath = new ArrayList<>();
        for (int i = 0; in.getProperty("classPath." + i) != null; i++) classPath.add(in.getProperty("classPath." + i));
        List<String> libraries = new ArrayList<>();
        for (int i = 0; in.getProperty("library." + i) != null; i++) libraries.add(in.getProperty("library." + i));

        SortedMap<String, String> properties = new TreeMap<>();
        for (String key : in.stringPropertyNames()) {
            if (key.startsWith("property.")) properties.put(key.substring("property.".length()), in.getProperty(key));
        }

        Loader loader;

        try {
            loader = Loader.valueOf(in.getProperty("loader", Loader.FABRIC.name()));
        } catch (IllegalArgumentException e) {
            throw new IOException("unknown loader in launch inputs: " + in.getProperty("loader"));
        }

        return new LaunchInputs(loader, required(in, "side"), Path.of(required(in, "agentJar")), Path.of(required(in, "javaCommand")),
                required(in, "javaHome"), required(in, "javaVersion"), Path.of(required(in, "workDir")),
                Path.of(required(in, "gameDir")), Path.of(required(in, "modsDir")), classPath, libraries, properties, null,
                List.of(), List.of());
    }

    boolean client() {
        return "client".equals(side);
    }

    /** The value of {@code --name value} or {@code --name=value} (Minecraft's option parser accepts both). */
    static String argument(List<String> args, String name, String fallback) {
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals(name) && i + 1 < args.size()) return args.get(i + 1);
            if (arg.startsWith(name + "=")) return arg.substring(name.length() + 1);
        }

        return fallback;
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").startsWith("Windows");
    }

    private static String required(Properties properties, String key) throws IOException {
        String value = properties.getProperty(key);
        if (value == null) throw new IOException("missing '" + key + "' in launch inputs");
        return value;
    }
}
