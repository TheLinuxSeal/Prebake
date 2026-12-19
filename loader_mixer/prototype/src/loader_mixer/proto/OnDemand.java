package loader_mixer.proto;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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
import org.sinytra.connector.ConnectorEarlyLoader;

import static loader_mixer.proto.Turns.LOG;

/**
 * Registers a NeoForge mod's content for one registry when something asks for it while Fabric's mods start: NeoForge's
 * normal {@link RegisterEvent}, sent to that mod only. {@link #postRest} later skips what was registered here.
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
    private static final Deque<Registration> running = new ArrayDeque<>();
    private static final Map<String, String> misses = new LinkedHashMap<>();
    private static long nanos;
    private static int otherThreads;

    private OnDemand() {}

    static void start() {
        thread = Thread.currentThread();
        active = true;
    }

    static void stop() {
        active = false;
        LOG.info("[loader-mixer] Fabric's mods started; {} on-demand registrations ({} ms), {} lookups from other threads ignored",
                done.size(), nanos / 1_000_000, otherThreads);
        misses.forEach((what, who) -> LOG.info("[loader-mixer] looked up while Fabric's mods started, but not there: {} (by {})", what, who));
    }

    public static boolean active() {
        return active;
    }

    /** A lookup that may fail: creating a {@code DeferredHolder} only notes the ID. */
    public static void quiet(boolean on) {
        if (Thread.currentThread() == thread) quiet += on ? 1 : -1;
    }

    /** Something needs an object that isn't registered. Registers its mod's content for that registry, if it can. */
    public static void wanted(ResourceKey<? extends Registry<?>> registryKey, ResourceLocation id) {
        if (!active || registryKey.location().equals(Registries.ROOT_REGISTRY_NAME)) return;
        if (Thread.currentThread() != thread) {
            otherThreads++;
            return;
        }
        if (quiet > 0) return;
        String namespace = id.getNamespace();
        if (namespace.equals("minecraft")) return;
        Registry<?> registry = BuiltInRegistries.REGISTRY.get(registryKey.location());
        if (registry == null) return; // a datapack registry

        Optional<? extends ModContainer> mod = ModList.get().getModContainerById(namespace);
        if (mod.isEmpty() || ConnectorEarlyLoader.isConnectorMod(namespace)) {
            miss(registryKey, id);
            return;
        }
        Registration registration = new Registration(namespace, registryKey);
        if (!done.add(registration)) {
            miss(registryKey, id);
            return;
        }
        register(mod.get(), registration, registryKey, registry, id);
    }

    private static void register(ModContainer mod, Registration registration, ResourceKey<? extends Registry<?>> registryKey,
                                 Registry<?> registry, ResourceLocation id) {
        String user = running.isEmpty() ? user(registration.mod()) : running.peek().mod();
        ModContainer previous = ActiveMod.get();
        int before = registry.size();
        long start = System.nanoTime();
        running.push(registration);
        try {
            RegisterEvent event = RegisterEventAccess.loader_mixer$create(registryKey, registry);
            ModLoadingContext.get().setActiveContainer(mod);
            for (EventPriority priority : EventPriority.values()) mod.acceptEvent(priority, event);
        } catch (RuntimeException e) {
            LOG.error("[loader-mixer] {} failed on demand, for {} ({} wanted {})", registration, id, user, id);
            throw e;
        } finally {
            ModLoadingContext.get().setActiveContainer(previous);
            running.pop();
            long took = System.nanoTime() - start;
            if (running.isEmpty()) nanos += took;
            LOG.info("[loader-mixer] on demand: {}, {} entries in {} ms, because {} wanted {}{}", registration, registry.size() - before,
                    took / 1_000_000, user, id, running.isEmpty() ? "" : " (inside " + running.peek() + ")");
        }
    }

    private static void miss(ResourceKey<?> registryKey, ResourceLocation id) {
        String what = registryKey.location() + " / " + id;
        if (misses.containsKey(what)) return;
        String user = user(null);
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
