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

import prebake.util.BakeFiles;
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
                        "--add-opens=java.base/java.lang=ALL-UNNAMED",
                        // The player's recording is of the game; the bake must not write over it.
                        "-XX:StartFlightRecording=filename=startup.jfr,settings=profile")));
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

        Path choice = Files.writeString(dir.resolve("config/loader_mixer.toml"), "prefer.default = \"neoforge\"");
        String withChoice = Fingerprint.compute(in);
        Files.writeString(choice, "prefer.default = \"fabric\"");
        assertEquals("loader_mixer.toml changed", Fingerprint.describeChange(withChoice, Fingerprint.compute(in)));
        Files.delete(choice);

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
        for (int i = 0; i < Relauncher.ARCHIVE_ATTEMPTS; i++) assertTrue(Relauncher.useArchive(files, 0, List.of(), true));
        assertFalse(Relauncher.useArchive(files, 0, List.of(), true));
        assertFalse(Relauncher.useArchive(files, 0, List.of(), true));

        // Once there is an archive, the count starts over.
        Files.createFile(files.cdsArchive());
        assertTrue(Relauncher.useArchive(files, 0, List.of(), true));
        assertFalse(Files.exists(files.file(prebake.util.BakeFiles.archiveAttempts("client"))));
        Files.delete(files.cdsArchive());
        assertTrue(Relauncher.useArchive(files, 0, List.of(), true));

        // Without the JDK's base archive, the JVM saves none.
        assertFalse(Relauncher.useArchive(new AgentFiles(dir.resolve("other"), "client"), 0, List.of(), false));
    }

    @Test
    void noArchiveWithADirectoryOfClassesOnThePath() throws IOException {
        AgentFiles files = new AgentFiles(dir.resolve(".prebake"), "client");
        Path jar = Files.createFile(dir.resolve("game.jar"));
        Path empty = Files.createDirectory(dir.resolve("empty"));
        Path classes = Files.createDirectory(dir.resolve("classes"));
        assertTrue(Relauncher.useArchive(files, 0, List.of(jar.toString(), empty.toString(), "", dir.resolve("gone").toString()), true));

        Files.createFile(classes.resolve("Main.class"));
        assertEquals(classes.toString(), Relauncher.nonEmptyDirectory(List.of(jar.toString(), classes.toString())));
        assertFalse(Relauncher.useArchive(files, 0, List.of(jar.toString(), classes.toString()), true));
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

    @Test
    void hiddenStartRunsTheBakedGameWithTheAgentAndItsOwnLogging() throws IOException {
        Path agentJar = Files.createFile(dir.resolve("prebake.jar"));
        LaunchInputs in = inputs(agentJar, List.of("-javaagent:prebake.jar", "-Xmx4G", "-Dlog4j.configurationFile=client-1.12.xml"),
                List.of("--gameDir", dir.toString(), "--quickPlayMultiplayer", "example.org", "--fullscreen", "--width", "854"));
        AgentFiles files = new AgentFiles(dir.resolve(".prebake"), "client");

        List<String> command = Relauncher.trainingCommand(in, files);
        assertEquals("prebake.runtime.BakedClientMain", command.getLast());
        assertTrue(command.containsAll(List.of("-Xmx4G", "-XX:SharedArchiveFile=" + files.cdsArchive(),
                "-XX:+AllowArchivingWithJavaAgent", "-javaagent:" + agentJar + "=training", "-Dprebake.training=true",
                "-Dlog4j2.configurationFile=" + files.file(AgentFiles.LOG_CONFIG))), command.toString());
        assertFalse(command.contains("-Dlog4j.configurationFile=client-1.12.xml"));
        assertTrue(Files.readString(files.file(AgentFiles.LOG_CONFIG)).contains("SYSTEM_OUT"));

        // An archive the hidden start saved needs the option at every later start on that Java, and only then.
        assertFalse(Relauncher.command(in, files, true).contains("-XX:+AllowArchivingWithJavaAgent"));
        Relauncher.archiveSavedWithAgent(in, files);
        assertTrue(Relauncher.command(in, files, true).contains("-XX:+AllowArchivingWithJavaAgent"));
        assertEquals(1, Relauncher.trainingCommand(in, files).stream().filter("-XX:+AllowArchivingWithJavaAgent"::equals).count());
        files.write("client-" + AgentFiles.ARCHIVE_AGENT, "21.0.9+10\n");
        assertFalse(Relauncher.command(in, files, true).contains("-XX:+AllowArchivingWithJavaAgent"));

        Map<String, String> environment = Relauncher.trainingEnvironment(in);
        assertEquals(List.of("--gameDir", dir.toString(), "--width", "854"), List.of(EncodedArgs.decode(environment.get(EncodedArgs.ENV))));
        assertEquals("null", environment.get("ALSOFT_DRIVERS"));
        // Crash Assistant would report the hidden game's end as a crash; the player's own game keeps it.
        assertEquals("true", environment.get("DisableEntirelyCrashAssistantModOnSystem"));
        assertFalse(Relauncher.environment(in).containsKey("DisableEntirelyCrashAssistantModOnSystem"));
        assertEquals(Long.toString(ProcessHandle.current().pid()), environment.get(Relauncher.PARENT_ENV));
        assertEquals(List.of("a"), Relauncher.withoutQuickPlay(List.of("a", "--server", "h", "--port", "1")));
        assertEquals(List.of("a"), Relauncher.withoutQuickPlay(List.of("a", "--quickPlayPath=x", "--quickPlaySingleplayer", "World")));
    }

    @Test
    void neoForgeHiddenStartHasItsOwnArgumentFile() throws IOException {
        Path agentJar = Files.createFile(dir.resolve("prebake.jar"));
        LaunchInputs in = new LaunchInputs(Loader.NEOFORGE, "client", agentJar, Path.of("/jdk/bin/java"), "/jdk", "25+1", dir, dir,
                dir.resolve("mods"), List.of(), List.of(), new TreeMap<>(), "cpw.mods.bootstraplauncher.BootstrapLauncher",
                List.of("-javaagent:prebake.jar", "-Xmx8G", "-Dlog4j2.configurationFile=mine.xml"), List.of("--launchTarget", "forgeclient"));
        AgentFiles files = new AgentFiles(dir.resolve(".prebake"), "client");

        List<String> relaunch = prebake.util.ArgFiles.parse(Files.readString(Path.of(Relauncher.neoForgeCommand(in, files).get(1).substring(1))));
        List<String> command = Relauncher.trainingCommand(in, files);
        assertEquals(List.of("/jdk/bin/java", "@" + files.file("client-" + AgentFiles.TRAINING_ARGS), in.mainClass()), command);

        List<String> jvmArgs = prebake.util.ArgFiles.parse(Files.readString(files.file("client-" + AgentFiles.TRAINING_ARGS)));
        assertTrue(jvmArgs.containsAll(List.of("-Xmx8G", "-Dprebake.training=true", "-javaagent:" + agentJar + "=baked",
                "-Dlog4j2.configurationFile=" + files.file(AgentFiles.LOG_CONFIG))), jvmArgs.toString());
        assertFalse(jvmArgs.contains("-Dlog4j2.configurationFile=mine.xml"));
        // The player's own start keeps the launch's logging and has no hidden window.
        assertTrue(relaunch.contains("-Dlog4j2.configurationFile=mine.xml"));
        assertFalse(relaunch.contains("-Dprebake.training=true"));
        assertEquals(relaunch, prebake.util.ArgFiles.parse(Files.readString(files.file("client-" + AgentFiles.RELAUNCH_ARGS))));
    }

    @Test
    void noArchiveWithoutTheJdksBaseArchive() {
        assertFalse(Relauncher.noBaseArchive("mixed mode, sharing", List.of()));
        assertTrue(Relauncher.noBaseArchive("mixed mode", List.of("-XX:+UseCompactObjectHeaders")));
        // Turned off on purpose: the baked game's own options replace that.
        assertFalse(Relauncher.noBaseArchive("mixed mode", List.of("-Xshare:off")));
    }

    @Test
    void hiddenStartOnlyWhenTheArchiveIsStillToBeSaved() throws IOException {
        Path agentJar = Files.createFile(dir.resolve("prebake.jar"));
        LaunchInputs in = inputs(agentJar, List.of(), List.of());
        AgentFiles files = new AgentFiles(dir.resolve(".prebake"), "client");
        Files.createDirectories(files.dir);

        assertTrue(Relauncher.archiveToSave(in, files, false));
        for (int i = 0; i < Relauncher.ARCHIVE_ATTEMPTS; i++) Relauncher.countArchiveAttempt(files);
        assertFalse(Relauncher.archiveToSave(in, files, false), "tried enough until the next bake");
        assertTrue(Relauncher.archiveToSave(in, files, true), "a new bake starts the count over");

        Files.delete(files.file(prebake.util.BakeFiles.archiveAttempts("client")));
        Files.createFile(files.cdsArchive());
        assertFalse(Relauncher.archiveToSave(in, files, false), "there is one");
    }

    @Test
    void autoBakeWhereAWindowCanOpen() {
        assertTrue(Settings.displayAvailable("Linux", ":0"));
        assertFalse(Settings.displayAvailable("Linux", null));
        assertFalse(Settings.displayAvailable("Linux", " "));
        assertTrue(Settings.displayAvailable("Windows 11", null));
        assertTrue(Settings.displayAvailable("Mac OS X", null));
        assertFalse(Settings.auto(false), "servers only with -Dprebake.auto=true");

        System.setProperty(Settings.AUTO, "true");
        try {
            assertTrue(Settings.auto(false));
            System.setProperty(Settings.AUTO, "false");
            assertFalse(Settings.auto(true));
        } finally {
            System.clearProperty(Settings.AUTO);
        }
    }

    @Test
    void autoStartAndNativeAreOffByDefault() {
        assertFalse(Settings.autoStart());
        assertFalse(Settings.nativeRequested());

        System.setProperty(Settings.AUTO_START, " TRUE ");
        System.setProperty(Settings.NATIVE, "true");
        try {
            assertTrue(Settings.autoStart());
            assertTrue(Settings.nativeRequested());
            System.setProperty(Settings.AUTO_START, "yes");
            assertFalse(Settings.autoStart(), "only true turns it on");
        } finally {
            System.clearProperty(Settings.AUTO_START);
            System.clearProperty(Settings.NATIVE);
        }
    }

    @Test
    void logTailReturnsFinishedLines() throws IOException {
        Path log = dir.resolve("bake.log");
        try (LogTail tail = new LogTail(log)) {
            assertEquals(List.of(), tail.read(), "no file yet");
            Files.writeString(log, "one\r\ntw");
            assertEquals(List.of("one"), tail.read());
            Files.writeString(log, "o\nthr€e", java.nio.file.StandardOpenOption.APPEND);
            assertEquals(List.of("two"), tail.read());
            assertEquals(List.of("thr€e"), tail.rest());

            Files.writeString(log, "new\n"); // a new log in the same file
            assertEquals(List.of("new"), tail.read());
        }
    }

    @Test
    void windowProtocolLines() {
        String line = prebake.ui.WindowProtocol.line("log", "a\tb\nc", null);
        assertEquals("log\ta b c\t", line);
        assertArrayEquals(new String[] {"log", "a b c", ""}, prebake.ui.WindowProtocol.fields(line, 2));
        assertArrayEquals(new String[] {"status", "", ""}, prebake.ui.WindowProtocol.fields("status", 3));
    }

    private LaunchInputs inputs(Path agentJar, List<String> jvmArgs, List<String> gameArgs) {
        Map<String, String> properties = new TreeMap<>(Map.of("fabric.addMods", dir.resolve("extra").toString()));
        return new LaunchInputs(Loader.FABRIC, "client", agentJar, Path.of("/jdk/bin/java"), "/jdk", "25+1", dir, dir, dir.resolve("mods"),
                List.of(agentJar.toString()), List.of(), new TreeMap<>(properties), "net.fabricmc.loader.impl.launch.knot.Knot", jvmArgs, gameArgs);
    }

    @Test
    void aTitleScreenTrainingRunIsMarkedUntilAFullOne() throws IOException {
        Path mark = dir.resolve(BakeFiles.TITLE_SCREEN_TRAINING);

        Agent.markTitleScreenTraining(dir, true);
        assertTrue(Files.readString(mark).contains("PREBAKE_TRACE=title"));
        Agent.markTitleScreenTraining(dir, true);
        assertTrue(Files.isRegularFile(mark));

        Agent.markTitleScreenTraining(dir, false);
        assertFalse(Files.exists(mark));
        Agent.markTitleScreenTraining(dir, false);
        assertFalse(Files.exists(mark));
    }
}
