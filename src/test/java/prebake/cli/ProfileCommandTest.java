package prebake.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

import jdk.jfr.FlightRecorder;
import jdk.jfr.Recording;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProfileCommandTest {
    private static final String SHAPE_CACHE = "block shape cache (BlockState.initCache)";

    /** Stands in for the game: its method name is the block shape cache's. */
    static final class FakeBlockState {
        static volatile double sink;

        static void initCache(long millis) {
            long end = System.nanoTime() + millis * 1_000_000;
            double x = 0;
            while (System.nanoTime() < end) x += Math.sqrt(x + 1);
            sink = x;
        }
    }

    /** A recording of a "Render thread" that spends its time in initCache, and of a busy worker beside it. */
    private static Path record(Path dir, boolean cpuTime) throws Exception {
        Path file = dir.resolve(cpuTime ? "cpu.jfr" : "execution.jfr");

        try (Recording recording = new Recording()) {
            recording.enable("jdk.JVMInformation");
            if (cpuTime) {
                recording.enable(ProfileCommand.CPU_SAMPLE).with("throttle", "10ms");
            } else {
                recording.enable(ProfileCommand.EXECUTION_SAMPLE).withPeriod(Duration.ofMillis(10));
            }
            recording.start();

            Thread render = new Thread(() -> FakeBlockState.initCache(700), "Render thread");
            Thread worker = new Thread(() -> FakeBlockState.initCache(700), "Worker-Main-1");
            render.start();
            worker.start();
            render.join();
            worker.join();

            recording.stop();
            recording.dump(file);
        }

        return file;
    }

    private static String print(ProfileCommand.Report report, Path file, String phase) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        report.print(new PrintStream(bytes, true, StandardCharsets.UTF_8), file, phase);
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void executionSamplesGiveSharesOnTheMainThread(@TempDir Path dir) throws Exception {
        Path file = record(dir, false);
        ProfileCommand.Report report = ProfileCommand.Report.read(file, null, Double.POSITIVE_INFINITY, "shape");

        assertFalse(report.cpuTime);
        assertTrue(report.mainNames.contains("Render thread"), report.mainNames.toString());
        assertTrue(report.main.getOrDefault(SHAPE_CACHE, 0.0) > 10, report.main.toString());
        // Both threads count on all threads; only the Render thread on the main thread.
        assertTrue(report.all.get(SHAPE_CACHE) > report.main.get(SHAPE_CACHE), report.all + " " + report.main);

        String text = print(report, file, "shape");
        assertTrue(text.contains("shares, not times"), text);
        assertTrue(text.contains(SHAPE_CACHE), text);
        assertTrue(text.contains("FakeBlockState.initCache"), text);
    }

    @Test
    void cpuTimeSamplesGiveMilliseconds(@TempDir Path dir) throws Exception {
        assumeTrue(FlightRecorder.getFlightRecorder().getEventTypes().stream()
                .anyMatch(type -> type.getName().equals(ProfileCommand.CPU_SAMPLE)), "JDK 25's CPU-time samples");
        assumeTrue(System.getProperty("os.name").startsWith("Linux"), "CPU-time samples are Linux-only");

        Path file = record(dir, true);
        ProfileCommand.Report report = ProfileCommand.Report.read(file, null, Double.POSITIVE_INFINITY, null);
        assumeTrue(report.cpuTime, "the JVM took CPU-time samples");

        // Up to 700 ms of CPU on the Render thread (less on a busy machine), sampled every 10 ms of it: milliseconds,
        // not a count of samples weighted 1.
        double millis = report.main.getOrDefault(SHAPE_CACHE, 0.0);
        assertTrue(millis > 100 && millis < 1000, report.main.toString());
        assertTrue(print(report, file, null).contains("ms CPU"));
    }

    @Test
    void untilLeavesOutWhatCameAfter(@TempDir Path dir) throws Exception {
        Path file = record(dir, false);
        ProfileCommand.Report report = ProfileCommand.Report.read(file, null, 0.0, null);
        assertEquals(0, report.main.size(), report.main.toString());
    }

    @Test
    void optionsAreChecked() {
        UsageException missing = org.junit.jupiter.api.Assertions.assertThrows(UsageException.class, () -> ProfileCommand.run(java.util.List.of()));
        assertTrue(missing.getMessage().contains("needs a recording"));
        org.junit.jupiter.api.Assertions.assertThrows(UsageException.class,
                () -> ProfileCommand.run(java.util.List.of("x.jfr", "--until", "soon")));
    }
}
