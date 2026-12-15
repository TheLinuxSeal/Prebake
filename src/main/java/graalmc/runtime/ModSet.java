package graalmc.runtime;

import java.util.Collection;
import java.util.SortedMap;
import java.util.TreeMap;

import net.fabricmc.loader.api.ModContainer;

/** The identity of a mod set, as recorded in {@link BakeManifest}. */
public final class ModSet {
    private ModSet() {
    }

    /**
     * Mod id to version. The {@code java} builtin mod is left out: its version is the JVM's, and running the
     * baked game on a newer JDK of the same feature level does not invalidate a bake.
     */
    public static SortedMap<String, String> of(Collection<ModContainer> mods) {
        SortedMap<String, String> result = new TreeMap<>();

        for (ModContainer mod : mods) {
            String id = mod.getMetadata().getId();
            if (id.equals("java")) continue;
            result.put(id, mod.getMetadata().getVersion().getFriendlyString());
        }

        return result;
    }
}
