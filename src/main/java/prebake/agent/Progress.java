package prebake.agent;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import prebake.ui.WindowProtocol;

/**
 * Where {@link AutoBake} shows what it does: in Prebake's window on a client ({@link Window}), else in the console
 * ({@link Console}).
 */
interface Progress {
    void step(String id, String state, String label, String detail);

    void log(String line);

    void status(String text);

    void buttons(boolean show, boolean play);

    /**
     * Before the first step: waits until the player presses Start ({@link WindowProtocol#START}). False if they chose
     * Play now, or closed the window, instead. True at once where there is nothing to press: in the console, or once
     * the window is gone (it exits at once without a display).
     */
    boolean awaitStart();

    /** The player's next request ({@link WindowProtocol#SHOW}, {@link WindowProtocol#PLAY}), or null. */
    String request();

    /** Shows the mixins the bake leaves for the launch, in a box the player may change before Start if {@code editable}. */
    void mixins(String list, boolean editable);

    /** What that box held when the player pressed Start, or null: no window, or no box. */
    String mixinsAnswer();

    /** Says that something failed, and gives the player up to {@code seconds} to read it. */
    void failed(String text, int seconds);

    void close();

    /** Prebake's window, in a JVM of its own ({@code prebake.ui.BakeWindow}); while it is gone, the console. */
    final class Window implements Progress {
        private final Process process;
        private final BufferedWriter input;
        private final ConcurrentLinkedQueue<String> requests = new ConcurrentLinkedQueue<>();
        private final Console console = new Console();
        private final Thread reader;
        private volatile boolean gone;
        private volatile String mixinsAnswer;

        Window(Process process) {
            this.process = process;
            this.input = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));

            reader = new Thread(this::readRequests, "prebake window requests");
            reader.setDaemon(true);
            reader.start();
        }

        /** Opens the window, or returns null if its JVM cannot start. */
        static Window open(LaunchInputs in) {
            List<String> command = List.of(in.javaCommand().toString(), "-Xmx128m", "-XX:+UseSerialGC",
                    "-XX:TieredStopAtLevel=1", "-Dawt.useSystemAAFontSettings=on", "-Dapple.awt.application.name=Prebake",
                    "-cp", in.agentJar().toString(), WindowProtocol.MAIN_CLASS);
            ProcessBuilder builder = new ProcessBuilder(command)
                    .directory(in.workDir().toFile())
                    .redirectError(ProcessBuilder.Redirect.INHERIT);
            List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS").forEach(builder.environment()::remove);

            try {
                return new Window(builder.start());
            } catch (IOException e) {
                Log.warn("cannot open Prebake's window; following the bake here instead", e);
                return null;
            }
        }

        private void readRequests() {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith(WindowProtocol.MIXINS + "\t")) {
                        mixinsAnswer = WindowProtocol.fields(line, 2)[1].trim();
                    } else {
                        requests.add(line.trim());
                    }
                }
            } catch (IOException e) {
                // The window is gone.
            }

            gone = true;
        }

        private void send(String... fields) {
            if (gone) return;

            try {
                input.write(WindowProtocol.line(fields));
                input.newLine();
                input.flush();
            } catch (IOException e) {
                gone = true;
            }
        }

        private boolean usable() {
            if (gone || !process.isAlive()) {
                if (!gone) Log.info("Prebake's window closed; following the bake here instead.");
                gone = true;
                return false;
            }

            return true;
        }

        @Override
        public void step(String id, String state, String label, String detail) {
            send(WindowProtocol.STEP, id, state, label, detail);
        }

        @Override
        public void log(String line) {
            if (usable()) {
                send(WindowProtocol.LOG, line);
            } else {
                console.log(line);
            }
        }

        @Override
        public void status(String text) {
            send(WindowProtocol.STATUS, text);
        }

        @Override
        public void buttons(boolean show, boolean play) {
            send(WindowProtocol.BUTTONS, show ? "1" : "0", play ? "1" : "0", "0");
        }

        @Override
        public boolean awaitStart() {
            send(WindowProtocol.BUTTONS, "0", "1", "1");
            send(WindowProtocol.STATUS, "Press Start to get the game ready, or Play now to start it as usual this time.");

            for (int polls = 0; ; polls++) {
                boolean open = usable();
                if (!open) awaitReader(); // an answer sent just before the window went still counts

                // Said once the window has stayed: without a display or AWT, its JVM exits at once, and nothing waits.
                if (open && polls == 20) {
                    Log.info("Prebake's window waits for Start (-D" + Settings.AUTO_START + "=true starts at once).");
                }

                String request;

                while ((request = requests.poll()) != null) {
                    if (WindowProtocol.START.equals(request)) {
                        send(WindowProtocol.BUTTONS, "0", "0", "0");
                        return true;
                    }

                    if (WindowProtocol.PLAY.equals(request)) return false;
                }

                if (!open) return true;
                sleep(100);
            }
        }

        @Override
        public String request() {
            return requests.poll();
        }

        @Override
        public void mixins(String list, boolean editable) {
            send(WindowProtocol.MIXINS, list, editable ? "1" : "0");
        }

        @Override
        public String mixinsAnswer() {
            return mixinsAnswer;
        }

        @Override
        public void failed(String text, int seconds) {
            send(WindowProtocol.FAILED, text, Integer.toString(seconds));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds + 5);

            while (usable() && System.nanoTime() < until) {
                if (WindowProtocol.CONTINUE.equals(requests.poll())) return;
                sleep(100);
            }
        }

        private void awaitReader() {
            try {
                reader.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /** Ends the window's input, which closes it. Its pipe must not live on in the game (exec keeps open files). */
        @Override
        public void close() {
            try {
                input.close();
            } catch (IOException e) {
                // Closed already.
            }

            try {
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroy();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }

            try {
                process.getInputStream().close();
            } catch (IOException e) {
                // Closed already.
            }
        }
    }

    /** The console: the log's lines, indented; the steps are in the agent's own messages. */
    final class Console implements Progress {
        @Override
        public void step(String id, String state, String label, String detail) {
        }

        @Override
        public void log(String line) {
            Log.line("  | " + line);
        }

        @Override
        public void status(String text) {
        }

        @Override
        public void buttons(boolean show, boolean play) {
        }

        @Override
        public boolean awaitStart() {
            return true;
        }

        @Override
        public String request() {
            return null;
        }

        @Override
        public void mixins(String list, boolean editable) {
        }

        @Override
        public String mixinsAnswer() {
            return null;
        }

        @Override
        public void failed(String text, int seconds) {
        }

        @Override
        public void close() {
        }
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
