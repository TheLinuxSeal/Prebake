package graalmc.bench;

/** Startup times recorded before Minecraft's classes may be loaded. Wall-clock milliseconds, -1 until reached. */
final class Marks {
    static volatile long preLaunch = -1;
    static volatile long clientInit = -1;

    private Marks() {
    }
}
