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
        NativeCommand.writeImageConfig(config, List.of(), names);
        String json = Files.readString(config.resolve("reachability-metadata.json"), StandardCharsets.UTF_8);
        assertTrue(json.contains("{\"glob\": \"" + DefinedClasses.INDEX + "\"}"), json);
        assertTrue(json.contains("\"reflection\": [\n    {\"type\": \"prebake.runtime.DefinedClasses\"}\n  ]"), json);
        assertTrue(json.strip().endsWith("}"), json);
    }

    @Test
    void withoutRecordedClassesNothingIsAdded() throws IOException {
        assertEquals(List.of(), NativeCommand.writeDefinedClasses(temp.resolve("none"), temp.resolve("image")));
        assertFalse(Files.exists(temp.resolve("image")));

        NativeCommand.writeImageConfig(temp, List.of(), List.of());
        String json = Files.readString(temp.resolve("reachability-metadata.json"), StandardCharsets.UTF_8);
        assertFalse(json.contains("reflection"), json);
        assertFalse(json.contains(DefinedClasses.INDEX), json);
    }
}
