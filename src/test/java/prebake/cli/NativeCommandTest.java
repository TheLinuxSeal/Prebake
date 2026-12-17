package prebake.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import prebake.runtime.DefinedClasses;

class NativeCommandTest {
    @TempDir
    Path temp;

    @Test
    void findsLwjglsForeignFunctionVariantsOnly() throws IOException {
        Path jar = temp.resolve("lwjgl.jar");

        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (String name : List.of(
                    "org/lwjgl/system/JNI.class",
                    "META-INF/versions/11/org/lwjgl/system/Old.class",
                    "META-INF/versions/25/module-info.class",
                    "META-INF/versions/25/org/lwjgl/system/JNI.class",
                    "META-INF/versions/27/org/lwjgl/system/ffm/FFM.class",
                    "META-INF/versions/25/com/other/Thing.class")) {
                out.putNextEntry(new ZipEntry(name));
                out.closeEntry();
            }
        }

        assertEquals(Set.of("META-INF/versions/25/org/lwjgl/system/JNI.class", "META-INF/versions/27/org/lwjgl/system/ffm/FFM.class"),
                NativeCommand.lwjglForeignVariants(jar));
    }

    @Test
    void compilesInRecordedClassesWithTheirIndex() throws IOException {
        byte[] bytes;
        try (InputStream in = DefinedClasses.class.getResourceAsStream("DefinedClasses.class")) {
            bytes = in.readAllBytes();
        }

        Path recorded = temp.resolve("recorded");
        // Saved under its internal name, as the training recorder does.
        Files.createDirectories(recorded.resolve("prebake/runtime"));
        Files.write(recorded.resolve("prebake/runtime/DefinedClasses.class"), bytes);
        Path target = temp.resolve("image/defined-classes");

        List<String> names = NativeCommand.writeDefinedClasses(recorded, target);

        assertEquals(List.of("prebake.runtime.DefinedClasses"), names);
        assertTrue(Files.isRegularFile(target.resolve("prebake/runtime/DefinedClasses.class")));
        assertTrue(Files.readString(target.resolve(DefinedClasses.INDEX))
                .contains(DefinedClasses.indexLine("prebake.runtime.DefinedClasses", bytes)));

        Path config = temp.resolve("config");
        NativeCommand.writeImageConfig(config, List.of(), names, List.of(), List.of());
        String json = Files.readString(config.resolve("reachability-metadata.json"), StandardCharsets.UTF_8);
        assertTrue(json.contains("{\"glob\": \"" + DefinedClasses.INDEX + "\"}"), json);
        assertTrue(json.contains("\"reflection\": [\n    {\"type\": \"prebake.runtime.DefinedClasses\"}\n  ]"), json);
        assertTrue(json.strip().endsWith("}"), json);
    }

    @Test
    void withoutRecordedClassesNothingIsAdded() throws IOException {
        assertEquals(List.of(), NativeCommand.writeDefinedClasses(temp.resolve("none"), temp.resolve("image")));
        assertFalse(Files.exists(temp.resolve("image")));

        NativeCommand.writeImageConfig(temp, List.of(), List.of(), List.of(), List.of());
        String json = Files.readString(temp.resolve("reachability-metadata.json"), StandardCharsets.UTF_8);
        assertFalse(json.contains("reflection"), json);
        assertFalse(json.contains(DefinedClasses.INDEX), json);
    }

    @Test
    void registersConstructedAndNamedClasses() throws IOException {
        NativeCommand.writeImageConfig(temp, List.of(), List.of("gen.Made"), NativeCommand.CLIENT_CONSTRUCTED,
                List.of("b.Second", "a.First", "io.netty.channel.local.LocalChannel"));
        String json = Files.readString(temp.resolve("reachability-metadata.json"), StandardCharsets.UTF_8);

        assertTrue(json.contains("""
                  "reflection": [
                    {"type": "io.netty.channel.local.LocalServerChannel", "allDeclaredConstructors": true, "allPublicConstructors": true},
                    {"type": "io.netty.channel.local.LocalChannel", "allDeclaredConstructors": true, "allPublicConstructors": true},
                    {"type": "a.First"},
                    {"type": "b.Second"},
                    {"type": "gen.Made"}
                  ]
                }"""), json);
    }

    @Test
    void namesTheClassesOfTheClassPathsJars() throws IOException {
        Path jar = jar("lib.jar", "a/B.class", "a/B$Inner.class", "a/package-info.class", "module-info.class",
                "META-INF/versions/22/a/C.class", "com/ibm/icu/util/Holiday.class", "a/data.txt");
        Path other = jar("other.jar", "c/D.class");

        NativeCommand.ClassPathScan scan = NativeCommand.ClassPathScan.of(jar + java.io.File.pathSeparator
                + temp.resolve("missing.jar") + java.io.File.pathSeparator + temp + java.io.File.pathSeparator + other);

        assertEquals(List.of("a.B", "a.B$Inner", "c.D"), NativeCommand.classNames(scan, Set.of()));
        assertEquals(List.of("a.B$Inner", "c.D"), NativeCommand.classNames(scan, Set.of("a/B")));
    }

    @Test
    void findsModJarsButNotTheLoader() throws IOException {
        Path mod = jar("mod.jar", "fabric.mod.json", "m/Mod.class");
        Path loader = jar("fabric-loader.jar", "fabric.mod.json", "net/fabricmc/loader/impl/FabricLoaderImpl.class");
        Path library = jar("library.jar", "l/Lib.class");
        Path comma = jar("a,b.jar", "fabric.mod.json");
        String classPath = String.join(java.io.File.pathSeparator, mod.toString(), loader.toString(), library.toString(),
                comma.toString(), temp.toString());

        assertEquals(List.of(mod.toString()), NativeCommand.modJars(classPath));
    }

    private Path jar(String name, String... entries) throws IOException {
        Path jar = temp.resolve(name);

        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (String entry : entries) {
                out.putNextEntry(new ZipEntry(entry));
                out.closeEntry();
            }
        }

        return jar;
    }
}
