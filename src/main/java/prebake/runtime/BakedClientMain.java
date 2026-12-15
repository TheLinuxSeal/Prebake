package prebake.runtime;

import net.fabricmc.api.EnvType;

import prebake.util.EncodedArgs;

/** Main class of a baked client, used in place of {@code KnotClient}. */
public final class BakedClientMain {
    private BakedClientMain() {
    }

    public static void main(String[] args) {
        new BakedLauncher(EnvType.CLIENT).launch(EncodedArgs.fromEnvironmentOr(args));
    }
}
