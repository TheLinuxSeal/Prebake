package prebake.crac.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ReloadInstance;
import net.minecraft.server.packs.resources.ReloadableResourceManager;
import net.minecraft.util.Unit;
import net.minecraft.util.Util;
import prebake.crac.client.mixin.MinecraftAccess;
import prebake.crac.client.mixin.ReloadableResourceManagerAccess;
import prebake.crac.client.mixin.TextureManagerAccess;

/**
 * The Minecraft constructor, reordered by ReorderPlugin, registers the resource listeners (textures, shaders, sounds,
 * atlases, fonts, models, ...) before it creates the GPU device and the window, and calls beforeGpu in between and
 * afterGpu after them.
 *
 * In -Dprebake.crac=checkpoint-late mode, beforeGpu starts the first resource reload with those listeners, its main-
 * thread tasks held back, waits until they have all reached the preparation barrier (everything a listener does
 * before it needs the main thread), and saves the process. After the restore, afterGpu creates what had to wait for
 * the device and releases the held tasks to the game, whose main loop then runs the listeners' apply steps; the
 * constructor's own reload is then made of the other listeners, and starts once the early one is done.
 */
public final class EarlyReload {
    public static final int DEFAULT_MAX_TEXTURE_SIZE = 8192;

    private static final Map<Object, Set<PreparableReloadListener>> listenersByReload = Collections.synchronizedMap(new IdentityHashMap<>());
    private static final Map<Object, Set<PreparableReloadListener>> preparedByReload = Collections.synchronizedMap(new IdentityHashMap<>());

    private static ReloadInstance early;
    private static HeldExecutor held;
    private static Set<PreparableReloadListener> earlyListeners;
    public static volatile CloseableResourceManager keepOpen;
    private static TextureManager missingTextureOwner;
    private static int assumedMaxTextureSize = -1;

    private static final CompletableFuture<Void> gpuReady = new CompletableFuture<>();
    /** Listeners that can only do part of their preparation before the device: that part. */
    private static final Map<PreparableReloadListener, CompletableFuture<?>> deferred = Collections.synchronizedMap(new IdentityHashMap<>());
    private static Runnable createProjectionBuffer, createMissingFontSet;
    private static boolean capturingState, inheritingState;
    private static PreparableReloadListener.SharedState earlyState;

    private EarlyReload() {}

    /** Every reload's new shared state: the early one's is kept, the second one starts with its entries. */
    public static void sharedState(PreparableReloadListener.SharedState state) {
        if (capturingState) {
            earlyState = state;
        } else if (inheritingState && earlyState != null) {
            ((prebake.crac.client.mixin.SharedStateAccess) (Object) state).prebake$state()
                    .putAll(((prebake.crac.client.mixin.SharedStateAccess) (Object) earlyState).prebake$state());
        }
    }

    // --- bookkeeping, from ReloadTimingMixin

    public static void listener(Object reload, PreparableReloadListener listener) {
        listenersByReload.computeIfAbsent(reload, r -> Collections.newSetFromMap(Collections.synchronizedMap(new IdentityHashMap<>()))).add(listener);
    }

    public static void prepared(Object reload, PreparableReloadListener listener) {
        preparedByReload.computeIfAbsent(reload, r -> Collections.newSetFromMap(Collections.synchronizedMap(new IdentityHashMap<>()))).add(listener);
    }

    // --- what has to wait for the GPU device

    /** TextureManager's constructor ran before the device: its missing texture is created in afterGpu. */
    public static void deferMissingTexture(TextureManager manager) {
        missingTextureOwner = manager;
    }

    public static CompletableFuture<Void> gpuReady() {
        return gpuReady;
    }

    public static void deferredListener(PreparableReloadListener listener, CompletableFuture<?> beforeGpu) {
        deferred.put(listener, beforeGpu);
    }

    public static void deferProjectionBuffer(net.minecraft.client.renderer.ShaderManager manager, String label) {
        createProjectionBuffer = () -> ((prebake.crac.client.mixin.ShaderManagerAccess) manager)
                .prebake$setPostChainProjectionMatrixBuffer(new net.minecraft.client.renderer.ProjectionMatrixBuffer(label));
    }

    @SuppressWarnings("rawtypes")
    public static void deferMissingFontSet(net.minecraft.client.gui.font.FontManager manager, net.minecraft.resources.Identifier id, List providers, Set options) {
        createMissingFontSet = () -> {
            prebake.crac.client.mixin.FontManagerAccess access = (prebake.crac.client.mixin.FontManagerAccess) manager;
            access.prebake$setMissingFontSet(access.prebake$createFontSet(id, providers, options));
        };
    }

    private static boolean preparedAsFarAsPossible(PreparableReloadListener listener, Set<PreparableReloadListener> prepared) {
        if (prepared.contains(listener)) return true;
        CompletableFuture<?> part = deferred.get(listener);
        return part != null && part.isDone();
    }

    /** TextureAtlas asks the device for its largest texture before there is one: the last real value, or a safe guess. */
    public static int assumedMaxTextureSize() {
        if (assumedMaxTextureSize < 0) {
            try {
                assumedMaxTextureSize = Integer.parseInt(Files.readString(sizeFile()).trim());
            } catch (IOException | NumberFormatException e) {
                assumedMaxTextureSize = DEFAULT_MAX_TEXTURE_SIZE;
            }
            Times.mark("atlases assume a largest texture of " + assumedMaxTextureSize);
        }
        return assumedMaxTextureSize;
    }

    private static Path sizeFile() {
        return Path.of("prebake-crac-max-texture-size.txt");
    }

    // --- the constructor hooks

    public static void beforeGpu(Minecraft minecraft) {
        Times.mark("resource listeners registered, GPU next");
        if (!"checkpoint-late".equals(Checkpoint.mode())) return;

        MinecraftAccess access = (MinecraftAccess) minecraft;
        ReloadableResourceManager manager = access.prebake$resourceManager();
        held = new HeldExecutor();
        List<PackResources> packs = access.prebake$resourcePackRepository().openAllSelected();
        Executor background = Util.backgroundExecutor().forName("resourceLoad");
        capturingState = true;
        try {
            early = manager.createReload(background, held, CompletableFuture.completedFuture(Unit.INSTANCE), packs);
        } finally {
            capturingState = false;
        }
        keepOpen = ((ReloadableResourceManagerAccess) manager).prebake$resources();
        Times.mark("early reload started");

        long lastChange = System.nanoTime();
        int lastCount = -1;
        while (true) {
            Set<PreparableReloadListener> all = listenersByReload.getOrDefault(early, Set.of());
            Set<PreparableReloadListener> done = preparedByReload.getOrDefault(early, Set.of());
            int count = 0;
            synchronized (all) {
                for (PreparableReloadListener l : all) if (preparedAsFarAsPossible(l, done)) count++;
            }
            if (!all.isEmpty() && count == all.size()) break;
            if (early.done().isCompletedExceptionally()) {
                System.out.println("[prebake-crac] the early reload failed:");
                early.done().exceptionNow().printStackTrace(System.out);
                System.exit(4);
            }
            if (count != lastCount) {
                lastCount = count;
                lastChange = System.nanoTime();
            } else if (System.nanoTime() - lastChange > 5_000_000_000L) {
                List<String> missing = new ArrayList<>();
                synchronized (all) {
                    for (PreparableReloadListener l : all) if (!preparedAsFarAsPossible(l, done)) missing.add(l.getName());
                }
                Times.mark("no progress for 5 s; not prepared: " + missing);
                break;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Set<PreparableReloadListener> all = listenersByReload.getOrDefault(early, Set.of());
        earlyListeners = Collections.newSetFromMap(new IdentityHashMap<>());
        synchronized (all) {
            earlyListeners.addAll(all);
        }
        Times.mark("early reload prepared: " + preparedByReload.getOrDefault(early, Set.of()).size() + " of " + all.size()
                + " listeners, " + deferred.size() + " up to the GPU part; " + held.held() + " main-thread tasks held");
        ReopenedChannels.closeAll(minecraft);
        Checkpoint.run();
        ReopenedChannels.reopenAll();
    }

    public static void afterGpu(Minecraft minecraft) {
        int actual = RenderSystem.getDevice().getDeviceInfo().limits().maxTextureSizeForFormat(GpuFormat.RGBA8_UNORM);
        if (assumedMaxTextureSize > 0 && actual < assumedMaxTextureSize) {
            System.out.printf("[prebake-crac] WARNING: atlases were stitched for textures up to %d, this GPU allows %d%n", assumedMaxTextureSize, actual);
        }
        try {
            Files.writeString(sizeFile(), Integer.toString(actual));
        } catch (IOException e) {
            System.out.println("[prebake-crac] could not save the largest texture size: " + e);
        }
        if (missingTextureOwner != null) {
            try (NativeImage image = MissingTextureAtlasSprite.generateMissingImage()) {
                TextureResources missing = TextureResources.from2dImage(() -> "(intentionally-)Missing Texture", image);
                ((TextureManagerAccess) missingTextureOwner).prebake$setMissingTexture(missing);
                missingTextureOwner.registerProvider(MissingTextureAtlasSprite.getLocation(), new ExternalTextureProvider(missing));
            }
            missingTextureOwner = null;
        }
        if (createProjectionBuffer != null) {
            createProjectionBuffer.run();
            createProjectionBuffer = null;
        }
        if (createMissingFontSet != null) {
            createMissingFontSet.run();
            createMissingFontSet = null;
        }
        if (held != null) {
            net.minecraft.client.sounds.SoundEngine engine = ((prebake.crac.client.mixin.SoundManagerAccess) minecraft.getSoundManager()).prebake$soundEngine();
            prebake.crac.client.mixin.SoundAccess sound = (prebake.crac.client.mixin.SoundAccess) engine;
            sound.prebake$setLastSeenDevices(sound.prebake$deviceTracker().currentDevices());
            Times.mark("audio devices listed");
        }
        Times.mark("GPU device and window ready");
        gpuReady.complete(null);
        if (held != null) {
            held.release(minecraft);
            Times.mark("held main-thread tasks released");
        }
    }

    /** The constructor's reload: without the listeners the early reload has, and after it is done. */
    public static ReloadInstance secondReload(ReloadableResourceManager manager, Executor background, Executor game,
            CompletableFuture<Unit> waitingFor, List<PackResources> packs) {
        if (early == null) return manager.createReload(background, game, waitingFor, packs);

        List<PreparableReloadListener> listeners = ((ReloadableResourceManagerAccess) manager).prebake$listeners();
        List<PreparableReloadListener> all = new ArrayList<>(listeners);
        // the texture manager loads what is registered by then: the constructor registers the title and loading screens' after the early reload
        listeners.removeIf(l -> earlyListeners.contains(l) && !(l instanceof TextureManager));
        CloseableResourceManager earlyResources = keepOpen;
        try {
            CompletableFuture<Unit> afterEarly = waitingFor.thenCombine(early.done(), (a, b) -> Unit.INSTANCE);
            inheritingState = true;
            ReloadInstance second;
            try {
                second = manager.createReload(background, game, afterEarly, packs);
            } finally {
                inheritingState = false;
            }
            Times.mark("second reload with the " + listeners.size() + " other listeners");
            early.done().whenComplete((result, error) -> {
                Times.mark(error == null ? "early reload done" : "early reload failed: " + error);
                earlyResources.close();
            });
            return second;
        } finally {
            keepOpen = null;
            listeners.clear();
            listeners.addAll(all);
        }
    }
}
