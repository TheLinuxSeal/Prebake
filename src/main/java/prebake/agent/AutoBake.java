package prebake.agent;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import prebake.runtime.LiveMixins;
import prebake.ui.WindowProtocol;
import prebake.util.BakeFiles;

import static prebake.ui.WindowProtocol.DONE;
import static prebake.ui.WindowProtocol.FAILED_STATE;
import static prebake.ui.WindowProtocol.PENDING;
import static prebake.ui.WindowProtocol.RUNNING;
import static prebake.ui.WindowProtocol.SKIPPED;

/**
 * Gets the game ready before it starts, with {@code -Dprebake.auto=true} ({@link Settings#AUTO}, the default on a
 * client with a display). Instead of starting as usual and baking after the game exits, it bakes first. Then, on a
 * client, it starts the baked game hidden once, so that the JVM saves the class data archive ({@link Training}).
 * Then the player's game starts, baked. A client shows all this in Prebake's window ({@code prebake.ui.BakeWindow}),
 * which waits for the player to press Start first (unless {@link Settings#AUTO_START}), with buttons to show the hidden
 * game or to start playing at once; a server shows the bake's log in its console.
 *
 * <p>As in the rest of the launch hook, nothing here may stop the game from starting: whatever fails, the game
 * starts, as usual or baked.
 */
final class AutoBake implements AutoCloseable {
    private static final String BAKE = "bake";
    private static final String RECORD = "record";
    private static final String START = "start";
    private static final String BAKE_LABEL = "Bake mods and Mixins";
    private static final String RECORD_LABEL = "Start the game hidden once, to save a class data archive";
    private static final String START_LABEL = "Start the game";
    private static final long BAKE_LIMIT = TimeUnit.MINUTES.toNanos(30);
    private static final long TRAINING_LIMIT = TimeUnit.MINUTES.toNanos(15);
    /** The bake's summary: {@code [prebake] baked 64,263 classes in 16.3 s: ...} (NeoForge) or {@code ... scanned in} (Fabric). */
    private static final Pattern SUMMARY = Pattern.compile("\\[prebake] (?:baked )?([\\d,.]+ classes)(?: scanned)? in ([\\d.]+ s)");

    /** The launch's inputs; the player may change the mixins to leave for the launch before Start. */
    private LaunchInputs in;
    private final AgentFiles files;
    private Progress progress;
    private boolean recordShown;
    private boolean begun;
    private String summary;

    private AutoBake(LaunchInputs in, AgentFiles files) {
        this.in = in;
        this.files = files;
    }

    /** For a launch with {@link Settings#AUTO} on, else null. */
    static AutoBake forLaunch(LaunchInputs in, AgentFiles files) {
        return Settings.auto(in.client()) ? new AutoBake(in, files) : null;
    }

    /** Opens the window, or else the console, with the steps to come. */
    private Progress progress(boolean baking) {
        if (progress != null) return progress;

        progress = in.client() ? Progress.Window.open(in) : null;
        if (progress == null) progress = new Progress.Console();

        if (baking) progress.step(BAKE, PENDING, BAKE_LABEL, "");
        if (baking && in.loader() == Loader.FABRIC) progress.mixins(IgnoredMixins.of(in), !IgnoredMixins.setByProperty());
        recordShown = Relauncher.trainingSupported(in) && Relauncher.archiveToSave(in, files, baking);
        if (recordShown) progress.step(RECORD, PENDING, RECORD_LABEL, "");
        progress.step(START, PENDING, START_LABEL, "");
        return progress;
    }

    /**
     * Before the first step: unless {@link Settings#AUTO_START}, Prebake's window waits for the player to press Start.
     * False if they chose to play now instead: the game starts as usual, and the window opens again at the next launch.
     */
    private boolean begin() {
        if (begun) return true;
        begun = true;
        if (!Settings.autoStart() && !progress.awaitStart()) return false;

        String answer = progress.mixinsAnswer();

        if (answer != null && in.loader() == Loader.FABRIC && !IgnoredMixins.setByProperty()) {
            String list = LiveMixins.Names.parse(answer).format();

            try {
                IgnoredMixins.save(files, list);
            } catch (IOException e) {
                Log.warn("cannot keep the mixins to apply at launch for the next launches", e);
            }

            if (!list.equals(IgnoredMixins.of(in))) {
                in = IgnoredMixins.apply(in, list);
                Log.info(list.isEmpty() ? "No mixins to apply at launch any more: the bake applies them all."
                        : "Mixins to apply at launch, as typed in Prebake's window: " + list);
            }
        }

        return true;
    }

    /** The launch's inputs, with the mixins to leave for the launch as the player last set them. */
    LaunchInputs inputs() {
        return in;
    }

    /** The player chose Play now before Start: the game starts as usual, and the window opens again next time. */
    private boolean playAsUsual() {
        Log.info("Play now, as asked: " + in.loader().asUsual() + ". Prebake's window opens again at the next launch.");
        return false;
    }

    /** A bake started earlier still runs: waits for it. False if the player would rather play now. */
    boolean awaitRunningBake(ProcessHandle bake) {
        Progress p = progress(true);

        if (!begin()) {
            Log.info("Play now, as asked: " + in.loader().asUsual() + ". The bake that started earlier goes on (process "
                    + bake.pid() + "), and the next launch after it finishes starts faster.");
            return false;
        }

        p.step(BAKE, RUNNING, BAKE_LABEL, "a bake started earlier is still running");
        p.status("Waiting for a bake that started earlier.");
        Log.info("A bake for this game is still running (process " + bake.pid() + "); waiting for it (log: "
                + files.file(AgentFiles.LOG) + ").");
        if (!follow(bake)) return false;

        p.step(BAKE, DONE, "", "the earlier bake finished");
        return true;
    }

    /** Bakes now. True once there is a bake for {@code fingerprint}; false to start as usual. */
    boolean bake(String reason, String fingerprint) throws IOException {
        Progress p = progress(true);
        if (!begin()) return playAsUsual();
        fingerprint = Fingerprint.compute(in); // the mixins to leave for the launch may have changed

        Process bake = BackgroundBake.start(in, files);

        if (bake == null) {
            // One started since the launch looked (another launch of the same game).
            ProcessHandle running = files.runningBake().orElse(null);
            if (running != null && !awaitRunningBake(running)) return false;
            return fingerprint.equals(files.read(AgentFiles.FINGERPRINT));
        }

        p.step(BAKE, RUNNING, BAKE_LABEL, reason.toLowerCase(Locale.ROOT).charAt(0) + reason.substring(1));
        p.status("Applying the mods' changes to the game's classes once, instead of at every start.");
        Log.info(reason + ": baking before the game starts (process " + bake.pid() + ", log: " + files.file(AgentFiles.LOG) + ").");
        if (!follow(bake.toHandle())) return false;

        if (fingerprint.equals(files.read(AgentFiles.FINGERPRINT))) {
            p.step(BAKE, DONE, "", summary != null ? summary : "done");
            Log.info("Baked" + (summary != null ? " " + summary : "") + ".");
            return true;
        }

        p.step(BAKE, FAILED_STATE, "", "see the log");
        Log.info("Baking failed (log: " + files.file(AgentFiles.LOG) + "); " + in.loader().asUsual()
                + ". Prebake tries again when mods change.");
        p.failed("Baking failed, so the game starts as usual. The log above says why (it is also in "
                + files.file(AgentFiles.LOG) + "). Prebake tries again when mods change.", 30);
        return false;
    }

    /**
     * Shows the bake's log until it ends. False if the player chose to play now, or it took too long: the bake goes on
     * in the background, and the next launch after it finishes uses it.
     */
    private boolean follow(ProcessHandle bake) {
        progress.buttons(false, true);
        long start = System.nanoTime();

        try (LogTail tail = new LogTail(files.file(AgentFiles.LOG))) {
            while (bake.isAlive()) {
                show(tail.read());
                String stop = WindowProtocol.PLAY.equals(progress.request()) ? "as asked"
                        : System.nanoTime() - start > BAKE_LIMIT ? "since the bake takes longer than 30 minutes" : null;

                if (stop != null) {
                    progress.step(BAKE, SKIPPED, "", "goes on in the background");
                    Log.info("Starting the game now, " + stop + ". The bake goes on in the background (process " + bake.pid()
                            + "), and the next launch after it finishes starts faster.");
                    return false;
                }

                Progress.sleep(100);
            }

            show(tail.rest());
        } finally {
            progress.buttons(false, false);
        }

        return true;
    }

    private void show(List<String> lines) {
        for (String line : lines) {
            progress.log(line);
            Matcher matcher = SUMMARY.matcher(line);
            if (matcher.find()) summary = matcher.group(1) + " in " + matcher.group(2);
        }
    }

    /**
     * On a client, before the baked game starts: starts it hidden once, so that the JVM saves the class data archive
     * when it exits, unless there is one already or the baked game would not keep one.
     */
    void recordArchive() {
        if (!Relauncher.archiveToSave(in, files, false) || !Relauncher.trainingSupported(in)) {
            if (recordShown) progress.step(RECORD, SKIPPED, "", "not needed");
            return;
        }

        Progress p = progress(false);

        if (!begin()) {
            p.step(RECORD, SKIPPED, "", "the game saves it when it exits instead");
            Log.info("Play now, as asked: starting the baked game, which saves the class data archive when it exits.");
            return;
        }

        Path log = files.file(in.side() + "-" + AgentFiles.TRAINING_LOG);
        Process game;

        try {
            List<String> command = Relauncher.trainingCommand(in, files);
            ProcessBuilder builder = new ProcessBuilder(command)
                    .directory(in.workDir().toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile());
            builder.environment().clear();
            builder.environment().putAll(Relauncher.trainingEnvironment(in));
            Relauncher.countArchiveAttempt(files);
            game = builder.start();
        } catch (IOException e) {
            Log.warn("cannot start the game hidden; it saves the class data archive when it exits instead", e);
            p.step(RECORD, FAILED_STATE, RECORD_LABEL, "it did not start");
            return;
        }

        p.step(RECORD, RUNNING, RECORD_LABEL, "it closes by itself once it has loaded");
        p.status("The game runs hidden until it has loaded, so the JVM can save what it loaded for later starts.");
        Log.info("Starting the baked game hidden, once, so that the JVM saves a class data archive (log: " + log + ").");

        long start = System.nanoTime();
        String stopped = run(game, log, start);
        long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
        String time = String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);

        // An archive is kept only from a game that loaded and closed: one that was stopped may have been cut off while
        // saved, and one that failed (an error, a crash) covers a start that went wrong.
        boolean failed = stopped == null && game.exitValue() != 0;

        try {
            if (stopped != null || failed) BakeFiles.deleteIfExists(files.cdsArchive());
        } catch (IOException e) {
            Log.warn("cannot delete the class data archive of a hidden start that did not finish", e);
        }

        if (Files.exists(files.cdsArchive())) {
            try {
                Relauncher.archiveSavedWithAgent(in, files);
            } catch (IOException e) {
                Log.warn("cannot note how the class data archive was saved; the game may not use it", e);
            }

            String size = size(files.cdsArchive());
            p.step(RECORD, DONE, "", "saved" + size + " in " + time);
            Log.info("The JVM saved the class data archive" + size + " in " + time + ".");
        } else {
            String why = stopped != null ? stopped : "the game exited with status " + game.exitValue();
            p.step(RECORD, stopped != null ? SKIPPED : FAILED_STATE, "", "the game saves it when it exits instead");
            Log.info("No class data archive yet (" + why + "); the game saves it when it exits instead (log: " + log + ").");
        }
    }

    /** Shows the hidden game's log until it exits. Returns why it was stopped, or null if it exited by itself. */
    private String run(Process game, Path log, long start) {
        progress.buttons(true, true);
        String stopped = null;
        // What the game started, such as an error message it shows (NeoForge runs zenity or kdialog). Ended with the
        // game: once the game is gone, its children are no longer its descendants.
        List<ProcessHandle> children = List.of();
        long childrenAt = 0;

        try (LogTail tail = new LogTail(log); Writer control = new OutputStreamWriter(game.getOutputStream(), StandardCharsets.UTF_8)) {
            while (game.isAlive()) {
                if (System.nanoTime() - childrenAt > TimeUnit.SECONDS.toNanos(1)) {
                    children = game.descendants().toList();
                    childrenAt = System.nanoTime();
                }

                for (String line : tail.read()) progress.log(line);
                String request = progress.request();

                if (WindowProtocol.SHOW.equals(request)) {
                    try {
                        control.write(Training.SHOW + "\n");
                        control.flush();
                    } catch (IOException e) {
                        // The game is exiting.
                    }
                } else if (WindowProtocol.PLAY.equals(request)) {
                    stopped = "stopped, as asked";
                } else if (System.nanoTime() - start > TRAINING_LIMIT) {
                    stopped = "stopped after 15 minutes";
                }

                if (stopped != null) {
                    children = game.descendants().toList();
                    game.destroyForcibly();
                    break;
                }

                Progress.sleep(100);
            }

            waitFor(game);
            for (String line : tail.rest()) progress.log(line);
        } catch (IOException e) {
            waitFor(game);
        } finally {
            children.forEach(ProcessHandle::destroyForcibly); // a reused process id is not this process: Java checks
            progress.buttons(false, false);
        }

        return stopped;
    }

    private static void waitFor(Process process) {
        while (true) {
            try {
                process.waitFor();
                return;
            } catch (InterruptedException e) {
                // Keep waiting: the game must be gone before the next one starts.
            }
        }
    }

    private static String size(Path file) {
        try {
            return String.format(Locale.ROOT, ", %d MB,", Files.size(file) / (1024 * 1024));
        } catch (IOException e) {
            return "";
        }
    }

    /** Closes the window: the game starts. */
    @Override
    public void close() {
        if (progress == null) return;

        progress.step(START, RUNNING, START_LABEL, "");
        progress.close();
        progress = null;
    }
}
