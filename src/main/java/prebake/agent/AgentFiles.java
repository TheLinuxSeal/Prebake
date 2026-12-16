package prebake.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Optional;

import prebake.util.BakeFiles;

/**
 * The agent's files in a bake directory, next to the bake output itself ({@code overlay.jar}, {@code client.args},
 * and so on).
 */
final class AgentFiles {
    /** The fingerprint of the launch that a bake was made for; written last, so only a finished bake has one. */
    static final String FINGERPRINT = "fingerprint.txt";
    /** The inputs of the launch, from which the bake JVM computes the fingerprint. */
    static final String INPUTS = "launch.properties";
    /** JVM arguments of the bake JVM (a file: the class path alone may exceed Windows' command line limit). */
    static final String BAKE_ARGS = "bake.args";
    /** NeoForge: JVM arguments of the baked game's JVM, after {@code <side>-}. */
    static final String RELAUNCH_ARGS = "relaunch.args";
    /** NeoForge: JVM arguments of the baked game's hidden start ({@link Training}), after {@code <side>-}. */
    static final String TRAINING_ARGS = "training.args";
    /**
     * Fabric: the Java version on which the hidden start saved the class data archive, after {@code <side>-}; such an
     * archive is used only with {@code -XX:+AllowArchivingWithJavaAgent}.
     */
    static final String ARCHIVE_AGENT = "archive-agent.txt";
    /** The log of the baked game's hidden start, after {@code <side>-}. */
    static final String TRAINING_LOG = "training.log";
    /** NeoForge: the background bake's logging configuration, which keeps NeoForge's log files as the game left them. */
    static final String LOG_CONFIG = "bake-log4j2.xml";
    static final String LOG = "bake.log";
    /** {@code <pid> <start time in ms>} of a running background bake. */
    static final String LOCK = "bake.lock";
    /** The fingerprint of the last failed bake: not retried until something changes. */
    static final String FAILED = "bake-failed.txt";

    final Path dir;
    final String side;

    AgentFiles(Path dir, String side) {
        this.dir = dir;
        this.side = side;
    }

    Path file(String name) {
        return dir.resolve(name);
    }

    Path argsFile() {
        return dir.resolve(BakeFiles.argsFile(side));
    }

    Path cdsArchive() {
        return dir.resolve(BakeFiles.cdsArchive(side));
    }

    /** The file's content, or null if it does not exist. */
    String read(String name) throws IOException {
        try {
            return Files.readString(file(name), StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    void write(String name, String content) throws IOException {
        Path target = file(name);
        Path temp = target.resolveSibling(name + ".tmp");
        Files.writeString(temp, content, StandardCharsets.UTF_8);
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** The background bake for this directory, if one is running. */
    Optional<ProcessHandle> runningBake() throws IOException {
        String lock = read(LOCK);
        if (lock == null) return Optional.empty();

        String[] parts = lock.trim().split(" ");
        long pid;
        long start;

        try {
            pid = Long.parseLong(parts[0]);
            start = parts.length > 1 ? Long.parseLong(parts[1]) : 0;
        } catch (NumberFormatException e) {
            return Optional.empty();
        }

        // A lock from a bake that died is stale; the start time tells a reused process id apart.
        return ProcessHandle.of(pid)
                .filter(ProcessHandle::isAlive)
                .filter(process -> start == 0 || process.info().startInstant().map(Instant::toEpochMilli).orElse(start) == start);
    }

    void lock(ProcessHandle process) throws IOException {
        long start = process.info().startInstant().map(Instant::toEpochMilli).orElse(0L);
        write(LOCK, process.pid() + " " + start + "\n");
    }
}
