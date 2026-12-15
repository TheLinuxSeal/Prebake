package graalmc.bench;

import net.fabricmc.api.ClientModInitializer;

/** Marks when Fabric runs the client entrypoints, from inside Minecraft's constructor. */
public final class BenchClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        Marks.clientInit = System.currentTimeMillis();
        Bench.logSettings();
    }
}
