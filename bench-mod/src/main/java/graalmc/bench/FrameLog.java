package graalmc.bench;

import java.util.Arrays;

/** Frame durations, each with the time it ended, in nanoseconds since the player joined the world. */
final class FrameLog {
    private long[] ends = new long[1 << 16];
    private long[] durations = new long[1 << 16];
    private int size;

    void add(long end, long duration) {
        if (size == ends.length) {
            ends = Arrays.copyOf(ends, size * 2);
            durations = Arrays.copyOf(durations, size * 2);
        }

        ends[size] = end;
        durations[size] = duration;
        size++;
    }

    int size() {
        return size;
    }

    long end(int i) {
        return ends[i];
    }

    long duration(int i) {
        return durations[i];
    }

    /** Statistics for the frames that ended in [from, to). */
    Window window(long from, long to) {
        long[] selected = new long[size];
        int count = 0;

        for (int i = 0; i < size; i++) {
            if (ends[i] >= from && ends[i] < to) selected[count++] = durations[i];
        }

        long[] sorted = Arrays.copyOf(selected, count);
        Arrays.sort(sorted);
        int over50 = 0;
        for (long duration : sorted) {
            if (duration > 50_000_000L) over50++;
        }

        return new Window((to - from) / 1e9, count, sorted, over50);
    }

    record Window(double seconds, int frames, long[] sorted, int over50ms) {
        double avgFps() {
            return frames / seconds;
        }

        /** Nearest-rank percentile of the frame time, in milliseconds; NaN without frames. */
        double percentileMs(double percent) {
            if (sorted.length == 0) return Double.NaN;
            int rank = (int) Math.ceil(percent / 100 * sorted.length);
            return sorted[Math.max(rank, 1) - 1] / 1e6;
        }

        double maxMs() {
            return sorted.length == 0 ? Double.NaN : sorted[sorted.length - 1] / 1e6;
        }
    }
}
