package prebake.crac.client;

import java.lang.management.ManagementFactory;

/** Milliseconds since the restore, or since the JVM started when this process was not restored. */
public final class Times {
    public static volatile long restoredAt = -1;

    private Times() {}

    public static long now() {
        long ref = restoredAt >= 0 ? restoredAt : ManagementFactory.getRuntimeMXBean().getStartTime();
        return System.currentTimeMillis() - ref;
    }

    public static void mark(String what) {
        System.out.printf("[prebake-crac] +%d ms %s (%s)%n", now(), what, Thread.currentThread().getName());
    }
}
