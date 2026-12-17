package prebake.cli;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;

import prebake.runtime.LiveMixins;
import prebake.util.ArgFiles;
import prebake.util.BakeFiles;
import prebake.util.CrashReporters;
import prebake.util.ToolJar;

/**
 * {@code prebake bake}: starts a JVM set up like a Fabric launch of a dedicated server or a client (same loader,
 * libraries, game jar, JVM and game arguments, working directory), but with {@link prebake.baker.BakerMain} as the
 * main class instead of Knot's.
 */
final class BakeCommand {
    private BakeCommand() {
    }

    /**
     * What a normal Fabric launch of the install looks like.
     *
     * @param classPath       the JVM class path without the game jar (which Fabric is given by path)
     * @param jvmArgs         JVM arguments the launcher passes (none for a server)
     * @param defaultJavaOpts heap and GC options the launcher uses unless the player set their own
     * @param gameArgs        game arguments
     */
    private record Launch(String side, Path workDir, Path gameJar, List<Path> classPath, List<String> jvmArgs,
                          List<String> defaultJavaOpts, List<String> gameArgs) {
    }

    static int run(List<String> args) throws UsageException, IOException, InterruptedException {
        Path serverDir = null;
        Path clientDir = null;
        String version = null;
        String username = null;
        Path out = null;
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> extraJvmArgs = new ArrayList<>();
        boolean keepGoing = false;
        String ignoreMixins = System.getProperty(LiveMixins.PROPERTY);

        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);

            switch (arg) {
                case "--server-dir" -> serverDir = Path.of(value(args, ++i, arg));
                case "--client-dir" -> clientDir = Path.of(value(args, ++i, arg));
                case "--version" -> version = value(args, ++i, arg);
                case "--username" -> username = value(args, ++i, arg);
                case "--out" -> out = Path.of(value(args, ++i, arg));
                case "--java" -> java = value(args, ++i, arg);
                case "--jvm-arg" -> extraJvmArgs.add(value(args, ++i, arg));
                case "--keep-going" -> keepGoing = true;
                case "--ignore-mixins" -> ignoreMixins = value(args, ++i, arg);
                default -> throw new UsageException("unknown option '" + arg + "'");
            }
        }

        if ((serverDir == null) == (clientDir == null)) throw new UsageException("give one of --server-dir and --client-dir");
        if (serverDir != null && (version != null || username != null)) {
            throw new UsageException("--version and --username are options for --client-dir");
        }

        ClientInstall client = null;
        Launch launch;

        if (serverDir != null) {
            FabricServerInstall install = FabricServerInstall.open(serverDir);
            launch = new Launch(BakeFiles.SERVER, install.dir(), install.serverJar(), install.loaderClassPath(),
                    List.of(), List.of(), List.of("nogui"));
        } else {
            client = ClientInstall.open(clientDir, version, username != null ? username : ClientInstall.DEFAULT_USERNAME);

            if (!client.isFabric()) {
                throw new UsageException("version " + client.versionId() + " is not a Fabric client (main class "
                        + client.mainClass() + ", expected " + ClientInstall.KNOT_CLIENT + ")");
            }

            client.warnings().forEach(warning -> System.out.println("[prebake] warning: " + warning));
            Files.createDirectories(ClientInstall.nativesDirectory(client.gameDir(), client.versionId()));
            launch = new Launch(BakeFiles.CLIENT, client.gameDir(), client.clientJar(), client.libraries(),
                    client.jvmArgs(), client.defaultJavaOpts(), client.gameArgs());
        }

        Path toolJar = locateToolJar();
        out = (out != null ? out : launch.workDir().resolve("prebake")).toAbsolutePath().normalize();
        Files.createDirectories(out);

        List<String> classPath = new ArrayList<>();
        classPath.add(toolJar.toString());
        launch.classPath().forEach(p -> classPath.add(p.toString()));

        List<String> command = new ArrayList<>();
        command.add(java);
        command.addAll(launch.jvmArgs());
        command.addAll(extraJvmArgs);
        // Records classes that mixin tooling defines while applying mixins (see DefinedClassRecorder).
        command.add("-javaagent:" + toolJar + "=bake");
        LiveMixins.Names liveMixins = LiveMixins.Names.parse(ignoreMixins);
        if (!liveMixins.isEmpty()) command.add("-D" + LiveMixins.PROPERTY + "=" + liveMixins.format());
        command.add("-Dfabric.gameJarPath=" + launch.gameJar());
        // Without this, Fabric would classify prebake.jar as a game library and put it on Knot's class path.
        command.add("-Dfabric.systemLibraries=" + toolJar);
        command.add("-cp");
        command.add(String.join(File.pathSeparator, classPath));
        command.add("prebake.baker.BakerMain");
        command.add("--out");
        command.add(out.toString());
        command.add("--tool-jar");
        command.add(toolJar.toString());
        command.add("--side");
        command.add(launch.side());

        for (String arg : launch.jvmArgs()) {
            command.add("--launch-jvm-arg");
            command.add(arg);
        }

        for (String arg : launch.defaultJavaOpts()) {
            command.add("--default-java-opt");
            command.add(arg);
        }

        if (keepGoing) command.add("--keep-going");
        command.add("--");
        command.addAll(launch.gameArgs()); // as Fabric would see them on a normal launch

        System.out.println("[prebake] baking the " + launch.side() + " in " + launch.workDir()
                + (client != null ? " (version " + client.versionId() + ")" : ""));
        System.out.println("[prebake] output: " + out);

        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(launch.workDir().toFile()) // Fabric resolves mods/, config/ and .fabric/ against the working directory
                .inheritIO();
        CrashReporters.turnOff(builder.environment());
        Process process = builder.start();

        int status = process.waitFor();

        if (status == 0 && client != null) {
            Path script = writeKnotClientScript(out, java, client);
            System.out.println("[prebake] the same client on Knot (normal Fabric), for comparison: " + script);
        }

        return status;
    }

    /** A script that starts the client the way a launcher would, on Knot. Fabric servers have their own launch jar. */
    private static Path writeKnotClientScript(Path out, String java, ClientInstall client) throws IOException {
        List<String> jvmArgs = new ArrayList<>(client.jvmArgs());
        jvmArgs.add("-cp");
        jvmArgs.add(String.join(File.pathSeparator, client.launchClassPath().stream().map(Path::toString).toList()));
        Files.writeString(out.resolve(BakeFiles.KNOT_CLIENT_ARGS_FILE), ArgFiles.format(jvmArgs), StandardCharsets.UTF_8);

        String script = """
                #!/usr/bin/env bash
                # Generated by prebake bake: the client on Knot (normal Fabric, nothing baked), launched as the Minecraft
                # launcher would launch version %s, for comparison with run-client.sh.
                #
                #   ./%s [extra game args]
                #   JAVA=/path/to/java JAVA_OPTS="-Xmx4G" ./%s   (JAVA_OPTS replaces the launcher's default JVM options)
                set -euo pipefail

                bake_dir=%s
                cd %s

                if [ -n "${JAVA_OPTS+x}" ]; then read -ra java_opts <<<"$JAVA_OPTS"; else java_opts=(%s); fi

                exec "${JAVA:-%s}" ${java_opts[@]+"${java_opts[@]}"} "@$bake_dir/%s" %s %s "$@"
                """.formatted(
                client.versionId(),
                BakeFiles.KNOT_CLIENT_RUN_SCRIPT, BakeFiles.KNOT_CLIENT_RUN_SCRIPT,
                BakeFiles.shellQuote(out.toString()),
                BakeFiles.shellQuote(client.gameDir().toString()),
                quoteAll(client.defaultJavaOpts()),
                java,
                BakeFiles.KNOT_CLIENT_ARGS_FILE,
                client.mainClass(),
                quoteAll(client.gameArgs()));

        Path target = out.resolve(BakeFiles.KNOT_CLIENT_RUN_SCRIPT);
        Files.writeString(target, script, StandardCharsets.UTF_8);

        try {
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (UnsupportedOperationException e) {
            // Not a POSIX file system; the script is still usable through bash.
        }

        return target;
    }

    static String quoteAll(List<String> values) {
        return String.join(" ", values.stream().map(BakeFiles::shellQuote).toList());
    }

    private static Path locateToolJar() throws IOException {
        try {
            return ToolJar.locate(Main.class);
        } catch (URISyntaxException e) {
            throw new IOException("cannot determine the location of prebake.jar", e);
        }
    }

    private static String value(List<String> args, int index, String option) throws UsageException {
        if (index >= args.size()) throw new UsageException(option + " needs a value");
        return args.get(index);
    }
}
