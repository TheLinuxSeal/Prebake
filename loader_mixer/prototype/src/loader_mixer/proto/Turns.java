package loader_mixer.proto;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.mojang.logging.LogUtils;
import loader_mixer.proto.mixin.BaseMappedRegistryAccess;
import loader_mixer.proto.mixin.DataPackRegistryEventAccess;
import loader_mixer.proto.mixin.FluidHandlerCompatAccess;
import loader_mixer.proto.mixin.ModifyRegistriesEventAccess;
import loader_mixer.proto.mixin.NewRegistryEventAccess;
import loader_mixer.proto.mixin.RegistryManagerAccess;
import net.minecraft.core.WritableRegistry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.fml.ModLoader;
import net.neoforged.fml.ModLoadingException;
import net.neoforged.fml.ModLoadingIssue;
import net.neoforged.fml.ModWorkManager;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.LoadingModList;
import net.neoforged.neoforge.common.util.LogicalSidedProvider;
import net.neoforged.neoforge.registries.DataPackRegistryEvent;
import net.neoforged.neoforge.registries.NewRegistryEvent;
import net.neoforged.neoforge.server.LanguageHook;
import org.slf4j.Logger;

/**
 * The startup order: NeoForge's mods are constructed and their new registries added, then Fabric's entrypoints run with
 * {@link OnDemand} registration, then NeoForge registers the rest.
 *
 * <p>Without this (and with {@code -Dloader_mixer.off=true}), Connector runs all Fabric entrypoints first, and NeoForge
 * does everything else later, in {@code ClientModLoader.begin}. The later call still happens; it finds the first steps
 * done.
 */
public final class Turns {
    static final Logger LOG = LogUtils.getLogger();
    public static final boolean OFF = Boolean.getBoolean("loader_mixer.off");

    private static boolean constructed;
    private static boolean registriesAdded;
    private static ModLoadingException failure;
    private static int issuesSeen;
    private static Set<ResourceLocation> neoForgeRegistries = Set.of();

    private Turns() {}

    /** Called by Connector right before it starts Fabric's mods, in Minecraft's constructor or the server's main method. */
    public static void beforeFabric() {
        issuesSeen = LoadingModList.get().getModLoadingIssues().size();
        if (OFF) return;
        Runnable tick = FMLEnvironment.dist.isClient() ? ClientSide.begin() : beginServer();
        long start = System.nanoTime();
        try {
            LanguageHook.loadBuiltinLanguages();
            ModLoader.gatherAndInitializeMods(ModWorkManager.syncExecutor(), ModWorkManager.parallelExecutor(), tick);
            constructed = true;
            long mods = System.nanoTime();
            ModLoader.runInitTask("New registries", ModWorkManager.syncExecutor(), tick, Turns::addRegistries);
            registriesAdded = true;
            LOG.info("[loader-mixer] NeoForge mods constructed before Fabric's start ({} ms), {} new registries ({} ms)",
                    (mods - start) / 1_000_000, neoForgeRegistries.size(), (System.nanoTime() - mods) / 1_000_000);
            OnDemand.start();
        } catch (ModLoadingException e) {
            LOG.error("[loader-mixer] NeoForge mods failed before Fabric's start", e);
            failure = e;
        }
    }

    /** What {@code ServerModLoader.load} sets up before it constructs mods. */
    private static Runnable beginServer() {
        LogicalSidedProvider.setServer(() -> {
            throw new IllegalStateException("Unable to access server yet");
        });
        return () -> {};
    }

    /** Called by Connector after Fabric's entrypoints, whether or not they failed. */
    public static void afterFabric() {
        // Connector keeps these for NeoForge's error screen. Without this, a crash before it hides them.
        for (ModLoadingIssue issue : newIssues())
            LOG.error("[loader-mixer] failed while Fabric's mods started: {}", issue.translationArgs(), issue.cause());
        if (!registriesAdded) return;
        OnDemand.stop();
        // Connector's mod constructor gives Fabric fluids a NeoForge fluid type; now it has run before they existed.
        FluidHandlerCompatAccess.loader_mixer$initFabricFluidTypes();
    }

    /**
     * In NeoForge's own start, before {@code ModLoader.gatherAndInitializeMods}: whether that is done already.
     *
     * @throws ModLoadingException if it failed, or if a Fabric mod failed since
     */
    public static boolean constructed() {
        if (failure != null) throw failure;
        if (!constructed) return false;
        // NeoForge collects the loader's issues before it constructs mods, which is too early for Fabric's failures now.
        List<ModLoadingIssue> added = newIssues();
        added.forEach(ModLoader::addLoadingIssue);
        if (added.stream().anyMatch(i -> i.severity() == ModLoadingIssue.Severity.ERROR)) throw new ModLoadingException(added);
        return true;
    }

    /** Logs what NeoForge would otherwise only show on its error screen, which a later crash can hide. */
    public static void logIssues(String when, List<ModLoadingIssue> issues) {
        for (ModLoadingIssue issue : issues) {
            String mod = issue.affectedMod() == null ? "unknown mod" : issue.affectedMod().getModId();
            LOG.error("[loader-mixer] {} failed in {}: {}", mod, when, issue.translationKey(), issue.cause());
        }
    }

    private static List<ModLoadingIssue> newIssues() {
        List<ModLoadingIssue> all = LoadingModList.get().getModLoadingIssues();
        return List.copyOf(all.subList(issuesSeen, all.size()));
    }

    /**
     * The first half of {@code RegistryManager.postNewRegistryEvent}. NeoForge freezes the list of registries and stops
     * tracking new ones at its end; Fabric mods still add theirs, so both wait for {@link #finishRegistries}.
     */
    private static void addRegistries() {
        Set<ResourceLocation> before = Set.copyOf(BuiltInRegistries.REGISTRY.keySet());
        RegistryManagerAccess.loader_mixer$setVanillaRegistryKeys(before); // for the order of registration
        NewRegistryEvent event = NewRegistryEventAccess.loader_mixer$create();
        ModLoader.postEventWrapContainerInModOrder(event);
        ((NewRegistryEventAccess) event).loader_mixer$fill();
        ModLoader.postEvent(ModifyRegistriesEventAccess.loader_mixer$create());
        Set<ResourceLocation> added = new HashSet<>(BuiltInRegistries.REGISTRY.keySet());
        added.removeAll(before);
        neoForgeRegistries = added;
        ((BaseMappedRegistryAccess) BuiltInRegistries.REGISTRY).loader_mixer$unfreeze();
    }

    /**
     * The second half of {@code RegistryManager.postNewRegistryEvent}, in its place in NeoForge's own start.
     *
     * @return false if the first half did not run either, so NeoForge has to do it all
     */
    public static boolean finishRegistries() {
        if (!registriesAdded) return false;
        // "Vanilla" registries are the ones that existed before the event. With Connector that includes Fabric's.
        Set<ResourceLocation> vanilla = new HashSet<>(BuiltInRegistries.REGISTRY.keySet());
        vanilla.removeAll(neoForgeRegistries);
        RegistryManagerAccess.loader_mixer$setVanillaRegistryKeys(Set.copyOf(vanilla));

        // Forgified Fabric API hands over the datapack registries that Fabric mods declared in their entrypoints.
        DataPackRegistryEvent.NewRegistry event = new DataPackRegistryEvent.NewRegistry();
        ModLoader.postEventWrapContainerInModOrder(event);
        ((DataPackRegistryEventAccess) (Object) event).loader_mixer$process();

        Set<ResourceLocation> pending = RegistryManagerAccess.loader_mixer$getPendingModdedRegistries();
        pending.removeIf(BuiltInRegistries.REGISTRY::containsKey);
        if (!pending.isEmpty()) throw new IllegalStateException("Registries created but not registered to NewRegistryEvent: " + pending);
        RegistryManagerAccess.loader_mixer$setPendingModdedRegistries(null);
        ((WritableRegistry<?>) BuiltInRegistries.REGISTRY).freeze();
        return true;
    }
}
