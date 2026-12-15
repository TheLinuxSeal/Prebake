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
    void gameDirectoryArgument() {
        assertEquals("a", LaunchInputs.argument(List.of("--gameDir", "a"), "--gameDir", "."));
        assertEquals("b", LaunchInputs.argument(List.of("--gameDir=b"), "--gameDir", "."));
        assertEquals(".", LaunchInputs.argument(List.of("--gameDir"), "--gameDir", "."));
    }

    private LaunchInputs inputs(Path agentJar, List<String> jvmArgs, List<String> gameArgs) {
        Map<String, String> properties = new TreeMap<>(Map.of("fabric.addMods", dir.resolve("extra").toString()));
        return new LaunchInputs("client", agentJar, Path.of("/jdk/bin/java"), "/jdk", "25+1", dir, dir, dir.resolve("mods"),
                List.of(agentJar.toString()), new TreeMap<>(properties), jvmArgs, gameArgs);
    }
}
