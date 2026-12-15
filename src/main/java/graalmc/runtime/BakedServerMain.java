package graalmc.runtime;

import net.fabricmc.api.EnvType;

/** Main class of a baked dedicated server, used in place of {@code KnotServer}. */
public final class BakedServerMain {
    private BakedServerMain() {
    }

    public static void main(String[] args) {
        new BakedLauncher(EnvType.SERVER).launch(args);
    }
}
