package graalmc.bench;

import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/** Marks when Fabric starts running mod code. Must not touch Minecraft classes. */
public final class BenchPreLaunch implements PreLaunchEntrypoint {
    @Override
    public void onPreLaunch() {
        Marks.preLaunch = System.currentTimeMillis();
    }
}
