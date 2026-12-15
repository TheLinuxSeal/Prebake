package prebake.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** What the bake JVM and the baked game report back to the agent, through files in the bake directory. */
public final class BakeRecord {
    private BakeRecord() {
    }

    /** The fingerprint of the launch described by the bake directory's launch inputs, as of now. */
    public static String fingerprint(Path bakeDir) throws IOException {
        return Fingerprint.compute(LaunchInputs.read(bakeDir.resolve(AgentFiles.INPUTS)));
    }

    /** Marks the bake as finished and made for {@code fingerprint}; the next matching launch runs it. */
    public static void succeeded(Path bakeDir, String fingerprint) throws IOException {
        AgentFiles files = new AgentFiles(bakeDir, "");
        Files.deleteIfExists(files.file(AgentFiles.FAILED));
        files.write(AgentFiles.FINGERPRINT, fingerprint);
    }

    /** Remembers that baking {@code fingerprint} failed, so the agent does not retry it after every game. */
    public static void failed(Path bakeDir, String fingerprint) throws IOException {
        new AgentFiles(bakeDir, "").write(AgentFiles.FAILED, fingerprint);
    }

    public static void releaseLock(Path bakeDir) {
        try {
            Files.deleteIfExists(bakeDir.resolve(AgentFiles.LOCK));
        } catch (IOException e) {
            // A stale lock is ignored once its process is gone.
        }
    }

    /** Makes launches start with Fabric and bake again: the baked game refused to start, or a re-bake was asked for. */
    public static void invalidate(Path bakeDir) {
        try {
            Files.deleteIfExists(bakeDir.resolve(AgentFiles.FINGERPRINT));
        } catch (IOException e) {
            // Nothing better to do; the error that led here is reported by the caller.
        }
    }
}
