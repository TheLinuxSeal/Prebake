package prebake.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TrainingClassRecorderTest {
    @TempDir
    Path temp;

    private final ClassLoader app = ClassLoader.getSystemClassLoader();

    @Test
    void savesGeneratedClassesOfTheApplicationLoader() throws IOException {
        TrainingClassRecorder recorder = new TrainingClassRecorder(temp);
        byte[] first = {1, 2, 3};
        byte[] second = {4, 5, 6};

        assertNull(recorder.transform(app, "mod/generated/Impl$1", null, null, first));
        assertArrayEquals(first, Files.readAllBytes(temp.resolve("mod/generated/Impl$1.class")));

        recorder.transform(app, "mod/generated/Impl$1", null, null, second);
        assertArrayEquals(second, Files.readAllBytes(temp.resolve("mod/generated/Impl$1.class")), "the latest run's bytes");
    }

    @Test
    void skipsClassesFromTheClassPathAndOtherLoaders() throws IOException {
        TrainingClassRecorder recorder = new TrainingClassRecorder(temp);

        recorder.transform(app, "prebake/agent/Agent", null, null, new byte[] {1}); // has a class file
        recorder.transform(null, "mod/Boot", null, null, new byte[] {1});
        recorder.transform(ClassLoader.getPlatformClassLoader(), "mod/Platform", null, null, new byte[] {1});
        recorder.transform(app, "mod/Redefined", Object.class, null, new byte[] {1});
        recorder.transform(app, "jdk/proxy2/$Proxy43", null, null, new byte[] {1});
        recorder.transform(app, "io/netty/channel/$Proxy44", null, null, new byte[] {1});

        try (URLClassLoader custom = new URLClassLoader(new URL[0], app)) {
            recorder.transform(custom, "mod/Custom", null, null, new byte[] {1}); // GraalVM's agent records these
        }

        try (var files = Files.list(temp)) {
            assertFalse(files.findAny().isPresent());
        }
        assertTrue(Files.isDirectory(temp));
    }
}
