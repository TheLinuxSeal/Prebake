package prebake.agent;

import java.util.List;
import java.util.Map;

/**
 * Replaces the running process with another program ({@code execve}), so the baked game keeps the process that the
 * launcher started and watches. Needs the Foreign Function API (Java 22+): this is the version older Java versions
 * load, which cannot; the multi-release jar has the real one in {@code META-INF/versions/22}.
 */
final class NativeExec {
    private NativeExec() {
    }

    static boolean supported() {
        return false;
    }

    /** Only returns by throwing. */
    static void exec(List<String> command, Map<String, String> environment) throws Throwable {
        throw new UnsupportedOperationException("needs Java 22 or newer");
    }
}
