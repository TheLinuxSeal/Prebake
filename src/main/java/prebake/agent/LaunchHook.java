package prebake.agent;

import java.nio.file.Files;
import java.util.List;
import java.util.Optional;

import prebake.neoforge.NeoForgeAgent;

/**
 * Called first thing in the loader's main method, before the loader does anything: Knot's for Fabric (see
 * {@link KnotMainPatcher}), BootstrapLauncher's for NeoForge (see {@code prebake.neoforge.NeoForgePatcher}). Runs
 * the baked game if there is a finished bake for this launch, else returns and lets the loader start as usual, and
 * bakes when the game exits.
 *
 * <p>Nothing here may stop the game from starting: every failure ends in a normal launch.
 */
public final class LaunchHook {
    /** Set by {@link Agent#premain} from {@code -javaagent:prebake.jar=--force-rebake}. */
    static volatile boolean forceRebake;
    private static boolean called;

    private LaunchHook() {
    }

    public static void client(String[] args) {
        run(Loader.FABRIC, () -> LaunchInputs.ofThisJvm("client", args));
    }

    public static void server(String[] args) {
        run(Loader.FABRIC, () -> LaunchInputs.ofThisJvm("server", args));
    }

    /** NeoForge's BootstrapLauncher, with its main method's arguments (called by reflection). */
    public static void neoForge(String[] args) {
        run(Loader.NEOFORGE, () -> LaunchInputs.ofNeoForge(args));
    }

    private interface Inputs {
        LaunchInputs get() throws Exception;
    }

    private static void run(Loader loader, Inputs inputs) {
        synchronized (LaunchHook.class) {
            if (called) return;
            called = true;
        }

        try {
            decide(inputs.get());
        } catch (Throwable t) {
            Log.warn("unexpected error; " + loader.asUsual(), t);
        }
    }

    private static void decide(LaunchInputs in) throws Exception {
        AgentFiles files = new AgentFiles(Settings.bakeDir(in.workDir(), in.gameDir()), in.side());
        Optional<ProcessHandle> running = files.runningBake();
        String asUsual = in.loader().asUsual();

        if (running.isPresent()) {
            Log.info("A bake for this game is still running (process " + running.get().pid()
                    + "); " + asUsual + ". " + (forceRebake
                    ? Agent.FORCE_REBAKE + " has no effect while it runs: launch with it again after it finishes."
                    : "The next launch after it finishes starts faster."));
            return;
        }

        if (forceRebake) {
            BakeRecord.invalidate(files.dir); // even if this game never gets to bake, the old bake is not used again
            Log.info(Agent.FORCE_REBAKE + ": " + asUsual + ", and baking again after the game exits. "
                    + "Remove " + Agent.FORCE_REBAKE + " before the next launch, or every launch bakes again.");
            BackgroundBake.scheduleAtExit(in, files);
            return;
        }

        String fingerprint = Fingerprint.compute(in);
        String baked = files.read(AgentFiles.FINGERPRINT);
        String reason;

        if (fingerprint.equals(baked)) {
            List<String> missing = in.loader() == Loader.NEOFORGE
                    ? NeoForgeAgent.missingBakeFiles(files.dir, in.side())
                    : Relauncher.missingFiles(files);

            if (missing.isEmpty()) {
                if (in.loader() == Loader.NEOFORGE) {
                    Relauncher.runNeoForge(in, files); // returns once this JVM is set up to run the bake
                } else {
                    Relauncher.run(in, files); // returns only if the baked game could not be started
                }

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
                    + "); " + asUsual + ". Prebake tries again when mods change.");
            return;
        }

        Log.info(reason + ": " + asUsual + ". Prebake bakes in the background after the game exits.");
        BackgroundBake.scheduleAtExit(in, files);
    }
}
