package loader_mixer.proto;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLLoadCompleteEvent;

/** Writes what is registered once loading is done, to compare launches: {@code -Dloader_mixer.dump=<file>}. */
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
        try {
            Files.write(file, lines);
        } catch (IOException e) {
            Turns.LOG.error("[loader-mixer] cannot write {}", file, e);
        }
        Turns.LOG.info("[loader-mixer] load complete: {} registries, {} entries", registries.size(), lines.size() - registries.size());
    }
}
