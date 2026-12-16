package prebake.cli;

import prebake.runtime.BakeManifest;
import prebake.runtime.ClassPathSubstitutes;
import prebake.runtime.RuntimeClassPath;
import prebake.util.ArgFiles;
import prebake.util.BakeFiles;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * {@code prebake native}: compiles a baked server into a native executable with GraalVM native-image.
 *
 * <p>Baking is what makes this possible: native-image needs every class up front and cannot follow a custom class
 * loader such as Knot, while a baked server is plain classes on a flat class path. What native-image cannot see
 * statically (reflection, resources, JNI, proxies) comes from training runs of the baked server under GraalVM's
 * tracing agent ({@code PREBAKE_TRACE=1 run-server.sh}).
 *
 * <p>Writes {@code native/server} and {@code run-native.sh} in the bake directory.
 */
final class NativeCommand {
    static final String MAIN_CLASS = "prebake.runtime.BakedServerMain";
    static final String EXECUTABLE = "server";
    static final String PREBAKE_CONFIG_DIR = "prebake-config";
    static final String IMAGE_CLASSPATH_DIR = "image-classpath";
    /** Class file major version of Java 5, the first with package-info classes. */
    private static final int JAVA_5 = 49;

    private NativeCommand() {
    }

    static int run(List<String> args) throws UsageException, IOException, InterruptedException {
        Path serverDir = null;
        Path bakeDir = null;
        Path graalvm = null;
        List<String> extraArgs = new ArrayList<>();

        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);

            switch (arg) {
                case "--server-dir" -> serverDir = Path.of(value(args, ++i, arg));
                case "--bake-dir" -> bakeDir = Path.of(value(args, ++i, arg));
                case "--graalvm" -> graalvm = Path.of(value(args, ++i, arg));
                case "--native-image-arg" -> extraArgs.add(value(args, ++i, arg));
                default -> throw new UsageException("unknown option '" + arg + "'");
            }
        }

        if (serverDir == null) throw new UsageException("--server-dir is required");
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
        if (!BakeFiles.SERVER.equals(manifest.side())) {
            throw new UsageException("the bake in " + bakeDir + " is for the " + manifest.side() + "; native builds support dedicated servers only");
        }

        BakedSetup setup = BakedSetup.read(bakeDir.resolve(BakeFiles.ARGS_FILE));
        Path nativeDir = bakeDir.resolve(BakeFiles.NATIVE_DIR);
        Path agentConfig = bakeDir.resolve(BakeFiles.AGENT_CONFIG_DIR);
        checkTrainingConfig(agentConfig, bakeDir, graalvm);

        Path prebakeConfig = nativeDir.resolve(PREBAKE_CONFIG_DIR);
        int resources = writeGameResourceConfig(prebakeConfig, setup.gameJars());

        List<String> imageArgs = new ArrayList<>();
        imageArgs.add("-cp");
        imageArgs.add(imageClassPath(setup.classPath(), nativeDir.resolve(IMAGE_CLASSPATH_DIR)));
        imageArgs.add("-o");
        imageArgs.add(nativeDir.resolve(EXECUTABLE).toString());
        // netty-codec-http asks for all of Netty at build time; Netty's static loggers would then capture Log4j
        // loggers, which belong to run time. Minecraft's own use of Netty is all run time anyway.
        imageArgs.add("--initialize-at-run-time=io.netty");
        // Minecraft defines JFR events (and 1.21.x registers one while loading the world); it also has /jfr.
        imageArgs.add("--enable-monitoring=jfr");
        // Images only open file and resource URLs unless told otherwise, and an online server talks to Mojang's
        // services over HTTPS: player authentication, and the keys that check chat signatures. Authlib 10 (Minecraft
        // 26.3) turns the refused URL into an Error that its fetch task does not catch, after which the server
        // thread waits forever for the services' key set on its first status update.
        imageArgs.add("--enable-url-protocols=http,https");
        // Fabric API event invokers without class generation (see prebake.nativeimage).
        imageArgs.add("--features=prebake.nativeimage.PrebakeFeature");
        imageArgs.add("-H:+UnlockExperimentalVMOptions");
        imageArgs.add("-H:ConfigurationFileDirectories=" + agentConfig + "," + prebakeConfig);
        imageArgs.add("-H:+ReportExceptionStackTraces");
        // OSHI (Minecraft's system report) decodes with charsets that are not in an image by default.
        imageArgs.add("-H:+AddAllCharsets");
        imageArgs.add("-H:-UnlockExperimentalVMOptions");
        imageArgs.addAll(extraArgs);
        imageArgs.add(MAIN_CLASS);

        Path argsFile = nativeDir.resolve("native-image.args");
        Files.writeString(argsFile, ArgFiles.format(imageArgs), StandardCharsets.UTF_8);

        System.out.println("[prebake] building a native executable for " + serverDir);
        System.out.println("[prebake] " + resources + " game data files embedded; native-image arguments: " + argsFile);

        Process process = new ProcessBuilder(nativeImage.toString(), "@" + argsFile)
                .directory(nativeDir.toFile())
                .inheritIO()
                .start();
        int status = process.waitFor();
        if (status != 0) return status;

        // The executable holds this bake's classes: snapshot the files the launcher checks them against, so a
        // later re-bake cannot make a stale executable look current.
        for (String name : List.of(BakeManifest.FILE_NAME, ClassPathSubstitutes.FILE_NAME, BakeFiles.MIXIN_PLUGINS)) {
            Path file = bakeDir.resolve(name);
            if (Files.exists(file)) Files.copy(file, nativeDir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
        }

        Path runScript = writeRunScript(serverDir, bakeDir, setup);
        System.out.println("[prebake] done. Start the native server with " + runScript);
        return 0;
    }

    private static Path defaultGraalvm() throws UsageException {
        String home = System.getenv("GRAALVM_HOME");
        if (home != null && !home.isEmpty()) return Path.of(home);

        Path javaHome = Path.of(System.getProperty("java.home"));
        if (Files.isExecutable(javaHome.resolve("bin").resolve("native-image"))) return javaHome;

        throw new UsageException("GraalVM not found: pass --graalvm DIR or set GRAALVM_HOME");
    }

    private static void checkTrainingConfig(Path agentConfig, Path bakeDir, Path graalvm) throws UsageException, IOException {
        List<Path> files;

        try (Stream<Path> stream = Files.isDirectory(agentConfig) ? Files.list(agentConfig) : Stream.empty()) {
            files = stream.filter(p -> p.getFileName().toString().endsWith(".json")).toList();
        }

        if (files.isEmpty()) {
            throw new UsageException("""
                    no training data in %s. Do a training run of the baked server first:
                      PREBAKE_TRACE=1 JAVA=%s %s
                    Let it start, use it the way it will be used (join, explore, run your usual commands), then stop it
                    with 'stop'. GraalVM's agent records the reflection, resource and JNI use that native-image cannot
                    see on its own; every run adds to it."""
                    .formatted(agentConfig, graalvm.resolve("bin").resolve("java"), bakeDir.resolve(BakeFiles.RUN_SCRIPT)));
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
     * Embeds the game jar's data and assets files, by exact name. Minecraft opens its built-in data pack as a file
     * system rooted at the resource {@code data/.mcassetsroot} and walks it, which the tracing agent does not see
     * as resource use. Exact names rather than {@code data/**}: a glob would also pull mods' data into the
     * embedded tree, and the game would load it a second time as part of the vanilla pack.
     */
    static int writeGameResourceConfig(Path dir, List<Path> gameJars) throws IOException {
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

        StringBuilder json = new StringBuilder("{\n  \"resources\": [\n");
        int i = 0;

        for (String name : names) {
            json.append("    {\"glob\": \"").append(name).append("\"}").append(++i < names.size() ? ",\n" : "\n");
        }

        json.append("  ]\n}\n");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("reachability-metadata.json"), json, StandardCharsets.UTF_8);
        return names.size();
    }

    /**
     * The class path to build the image from: the baked one, except that jars with pre-Java 5 {@code package-info}
     * classes (JOML's are compiled for Java 1.2) are replaced by copies without them. native-image defines every
     * package-info class while scanning the class path, the JVM refuses those, and the build aborts. They only
     * carry package annotations. The run script keeps the original jars, which is what Fabric Loader sees.
     */
    static String imageClassPath(String classPath, Path dir) throws IOException {
        deleteRecursively(dir);
        List<String> entries = new ArrayList<>();
        int copies = 0;

        for (String entry : classPath.split(File.pathSeparator)) {
            Path jar = Path.of(entry);
            Set<String> drop = Files.isRegularFile(jar) ? oldPackageInfos(jar) : Set.of();

            if (drop.isEmpty()) {
                entries.add(entry);
                continue;
            }

            Files.createDirectories(dir);
            Path copy = dir.resolve(++copies + "-" + jar.getFileName());
            copyWithout(jar, copy, drop);
            entries.add(copy.toString());
            System.out.println("[prebake] " + jar.getFileName() + ": building from a copy without " + drop.size()
                    + " pre-Java 5 package-info classes, which native-image cannot load");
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

    private static Path writeRunScript(Path serverDir, Path bakeDir, BakedSetup setup) throws IOException {
        StringBuilder properties = new StringBuilder();

        setup.properties().forEach((key, value) -> {
            if (key.equals("prebake.bakeDir")) return; // replaced below by the native directory's snapshot
            properties.append("  ").append(BakeFiles.shellQuote("-D" + key + "=" + value)).append(" \\\n");
        });
        properties.append("  ").append(BakeFiles.shellQuote("-D" + RuntimeClassPath.PROPERTY + "=" + setup.classPath())).append(" \\\n");

        String script = """
                #!/usr/bin/env bash
                # Generated by prebake native. Starts the native executable built from the baked server.
                #
                #   ./%1$s [game args]              start (game args default to "nogui")
                #   NATIVE_OPTS="-Xmx4G" ./%1$s     runtime options: -Xmx, -Xms, -Xmn, -D... (default: $JAVA_OPTS)
                #
                # The executable contains the classes of the bake it was built from and refuses to start if the
                # mods changed. Then run prebake bake, a PREBAKE_TRACE=1 training run and prebake native again.
                # Mod jars and the game jar stay in use: Fabric Loader reads metadata and resources from them.
                set -euo pipefail

                bake_dir=%2$s
                cd %3$s

                if [ "$#" -eq 0 ]; then set -- nogui; fi

                # NATIVE_OPTS is split into words on purpose.
                # shellcheck disable=SC2086
                exec "$bake_dir/%4$s/%5$s" ${NATIVE_OPTS-${JAVA_OPTS:-}} \\
                  -Dprebake.bakeDir="$bake_dir/%4$s" \\
                %6$s  "$@"
                """.formatted(
                BakeFiles.NATIVE_RUN_SCRIPT,
                BakeFiles.shellQuote(bakeDir.toString()),
                BakeFiles.shellQuote(serverDir.toString()),
                BakeFiles.NATIVE_DIR,
                EXECUTABLE,
                properties);

        Path target = bakeDir.resolve(BakeFiles.NATIVE_RUN_SCRIPT);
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
