package prebake.agent;

import java.nio.file.Files;
import java.util.List;
import java.util.Optional;

/**
 * Called first thing in Knot's main method (see {@link KnotMainPatcher}), before Fabric does anything: runs the
 * baked game if there is a finished bake for this launch, else returns and lets Fabric start as usual, and bakes
 * when the game exits.
 *
 * <p>Nothing here may stop the game from starting: every failure ends in a normal Fabric launch.
 */
public final class LaunchHook {
    /** Set by {@link Agent#premain} from {@code -javaagent:prebake.jar=--force-rebake}. */
    static volatile boolean forceRebake;
    private static boolean called;

    private LaunchHook() {
    }

    public static void client(String[] args) {
        run("client", args);
    }

    public static void server(String[] args) {
        run("server", args);
    }

    private static void run(String side, String[] args) {
        synchronized (LaunchHook.class) {
            if (called) return;
            called = true;
        }

        try {
            decide(LaunchInputs.ofThisJvm(side, args));
        } catch (Throwable t) {
            Log.warn("unexpected error; starting with Fabric as usual", t);
        }
    }

    private static void decide(LaunchInputs in) throws Exception {
        AgentFiles files = new AgentFiles(Settings.bakeDir(in.workDir(), in.gameDir()), in.side());
        Optional<ProcessHandle> running = files.runningBake();

        if (running.isPresent()) {
            Log.info("A bake for this game is still running (process " + running.get().pid()
                    + "); starting with Fabric as usual. " + (forceRebake
                    ? Agent.FORCE_REBAKE + " has no effect while it runs: launch with it again after it finishes."
                    : "The next launch after it finishes starts faster."));
            return;
        }

        if (forceRebake) {
            BakeRecord.invalidate(files.dir); // even if this game never gets to bake, the old bake is not used again
            Log.info(Agent.FORCE_REBAKE + ": starting with Fabric as usual, and baking again after the game exits. "
                    + "Remove " + Agent.FORCE_REBAKE + " before the next launch, or every launch bakes again.");
            BackgroundBake.scheduleAtExit(in, files);
            return;
        }

        String fingerprint = Fingerprint.compute(in);
        String baked = files.read(AgentFiles.FINGERPRINT);
        String reason;

        if (fingerprint.equals(baked)) {
            List<String> missing = Relauncher.missingFiles(files);

            if (missing.isEmpty()) {
                Relauncher.run(in, files); // returns only if the baked game could not be started
                return;
            }

            reason = "A file of the bake is missing (" + missing.getFirst() + ")";
        } else if (baked == null) {
            reason = Files.isDirectory(files.dir) ? "The last bake did not finish" : "No bake yet";
        } else {
            reason = "Since the last bake, " + Fingerprint.describeChange(baked, fingerprint);
        }

        if (fingerprint.equals(files.read(AgentFiles.FAILED))) {
            Log.info(reason + ", and baking this setup failed before (see " + files.file(AgentFiles.LOG)
                    + "); starting with Fabric as usual. Prebake tries again when mods change.");
            return;
        }

        Log.info(reason + ": starting with Fabric as usual. Prebake bakes in the background after the game exits.");
        BackgroundBake.scheduleAtExit(in, files);
    }
}
