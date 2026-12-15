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
import java.util.Properties;
import java.util.SortedMap;
import java.util.TreeMap;

import prebake.util.ToolJar;

/**
 * A Fabric launch as the agent sees it when Knot's main method is called.
 *
 * @param side        "client" or "server"
 * @param agentJar    prebake.jar
 * @param javaCommand the Java executable running this launch
 * @param javaHome    {@code java.home}
 * @param javaVersion {@code java.vm.version}: changes with every JDK update
 * @param workDir     the working directory
 * @param gameDir     the game directory ({@code --gameDir}, else the working directory, as for Fabric)
 * @param modsDir     where Fabric looks for mods
 * @param classPath   {@code java.class.path} entries in order
 * @param properties  the {@code fabric.*} and {@code mixin.*} system properties; some launchers set them at run time
 * @param jvmArgs     the JVM's own arguments (not kept in {@link #write})
 * @param gameArgs    the arguments of Knot's main method (not kept in {@link #write}: they may hold an access token)
 */
record LaunchInputs(String side, Path agentJar, Path javaCommand, String javaHome, String javaVersion, Path workDir,
                    Path gameDir, Path modsDir, List<String> classPath, SortedMap<String, String> properties,
                    List<String> jvmArgs, List<String> gameArgs) {

    LaunchInputs {
        classPath = List.copyOf(classPath);
        properties = new TreeMap<>(properties);
        jvmArgs = List.copyOf(jvmArgs);
        gameArgs = List.copyOf(gameArgs);
    }

    static LaunchInputs ofThisJvm(String side, String[] args) throws IOException {
        Path agentJar;

        try {
            agentJar = ToolJar.locate(LaunchInputs.class);
        } catch (URISyntaxException e) {
            throw new IOException("cannot locate prebake.jar", e);
        }

        Path javaHome = Path.of(System.getProperty("java.home"));
        Path javaCommand = ProcessHandle.current().info().command().map(Path::of)
                .orElseGet(() -> javaHome.resolve("bin").resolve(isWindows() ? "java.exe" : "java"));
        Path workDir = Path.of("").toAbsolutePath();
        List<String> gameArgs = Arrays.asList(args);
        // Fabric's MinecraftGameProvider: --gameDir, else the working directory; mods in fabric.modsFolder or <gameDir>/mods.
        Path gameDir = workDir.resolve(argument(gameArgs, "--gameDir", ".")).toAbsolutePath().normalize();
        String modsFolder = System.getProperty("fabric.modsFolder");
        Path modsDir = modsFolder != null ? workDir.resolve(modsFolder).toAbsolutePath().normalize() : gameDir.resolve("mods");

        List<String> classPath = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator)) {
            if (!entry.isEmpty()) classPath.add(entry);
        }

        SortedMap<String, String> properties = new TreeMap<>();
        for (String key : System.getProperties().stringPropertyNames()) {
            if (key.startsWith("fabric.") || key.startsWith("mixin.")) properties.put(key, System.getProperty(key));
        }

        return new LaunchInputs(side, agentJar, javaCommand, javaHome.toString(), System.getProperty("java.vm.version"),
                workDir, gameDir, modsDir, classPath, properties,
                ManagementFactory.getRuntimeMXBean().getInputArguments(), gameArgs);
    }

    /** What the bake JVM needs to compute the same fingerprint. */
    void write(Path file) throws IOException {
        Properties out = new Properties();
        out.setProperty("side", side);
        out.setProperty("agentJar", agentJar.toString());
        out.setProperty("javaCommand", javaCommand.toString());
        out.setProperty("javaHome", javaHome);
        out.setProperty("javaVersion", javaVersion);
        out.setProperty("workDir", workDir.toString());
        out.setProperty("gameDir", gameDir.toString());
        out.setProperty("modsDir", modsDir.toString());
        for (int i = 0; i < classPath.size(); i++) out.setProperty("classPath." + i, classPath.get(i));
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

        SortedMap<String, String> properties = new TreeMap<>();
        for (String key : in.stringPropertyNames()) {
            if (key.startsWith("property.")) properties.put(key.substring("property.".length()), in.getProperty(key));
        }

        return new LaunchInputs(required(in, "side"), Path.of(required(in, "agentJar")), Path.of(required(in, "javaCommand")),
                required(in, "javaHome"), required(in, "javaVersion"), Path.of(required(in, "workDir")),
                Path.of(required(in, "gameDir")), Path.of(required(in, "modsDir")), classPath, properties, List.of(), List.of());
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
