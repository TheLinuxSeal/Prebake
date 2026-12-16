package prebake.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** The agent's side of Prebake's window, with a stand-in for the window's JVM. */
class ProgressTest {
    /** The window's JVM: what the agent writes to it, and its answers, written by the test. */
    private static final class FakeWindow extends Process {
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        final PipedInputStream answers = new PipedInputStream();
        final PipedOutputStream answer;
        volatile boolean alive = true;

        FakeWindow() throws IOException {
            answer = new PipedOutputStream(answers);
        }

        void say(String line) throws IOException {
            answer.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            answer.flush();
        }

        List<String> lines() {
            return received.toString(StandardCharsets.UTF_8).lines().toList();
        }

        @Override
        public OutputStream getOutputStream() {
            return received;
        }

        @Override
        public InputStream getInputStream() {
            return answers;
        }

        @Override
        public InputStream getErrorStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public int waitFor() {
            return 0;
        }

        @Override
        public int exitValue() {
            return 0;
        }

        @Override
        public boolean isAlive() {
            return alive;
        }

        @Override
        public void destroy() {
            alive = false;
        }
    }

    @Test
    void startBeginsTheSteps() throws IOException {
        FakeWindow window = new FakeWindow();
        Progress.Window progress = new Progress.Window(window);
        window.say("start");

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertTrue(progress.awaitStart()));
        List<String> lines = window.lines();
        assertEquals("buttons\t0\t1\t1", lines.getFirst(), "Start and Play now work while it waits");
        assertTrue(lines.getLast().equals("buttons\t0\t0\t0"), "and neither once it begins: " + lines);
    }

    @Test
    void playNowBeforeStartStartsTheGameAsUsual() throws IOException {
        FakeWindow window = new FakeWindow();
        Progress.Window progress = new Progress.Window(window);
        window.say("show"); // not a choice before Start: ignored
        window.say("play");

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertFalse(progress.awaitStart()));
    }

    @Test
    void withoutTheWindowThereIsNothingToWaitFor() throws IOException {
        FakeWindow window = new FakeWindow();
        Progress.Window progress = new Progress.Window(window);
        window.alive = false; // as a window JVM that found no display
        window.answer.close();

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertTrue(progress.awaitStart()));
        assertTrue(new Progress.Console().awaitStart());
    }

    @Test
    void anAnswerSentJustBeforeTheWindowWentStillCounts() throws IOException {
        FakeWindow window = new FakeWindow();
        Progress.Window progress = new Progress.Window(window);
        window.say("play");
        window.answer.close();
        window.alive = false;

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertFalse(progress.awaitStart()));
    }
}
