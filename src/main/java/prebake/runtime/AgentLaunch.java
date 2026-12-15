package prebake.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import prebake.agent.BakeRecord;
import prebake.util.BakeFiles;

/** What a baked game started by the agent ({@code -Dprebake.agent=true}) does besides running. */
final class AgentLaunch {
    private static final String PROPERTY = "prebake.agent";
    private static final String PARENT_ENV = "PREBAKE_PARENT_PID";

    private AgentLaunch() {
    }

    static boolean active() {
        return Boolean.getBoolean(PROPERTY);
    }

    static void start(Path bakeDir, String side) {
        watchParent();
        checkClassDataArchive(bakeDir.resolve(BakeFiles.cdsArchive(side)));
    }

    /** The baked launcher refused to start (for example, mods changed): bake again instead of failing every launch. */
    static void bakeRejected(Path bakeDir) {
        BakeRecord.invalidate(bakeDir);
        System.out.println("[prebake] The baked game cannot start (see the error); the next launch starts with Fabric as "
                + "usual and bakes again.");
    }

    /**
     * When the agent waits for this game as a child process, it is the process the launcher watches. If the launcher
     * kills it, stop too, as the game would have.
     */
    private static void watchParent() {
        String pid = System.getenv(PARENT_ENV);
        if (pid == null) return;

        try {
            ProcessHandle.of(Long.parseLong(pid)).ifPresent(parent -> parent.onExit().thenRun(() -> {
                System.out.println("[prebake] The launching process ended; stopping the game.");
                System.out.flush();
                Runtime.getRuntime().halt(1);
            }));
        } catch (RuntimeException e) {
            // No watchdog; the game still runs normally.
        }
    }

    /**
     * The JVM makes a new class data archive when the JDK changes, but if a jar on the class path changed since the
     * archive was made, it only stops using it. Delete such an archive, so the next launch saves a new one.
     */
    private static void checkClassDataArchive(Path archive) {
        if (!Files.exists(archive)) return;

        try {
            Object using = Class.forName("jdk.internal.misc.CDS").getMethod("isUsingArchive").invoke(null);
            if (!Boolean.FALSE.equals(using)) return;

            BakeFiles.deleteIfExists(archive);
            System.out.println("[prebake] The class data archive did not match this launch; a new one is saved when the "
                    + "game exits next time.");
        } catch (ReflectiveOperationException | RuntimeException | IOException e) {
            // Cannot tell (the JVM may not export jdk.internal.misc here); leave the archive alone.
        }
    }
}
