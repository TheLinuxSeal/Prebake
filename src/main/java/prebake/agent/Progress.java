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

    /** The player's next request ({@link WindowProtocol#SHOW}, {@link WindowProtocol#PLAY}), or null. */
    String request();

    /** Says that something failed, and gives the player up to {@code seconds} to read it. */
    void failed(String text, int seconds);

    void close();

    /** Prebake's window, in a JVM of its own ({@code prebake.ui.BakeWindow}); while it is gone, the console. */
    final class Window implements Progress {
        private final Process process;
        private final BufferedWriter input;
        private final ConcurrentLinkedQueue<String> requests = new ConcurrentLinkedQueue<>();
        private final Console console = new Console();
        private volatile boolean gone;

        private Window(Process process) {
            this.process = process;
            this.input = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));

            Thread reader = new Thread(this::readRequests, "prebake window requests");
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
                while ((line = reader.readLine()) != null) requests.add(line.trim());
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
            send(WindowProtocol.BUTTONS, show ? "1" : "0", play ? "1" : "0");
        }

        @Override
        public String request() {
            return requests.poll();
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
        public String request() {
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
