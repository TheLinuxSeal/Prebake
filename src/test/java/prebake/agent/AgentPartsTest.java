package prebake.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import prebake.util.EncodedArgs;

class AgentPartsTest {
    @TempDir
    Path dir;

    @Test
    void gameArgumentsSurviveTheEnvironment() {
        for (List<String> args : List.of(List.<String>of(), List.of(""), List.of("--username", "Ünïcode, comma", "", "a=b"))) {
            assertArrayEquals(args.toArray(), EncodedArgs.decode(EncodedArgs.encode(args)), args.toString());
        }
    }

    @Test
    void agentOptions() {
        assertEquals(new Agent.Options(false, List.of()), Agent.Options.parse(null));
        assertEquals(new Agent.Options(false, List.of()), Agent.Options.parse(""));
        assertEquals(new Agent.Options(true, List.of()), Agent.Options.parse("--force-rebake"));
        assertEquals(new Agent.Options(true, List.of("--other")), Agent.Options.parse(" force-rebake , --other,"));
    }

    @Test
    void bakeNeverSeesSecrets() {
        assertEquals(List.of("--username", "Steve", "--accessToken", "0", "--xuid=0", "--clientId", "0"),
                BackgroundBake.withoutSecrets(List.of("--username", "Steve", "--accessToken", "eyJ.secret", "--xuid=123", "--clientId", "abc")));
    }

    @Test
    void bakeJvmLeavesOutAgentsCachesAndPreTouch() {
        assertEquals(List.of("-Xmx6G", "-Dfoo=bar", "--add-opens=java.base/java.lang=ALL-UNNAMED"),
                BackgroundBake.bakeJvmArgs(List.of("-javaagent:/x/prebake.jar", "-Xms6G", "-Xmx6G", "-XX:+AlwaysPreTouch",
                        "-agentlib:jdwp=transport=dt_socket", "-XX:SharedArchiveFile=a.jsa", "-Dfoo=bar",
                        "--add-opens=java.base/java.lang=ALL-UNNAMED")));
    }

    @Test
    void relaunchDropsOnlyThisAgentAndAddsTheArchive() throws IOException {
        Path agentJar = Files.createFile(dir.resolve("prebake.jar"));
        LaunchInputs in = inputs(agentJar, List.of("-javaagent:prebake.jar", "-javaagent:/other/profiler.jar=x",
                "-Xshare:auto", "-Xmx4G"), List.of("--gameDir", dir.toString()));
        AgentFiles files = new AgentFiles(dir.resolve(".prebake"), "client");

        List<String> command = Relauncher.command(in, files, true);
        assertEquals("/jdk/bin/java", command.getFirst());
        assertTrue(command.contains("-javaagent:/other/profiler.jar=x"));
        assertFalse(command.contains("-javaagent:prebake.jar"));
        assertTrue(Relauncher.isOwnAgent("-javaagent:prebake.jar=--force-rebake", in));
        assertFalse(command.contains("-Xshare:auto"));
        assertTrue(command.contains("-XX:SharedArchiveFile=" + files.cdsArchive()));
        assertEquals(List.of("@" + files.argsFile(), "-Dprebake.agent=true", "prebake.runtime.BakedClientMain"),
                command.subList(command.size() - 3, command.size()));

        assertFalse(Relauncher.command(in, files, false).stream().anyMatch(arg -> arg.contains("SharedArchive")));
        assertTrue(Relauncher.command(in, files, false).contains("-Xshare:auto"));

        Map<String, String> environment = Relauncher.environment(in);
        assertArrayEquals(in.gameArgs().toArray(), EncodedArgs.decode(environment.get(EncodedArgs.ENV)));
        assertFalse(environment.containsKey("JAVA_TOOL_OPTIONS"));
    }

    @Test
    void fingerprintFollowsModsAndNamesTheChange() throws IOException {
        Path mods = Files.createDirectories(dir.resolve("mods"));
        Path sodium = Files.writeString(mods.resolve("sodium.jar"), "a");
        Files.writeString(mods.resolve(".hidden.jar"), "x");
        LaunchInputs in = inputs(Files.createFile(dir.resolve("prebake.jar")), List.of(), List.of());

        String first = Fingerprint.compute(in);
        assertEquals(first, Fingerprint.compute(in));
        assertFalse(first.contains(".hidden.jar"));

        Files.writeString(mods.resolve("lithium.jar"), "b");
        String added = Fingerprint.compute(in);
        assertEquals("mod lithium.jar was added", Fingerprint.describeChange(first, added));

        Files.writeString(sodium, "longer");
        Files.setLastModifiedTime(sodium, FileTime.fromMillis(1_000));
        String changed = Fingerprint.compute(in);
        assertNotEquals(added, changed);
        assertEquals("mod sodium.jar changed", Fingerprint.describeChange(added, changed));

        Files.delete(sodium);
        assertEquals("mod sodium.jar was removed", Fingerprint.describeChange(changed, Fingerprint.compute(in)));
    }

    @Test
    void launchInputsRoundTripWithoutSecrets() throws IOException {
        LaunchInputs in = inputs(Files.createFile(dir.resolve("prebake.jar")), List.of("-Xmx1G"), List.of("--accessToken", "secret"));
        Path file = dir.resolve("launch.properties");
        in.write(file);

        assertFalse(Files.readString(file).contains("secret"));
        LaunchInputs read = LaunchInputs.read(file);
        assertEquals(Fingerprint.compute(in), Fingerprint.compute(read));
    }

    @Test
    void neoForgeFingerprintFollowsItsLibrariesAndSettings() throws IOException {
        Path agentJar = Files.createFile(dir.resolve("prebake.jar"));
        Path neoForge = Files.createDirectories(dir.resolve("libraries/net/neoforged/neoforge/21.1.268"));
        Files.writeString(neoForge.resolve("neoforge-21.1.268-universal.jar"), "u");
        Files.writeString(neoForge.resolve("neoforge-21.1.268-server.jar"), "s");
        Files.writeString(neoForge.resolve("neoforge-21.1.268-installer.log"), "not a jar");
        Path minecraft = Files.createDirectories(dir.resolve("libraries/net/minecraft/server/1.21.1-20240808.144430"));
        Path srg = Files.writeString(minecraft.resolve("server-1.21.1-20240808.144430-srg.jar"), "m");
        Path loader = Files.writeString(dir.resolve("loader.jar"), "l");

        TreeMap<String, String> properties = new TreeMap<>(Map.of("libraryDirectory", "libraries", "--launchTarget", "forgeserver",
                "--fml.neoForgeVersion", "21.1.268", "--fml.mcVersion", "1.21.1", "--fml.neoFormVersion", "20240808.144430"));
        List<String> gameJars = LaunchInputs.neoForgeGameJars(dir, properties, "server");
        assertEquals(3, gameJars.size(), gameJars.toString());

        LaunchInputs in = neoForgeInputs(agentJar, properties, gameJars, loader);
        String first = Fingerprint.compute(in);
        assertTrue(first.contains("loader\tneoforge\n"));
        assertTrue(first.contains("library\t" + srg));

        Files.writeString(srg, "changed");
        String changed = Fingerprint.compute(in);
        assertEquals("game or loader library " + srg.getFileName() + " changed", Fingerprint.describeChange(first, changed));

        Path fmlConfig = Files.writeString(Files.createDirectories(dir.resolve("config")).resolve("fml.toml"), "dependencyOverrides = {}");
        String withConfig = Fingerprint.compute(in);
        assertEquals("fml.toml changed", Fingerprint.describeChange(changed, withConfig));
        // FML saves it at every start; only its content counts.
        Files.setLastModifiedTime(fmlConfig, FileTime.fromMillis(1_000_000));
        assertEquals(withConfig, Fingerprint.compute(in));

        properties.put("--fml.neoForgeVersion", "21.1.269");
        assertEquals("the option --fml.neoForgeVersion changed",
                Fingerprint.describeChange(withConfig, Fingerprint.compute(neoForgeInputs(agentJar, properties, gameJars, loader))));

        Path file = dir.resolve("launch.properties");
        in.write(file);
        LaunchInputs read = LaunchInputs.read(file);
        assertEquals(Loader.NEOFORGE, read.loader());
        assertEquals(Fingerprint.compute(in), Fingerprint.compute(read));
        assertFalse(Fingerprint.compute(inputs(agentJar, List.of(), List.of())).contains("loader\t"));
    }

    @Test
    void neoForgeRelaunchRepeatsTheLaunchWithTheArchive() throws IOException {
        Path agentJar = Files.createFile(dir.resolve("prebake.jar"));
        LaunchInputs in = new LaunchInputs(Loader.NEOFORGE, "server", agentJar, Path.of("/jdk/bin/java"), "/jdk", "21+1", dir, dir,
                dir.resolve("mods"), List.of(), List.of(), new TreeMap<>(), "cpw.mods.bootstraplauncher.BootstrapLauncher",
                List.of("-javaagent:prebake.jar", "-Xmx8G", "--module-path=libraries/a.jar", "-XX:SharedArchiveFile=old.jsa",
                        "-Dprebake.dir=elsewhere"),
                List.of("--launchTarget", "forgeserver", "nogui"));
        AgentFiles files = new AgentFiles(dir.resolve(".prebake"), "server");

        // The game arguments go in the environment, as for Fabric: a client's hold the access token.
        List<String> command = Relauncher.neoForgeCommand(in, files);
        Path argsFile = files.file("server-" + AgentFiles.RELAUNCH_ARGS);
        assertEquals(List.of("/jdk/bin/java", "@" + argsFile, "cpw.mods.bootstraplauncher.BootstrapLauncher"), command);
        assertArrayEquals(in.gameArgs().toArray(), EncodedArgs.decode(Relauncher.environment(in).get(EncodedArgs.ENV)));

        List<String> jvmArgs = prebake.util.ArgFiles.parse(Files.readString(argsFile));
        assertTrue(jvmArgs.containsAll(List.of("-Xmx8G", "--module-path=libraries/a.jar", "-XX:+AutoCreateSharedArchive",
                "-XX:SharedArchiveFile=" + files.cdsArchive(), "-XX:+AllowArchivingWithJavaAgent",
                "-javaagent:" + agentJar + "=baked", "-Dprebake.dir=" + files.dir, "-Dprebake.side=server")), jvmArgs.toString());
        assertFalse(jvmArgs.contains("-javaagent:prebake.jar"));
        assertFalse(jvmArgs.contains("-XX:SharedArchiveFile=old.jsa"));
        assertFalse(jvmArgs.contains("-Dprebake.dir=elsewhere"));
        assertFalse(jvmArgs.contains("-cp"));
    }

    @Test
    void exitWatchdogsGetTimeWhileTheArchiveIsSaved() throws IOException {
        AgentFiles files = new AgentFiles(dir, "client");
        List<String> saving = new java.util.ArrayList<>(List.of("-Xmx6G"));
        Relauncher.addClassDataOptions(saving, files);
        assertTrue(saving.contains("-Drailways.shutdownWatchdogSeconds=120"), saving.toString());

        // The player's own setting stays.
        List<String> own = new java.util.ArrayList<>(List.of("-Drailways.shutdownWatchdogSeconds=30"));
        Relauncher.addClassDataOptions(own, files);
        assertEquals(1, own.stream().filter(arg -> arg.startsWith("-Drailways.")).count());

        // A launch that uses the archive exits as fast as usual.
        Files.createFile(files.cdsArchive());
        List<String> using = new java.util.ArrayList<>();
        Relauncher.addClassDataOptions(using, files);
        assertTrue(using.stream().noneMatch(arg -> arg.startsWith("-Drailways.")), using.toString());
    }

    @Test
    void archiveIsNotTriedForeverWhenTheGameIsStoppedBeforeItIsSaved() throws IOException {
        AgentFiles files = new AgentFiles(dir, "client");
        for (int i = 0; i < Relauncher.ARCHIVE_ATTEMPTS; i++) assertTrue(Relauncher.useArchive(files, 0, List.of()));
        assertFalse(Relauncher.useArchive(files, 0, List.of()));
        assertFalse(Relauncher.useArchive(files, 0, List.of()));

        // Once there is an archive, the count starts over.
        Files.createFile(files.cdsArchive());
        assertTrue(Relauncher.useArchive(files, 0, List.of()));
        assertFalse(Files.exists(files.file(prebake.util.BakeFiles.archiveAttempts("client"))));
        Files.delete(files.cdsArchive());
        assertTrue(Relauncher.useArchive(files, 0, List.of()));
    }

    @Test
    void noArchiveWithADirectoryOfClassesOnThePath() throws IOException {
        AgentFiles files = new AgentFiles(dir.resolve(".prebake"), "client");
        Path jar = Files.createFile(dir.resolve("game.jar"));
        Path empty = Files.createDirectory(dir.resolve("empty"));
        Path classes = Files.createDirectory(dir.resolve("classes"));
        assertTrue(Relauncher.useArchive(files, 0, List.of(jar.toString(), empty.toString(), "", dir.resolve("gone").toString())));

        Files.createFile(classes.resolve("Main.class"));
        assertEquals(classes.toString(), Relauncher.nonEmptyDirectory(List.of(jar.toString(), classes.toString())));
        assertFalse(Relauncher.useArchive(files, 0, List.of(jar.toString(), classes.toString())));
    }

    @Test
    void neoForgeSide() {
        assertEquals("server", LaunchInputs.neoForgeSide("forgeserver"));
        assertEquals("client", LaunchInputs.neoForgeSide("forgeclient"));
        assertEquals("client", LaunchInputs.neoForgeSide(""));
    }

    private LaunchInputs neoForgeInputs(Path agentJar, TreeMap<String, String> properties, List<String> gameJars, Path loader) {
        List<String> libraries = new java.util.ArrayList<>(List.of(loader.toString()));
        libraries.addAll(gameJars);
        return new LaunchInputs(Loader.NEOFORGE, "server", agentJar, Path.of("/jdk/bin/java"), "/jdk", "21+1", dir, dir,
                dir.resolve("mods"), List.of(), libraries, properties, null, List.of(), List.of());
    }

    @Test
    void gameDirectoryArgument() {
        assertEquals("a", LaunchInputs.argument(List.of("--gameDir", "a"), "--gameDir", "."));
        assertEquals("b", LaunchInputs.argument(List.of("--gameDir=b"), "--gameDir", "."));
        assertEquals(".", LaunchInputs.argument(List.of("--gameDir"), "--gameDir", "."));
    }

    private LaunchInputs inputs(Path agentJar, List<String> jvmArgs, List<String> gameArgs) {
        Map<String, String> properties = new TreeMap<>(Map.of("fabric.addMods", dir.resolve("extra").toString()));
        return new LaunchInputs(Loader.FABRIC, "client", agentJar, Path.of("/jdk/bin/java"), "/jdk", "25+1", dir, dir, dir.resolve("mods"),
                List.of(agentJar.toString()), List.of(), new TreeMap<>(properties), "net.fabricmc.loader.impl.launch.knot.Knot", jvmArgs, gameArgs);
    }
}
