package prebake.runtime;

import net.fabricmc.api.EnvType;

import prebake.util.EncodedArgs;

/** Main class of a baked dedicated server, used in place of {@code KnotServer}. */
public final class BakedServerMain {
    private BakedServerMain() {
    }

    public static void main(String[] args) {
        new BakedLauncher(EnvType.SERVER).launch(EncodedArgs.fromEnvironmentOr(args));
    }
}
