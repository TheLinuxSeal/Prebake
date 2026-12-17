package prebake.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import prebake.runtime.LiveMixins;

/** A developer's mod jar with mixins left for the launch: only what the bake used from it counts. */
class LiveMixinsFingerprintTest {
    @TempDir
    Path dir;

    private static final String METADATA = """
            {"schemaVersion": 1, "id": "devmod", "version": "1.0.0", "mixins": ["devmod.mixins.json", {"config": "devmod.client.mixins.json", "environment": "client"}]}
            """;
    private static final String CONFIG = """
            {"package": "com.example.mixin", "mixins": ["LiveMixin", "BakedMixin"], "client": ["client.ScreenMixin"]}
            """;
    private static final String CLIENT_CONFIG = """
            {"package": "com.example.client.mixin", "plugin": "com.example.client.Plugin", "client": ["HudMixin"]}
            """;

    private Map<String, String> jar() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("fabric.mod.json", METADATA);
        files.put("devmod.mixins.json", CONFIG);
        files.put("devmod.client.mixins.json", CLIENT_CONFIG);
        files.put("devmod.accesswidener", "accessWidener v2 named");
        files.put("com/example/DevMod.class", "code");
        files.put("com/example/mixin/LiveMixin.class", "live");
        files.put("com/example/mixin/BakedMixin.class", "baked");
        files.put("com/example/mixin/BakedMixin$1.class", "baked inner");
        files.put("com/example/mixin/client/ScreenMixin.class", "screen");
        files.put("com/example/client/mixin/HudMixin.class", "hud");
        files.put("com/example/client/Plugin.class", "plugin");
        files.put("assets/devmod/lang/en_us.json", "{}");
        files.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n");
        return files;
    }

    private Path write(Map<String, String> files) throws IOException {
        Path jar = dir.resolve("mods").resolve("devmod.jar");
        Files.createDirectories(jar.getParent());

        try (OutputStream out = Files.newOutputStream(jar); ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, String> file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }

        return jar;
    }

    private String stateAfter(String file, String content, LiveMixins.Names names) throws IOException {
        Map<String, String> files = jar();
        files.put(file, content);
        return Fingerprint.liveState(write(files), names);
    }

    @Test
    void namesAreReadInAnyForm() {
        LiveMixins.Names names = LiveMixins.Names.parse(" b.mixins.json ,com/example/Foo.class;  com.example.Bar\na.mixins.json,");
        assertEquals(List.of("a.mixins.json", "b.mixins.json"), List.copyOf(names.configs()));
        assertEquals(List.of("com.example.Bar", "com.example.Foo"), List.copyOf(names.classes()));
        assertEquals("a.mixins.json,b.mixins.json,com.example.Bar,com.example.Foo", names.format());
        assertEquals(names, LiveMixins.Names.parse(names.format()));
        assertTrue(LiveMixins.Names.parse("  ,, ").isEmpty());
        assertTrue(LiveMixins.Names.parse(null).isEmpty());
    }

    @Test
    void aListedClassMakesItsJarLiveAndOnlyBakedPartsCount() throws IOException {
        LiveMixins.Names names = LiveMixins.Names.parse("com.example.mixin.LiveMixin");
        String state = Fingerprint.liveState(write(jar()), names);
        assertTrue(state != null && state.contains("files the bake used"), state);

        // Loaded from the jar at launch, or applied there: a new build with only these changes needs no new bake.
        for (String file : List.of("com/example/DevMod.class", "com/example/mixin/LiveMixin.class",
                "assets/devmod/lang/en_us.json", "META-INF/MANIFEST.MF")) {
            assertEquals(state, stateAfter(file, "changed", names), file);
        }

        // Taken into the bake: a mixin it applied, its inner class, another config's mixin and plugin, the configs
        // themselves, the access widener and the metadata.
        for (String file : List.of("com/example/mixin/BakedMixin.class", "com/example/mixin/BakedMixin$1.class",
                "com/example/mixin/client/ScreenMixin.class", "com/example/client/mixin/HudMixin.class",
                "com/example/client/Plugin.class", "devmod.mixins.json", "devmod.accesswidener", "fabric.mod.json")) {
            assertNotEquals(state, stateAfter(file, "changed", names), file);
        }
    }

    @Test
    void aListedConfigLeavesAllOfItsMixinsToTheLaunch() throws IOException {
        LiveMixins.Names names = LiveMixins.Names.parse("devmod.mixins.json");
        String state = Fingerprint.liveState(write(jar()), names);

        for (String file : List.of("devmod.mixins.json", "com/example/mixin/BakedMixin.class", "com/example/mixin/LiveMixin.class")) {
            assertEquals(state, stateAfter(file, "changed", names), file);
        }

        assertNotEquals(state, stateAfter("com/example/client/mixin/HudMixin.class", "changed", names));
    }

    @Test
    void otherJarsCountAsUsual() throws IOException {
        Path jar = write(jar());
        assertNull(Fingerprint.liveState(jar, LiveMixins.Names.parse("other.mixins.json,com.other.Mixin")));

        Path agentJar = Files.createFile(dir.resolve("prebake.jar"));
        LaunchInputs in = new LaunchInputs(Loader.FABRIC, "client", agentJar, Path.of("/jdk/bin/java"), "/jdk", "25+1", dir, dir,
                dir.resolve("mods"), List.of(agentJar.toString()), List.of(), new TreeMap<>(), null, List.of(), List.of());
        String plain = Fingerprint.compute(in);
        String live = Fingerprint.compute(IgnoredMixins.apply(in, "com.example.mixin.LiveMixin"));

        assertTrue(plain.contains("mod\t" + jar), plain);
        assertTrue(live.contains("live\t" + jar + "\t"), live);
        assertEquals("the option " + LiveMixins.PROPERTY + " changed", Fingerprint.describeChange(plain, live));
        assertEquals(live, Fingerprint.compute(LaunchInputs.read(writeInputs(IgnoredMixins.apply(in, "com.example.mixin.LiveMixin")))));
    }

    private Path writeInputs(LaunchInputs in) throws IOException {
        Path file = dir.resolve("launch.properties");
        in.write(file);
        return file;
    }
}
