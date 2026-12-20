package loader_mixer.proto;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.fml.loading.LoadingModList;
import net.neoforged.neoforgespi.language.IModFileInfo;
import net.neoforged.neoforgespi.language.IModInfo;

/** For the dump: which mods each loader says are there, and what it knows about them. */
final class Loaders {
    /** The times at which a mod can have Fabric Loader call it, here or in another mod. */
    private static final Set<String> ENTRYPOINTS = Set.of("main", "client", "server", "preLaunch", "modmenu", "emi", "wover.datapack.registry", "cardinal-components-entity");

    private Loaders() {}

    static void describe(List<String> lines) {
        for (IModFileInfo info : LoadingModList.get().getModFiles()) {
            var module = info.getFile().getSecureJar().moduleDataProvider().descriptor();
            String file = info.getFile().getFileName().replaceAll("_mapped_moj_[^_]*\\.jar$", ".jar");
            String mods = info.getMods().stream().map(Loaders::describe).sorted().collect(Collectors.joining("; "));
            lines.add("neoforge file " + file + " " + info.getFile().getType() + " license=" + info.getLicense() + " resources=" + info.showAsResourcePack()
                    + " data=" + info.showAsDataPack() + " languages=" + info.requiredLanguageLoaders().stream().map(l -> l.languageName()).toList() + " properties=" + info.getFileProperties().keySet()
                    + " version=" + info.versionString() + " packages=" + module.packages().size() + "/" + new TreeSet<>(module.packages()).hashCode() + " mods: " + mods);
        }
        ModList.get().forEachModContainer((id, mod) -> lines.add("neoforge mod " + id + " " + mod.getClass().getSimpleName() + " bus=" + (mod.getEventBus() != null)));

        FabricLoader loader = FabricLoader.getInstance();
        for (ModContainer mod : loader.getAllMods()) {
            var about = mod.getMetadata();
            lines.add("fabric mod " + about.getId() + " " + about.getVersion() + " " + about.getType() + " name=" + about.getName() + " provides=" + new TreeSet<>(about.getProvides())
                    + " depends=" + about.getDependencies().size() + " custom=" + new TreeSet<>(about.getCustomValues().keySet()) + " icon=" + about.getIconPath(64).orElse(null)
                    + " icon there=" + about.getIconPath(64).flatMap(mod::findPath).isPresent() + " roots=" + mod.getRootPaths().size() + " authors=" + about.getAuthors().size());
        }
        for (String when : new TreeSet<>(ENTRYPOINTS)) {
            List<String> mods = new ArrayList<>();
            loader.getEntrypointContainers(when, Object.class).forEach(c -> mods.add(c.getProvider().getMetadata().getId()));
            lines.add("fabric entrypoints " + when + " " + mods);
        }
        lines.add("fabric game " + loader.getGameDir().toAbsolutePath().normalize().equals(FMLPaths.GAMEDIR.get()) + " " + loader.getConfigDir().getFileName() + " " + loader.getEnvironmentType()
                + " development=" + loader.isDevelopmentEnvironment() + " version=" + ask(loader::getRawGameVersion) + " instance=" + ask(() -> loader.getGameInstance().getClass().getName()));
        lines.add("fabric names " + ask(() -> loader.getMappingResolver().getCurrentRuntimeNamespace() + " " + new TreeSet<>(loader.getMappingResolver().getNamespaces())) + " class_1799="
                + ask(() -> loader.getMappingResolver().mapClassName("intermediary", "net.minecraft.class_1799")) + " method_7964="
                + ask(() -> loader.getMappingResolver().mapMethodName("intermediary", "net.minecraft.class_1799", "method_7964", "()Lnet/minecraft/class_2561;")));
    }

    /** Not every version of Fabric Loader answers everything. */
    private static String ask(Supplier<Object> question) {
        try {
            return String.valueOf(question.get());
        } catch (RuntimeException | Error e) {
            return e.getClass().getSimpleName();
        }
    }

    private static String describe(IModInfo mod) {
        return mod.getModId() + " " + mod.getVersion() + " name=" + mod.getDisplayName() + " namespace=" + mod.getNamespace() + " depends=" + mod.getDependencies().stream()
                .map(d -> d.getModId() + ":" + d.getType()).sorted().toList() + " logo=" + mod.getLogoFile().orElse(null) + " properties=" + mod.getModProperties().keySet();
    }
}
