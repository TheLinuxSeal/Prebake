package prebake.cli;

import prebake.runtime.BakeManifest;
import prebake.runtime.LiveMixins;
import prebake.runtime.DefinedClasses;
import prebake.runtime.ClassPathSubstitutes;
import prebake.runtime.RuntimeClassPath;
import prebake.util.ArgFiles;
import prebake.util.BakeFiles;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * {@code prebake native}: compiles a baked server, or (experimentally) a baked client, into a native executable with
 * GraalVM native-image.
 *
 * <p>Baking is what makes this possible: native-image needs every class up front and cannot follow a custom class
 * loader such as Knot, while a baked server is plain classes on a flat class path. What native-image cannot see
 * statically (reflection, resources, JNI, proxies) comes from training runs of the baked server under GraalVM's
 * tracing agent ({@code PREBAKE_TRACE=1 run-server.sh}).
 *
 * <p>Writes {@code native/server} and {@code run-native.sh} in the bake directory, or for a client {@code native/client}
 * and {@code run-native-client.sh}.
 */
final class NativeCommand {
    static final String MAIN_CLASS = "prebake.runtime.BakedServerMain";
    static final String CLIENT_MAIN_CLASS = "prebake.runtime.BakedClientMain";
    static final String EXECUTABLE = "server";
    static final String CLIENT_EXECUTABLE = "client";
    static final String CLIENT_RUN_SCRIPT = "run-native-client.sh";
    static final String PREBAKE_CONFIG_DIR = "prebake-config";
    static final String IMAGE_CLASSPATH_DIR = "image-classpath";
    static final String DEFINED_CLASSES = "defined-classes";
    /** Class file major version of Java 5, the first with package-info classes. */
    private static final int JAVA_5 = 49;
    /** The Java version whose Foreign Function and Memory API LWJGL's multi-release jar uses. */
    private static final int FOREIGN_API = 22;
    private static final String VERSIONS = "META-INF/versions/";
    /**
     * Netty channels that a client's integrated server creates through their constructors, reflectively (Netty's
     * {@code ReflectiveChannelFactory}): every singleplayer world needs them, but only a training run that opened one
     * records them.
     */
    static final List<String> CLIENT_CONSTRUCTED = List.of("io.netty.channel.local.LocalServerChannel",
            "io.netty.channel.local.LocalChannel");
    /** Not registered by name after a title-screen training run: see {@link #classNames}. */
    private static final String ICU = "com/ibm/icu/";
    /**
     * Code that uses these has native-image look up the fields involved while it compiles the code (field updaters,
     * Unsafe field offsets): see {@link #unbuildable}.
     */
    private static final Set<String> FIELD_LOOKUPS = Set.of("java/util/concurrent/atomic/AtomicReferenceFieldUpdater",
            "java/util/concurrent/atomic/AtomicIntegerFieldUpdater", "java/util/concurrent/atomic/AtomicLongFieldUpdater",
            "sun/misc/Unsafe", "jdk/internal/misc/Unsafe");

    private NativeCommand() {
    }

    static int run(List<String> args) throws UsageException, IOException, InterruptedException {
        Path serverDir = null;
        Path clientDir = null;
        String version = null;
        String username = null;
        Path bakeDir = null;
        Path graalvm = null;
        List<String> extraArgs = new ArrayList<>();

        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);

            switch (arg) {
                case "--server-dir" -> serverDir = Path.of(value(args, ++i, arg));
                case "--client-dir" -> clientDir = Path.of(value(args, ++i, arg));
                case "--version" -> version = value(args, ++i, arg);
                case "--username" -> username = value(args, ++i, arg);
                case "--bake-dir" -> bakeDir = Path.of(value(args, ++i, arg));
                case "--graalvm" -> graalvm = Path.of(value(args, ++i, arg));
                case "--native-image-arg" -> extraArgs.add(value(args, ++i, arg));
                default -> throw new UsageException("unknown option '" + arg + "'");
            }
        }

        if ((serverDir == null) == (clientDir == null)) throw new UsageException("give one of --server-dir and --client-dir");
        boolean client = clientDir != null;
        String side = client ? BakeFiles.CLIENT : BakeFiles.SERVER;
        // A client's game arguments (user name, version, asset index) come from its launcher profile, as when baking.
        List<String> gameArgs = List.of("nogui");

        if (client) {
            ClientInstall install = ClientInstall.open(clientDir.toAbsolutePath().normalize(), version,
                    username != null ? username : ClientInstall.DEFAULT_USERNAME);
            gameArgs = install.gameArgs();
            serverDir = install.gameDir();
        }

        serverDir = serverDir.toAbsolutePath().normalize();
        bakeDir = (bakeDir != null ? bakeDir : serverDir.resolve("prebake")).toAbsolutePath().normalize();
        graalvm = (graalvm != null ? graalvm : defaultGraalvm()).toAbsolutePath().normalize();

        Path nativeImage = graalvm.resolve("bin").resolve("native-image");
        if (!Files.isExecutable(nativeImage)) throw new UsageException("no native-image in " + graalvm + " (is it a GraalVM?)");

        if (!Files.isRegularFile(bakeDir.resolve(BakeManifest.FILE_NAME))) {
            throw new UsageException("no bake in " + bakeDir + "; run prebake bake first");
        }

        BakeManifest manifest = BakeManifest.read(bakeDir);
        if (!manifest.complete()) throw new UsageException("the bake in " + bakeDir + " is incomplete (see bake-report.txt)");
        if (Files.exists(bakeDir.resolve(LiveMixins.FILE))) {
            throw new UsageException("the bake in " + bakeDir + " leaves mixins for the launch (-D" + LiveMixins.PROPERTY
                    + "), which a native executable cannot apply; bake without it first");
        }
        if (!side.equals(manifest.side())) {
            throw new UsageException("the bake in " + bakeDir + " is for the " + manifest.side() + ", not the " + side);
        }

        BakedSetup setup = BakedSetup.read(bakeDir.resolve(BakeFiles.argsFile(side)));
        Path nativeDir = bakeDir.resolve(BakeFiles.NATIVE_DIR);
        Path agentConfig = bakeDir.resolve(BakeFiles.AGENT_CONFIG_DIR);
        checkTrainingConfig(agentConfig, bakeDir, graalvm, side);
        boolean titleScreenTraining = client && Files.exists(bakeDir.resolve(BakeFiles.TITLE_SCREEN_TRAINING));

        String imageClassPath = imageClassPath(setup.classPath(), nativeDir.resolve(IMAGE_CLASSPATH_DIR));
        List<String> byName = List.of();
        List<String> modJars = List.of();
        List<String> leftOut = List.of();

        if (titleScreenTraining) {
            ClassPathScan scan = ClassPathScan.of(imageClassPath);
            Set<String> unbuildable = unbuildable(scan, jdkPackages());
            byName = classNames(scan, unbuildable);
            modJars = modJars(imageClassPath);
            leftOut = unbuildable.stream().map(n -> n.replace('/', '.')).sorted().toList();
            System.out.println("[prebake] the training stopped at the title screen (PREBAKE_TRACE=title), so the build adds what"
                    + " a world needs: " + byName.size() + " classes registered by name, for mods that look up the game's"
                    + " classes and methods, and the whole code of " + modJars.size() + " mod jars (-H:Preserve)");
            if (!leftOut.isEmpty()) {
                System.out.println("[prebake] left out of both: " + leftOut.size() + " classes that use fields typed with classes"
                        + " from libraries that are not installed (or use such classes), which native-image cannot compile;"
                        + " for example " + leftOut.getFirst());
            }
        }

        Path definedClassesDir = nativeDir.resolve(IMAGE_CLASSPATH_DIR).resolve(DEFINED_CLASSES);
        List<String> definedClasses = writeDefinedClasses(bakeDir.resolve(BakeFiles.DEFINED_CLASSES_DIR), definedClassesDir);
        if (!definedClasses.isEmpty()) {
            imageClassPath += File.pathSeparator + definedClassesDir;
            System.out.println("[prebake] " + definedClasses.size() + " classes that mods generated in training runs compiled in");
        }

        Path prebakeConfig = nativeDir.resolve(PREBAKE_CONFIG_DIR);
        int resources = writeImageConfig(prebakeConfig, setup.gameJars(), definedClasses,
                client ? CLIENT_CONSTRUCTED : List.of(), byName);

        List<String> imageArgs = new ArrayList<>();
        imageArgs.add("-cp");
        imageArgs.add(imageClassPath);
        imageArgs.add("-o");
        imageArgs.add(nativeDir.resolve(client ? CLIENT_EXECUTABLE : EXECUTABLE).toString());
        // netty-codec-http asks for all of Netty at build time; Netty's static loggers would then capture Log4j
        // loggers, which belong to run time. Minecraft's own use of Netty is all run time anyway.
        imageArgs.add("--initialize-at-run-time=io.netty");
        // The JDK's password prompt keeps the console in a static field, and native-image initializes it at build time
        // when code can reach it (a mod jar compiled whole did): run from a terminal, the build machine's console then
        // ends up in the image, which native-image refuses. Its own console, at run time.
        imageArgs.add("--initialize-at-run-time=sun.security.util.Password$ConsoleHolder");
        // Minecraft defines JFR events (and 1.21.x registers one while loading the world); it also has /jfr.
        imageArgs.add("--enable-monitoring=jfr");
        // Images only open file and resource URLs unless told otherwise, and an online server talks to Mojang's
        // services over HTTPS: player authentication, and the keys that check chat signatures. Authlib 10 (Minecraft
        // 26.3) turns the refused URL into an Error that its fetch task does not catch, after which the server
        // thread waits forever for the services' key set on its first status update. Mods also turn the paths of
        // their own jars into jar: URLs (Polymer, in a static initializer that its registry events need).
        imageArgs.add("--enable-url-protocols=http,https,jar");
        // Fabric API event invokers without class generation (see prebake.nativeimage).
        imageArgs.add("--features=prebake.nativeimage.PrebakeFeature");
        imageArgs.add("-H:+UnlockExperimentalVMOptions");
        imageArgs.add("-H:ConfigurationFileDirectories=" + agentConfig + "," + prebakeConfig);
        imageArgs.add("-H:+ReportExceptionStackTraces");
        // OSHI (Minecraft's system report) decodes with charsets that are not in an image by default.
        imageArgs.add("-H:+AddAllCharsets");
        // A client's OSHI (Minecraft's system report) calls native code through the Foreign Function API, which
        // images only support with this option.
        if (client) imageArgs.add("-H:+ForeignAPISupport");
        // After a title-screen training run: the mods' code that only runs in a world, which no run has seen.
        for (String jar : modJars) imageArgs.add("-H:Preserve=path=" + jar);
        if (!leftOut.isEmpty()) imageArgs.add("-H:IgnorePreserveForClasses=" + String.join(",", leftOut));
        imageArgs.add("-H:-UnlockExperimentalVMOptions");
        imageArgs.addAll(extraArgs);
        imageArgs.add(client ? CLIENT_MAIN_CLASS : MAIN_CLASS);

        Path argsFile = nativeDir.resolve(side + "-native-image.args");
        Files.writeString(argsFile, ArgFiles.format(imageArgs), StandardCharsets.UTF_8);

        System.out.println("[prebake] building a native executable of the " + side + " in " + serverDir);
        System.out.println("[prebake] " + resources + " game data files embedded; native-image arguments: " + argsFile);

        // No terminal input either: what the build sees of the console should not depend on where it was started.
        Process process = new ProcessBuilder(nativeImage.toString(), "@" + argsFile)
                .directory(nativeDir.toFile())
                .inheritIO()
                .redirectInput(ProcessBuilder.Redirect.from(new File(File.separatorChar == '\\' ? "NUL" : "/dev/null")))
                .start();
        int status = process.waitFor();
        if (status != 0) return status;

        // The executable holds this bake's classes: snapshot the files the launcher checks them against, so a
        // later re-bake cannot make a stale executable look current.
        for (String name : List.of(BakeManifest.FILE_NAME, ClassPathSubstitutes.FILE_NAME, BakeFiles.MIXIN_PLUGINS)) {
            Path file = bakeDir.resolve(name);
            if (Files.exists(file)) Files.copy(file, nativeDir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
        }

        Path runScript = writeRunScript(serverDir, bakeDir, setup, client, gameArgs);
        System.out.println("[prebake] done. Start the native " + side + " with " + runScript);
        return 0;
    }

    private static Path defaultGraalvm() throws UsageException {
        String home = System.getenv("GRAALVM_HOME");
        if (home != null && !home.isEmpty()) return Path.of(home);

        Path javaHome = Path.of(System.getProperty("java.home"));
        if (Files.isExecutable(javaHome.resolve("bin").resolve("native-image"))) return javaHome;

        throw new UsageException("GraalVM not found: pass --graalvm DIR or set GRAALVM_HOME");
    }

    private static void checkTrainingConfig(Path agentConfig, Path bakeDir, Path graalvm, String side) throws UsageException, IOException {
        List<Path> files;

        try (Stream<Path> stream = Files.isDirectory(agentConfig) ? Files.list(agentConfig) : Stream.empty()) {
            files = stream.filter(p -> p.getFileName().toString().endsWith(".json")).toList();
        }

        if (files.isEmpty()) {
            throw new UsageException("""
                    no training data in %s. Do a training run of the baked %s first:
                      PREBAKE_TRACE=1 JAVA=%s %s
                    Let it start, use it the way it will be used (join, explore, run your usual commands), then stop it.
                    GraalVM's agent records the reflection, resource and JNI use that native-image cannot see on its
                    own, and Prebake the classes that mods generate; every run adds to them.%s"""
                    .formatted(agentConfig, side, graalvm.resolve("bin").resolve("java"), bakeDir.resolve(BakeFiles.runScript(side)),
                            side.equals(BakeFiles.CLIENT) ? """

                    Or, more experimental: with PREBAKE_TRACE=title the client starts hidden and closes itself at the
                    title screen, and the build adds what a world needs.""" : ""));
        }

        FileTime baked = Files.getLastModifiedTime(bakeDir.resolve(BakeManifest.FILE_NAME));

        for (Path file : files) {
            if (Files.getLastModifiedTime(file).compareTo(baked) < 0) {
                System.out.println("[prebake] warning: " + file + " predates the current bake. If mods changed, delete "
                        + agentConfig + " and do a new training run.");
                break;
            }
        }
    }

    /**
     * Prebake's own image configuration, next to the training runs' ({@code reachability-metadata.json}):
     * <ul>
     *   <li>The game jar's data and assets files, by exact name. Minecraft opens its built-in data pack as a file
     *       system rooted at the resource {@code data/.mcassetsroot} and walks it, which the tracing agent does not
     *       see as resource use. Exact names rather than {@code data/**}: a glob would also pull mods' data into the
     *       embedded tree, and the game would load it a second time as part of the vanilla pack.</li>
     *   <li>The classes that mods generated in training runs, for {@link DefinedClasses} to find by name, and their
     *       index.</li>
     *   <li>{@code constructed}: classes whose constructors code calls reflectively ({@link #CLIENT_CONSTRUCTED}).</li>
     *   <li>{@code byName}: classes registered by name ({@link #classNames}).</li>
     * </ul>
     *
     * @return the number of game files embedded
     */
    static int writeImageConfig(Path dir, List<Path> gameJars, List<String> definedClasses, List<String> constructed,
            Collection<String> byName) throws IOException {
        TreeSet<String> names = new TreeSet<>();

        for (Path jar : gameJars) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                zip.stream()
                        .filter(e -> !e.isDirectory())
                        .map(ZipEntry::getName)
                        .filter(n -> (n.startsWith("data/") || n.startsWith("assets/")) && !n.endsWith(".class"))
                        .filter(n -> n.chars().noneMatch(c -> c == '*' || c == '?' || c == '{' || c == '[' || c == '\\' || c == '"'))
                        .forEach(names::add);
            }
        }

        int gameFiles = names.size();
        if (!definedClasses.isEmpty()) names.add(DefinedClasses.INDEX);

        StringBuilder json = new StringBuilder("{\n  \"resources\": [\n");
        int i = 0;

        for (String name : names) {
            json.append("    {\"glob\": \"").append(name).append("\"}").append(++i < names.size() ? ",\n" : "\n");
        }

        json.append("  ]");

        TreeSet<String> types = new TreeSet<>(definedClasses);
        types.addAll(byName);
        types.removeAll(constructed);
        List<String> reflection = new ArrayList<>();
        for (String name : constructed) {
            reflection.add("{\"type\": \"" + name + "\", \"allDeclaredConstructors\": true, \"allPublicConstructors\": true}");
        }
        for (String name : types) reflection.add("{\"type\": \"" + name + "\"}");

        if (!reflection.isEmpty()) {
            json.append(",\n  \"reflection\": [\n    ").append(String.join(",\n    ", reflection)).append("\n  ]");
        }

        json.append("\n}\n");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("reachability-metadata.json"), json, StandardCharsets.UTF_8);
        return gameFiles;
    }

    /** The class path's classes: each jar's class files (internal names), and what each class links to. */
    record ClassPathScan(Map<String, List<String>> classesByJar, Map<String, ClassLinks> links) {
        static ClassPathScan of(String classPath) throws IOException {
            Map<String, String> names = new HashMap<>();
            UnaryOperator<String> intern = name -> names.computeIfAbsent(name, n -> n);
            Map<String, List<String>> classesByJar = new LinkedHashMap<>();
            Map<String, ClassLinks> links = new HashMap<>();

            for (String entry : classPath.split(File.pathSeparator)) {
                Path jar = Path.of(entry);
                if (!Files.isRegularFile(jar)) continue;
                List<String> classes = new ArrayList<>();

                try (ZipFile zip = new ZipFile(jar.toFile())) {
                    for (ZipEntry e : Collections.list(zip.entries())) {
                        String n = e.getName();
                        if (!n.endsWith(".class") || n.startsWith("META-INF/")) continue;
                        if (n.endsWith("module-info.class") || n.endsWith("package-info.class")) continue;
                        String name = intern.apply(n.substring(0, n.length() - ".class".length()));
                        classes.add(name);
                        if (links.containsKey(name)) continue; // the first on the class path wins, as when loading

                        try (InputStream in = zip.getInputStream(e)) {
                            links.put(name, ClassLinks.read(in.readAllBytes(), intern));
                        } catch (IOException | RuntimeException unreadable) {
                            // Not a class file this reader understands: it is left out of the check.
                        }
                    }
                }

                classesByJar.put(entry, classes);
            }

            return new ClassPathScan(classesByJar, links);
        }
    }

    /**
     * The classes in the class path's jars by binary name, to register by name after a training run that stopped at
     * the title screen. Mods look up the game's classes and their methods reflectively, and an image only answers for
     * registered classes: Lithium, for one, checks which entity classes override a method, and an unregistered class
     * seems to override nothing, which Lithium treats as a bug (the world does not load). Registering a class by name
     * adds its name and its members' signatures to the image, not their code.
     * <p>Not ICU's ({@value #ICU}), Minecraft's Unicode library: most of it is locale data (holiday tables, calendars)
     * that the game never uses, and that native-image could not build in when asked for all of it. Not
     * {@code excluded} ({@link #unbuildable}).
     */
    static List<String> classNames(ClassPathScan scan, Set<String> excluded) {
        TreeSet<String> names = new TreeSet<>();

        for (List<String> classes : scan.classesByJar().values()) {
            for (String name : classes) {
                if (!name.startsWith(ICU) && !excluded.contains(name)) names.add(name.replace('/', '.'));
            }
        }

        return new ArrayList<>(names);
    }

    /**
     * Classes that native-image cannot compile, which a title-screen build therefore neither registers by name nor
     * compiles whole (internal names). Mods carry code for optional libraries that a pack may not have, which the JVM
     * never loads; native-image compiles what it is given, and tolerates missing classes, except where it looks up a
     * class's fields while compiling code that uses a field updater or an Unsafe field offset: the JVM then resolves
     * the types of all that class's fields, and a missing one fails the build (seen with a scheduler library in a
     * lighting mod, whose field types come from RxJava). So: the classes that use those ({@link #FIELD_LOOKUPS}) and
     * name a class with a field whose type is missing or cannot load (its supertypes missing), and every class that
     * uses one of those, since compiling it reaches the first.
     *
     * @param jdkPackages the JDK's packages (internal form), whose classes count as present
     */
    static Set<String> unbuildable(ClassPathScan scan, Set<String> jdkPackages) {
        Map<String, ClassLinks> links = scan.links();
        Map<String, Boolean> loadable = new HashMap<>();
        Set<String> unbuildable = new HashSet<>();

        for (ClassLinks c : links.values()) {
            if (!usesAny(c, FIELD_LOOKUPS)) continue;

            for (String named : c.references()) {
                ClassLinks target = links.get(named);
                if (target != null && hasBrokenField(target, links, jdkPackages, loadable)) {
                    unbuildable.add(c.name());
                    break;
                }
            }
        }

        // Every class that uses one of them, until none is added.
        for (boolean added = !unbuildable.isEmpty(); added; ) {
            added = false;

            for (ClassLinks c : links.values()) {
                if (unbuildable.contains(c.name())) continue;

                for (String named : c.references()) {
                    if (unbuildable.contains(named)) {
                        unbuildable.add(c.name());
                        added = true;
                        break;
                    }
                }
            }
        }

        return unbuildable;
    }

    private static boolean usesAny(ClassLinks c, Set<String> classes) {
        for (String named : c.references()) if (classes.contains(named)) return true;
        return false;
    }

    private static boolean hasBrokenField(ClassLinks c, Map<String, ClassLinks> links, Set<String> jdkPackages,
            Map<String, Boolean> loadable) {
        for (String type : c.fieldTypes()) if (!loadable(type, links, jdkPackages, loadable)) return true;
        return false;
    }

    /** Whether the class is on the class path or in the JDK, and so are its supertypes. */
    private static boolean loadable(String name, Map<String, ClassLinks> links, Set<String> jdkPackages,
            Map<String, Boolean> memo) {
        Boolean known = memo.get(name);
        if (known != null) return known;
        ClassLinks c = links.get(name);
        int slash = name.lastIndexOf('/');
        if (c == null) {
            boolean jdk = jdkPackages.contains(slash < 0 ? "" : name.substring(0, slash));
            memo.put(name, jdk);
            return jdk;
        }

        memo.put(name, true); // a cycle in the supertypes would be a broken class path anyway
        for (String supertype : c.supertypes()) {
            if (!loadable(supertype, links, jdkPackages, memo)) {
                memo.put(name, false);
                return false;
            }
        }

        return true;
    }

    /** The packages of the JDK running Prebake, in internal form. */
    static Set<String> jdkPackages() {
        Set<String> packages = new HashSet<>();
        for (ModuleReference module : ModuleFinder.ofSystem().findAll()) {
            for (String p : module.descriptor().packages()) packages.add(p.replace('.', '/'));
        }
        return packages;
    }

    /**
     * The class path's mod jars: those with a {@code fabric.mod.json}, except Fabric Loader's own. Their code is
     * compiled in whole after a training run that stopped at the title screen, since much of it only runs in a world.
     * Not jars whose path has a comma, which native-image's option would split.
     */
    static List<String> modJars(String classPath) throws IOException {
        List<String> jars = new ArrayList<>();

        for (String entry : classPath.split(File.pathSeparator)) {
            Path jar = Path.of(entry);
            if (!Files.isRegularFile(jar)) continue;

            try (ZipFile zip = new ZipFile(jar.toFile())) {
                if (zip.getEntry("fabric.mod.json") == null) continue;
                if (zip.getEntry("net/fabricmc/loader/impl/FabricLoaderImpl.class") != null) continue;
            }

            if (entry.contains(",")) {
                System.out.println("[prebake] warning: not compiling " + jar.getFileName() + " in whole: its path has a comma");
                continue;
            }

            jars.add(entry);
        }

        return jars;
    }

    /**
     * Copies the classes that training runs saw mods generate ({@link BakeFiles#DEFINED_CLASSES_DIR}) to a class
     * directory for the image, with their index ({@link DefinedClasses#INDEX}).
     *
     * @return their binary names
     */
    static List<String> writeDefinedClasses(Path recorded, Path target) throws IOException {
        deleteRecursively(target);
        if (!Files.isDirectory(recorded)) return List.of();

        List<Path> files;
        try (Stream<Path> walk = Files.walk(recorded)) {
            files = walk.filter(f -> f.getFileName().toString().endsWith(".class") && Files.isRegularFile(f)).sorted().toList();
        }

        List<String> names = new ArrayList<>();
        StringBuilder index = new StringBuilder("# Classes that mods generated in training runs: binary name, SHA-256 of the bytes\n");

        for (Path file : files) {
            byte[] bytes = Files.readAllBytes(file);
            String name = DefinedClasses.binaryName(bytes);
            Path copy = target.resolve(name.replace('.', '/') + ".class");
            Files.createDirectories(copy.getParent());
            Files.write(copy, bytes);
            names.add(name);
            index.append(DefinedClasses.indexLine(name, bytes)).append('\n');
        }

        if (names.isEmpty()) return names;
        Path indexFile = target.resolve(DefinedClasses.INDEX);
        Files.createDirectories(indexFile.getParent());
        Files.writeString(indexFile, index, StandardCharsets.UTF_8);
        return names;
    }

    /**
     * The class path to build the image from: the baked one, except that some jars are replaced by copies without
     * classes the image cannot use. The run script keeps the original jars, which is what Fabric Loader sees.
     * <ul>
     *   <li>Pre-Java 5 {@code package-info} classes (JOML's are compiled for Java 1.2): native-image defines every
     *       package-info class while scanning the class path, the JVM refuses those, and the build aborts. They only
     *       carry package annotations.</li>
     *   <li>LWJGL's Java 22+ variants in its multi-release jar: on those versions LWJGL calls native code through
     *       bindings that it generates as hidden classes at run time, which an image cannot define. Without them the
     *       image uses LWJGL's JNI implementation, which LWJGL supports in native images.</li>
     * </ul>
     */
    static String imageClassPath(String classPath, Path dir) throws IOException {
        deleteRecursively(dir);
        List<String> entries = new ArrayList<>();
        int copies = 0;

        for (String entry : classPath.split(File.pathSeparator)) {
            Path jar = Path.of(entry);
            Set<String> oldPackageInfos = Files.isRegularFile(jar) ? oldPackageInfos(jar) : Set.of();
            Set<String> lwjglVariants = Files.isRegularFile(jar) ? lwjglForeignVariants(jar) : Set.of();
            Set<String> drop = new TreeSet<>(oldPackageInfos);
            drop.addAll(lwjglVariants);

            if (drop.isEmpty()) {
                entries.add(entry);
                continue;
            }

            Files.createDirectories(dir);
            Path copy = dir.resolve(++copies + "-" + jar.getFileName());
            copyWithout(jar, copy, drop);
            entries.add(copy.toString());
            if (!oldPackageInfos.isEmpty()) {
                System.out.println("[prebake] " + jar.getFileName() + ": building from a copy without " + oldPackageInfos.size()
                        + " pre-Java 5 package-info classes, which native-image cannot load");
            }
            if (!lwjglVariants.isEmpty()) {
                System.out.println("[prebake] " + jar.getFileName() + ": building from a copy without its " + lwjglVariants.size()
                        + " Java 22+ classes, so that LWJGL calls native code through JNI rather than generated classes");
            }
        }

        return String.join(File.pathSeparator, entries);
    }

    private static Set<String> oldPackageInfos(Path jar) throws IOException {
        Set<String> names = new TreeSet<>();

        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (!entry.getName().endsWith("package-info.class")) continue;

                try (InputStream in = zip.getInputStream(entry)) {
                    byte[] header = in.readNBytes(8);
                    int major = header.length == 8 ? ((header[6] & 0xff) << 8) | (header[7] & 0xff) : 0;
                    if (major < JAVA_5) names.add(entry.getName());
                }
            }
        } catch (ZipException e) {
            return Set.of(); // not a jar
        }

        return names;
    }

    /** LWJGL's classes for Java 22 and later in a multi-release jar: {@code META-INF/versions/N/org/lwjgl/...}. */
    static Set<String> lwjglForeignVariants(Path jar) throws IOException {
        Set<String> names = new TreeSet<>();

        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (ZipEntry entry : Collections.list(zip.entries())) {
                String name = entry.getName();
                if (!name.startsWith(VERSIONS) || entry.isDirectory()) continue;

                int slash = name.indexOf('/', VERSIONS.length());
                if (slash < 0 || !name.startsWith("org/lwjgl/", slash + 1)) continue;

                try {
                    if (Integer.parseInt(name.substring(VERSIONS.length(), slash)) >= FOREIGN_API) names.add(name);
                } catch (NumberFormatException e) {
                    // not a version folder
                }
            }
        } catch (ZipException e) {
            return Set.of(); // not a jar
        }

        return names;
    }

    private static void copyWithout(Path source, Path target, Set<String> drop) throws IOException {
        try (ZipFile zip = new ZipFile(source.toFile());
             ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(target))) {
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (drop.contains(entry.getName())) continue;

                ZipEntry copy = new ZipEntry(entry.getName());
                copy.setTime(entry.getTime());
                out.putNextEntry(copy);

                try (InputStream in = zip.getInputStream(entry)) {
                    in.transferTo(out);
                }

                out.closeEntry();
            }
        }
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) return;

        try (Stream<Path> walk = Files.walk(path)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    private static Path writeRunScript(Path serverDir, Path bakeDir, BakedSetup setup, boolean client, List<String> gameArgs)
            throws IOException {
        StringBuilder properties = new StringBuilder();

        setup.properties().forEach((key, value) -> {
            if (key.equals("prebake.bakeDir")) return; // replaced below by the native directory's snapshot
            properties.append("  ").append(BakeFiles.shellQuote("-D" + key + "=" + value)).append(" \\\n");
        });
        properties.append("  ").append(BakeFiles.shellQuote("-D" + RuntimeClassPath.PROPERTY + "=" + setup.classPath())).append(" \\\n");

        String script = """
                #!/usr/bin/env bash
                # Generated by prebake native. Starts the native executable built from the baked %7$s.
                #
                #   ./%1$s [game args]              start (game args default to the bake's)
                #   NATIVE_OPTS="-Xmx4G" ./%1$s     runtime options: -Xmx, -Xms, -Xmn, -D... (default: %9$s)
                #
                # The executable contains the classes of the bake it was built from and refuses to start if the
                # mods changed. Then run prebake bake, a PREBAKE_TRACE=1 training run and prebake native again.
                # Mod jars and the game jar stay in use: Fabric Loader reads metadata and resources from them.
                set -euo pipefail

                bake_dir=%2$s
                cd %3$s

                if [ "$#" -eq 0 ]; then set -- %8$s; fi

                # NATIVE_OPTS is split into words on purpose.
                # shellcheck disable=SC2086
                exec "$bake_dir/%4$s/%5$s" ${NATIVE_OPTS-%10$s} \\
                  -Dprebake.bakeDir="$bake_dir/%4$s" \\
                %6$s  "$@"
                """.formatted(
                client ? CLIENT_RUN_SCRIPT : BakeFiles.NATIVE_RUN_SCRIPT,
                BakeFiles.shellQuote(bakeDir.toString()),
                BakeFiles.shellQuote(serverDir.toString()),
                BakeFiles.NATIVE_DIR,
                client ? CLIENT_EXECUTABLE : EXECUTABLE,
                properties,
                client ? "client" : "server",
                String.join(" ", gameArgs.stream().map(BakeFiles::shellQuote).toList()),
                // A client's JAVA_OPTS are JVM options (ZGC and the like) that the image does not take.
                client ? "-Xmx4G" : "$JAVA_OPTS",
                client ? "-Xmx4G" : "${JAVA_OPTS:-}");

        Path target = bakeDir.resolve(client ? CLIENT_RUN_SCRIPT : BakeFiles.NATIVE_RUN_SCRIPT);
        Files.writeString(target, script, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwxr-xr-x"));
        return target;
    }

    private static String value(List<String> args, int index, String option) throws UsageException {
        if (index >= args.size()) throw new UsageException(option + " needs a value");
        return args.get(index);
    }

    /** The class path and system properties of a baked launch, read back from its argument file. */
    record BakedSetup(String classPath, Map<String, String> properties) {
        static BakedSetup read(Path argsFile) throws IOException, UsageException {
            List<String> args = ArgFiles.parse(Files.readString(argsFile, StandardCharsets.UTF_8));
            String classPath = null;
            Map<String, String> properties = new LinkedHashMap<>();

            for (int i = 0; i < args.size(); i++) {
                String arg = args.get(i);

                if ((arg.equals("-cp") || arg.equals("-classpath") || arg.equals("--class-path")) && i + 1 < args.size()) {
                    classPath = args.get(++i);
                } else if (arg.startsWith("-D")) {
                    int eq = arg.indexOf('=');
                    if (eq < 0) properties.put(arg.substring(2), "");
                    else properties.put(arg.substring(2, eq), arg.substring(eq + 1));
                }
            }

            if (classPath == null) throw new UsageException(argsFile + " has no class path; run prebake bake again");
            return new BakedSetup(classPath, properties);
        }

        /** The original game jars (fabric.gameJarPath), whose resources are the same as the remapped ones'. */
        List<Path> gameJars() {
            String value = properties.get("fabric.gameJarPath");
            if (value == null || value.isEmpty()) return List.of();
            return Stream.of(value.split(File.pathSeparator)).map(Path::of).toList();
        }
    }
}
