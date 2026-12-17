package prebake.ui;

/**
 * What the agent and {@link BakeWindow} say to each other: a line each, fields separated by tabs. The agent writes
 * to the window's standard input, and the window answers on its standard output. The window closes when its input
 * ends. This class must not refer to AWT or Swing: the agent uses it in the game's JVM.
 */
public final class WindowProtocol {
    /** The main class of the window's JVM. */
    public static final String MAIN_CLASS = "prebake.ui.BakeWindow";

    /** {@code step <id> <state> <label> <detail>}: adds a step, or updates the one with that id. */
    public static final String STEP = "step";
    /** {@code log <line>}: a line of the log of the step that runs. */
    public static final String LOG = "log";
    /** {@code status <text>}: what goes on, in a sentence. */
    public static final String STATUS = "status";
    /** {@code buttons <show> <play> <start>}: which buttons work, 1 or 0 each. */
    public static final String BUTTONS = "buttons";
    /** {@code failed <text> <seconds>}: something failed; the window says so, and answers {@link #CONTINUE}. */
    public static final String FAILED = "failed";

    /**
     * {@code mixins <list> <editable>}: the mixins the bake leaves for the launch (Fabric), shown in a box under the
     * buttons, which the player may change before Start if {@code editable} is 1 (0: {@code -Dprebake.ignoreMixins}
     * sets them). The window answers {@code mixins <list>}, what the box holds, just before {@link #START}.
     */
    public static final String MIXINS = "mixins";
    /** The window's answer: begin the steps (the Start button). */
    public static final String START = "start";
    /** The window's answer: show the hidden game. */
    public static final String SHOW = "show";
    /** The window's answer: stop waiting and start the game now. */
    public static final String PLAY = "play";
    /** The window's answer: the player has read the failure, or did not in time. */
    public static final String CONTINUE = "continue";

    public static final String PENDING = "pending";
    public static final String RUNNING = "running";
    public static final String DONE = "done";
    public static final String FAILED_STATE = "failed";
    public static final String SKIPPED = "skipped";

    private WindowProtocol() {
    }

    /** One line: the fields with tabs and line breaks in them made spaces. */
    public static String line(String... fields) {
        StringBuilder line = new StringBuilder();

        for (int i = 0; i < fields.length; i++) {
            if (i > 0) line.append('\t');
            line.append(fields[i] == null ? "" : fields[i].replace('\t', ' ').replace('\n', ' ').replace('\r', ' '));
        }

        return line.toString();
    }

    /** The fields of a line, at least {@code count} of them (the missing ones empty). */
    public static String[] fields(String line, int count) {
        String[] parts = line.split("\t", -1);
        if (parts.length >= count) return parts;

        String[] padded = new String[count];
        for (int i = 0; i < count; i++) padded[i] = i < parts.length ? parts[i] : "";
        return padded;
    }
}
