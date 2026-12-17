package prebake.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Optional;

import prebake.neoforge.NeoForgeAgent;

/**
 * Called first thing in the loader's main method, before the loader does anything: Knot's for Fabric (see
 * {@link KnotMainPatcher}), BootstrapLauncher's for NeoForge (see {@code prebake.neoforge.NeoForgePatcher}). Runs
 * the baked game if there is a finished bake for this launch, else returns and lets the loader start as usual, and
 * bakes when the game exits; with {@link AutoBake} (by default on a client), bakes first.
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
        if (Settings.nativeRequested()) {
            Log.info("-D" + Settings.NATIVE + "=true: compiling the game to machine code is not available at launch yet, so it "
                    + "runs on the JVM as usual. (prebake native builds a native executable of a Fabric server or client by "
                    + "hand: see the README.)");
        }

        AgentFiles files = new AgentFiles(Settings.bakeDir(in.workDir(), in.gameDir()), in.side());

        if (in.loader() == Loader.FABRIC) {
            in = IgnoredMixins.apply(in, IgnoredMixins.current(files));
        } else if (IgnoredMixins.setByProperty()) {
            Log.info("-D" + Settings.IGNORE_MIXINS + " works with Fabric only: NeoForge's bake applies every mixin.");
        }

        try (AutoBake auto = AutoBake.forLaunch(in, files)) {
            decide(in, files, auto);
        }
    }

    /** With {@code auto} (null when off), bakes now instead of after the game exits. */
    private static void decide(LaunchInputs in, AgentFiles files, AutoBake auto) throws Exception {
        Optional<ProcessHandle> running = files.runningBake();
        String asUsual = in.loader().asUsual();

        if (running.isPresent() && (auto == null || !auto.awaitRunningBake(running.get()))) {
            if (auto == null) {
                Log.info("A bake for this game is still running (process " + running.get().pid()
                        + "); " + asUsual + ". " + (forceRebake
                        ? Agent.FORCE_REBAKE + " has no effect while it runs: launch with it again after it finishes."
                        : "The next launch after it finishes starts faster."));
            }

            return;
        }

        // The player may change the mixins to leave for the launch in Prebake's window before Start.
        if (auto != null) in = auto.inputs();
        String fingerprint = Fingerprint.compute(in);

        if (forceRebake) {
            BakeRecord.invalidate(files.dir); // even if this game never gets to bake, the old bake is not used again

            if (auto == null) {
                Log.info(Agent.FORCE_REBAKE + ": " + asUsual + ", and baking again after the game exits. "
                        + "Remove " + Agent.FORCE_REBAKE + " before the next launch, or every launch bakes again.");
                BackgroundBake.scheduleAtExit(in, files);
                return;
            }

            Log.info(Agent.FORCE_REBAKE + ": baking again. Remove " + Agent.FORCE_REBAKE
                    + " before the next launch, or every launch bakes again.");
            if (!auto.bake("Baking again, as asked", fingerprint)) return;
            in = auto.inputs();
            fingerprint = Fingerprint.compute(in);
        }

        for (boolean baked = false; ; baked = true) {
            String bakedFingerprint = files.read(AgentFiles.FINGERPRINT);
            String reason;

            if (fingerprint.equals(bakedFingerprint)) {
                List<String> missing = in.loader() == Loader.NEOFORGE
                        ? NeoForgeAgent.missingBakeFiles(files.dir, in.side())
                        : Relauncher.missingFiles(files);

                if (missing.isEmpty()) {
                    startBaked(in, files, auto);
                    return;
                }

                reason = "A file of the bake is missing (" + missing.getFirst() + ")";
            } else if (bakedFingerprint == null) {
                reason = Files.isDirectory(files.dir) ? "The last bake did not finish" : "No bake yet";
            } else {
                reason = "Since the last bake, " + Fingerprint.describeChange(bakedFingerprint, fingerprint);
            }

            if (fingerprint.equals(files.read(AgentFiles.FAILED))) {
                Log.info(reason + ", and baking this setup failed before (see " + files.file(AgentFiles.LOG)
                        + "); " + asUsual + ". Prebake tries again when mods change.");
                return;
            }

            if (auto == null) {
                Log.info(reason + ": " + asUsual + ". Prebake bakes in the background after the game exits.");
                BackgroundBake.scheduleAtExit(in, files);
                return;
            }

            if (baked) {
                Log.info("The new bake does not fit this launch either (" + reason + "); " + asUsual + ".");
                return;
            }

            if (!auto.bake(reason, fingerprint)) return;
            in = auto.inputs();
            fingerprint = Fingerprint.compute(in);
        }
    }

    private static void startBaked(LaunchInputs in, AgentFiles files, AutoBake auto) throws IOException {
        if (auto != null) {
            auto.recordArchive();
            auto.close(); // before the game starts: the window goes, and with exec nothing of it may stay open
        }

        if (in.loader() == Loader.NEOFORGE) {
            Relauncher.runNeoForge(in, files); // returns once this JVM is set up to run the bake
        } else {
            Relauncher.run(in, files); // returns only if the baked game could not be started
        }
    }
}
