package loader_mixer.proto;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.bus.api.EventListener;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLLoadCompleteEvent;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.common.NeoForge;
import sun.misc.Unsafe;

/**
 * Writes what is registered once loading is done, to compare launches: {@code -Dloader_mixer.dump=<file>}. Besides
 * registries: event listeners, and on a client reload listeners and keys. A mod that skips part of its setup shows here.
 */
@Mod("loader_mixer_proto")
public final class ProtoMod {
    public ProtoMod(IEventBus bus) {
        String file = System.getProperty("loader_mixer.dump");
        if (file != null) bus.addListener(FMLLoadCompleteEvent.class, e -> e.enqueueWork(() -> dump(Path.of(file))));
    }

    private static void dump(Path file) {
        List<String> lines = new ArrayList<>();
        TreeMap<String, Registry<?>> registries = new TreeMap<>();
        for (Registry<?> registry : BuiltInRegistries.REGISTRY) registries.put(registry.key().location().toString(), registry);
        registries.forEach((name, registry) -> {
            lines.add("registry " + name + " sync=" + registry.doesSync());
            registry.keySet().stream().map(ResourceLocation::toString).sorted().forEach(id -> lines.add(name + " / " + id));
        });
        int entries = lines.size() - registries.size();
        listeners("game", NeoForge.EVENT_BUS, lines);
        ModList.get().forEachModContainer((id, mod) -> {
            if (mod.getEventBus() != null) listeners(id, mod.getEventBus(), lines);
        });
        if (FMLEnvironment.dist.isClient()) ClientSide.describe(lines);
        try {
            Files.write(file, lines);
        } catch (IOException e) {
            Turns.LOG.error("[loader-mixer] cannot write {}", file, e);
        }
        Turns.LOG.info("[loader-mixer] load complete: {} registries, {} entries", registries.size(), entries);
    }

    /** The listeners on an event bus, sorted, since mods are constructed in parallel. */
    private static void listeners(String bus, IEventBus eventBus, List<String> lines) {
        List<String> found = new ArrayList<>();
        Map<?, ?> lists = (Map<?, ?>) read(read(eventBus, "listenerLists"), "backingMap");
        lists.forEach((event, list) -> {
            List<?> priorities = (List<?>) read(list, "priorities");
            for (int p = 0; p < priorities.size(); p++)
                for (Object listener : (List<?>) priorities.get(p))
                    found.add("listener " + bus + " " + ((Class<?>) event).getName() + " " + EventPriority.values()[p] + " " + name(listener));
        });
        found.stream().sorted().forEach(lines::add);
    }

    /** A name that is the same in every launch: without hashes and without the numbers of lambdas. */
    static String name(Object listener) {
        Object consumer = listener instanceof EventListener ? read(listener, "consumer") : null;
        if (consumer != null) listener = consumer;
        String text = listener instanceof EventListener ? listener.toString() : listener.getClass().getName();
        return text.replaceAll("\\$\\$Lambda.*", " lambda").replaceAll("@[0-9a-f]+", "").replaceAll("[/.]0x[0-9a-f]+", "");
    }

    /** A private field of the event bus, which is not open to mods or mixins. Null if there is no such field. */
    @SuppressWarnings("removal")
    private static Object read(Object object, String field) {
        for (Class<?> c = object.getClass(); c != null; c = c.getSuperclass()) {
            try {
                return UNSAFE.getObject(object, UNSAFE.objectFieldOffset(c.getDeclaredField(field)));
            } catch (NoSuchFieldException e) {
                // in a superclass, then
            }
        }
        return null;
    }

    private static final Unsafe UNSAFE = unsafe();

    private static Unsafe unsafe() {
        try {
            Field field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (Unsafe) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
