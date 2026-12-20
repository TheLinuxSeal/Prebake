package loader_mixer.proto;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import loader_mixer.proto.mixin.GameDataAccess;
import loader_mixer.proto.mixin.RegisterEventAccess;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.ModLoader;
import net.neoforged.fml.ModLoadingContext;
import net.neoforged.neoforge.registries.RegisterEvent;
import net.neoforged.neoforgespi.language.IModInfo;
import org.sinytra.connector.ConnectorEarlyLoader;

import static loader_mixer.proto.Turns.LOG;

/**
 * Registers a NeoForge mod's content when something asks for it while Fabric's mods start: NeoForge's normal
 * {@link RegisterEvent}s, sent to that mod and the mods it requires. {@link #postRest} later skips what was registered here.
 *
 * <p>These mods register everything at once, so that nobody sees half of a mod: a block that is asked for its item before
 * the item exists remembers "air" forever. The order among them stays NeoForge's: all blocks come before the items, and
 * so on. Mods rely on it without any lookup that could be noticed, for example when an item is made from a block object.
 */
public final class OnDemand {
    private record Registration(String mod, ResourceKey<?> registry) {
        @Override public String toString() { return mod + " -> " + registry.location(); }
    }

    /** Checked on every registry lookup of the game, so it is a plain static field. */
    private static boolean active;
    private static Thread thread;
    private static int quiet;
    private static final Set<Registration> done = new HashSet<>();
    /** NeoForge's order of mods and of registries. */
    private static final Map<String, Integer> positions = new HashMap<>();
    private static List<ResourceKey<? extends Registry<?>>> order;
    /** The mods that register on demand, by position, and why. */
    private static final TreeMap<Integer, ModContainer> started = new TreeMap<>();
    private static final Map<String, String> reasons = new LinkedHashMap<>();
    private static final Map<String, Integer> entries = new HashMap<>();
    /** What is being registered right now, and its position in {@link #order}. */
    private static Registration running;
    private static int at;
    private static final Map<String, String> misses = new LinkedHashMap<>();
    private static long nanos;
    private static int otherThreads;

    private OnDemand() {}

    static void start() {
        thread = Thread.currentThread();
        ModList.get().forEachModInOrder(mod -> positions.put(mod.getModId(), positions.size()));
        order = new ArrayList<>();
        for (ResourceLocation name : GameDataAccess.loader_mixer$order()) order.add(ResourceKey.createRegistryKey(name));
        active = true;
    }

    static void stop() {
        active = false;
        LOG.info("[loader-mixer] Fabric's mods started; {} mods registered on demand ({} ms), {} lookups from other threads ignored",
                started.size(), nanos / 1_000_000, otherThreads);
        reasons.forEach((mod, reason) -> LOG.info("[loader-mixer] on demand: {}, {} entries, for {}", mod, entries.get(mod), reason));
        misses.forEach((what, who) -> LOG.info("[loader-mixer] looked up while Fabric's mods started, but not there: {} (by {})", what, who));
    }

    public static boolean active() {
        return active;
    }

    /** A lookup that may fail: creating a {@code DeferredHolder} only notes the ID. */
    public static void quiet(boolean on) {
        if (Thread.currentThread() == thread) quiet += on ? 1 : -1;
    }

    /** Something needs an object that isn't registered. Registers its mod's content, if it can. */
    public static void wanted(ResourceKey<? extends Registry<?>> registryKey, ResourceLocation id) {
        if (!active || registryKey.location().equals(Registries.ROOT_REGISTRY_NAME)) return;
        if (Thread.currentThread() != thread) {
            otherThreads++;
            return;
        }
        if (quiet > 0) return;
        String namespace = id.getNamespace();
        if (namespace.equals("minecraft")) return;
        if (!BuiltInRegistries.REGISTRY.containsKey(registryKey.location())) return; // a datapack registry

        Optional<? extends ModContainer> mod = ModList.get().getModContainerById(namespace);
        if (mod.isEmpty() || ConnectorEarlyLoader.isConnectorMod(namespace)) {
            miss(registryKey, id);
            return;
        }
        if (started.containsKey(positions.get(namespace))) { // registered already, or is about to
            miss(registryKey, id);
            return;
        }
        String reason = (running == null ? user(namespace) : running.mod()) + " wanted " + registryKey.location() + " / " + id;
        start(mod.get(), reason);
        if (running == null) {
            long start = System.nanoTime();
            for (int i = 0; i < order.size(); i++) register(i, Integer.MAX_VALUE);
            nanos += System.nanoTime() - start;
        } else { // a mod that registers on demand needs another one: this one catches up to where NeoForge would be by now
            int now = at;
            for (int i = 0; i < now; i++) register(i, Integer.MAX_VALUE);
            register(now, positions.get(running.mod()));
        }
    }

    /** Adds the mod and all NeoForge mods it requires to those that register on demand. */
    private static void start(ModContainer mod, String reason) {
        String name = mod.getModId();
        if (started.putIfAbsent(positions.get(name), mod) != null) return;
        reasons.put(name, reason);
        for (IModInfo.ModVersion dependency : mod.getModInfo().getDependencies()) {
            String id = dependency.getModId();
            if (dependency.getType() != IModInfo.DependencyType.REQUIRED || NOT_MODS.contains(id) || ConnectorEarlyLoader.isConnectorMod(id)) continue;
            ModList.get().getModContainerById(id).ifPresent(required -> start(required, name + ", which needs it: " + reason));
        }
    }

    /** One registry, for the started mods before the given position. Mods may be added while this runs. */
    private static void register(int index, int before) {
        for (var next = started.firstEntry(); next != null && next.getKey() < before; next = started.higherEntry(next.getKey())) {
            Registration registration = new Registration(next.getValue().getModId(), order.get(index));
            if (done.add(registration)) register(next.getValue(), registration, index);
        }
    }

    private static void register(ModContainer mod, Registration registration, int index) {
        Registry<?> registry = BuiltInRegistries.REGISTRY.get(registration.registry().location());
        ModContainer previous = ActiveMod.get();
        Registration outer = running;
        int outerAt = at, size = registry.size();
        running = registration;
        at = index;
        try {
            RegisterEvent event = RegisterEventAccess.loader_mixer$create(order.get(index), registry);
            ModLoadingContext.get().setActiveContainer(mod);
            for (EventPriority priority : EventPriority.values()) mod.acceptEvent(priority, event);
        } catch (RuntimeException e) {
            LOG.error("[loader-mixer] {} failed on demand, because {}", registration, reasons.get(mod.getModId()));
            throw e;
        } finally {
            ModLoadingContext.get().setActiveContainer(previous);
            running = outer;
            at = outerAt;
            entries.merge(mod.getModId(), registry.size() - size, Integer::sum);
        }
    }

    private static void miss(ResourceKey<?> registryKey, ResourceLocation id) {
        String what = registryKey.location() + " / " + id;
        if (misses.containsKey(what)) return;
        String user = running == null ? user(null) : running.mod();
        if (!user.equals(id.getNamespace())) misses.put(what, user); // a mod may check its own content before registering it
    }

    /** The mod that asked: the nearest caller that is neither the game, a loader, Fabric API nor the given owner. */
    private static String user(String owner) {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> frames
                .map(f -> f.getDeclaringClass().getModule().getName())
                .filter(m -> m != null && !m.equals(owner) && !m.startsWith("fabric_") && !NOT_MODS.contains(m)
                        && ModList.get().isLoaded(m))
                .findFirst().orElse("the game"));
    }

    private static final Set<String> NOT_MODS = Set.of("minecraft", "neoforge", "connector", "loader_mixer_proto");

    /**
     * NeoForge's own RegisterEvent for a registry: sends it to the mods that did not register on demand, as
     * {@code ModLoader.postEventWrapContainerInModOrder} does.
     *
     * @return false if no mod did, so that NeoForge (or a mod that changes it) can do it
     */
    public static boolean postRest(RegisterEvent event) {
        if (ModLoader.hasErrors() || done.stream().noneMatch(r -> r.registry().equals(event.getRegistryKey()))) return false;
        for (EventPriority priority : EventPriority.values()) {
            ModList.get().forEachModInOrder(mod -> {
                if (done.contains(new Registration(mod.getModId(), event.getRegistryKey()))) return;
                ModLoadingContext.get().setActiveContainer(mod);
                mod.acceptEvent(priority, event);
                ModLoadingContext.get().setActiveContainer(null);
            });
        }
        return true;
    }

    /** NeoForge's getter falls back to Minecraft's container, so "none" has to be told apart by the namespace. */
    private static final class ActiveMod {
        static ModContainer get() {
            ModLoadingContext context = ModLoadingContext.get();
            return context.getActiveNamespace().equals("minecraft") ? null : context.getActiveContainer();
        }
    }
}
