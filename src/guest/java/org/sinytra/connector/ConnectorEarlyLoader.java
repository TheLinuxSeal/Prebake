package org.sinytra.connector;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * In place of Sinytra Connector's class of this name, when Connector only converted the mods: the part of it that is in
 * the game, with its changes to Minecraft, still asks it which mods are Fabric's. Has only what that part uses.
 */
public class ConnectorEarlyLoader {
    private static List<Object> mods = List.of();
    private static final Set<String> IDS = new HashSet<>(), MODULES = new HashSet<>();
    private static final List<Throwable> FAILURES = new ArrayList<>();

    /** @param infos the base loader's description of each mod */
    public static void set(List<Object> infos, Set<String> ids, Set<String> modules) {
        mods = List.copyOf(infos);
        IDS.addAll(ids);
        MODULES.addAll(modules);
    }

    public static List<Object> getConnectorMods() {
        return mods;
    }

    public static boolean isConnectorMod(String id) {
        return IDS.contains(id);
    }

    public static boolean isConnectorModClass(Class<?> type) {
        return type.getModule().isNamed() && MODULES.contains(type.getModule().getName());
    }

    public static boolean hasEncounteredException() {
        return !FAILURES.isEmpty();
    }

    /** A Fabric mod failed to start. Connector shows an error screen later; Fabric Loader stops the game. */
    public static void addGenericLoadingException(Throwable failure, String message) {
        FAILURES.add(failure);
        throw failure instanceof RuntimeException exception ? exception : new IllegalStateException(message, failure);
    }
}
