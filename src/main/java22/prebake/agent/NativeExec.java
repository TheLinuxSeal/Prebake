package prebake.agent;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Replaces the running process with another program ({@code execve}) on Linux and macOS, through the Foreign
 * Function API. The process keeps its id, standard streams and parent, so launchers and terminals see no change.
 */
final class NativeExec {
    private static final int F_SETFD = 2;     // Linux and macOS
    private static final int FD_CLOEXEC = 1;  // Linux and macOS
    /** Big enough for sigset_t on Linux (128 bytes) and macOS (4 bytes). */
    private static final long SIGSET_BYTES = 128;

    private NativeExec() {
    }

    static boolean supported() {
        return os().startsWith("linux") || os().startsWith("mac");
    }

    /** Only returns by throwing. Before the call, nothing in this JVM has changed that matters if it fails. */
    @SuppressWarnings("restricted") // the agent's whole point here; the JVM warns unless native access is enabled
    static void exec(List<String> command, Map<String, String> environment) throws Throwable {
        boolean mac = os().startsWith("mac");
        Linker linker = Linker.nativeLinker();
        SymbolLookup libc = linker.defaultLookup();

        MethodHandle execve = linker.downcallHandle(libc.find("execve").orElseThrow(),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS), Linker.Option.captureCallState("errno"));
        MethodHandle fcntl = linker.downcallHandle(libc.find("fcntl").orElseThrow(),
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), Linker.Option.firstVariadicArg(2));
        MethodHandle sigmask = linker.downcallHandle(libc.find("pthread_sigmask").or(() -> libc.find("sigprocmask")).orElseThrow(),
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS));

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment path = arena.allocateFrom(command.getFirst());
            MemorySegment argv = strings(arena, command);
            MemorySegment envp = strings(arena, environment.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList());

            // The JVM's own files (jars, its performance data file) would otherwise stay open in the new program.
            // Close-on-exec only takes effect if execve succeeds.
            for (int fd : openDescriptors(mac)) {
                if (fd > 2) {
                    int ignored = (int) fcntl.invokeExact(fd, F_SETFD, FD_CLOEXEC);
                }
            }

            // Java threads block some signals; the new program inherits the calling thread's mask. Restore it to
            // empty, as a launcher would start it. SIG_SETMASK is 2 on Linux, 3 on macOS.
            int ignored = (int) sigmask.invokeExact(mac ? 3 : 2, arena.allocate(SIGSET_BYTES), MemorySegment.NULL);

            System.out.flush();
            System.err.flush();

            StructLayout stateLayout = Linker.Option.captureStateLayout();
            MemorySegment state = arena.allocate(stateLayout);
            int result = (int) execve.invokeExact(state, path, argv, envp);
            int errno = state.get(JAVA_INT, stateLayout.byteOffset(MemoryLayout.PathElement.groupElement("errno")));
            throw new IOException("execve returned " + result + ", errno " + errno);
        }
    }

    private static MemorySegment strings(Arena arena, List<String> values) {
        MemorySegment array = arena.allocate(ADDRESS, values.size() + 1L);

        for (int i = 0; i < values.size(); i++) {
            array.setAtIndex(ADDRESS, i, arena.allocateFrom(values.get(i)));
        }

        array.setAtIndex(ADDRESS, values.size(), MemorySegment.NULL);
        return array;
    }

    private static int[] openDescriptors(boolean mac) {
        try (Stream<Path> entries = Files.list(Path.of(mac ? "/dev/fd" : "/proc/self/fd"))) {
            return entries.map(entry -> entry.getFileName().toString())
                    .filter(name -> !name.isEmpty() && name.chars().allMatch(Character::isDigit))
                    .mapToInt(Integer::parseInt)
                    .toArray();
        } catch (IOException | RuntimeException e) {
            return new int[0];
        }
    }

    private static String os() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    }
}
