package prebake.crac.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Set;
import java.util.TreeSet;

import net.minecraft.CrashReport;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;

/**
 * The checkpoint itself: -Dprebake.crac=checkpoint saves the client at the start of its main method,
 * -Dprebake.crac=checkpoint-late inside the Minecraft constructor, before the GPU, with the first resource reload
 * prepared. Around it: log4j is stopped, files mapped from java.io.tmpdir are saved for the restore script to put
 * back, and after the restore the process is renamed (Warp leaves it named "exe\n") and a deferred
 * CrashReport.preload runs on a background thread.
 */
public final class Checkpoint {
    public static volatile boolean restored;
    public static volatile boolean preloadDeferred;

    private Checkpoint() {}

    public static String mode() {
        return System.getProperty("prebake.crac", "");
    }

    public static void run() {
        System.out.printf("[prebake-crac] checkpoint at %d ms after JVM start%n", ManagementFactory.getRuntimeMXBean().getUptime());
        saveTempMappings();
        LoggerContext logs = (LoggerContext) LogManager.getContext(false);
        logs.stop();
        try {
            Class.forName("jdk.crac.Core").getMethod("checkpointRestore").invoke(null);
        } catch (ReflectiveOperationException e) {
            logs.start();
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            System.out.println("[prebake-crac] checkpoint failed: " + cause);
            for (Throwable s : cause.getSuppressed()) {
                System.out.println("[prebake-crac]   " + s);
                if (s.getCause() != null) s.getCause().printStackTrace(System.out);
                else if (s instanceof UnsupportedOperationException || s instanceof IllegalStateException) s.printStackTrace(System.out);
            }
            System.exit(3);
        }
        restored = true;
        Times.restoredAt = System.currentTimeMillis();
        renameProcess("java");
        logs.start();
        // what the bench mod takes as the process start (still the checkpoint process's), to correct its times
        long benchStart = ProcessHandle.current().info().startInstant().map(java.time.Instant::toEpochMilli)
                .orElseGet(() -> ManagementFactory.getRuntimeMXBean().getStartTime());
        System.out.printf("[prebake-crac] bench-start-ms=%d%n", benchStart);
        Times.mark("restored, pid " + ProcessHandle.current().pid());
        if (preloadDeferred) backgroundPreload();
    }

    /** CrashReport.preload only reserves memory and loads the crash report's classes: it needn't hold up the start. */
    public static void backgroundPreload() {
        Thread preload = new Thread(() -> {
            long t = System.nanoTime();
            CrashReport.preload();
            System.out.printf("[prebake-crac] CrashReport.preload took %d ms in the background%n", (System.nanoTime() - t) / 1_000_000);
        }, "Prebake crash report preload");
        preload.setDaemon(true);
        preload.start();
    }

    private static void renameProcess(String name) {
        try {
            Files.writeString(Path.of("/proc/self/task/" + ProcessHandle.current().pid() + "/comm"), name);
        } catch (IOException e) {
            System.out.println("[prebake-crac] could not rename the process: " + e);
        }
    }

    private static void saveTempMappings() {
        String dir = System.getProperty("prebake.crac.files");
        if (dir == null) return;
        try {
            Path out = Path.of(dir);
            Path tmp = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
            Set<String> paths = new TreeSet<>();
            for (String line : Files.readAllLines(Path.of("/proc/self/maps"))) {
                String[] f = line.trim().split("\\s+", 6);
                if (f.length < 6 || !f[5].startsWith("/")) continue;
                if (f[5].endsWith(" (deleted)")) System.out.println("[prebake-crac] mapped file already deleted: " + f[5]);
                else if (Path.of(f[5]).startsWith(tmp) && !f[5].contains("/hsperfdata_")) paths.add(f[5]);
            }
            Files.createDirectories(out);
            StringBuilder list = new StringBuilder();
            int n = 0;
            for (String path : paths) {
                String copy = (n++) + "-" + Path.of(path).getFileName();
                Files.copy(Path.of(path), out.resolve(copy), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                list.append(copy).append('\t').append(path).append('\n');
                System.out.println("[prebake-crac] saved mapped temp file " + path);
            }
            Files.writeString(out.resolve("files.tsv"), list);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
