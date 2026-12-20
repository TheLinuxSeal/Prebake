package loader_mixer.choice;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import loader_mixer.choice.Setting.Loader;

/**
 * What to leave out so that mods installed for both loaders load in the build that the player chose. Connector always
 * leaves out a Fabric mod if there is one with its ID for NeoForge, so the Fabric build only loads without the other.
 *
 * @param files   jars in the mods folder to leave out, with what is inside them. The Fabric ones are here because
 *                NeoForge otherwise stops at a screen that says they cannot be loaded.
 * @param mods    NeoForge mods to leave out wherever they are, also inside another jar
 * @param message what happens and why, for the log
 */
record Choice(Set<Path> files, Set<String> mods, List<String> message) {
    static Choice make(List<Jar> jars, Setting setting) {
        Map<String, String> neoForge = new TreeMap<>(), fabric = new TreeMap<>();
        for (Jar jar : jars) findNeoForge(jar, "", neoForge);
        for (Jar jar : jars) findFabric(jar, "", neoForge.keySet(), setting, fabric);

        Choice choice = new Choice(new HashSet<>(), new TreeSet<>(), new ArrayList<>());
        for (Jar jar : jars) choice.leaveOut(jar, setting, neoForge, fabric);

        for (Jar jar : jars) {
            if (jar.loader() != Loader.FABRIC) continue;
            String id = jar.ids().get(0);
            if (!neoForge.containsKey(id) || choice.mods.contains(id)) continue;
            choice.files.add(jar.path());
            choice.message.add(id + ": uses the NeoForge build (" + neoForge.get(id) + "), leaves out the Fabric build (" + jar.name() + ")");
        }

        setting.mods().forEach((id, loader) -> {
            if (neoForge.containsKey(id) && loader == Loader.FABRIC && !fabric.containsKey(id)) {
                choice.message.add(id + ": uses the NeoForge build (" + neoForge.get(id) + "), because there is no jar with the Fabric build");
            } else if (!neoForge.containsKey(id) && !fabric.containsKey(id)) {
                choice.message.add(id + ": is in the settings, but no mod here has this ID");
            }
        });
        return choice;
    }

    private static void findNeoForge(Jar jar, String outer, Map<String, String> found) {
        if (jar.loader() == Loader.NEOFORGE) for (String id : jar.ids()) found.putIfAbsent(id, jar.name() + outer);
        for (Jar inner : jar.inner()) findNeoForge(inner, " inside " + jar.name(), found);
    }

    /** Fabric mods that Connector finds. Where the NeoForge build is used, what is inside the Fabric jar is left out with it. */
    private static void findFabric(Jar jar, String outer, Set<String> neoForge, Setting setting, Map<String, String> found) {
        if (jar.loader() != Loader.FABRIC) return;
        String id = jar.ids().get(0);
        if (neoForge.contains(id) && setting.of(id) == Loader.NEOFORGE) return;
        found.putIfAbsent(id, jar.name() + outer);
        for (Jar inner : jar.inner()) findFabric(inner, " inside " + jar.name(), neoForge, setting, found);
    }

    private void leaveOut(Jar jar, Setting setting, Map<String, String> neoForge, Map<String, String> fabric) {
        if (jar.loader() == Loader.NEOFORGE) {
            List<String> chosen = jar.ids().stream().filter(id -> setting.of(id) == Loader.FABRIC && fabric.containsKey(id)).toList();

            if (chosen.size() == jar.ids().size()) {
                for (String id : chosen) {
                    if (mods.add(id)) message.add(id + ": uses the Fabric build (" + fabric.get(id) + "), leaves out the NeoForge build (" + neoForge.get(id) + ")");
                }

                if (jar.path() != null) {
                    files.add(jar.path());
                    return;
                }
            } else if (!chosen.isEmpty()) {
                List<String> others = jar.ids().stream().filter(id -> !chosen.contains(id)).toList();
                message.add(String.join(", ", chosen) + ": uses the NeoForge build, because " + jar.name() + " also has " + String.join(", ", others));
            }
        }

        for (Jar inner : jar.inner()) leaveOut(inner, setting, neoForge, fabric);
    }
}
