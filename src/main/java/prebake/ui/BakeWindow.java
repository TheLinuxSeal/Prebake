package prebake.ui;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Pattern;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.text.BadLocationException;

import static prebake.ui.WindowProtocol.BUTTONS;
import static prebake.ui.WindowProtocol.CONTINUE;
import static prebake.ui.WindowProtocol.DONE;
import static prebake.ui.WindowProtocol.FAILED;
import static prebake.ui.WindowProtocol.FAILED_STATE;
import static prebake.ui.WindowProtocol.LOG;
import static prebake.ui.WindowProtocol.MIXINS;
import static prebake.ui.WindowProtocol.PENDING;
import static prebake.ui.WindowProtocol.PLAY;
import static prebake.ui.WindowProtocol.RUNNING;
import static prebake.ui.WindowProtocol.SHOW;
import static prebake.ui.WindowProtocol.SKIPPED;
import static prebake.ui.WindowProtocol.START;
import static prebake.ui.WindowProtocol.STATUS;
import static prebake.ui.WindowProtocol.STEP;

/**
 * The window a client shows while Prebake gets the game ready before it starts ({@code prebake.agent.AutoBake}): a
 * Start button (the steps wait for it unless {@code -Dprebake.autoStartBaking=true}) and one to show the hidden game at
 * the top, then the steps, the log of the one that runs, and a button to start playing now. It runs in a JVM of
 * its own, so that the game's JVM never loads AWT, and does what the agent writes to its standard input
 * ({@link WindowProtocol}). It closes when that input ends.
 */
public final class BakeWindow {
    private static final int MAX_LOG_LINES = 5000;
    private static final Pattern ESCAPES = Pattern.compile("\u001B\\[[0-9;?]*[A-Za-z]");
    private static final Color ACCENT = new Color(0x2F6FDB);
    private static final Color GOOD = new Color(0x2E9D4F);
    private static final Color BAD = new Color(0xD0453A);
    private static final Color QUIET = new Color(0x8A8F98);

    private final PrintStream out;
    private final ConcurrentLinkedQueue<String> incoming = new ConcurrentLinkedQueue<>();
    private final Map<String, Step> steps = new HashMap<>();

    private JFrame frame;
    private JPanel stepPanel;
    private JLabel status;
    private JProgressBar bar;
    private JTextArea log;
    private JScrollPane logScroll;
    private JButton start;
    private JButton show;
    private Component controlsGap;
    private JPanel mixinsRow;
    private JTextField mixins;
    private JButton play;
    private JButton next;
    private Timer countdown;
    private int secondsLeft;

    private BakeWindow(PrintStream out) {
        this.out = out;
    }

    public static void main(String[] args) throws Exception {
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);

        if (GraphicsEnvironment.isHeadless()) {
            System.err.println("[prebake] no display for the window");
            System.exit(3);
        }

        lookAndFeel();
        BakeWindow window = new BakeWindow(out);
        SwingUtilities.invokeAndWait(window::build);
        window.readInput();
    }

    private static void lookAndFeel() {
        UIManager.put("swing.boldMetal", Boolean.FALSE);
        String system = UIManager.getSystemLookAndFeelClassName();
        // GTK's look draws Swing poorly and slowly; Metal is the same everywhere.
        if (system.toLowerCase(Locale.ROOT).contains("gtk")) return;

        try {
            UIManager.setLookAndFeel(system);
        } catch (Exception e) {
            // Keep the default.
        }
    }

    private void build() {
        frame = new JFrame("Prebake");
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent event) {
                if (next.isVisible()) {
                    answer(CONTINUE);
                } else if (play.isEnabled()) {
                    answer(PLAY);
                }
            }
        });

        JPanel root = new JPanel(new BorderLayout(0, 12));
        root.setBorder(BorderFactory.createEmptyBorder(16, 18, 14, 18));

        JPanel top = new JPanel();
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        JLabel title = new JLabel("Getting the game ready to start faster");
        title.setFont(title.getFont().deriveFont(Font.BOLD, title.getFont().getSize2D() + 5));
        JLabel subtitle = new JLabel("Prebake does this once after mods change; every later start is faster.");
        subtitle.setForeground(QUIET);
        start = new JButton("Start");
        start.setToolTipText("Get the game ready now: bake the mods, then start the game hidden once. Prebake does this once after mods change.");
        start.setVisible(false);
        start.addActionListener(event -> {
            setControls(false, show.isVisible());
            if (mixinsRow.isVisible()) {
                mixins.setEditable(false);
                answer(WindowProtocol.line(MIXINS, mixins.getText().trim()));
            }
            answer(START);
        });
        show = new JButton("Show the hidden game");
        show.setToolTipText("The game starts hidden once, to save a class data archive. This shows its window.");
        show.setVisible(false);
        show.addActionListener(event -> {
            setControls(start.isVisible(), false);
            answer(SHOW);
        });
        // Start and Show the hidden game, at the top. FlowLayout leaves out hidden buttons; the strut keeps the row's
        // height while neither shows, so that the steps below do not move.
        JPanel controls = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        controlsGap = Box.createHorizontalStrut(8);
        controls.add(start);
        controls.add(controlsGap);
        controls.add(show);
        controls.add(Box.createRigidArea(new Dimension(0, start.getPreferredSize().height)));
        setControls(false, false);

        // For mod developers: mixins the bake leaves out, for Mixin to apply at launch. Shows once the agent sends them.
        mixinsRow = new JPanel(new BorderLayout(8, 0));
        JLabel mixinsLabel = new JLabel("Mixins to apply at launch:");
        mixins = new JTextField();
        mixins.setToolTipText("<html>For mod developers. Mixin configs (examplemod.mixins.json) or mixin classes, separated by "
                + "commas.<br>The bake leaves them out and they are applied as the game loads, as without Prebake; the "
                + "jars that hold them<br>are not baked, so building them again needs no new bake. Leave empty to bake "
                + "everything.</html>");
        mixinsLabel.setLabelFor(mixins);
        mixinsLabel.setToolTipText(mixins.getToolTipText());
        mixinsRow.add(mixinsLabel, BorderLayout.WEST);
        mixinsRow.add(mixins, BorderLayout.CENTER);
        mixinsRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, mixins.getPreferredSize().height));
        mixinsRow.setVisible(false);

        stepPanel = new JPanel(new GridBagLayout());
        for (JLabel label : new JLabel[] {title, subtitle}) label.setAlignmentX(Component.LEFT_ALIGNMENT);
        controls.setAlignmentX(Component.LEFT_ALIGNMENT);
        mixinsRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        stepPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
        top.add(title);
        top.add(Box.createVerticalStrut(4));
        top.add(subtitle);
        top.add(Box.createVerticalStrut(12));
        top.add(controls);
        top.add(Box.createVerticalStrut(10));
        top.add(mixinsRow);
        top.add(Box.createVerticalStrut(12));
        top.add(stepPanel);
        root.add(top, BorderLayout.NORTH);

        log = new JTextArea();
        log.setEditable(false);
        log.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        log.setMargin(new Insets(6, 8, 6, 8));
        logScroll = new JScrollPane(log);
        logScroll.setPreferredSize(new Dimension(780, 260));
        root.add(logScroll, BorderLayout.CENTER);

        JPanel bottom = new JPanel(new BorderLayout(12, 8));
        status = new JLabel(" ");
        bar = new JProgressBar();
        bar.setIndeterminate(true);
        play = new JButton("Play now");
        play.setToolTipText("Start the game now. What is left is done later, and this launch is not faster.");
        play.setEnabled(false);
        play.addActionListener(event -> {
            play.setEnabled(false);
            setControls(false, false);
            answer(PLAY);
        });
        next = new JButton("Continue");
        next.setVisible(false);
        next.addActionListener(event -> {
            stopCountdown();
            next.setEnabled(false);
            answer(CONTINUE);
        });
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.add(play);
        buttons.add(next);
        bottom.add(status, BorderLayout.NORTH);
        bottom.add(bar, BorderLayout.CENTER);
        bottom.add(buttons, BorderLayout.EAST);
        root.add(bottom, BorderLayout.SOUTH);

        frame.setContentPane(root);
        frame.pack();
        frame.setMinimumSize(new Dimension(620, 440));
        frame.setLocationRelativeTo(null);
        frame.setVisible(true);
        frame.toFront();

        new Timer(80, event -> drain()).start();
        new Timer(1000, event -> steps.values().forEach(Step::tick)).start();
    }

    /** Reads commands until the input ends, then closes. */
    private void readInput() {
        try (BufferedReader input = new BufferedReader(new InputStreamReader(new FileInputStream(FileDescriptor.in), StandardCharsets.UTF_8))) {
            String line;
            while ((line = input.readLine()) != null) incoming.add(line);
        } catch (IOException e) {
            // As at the end of input.
        }

        try {
            SwingUtilities.invokeAndWait(() -> {
                drain();
                frame.dispose();
            });
        } catch (Exception e) {
            // Exiting anyway.
        }

        System.exit(0);
    }

    private void drain() {
        StringBuilder lines = new StringBuilder();
        String line;

        while ((line = incoming.poll()) != null) {
            String command = line.contains("\t") ? line.substring(0, line.indexOf('\t')) : line;

            if (command.equals(LOG)) {
                lines.append(ESCAPES.matcher(line.substring(Math.min(line.length(), LOG.length() + 1))).replaceAll("")).append('\n');
                continue;
            }

            appendLog(lines);
            lines.setLength(0);
            apply(command, line);
        }

        appendLog(lines);
    }

    private void apply(String command, String line) {
        switch (command) {
            case STEP -> {
                String[] fields = WindowProtocol.fields(line, 5);
                steps.computeIfAbsent(fields[1], id -> new Step()).set(fields[2], fields[3], fields[4]);
                bar.setIndeterminate(steps.values().stream().anyMatch(step -> step.state.equals(RUNNING)));
            }
            case STATUS -> status.setText(WindowProtocol.fields(line, 2)[1]);
            case MIXINS -> {
                String[] fields = WindowProtocol.fields(line, 3);
                mixins.setText(fields[1]);
                mixins.setEditable(fields[2].equals("1"));
                if (!mixins.isEditable()) mixins.setToolTipText("Set by -Dprebake.ignoreMixins in the game's JVM arguments.");
                mixinsRow.setVisible(true);
                frame.pack();
            }
            case BUTTONS -> {
                String[] fields = WindowProtocol.fields(line, 4);
                // Start and Show the hidden game show only while they work: a greyed-out button reads like an enabled
                // one in some looks.
                boolean waiting = fields[3].equals("1");
                setControls(waiting, fields[1].equals("1"));
                play.setEnabled(fields[2].equals("1"));

                if (waiting) {
                    frame.getRootPane().setDefaultButton(start);
                    start.requestFocusInWindow();
                    frame.toFront();
                }
            }
            case FAILED -> {
                String[] fields = WindowProtocol.fields(line, 3);
                status.setText(fields[1]);
                status.setForeground(BAD);
                setControls(false, false);
                play.setVisible(false);
                bar.setIndeterminate(false);
                bar.setVisible(false);
                startCountdown(fields[2]);
            }
            default -> {
                // Unknown: from a newer agent.
            }
        }
    }

    /** Which of the buttons at the top show; the gap between them only with both. */
    private void setControls(boolean startShown, boolean showShown) {
        start.setVisible(startShown);
        show.setVisible(showShown);
        controlsGap.setVisible(startShown && showShown);
        if (!startShown && frame.getRootPane().getDefaultButton() == start) frame.getRootPane().setDefaultButton(null);
    }

    private void appendLog(StringBuilder lines) {
        if (lines.isEmpty()) return;

        JScrollBar scroll = logScroll.getVerticalScrollBar();
        boolean atEnd = scroll.getValue() + scroll.getVisibleAmount() >= scroll.getMaximum() - 4;
        log.append(lines.toString());

        int extra = log.getLineCount() - MAX_LOG_LINES;
        if (extra > 0) {
            try {
                log.replaceRange("", 0, log.getLineStartOffset(extra));
            } catch (BadLocationException e) {
                // Keep it all.
            }
        }

        if (atEnd) log.setCaretPosition(log.getDocument().getLength());
    }

    private void startCountdown(String seconds) {
        try {
            secondsLeft = Math.max(1, Integer.parseInt(seconds.trim()));
        } catch (NumberFormatException e) {
            secondsLeft = 30;
        }

        next.setVisible(true);
        next.setText("Continue (" + secondsLeft + ")");
        frame.toFront();
        countdown = new Timer(1000, event -> {
            if (--secondsLeft > 0) {
                next.setText("Continue (" + secondsLeft + ")");
            } else {
                stopCountdown();
                next.setEnabled(false);
                answer(CONTINUE);
            }
        });
        countdown.start();
    }

    private void stopCountdown() {
        if (countdown != null) countdown.stop();
        next.setText("Continue");
    }

    private void answer(String request) {
        out.println(request);
    }

    /** A step's row: its state, its name and detail, and how long it has run. */
    private final class Step {
        private final StateIcon icon = new StateIcon();
        private final JLabel name = new JLabel();
        private final JLabel detail = new JLabel();
        private final JLabel time = new JLabel();
        private String state = PENDING;
        private long started;
        private long ended;

        Step() {
            int row = steps.size();
            name.setIcon(icon);
            name.setIconTextGap(10);
            detail.setForeground(QUIET);
            time.setForeground(QUIET);

            GridBagConstraints at = new GridBagConstraints();
            at.gridy = row;
            at.anchor = GridBagConstraints.WEST;
            at.insets = new Insets(3, 0, 3, 14);
            at.gridx = 0;
            stepPanel.add(name, at);
            at.gridx = 1;
            at.weightx = 1;
            stepPanel.add(detail, at);
            at.gridx = 2;
            at.weightx = 0;
            at.anchor = GridBagConstraints.EAST;
            at.insets = new Insets(3, 0, 3, 0);
            stepPanel.add(time, at);
            stepPanel.revalidate();
        }

        void set(String state, String label, String text) {
            if (state.equals(RUNNING) && !this.state.equals(RUNNING)) {
                started = System.nanoTime();
                ended = 0;
            } else if (!state.equals(RUNNING) && this.state.equals(RUNNING)) {
                ended = System.nanoTime();
            }

            this.state = state;
            icon.state = state;
            if (!label.isEmpty()) name.setText(label);
            detail.setText(text);
            name.setFont(name.getFont().deriveFont(state.equals(RUNNING) ? Font.BOLD : Font.PLAIN));
            name.setForeground(state.equals(PENDING) || state.equals(SKIPPED) ? QUIET : UIManager.getColor("Label.foreground"));
            tick();
            name.repaint();
        }

        void tick() {
            if (started == 0) {
                time.setText("");
                return;
            }

            long seconds = ((ended != 0 ? ended : System.nanoTime()) - started) / 1_000_000_000L;
            time.setText(String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60));
        }
    }

    /** A small round mark for a step's state. */
    private static final class StateIcon implements Icon {
        private static final int SIZE = 16;
        String state = PENDING;

        @Override
        public void paintIcon(Component component, Graphics graphics, int x, int y) {
            Graphics2D g = (Graphics2D) graphics.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.translate(x, y);
            g.setStroke(new BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));

            switch (state) {
                case RUNNING -> {
                    g.setColor(ACCENT);
                    g.drawOval(1, 1, SIZE - 3, SIZE - 3);
                    g.fillOval(5, 5, SIZE - 10, SIZE - 10);
                }
                case DONE -> {
                    g.setColor(GOOD);
                    g.fillOval(0, 0, SIZE - 1, SIZE - 1);
                    g.setColor(Color.WHITE);
                    g.drawPolyline(new int[] {4, 7, 12}, new int[] {8, 11, 5}, 3);
                }
                case FAILED_STATE -> {
                    g.setColor(BAD);
                    g.fillOval(0, 0, SIZE - 1, SIZE - 1);
                    g.setColor(Color.WHITE);
                    g.drawLine(5, 5, 10, 10);
                    g.drawLine(10, 5, 5, 10);
                }
                case SKIPPED -> {
                    g.setColor(QUIET);
                    g.drawOval(1, 1, SIZE - 3, SIZE - 3);
                    g.drawLine(5, 8, 10, 8);
                }
                default -> {
                    g.setColor(QUIET);
                    g.drawOval(1, 1, SIZE - 3, SIZE - 3);
                }
            }

            g.dispose();
        }

        @Override
        public int getIconWidth() {
            return SIZE;
        }

        @Override
        public int getIconHeight() {
            return SIZE;
        }
    }
}
