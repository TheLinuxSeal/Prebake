package prebake.agent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/** Follows a log file that another process writes: each call returns the lines finished since the last. */
final class LogTail implements AutoCloseable {
    private final Path file;
    private final ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
    private final ByteArrayOutputStream partial = new ByteArrayOutputStream();
    private SeekableByteChannel channel;
    private long position;

    LogTail(Path file) {
        this.file = file;
    }

    /** The lines written since the last call; a line is finished at its line break. */
    List<String> read() {
        List<String> lines = new ArrayList<>();

        try {
            if (channel == null) {
                if (!Files.exists(file)) return lines;
                channel = Files.newByteChannel(file, StandardOpenOption.READ);
            }

            if (channel.size() < position) {
                // Started over: a new log in the same file.
                position = 0;
                partial.reset();
            }

            channel.position(position);
            int read;

            while ((read = channel.read(buffer.clear())) > 0) {
                position += read;
                buffer.flip();

                while (buffer.hasRemaining()) {
                    byte b = buffer.get();

                    if (b == '\n') {
                        lines.add(partial.toString(StandardCharsets.UTF_8));
                        partial.reset();
                    } else if (b != '\r') {
                        partial.write(b);
                    }
                }
            }
        } catch (IOException e) {
            // Read again next time.
        }

        return lines;
    }

    /** The rest, once the writer is done: also a last line without a line break. */
    List<String> rest() {
        List<String> lines = read();

        if (partial.size() > 0) {
            lines.add(partial.toString(StandardCharsets.UTF_8));
            partial.reset();
        }

        return lines;
    }

    @Override
    public void close() {
        try {
            if (channel != null) channel.close();
        } catch (IOException e) {
            // Nothing to do.
        }
    }
}
