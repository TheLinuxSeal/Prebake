package prebake.crac.neo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractOutputStreamAppender;
import org.apache.logging.log4j.core.appender.rolling.RollingFileManager;
import org.apache.logging.log4j.core.appender.rolling.RollingRandomAccessFileManager;
import org.apache.logging.log4j.core.impl.Log4jContextFactory;

/**
 * Called from Minecraft's constructor after mod loading, just before the window ({@link ConstructorMove}). With
 * -Dprebake.crac=checkpoint it saves the process there: log4j's files are closed around it, files mapped from
 * java.io.tmpdir are saved for the restore script to put back, and after the restore the process is renamed (Warp
 * leaves it named "exe").
 */
public final class Checkpoint {
    private Checkpoint() {}

    public static void beforeWindow() {
        Times.mark("mods loaded, window next");
        if (!"checkpoint".equals(System.getProperty("prebake.crac", ""))) return;
        System.out.printf("[prebake-crac] checkpoint at %d ms after JVM start%n", ManagementFactory.getRuntimeMXBean().getUptime());
        saveTempMappings();
        List<RollingFileManager> logFiles = closeLogFiles();
        try {
            Class.forName("jdk.crac.Core").getMethod("checkpointRestore").invoke(null);
        } catch (ReflectiveOperationException e) {
            reopen(logFiles);
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            System.out.println("[prebake-crac] checkpoint failed: " + cause);
            for (Throwable s : cause.getSuppressed()) {
                System.out.println("[prebake-crac]   " + s);
                if (s.getCause() != null) s.getCause().printStackTrace(System.out);
            }
            System.exit(3);
        }
        Times.restoredAt = System.currentTimeMillis();
        try {
            Files.writeString(Path.of("/proc/self/task/" + ProcessHandle.current().pid() + "/comm"), "java");
        } catch (IOException e) {
            System.out.println("[prebake-crac] could not rename the process: " + e);
        }
        reopen(logFiles);
        Times.mark("restored, pid " + ProcessHandle.current().pid());
    }

    /**
     * log4j's rolling log files, flushed and closed: stopping the context leaves them open (something else still holds
     * their managers). After the restore they roll over as at a normal start, so the previous log goes to a .gz file.
     */
    private static List<RollingFileManager> closeLogFiles() {
        List<RollingFileManager> closed = new ArrayList<>();
        for (LoggerContext context : loggerContexts()) {
            for (Appender appender : context.getConfiguration().getAppenders().values()) {
                if (appender instanceof AbstractOutputStreamAppender<?> out && out.getManager() instanceof RollingRandomAccessFileManager m && !closed.contains(m)) {
                    m.flush();
                    m.closeOutputStream();
                    closed.add(m);
                }
            }
        }
        return closed;
    }

    private static void reopen(List<RollingFileManager> logFiles) {
        for (RollingFileManager m : logFiles) m.rollover();
        Times.mark("rolled over " + logFiles.size() + " log files");
    }

    /** Every log4j context (NeoForge's layers can have more than one). */
    private static List<LoggerContext> loggerContexts() {
        if (LogManager.getFactory() instanceof Log4jContextFactory factory) return List.copyOf(factory.getSelector().getLoggerContexts());
        return List.of((LoggerContext) LogManager.getContext(false));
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
