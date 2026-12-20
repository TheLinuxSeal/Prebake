package prebake.neoforge;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;

import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import prebake.agent.BakeRecord;
import prebake.agent.Log;
import prebake.agent.Training;
import prebake.runtime.MixinPlugins;
import prebake.util.EncodedArgs;

/**
 * What NeoForge's patched classes call (see {@link NeoForgePatcher}), by reflection through the system class loader.
 * Set up by the agent in {@code premain}, so before any of it runs.
 */
public final class Hooks {
    enum Mode { BAKE, BAKED }

    private static volatile Mode mode;
    private static volatile Path bakeDir;
    private static volatile String side;
    private static volatile Instrumentation instrumentation;
    private static volatile BakedClasses bakedClasses;
    private static volatile boolean targetStarted;
    private static final AtomicBoolean mixinStarted = new AtomicBoolean();
    private static final AtomicBoolean gameLayerPrepared = new AtomicBoolean();
    /** The fingerprint a background bake records its result for, or null. */
    private static volatile String recordFor;

    private Hooks() {
    }

    static void setUp(Mode mode, Path bakeDir, String side, Instrumentation instrumentation) {
        mixinStarted.set(false);
        gameLayerPrepared.set(false);
        Hooks.mode = mode;
        Hooks.bakeDir = bakeDir;
        Hooks.side = side;
        Hooks.instrumentation = instrumentation;
        if (mode != null) ModSearch.setUp(bakeDir, side, mode == Mode.BAKE);
    }

    /** For reflection on a class in a module layer. Not needed, and not possible, outside of a launch. */
    static void openTo(Class<?> type) {
        if (instrumentation != null) NeoForgeBake.openTo(instrumentation, type);
    }

    static void recordFor(String fingerprint) {
        recordFor = fingerprint;
    }

    /** Tells the agent how the background bake for {@code fingerprint} went (as {@code prebake.baker.AgentBakeMain}). */
    static void record(Path dir, String fingerprint, int status) {
        try {
            if (status == 0) {
                BakeRecord.succeeded(dir, fingerprint);
                Log.info("the next launch starts the baked game");
            } else {
                BakeRecord.failed(dir, fingerprint);
                Log.info("bake failed; the agent tries again when mods change");
            }
        } catch (Exception e) {
            Log.warn("cannot record the bake result", e);
        } finally {
            BakeRecord.releaseLock(dir);
        }
    }

    /**
     * For {@code TransformingClassLoader}'s static initializer: the baked classes, as a function of the class loader and
     * {@code {class name, class bytes}}, or null to let ModLauncher transform as usual (not a baked launch, or the bake
     * cannot be read). The first class also starts what Mixin would ({@link #startMixin}).
     */
    public static BiFunction<Object, Object[], byte[]> classBytes() {
        if (mode != Mode.BAKED) return null;
        NeoForgePatcher.foundMods();

        try {
            BakedClasses baked = BakedClasses.open(bakeDir, side);
            bakedClasses = baked;
            return (loader, call) -> {
                if (loader instanceof ClassLoader gameLoader) startMixin(gameLoader);
                return baked.apply((String) call[0], (byte[]) call[1]);
            };
        } catch (Throwable t) {
            Log.warn("cannot read the bake in " + bakeDir + "; NeoForge transforms classes as usual", t);
            return null;
        }
    }

    /**
     * First thing in BootstrapLauncher's main method in the agent's relaunch: the game arguments, which the agent
     * passes in the environment rather than on the command line (they can hold the player's access token).
     */
    public static String[] mainArguments(String[] args) {
        return args.length == 0 ? EncodedArgs.fromEnvironmentOr(args) : args;
    }

    /**
     * FML looks for mods, which become the modules of the game layer, and ASM is there. Nothing waits for the thread: if it
     * were late, Java would do the work it does without it.
     */
    static void beforeGameLayer() {
        // Not in the hidden start: a patched class of Java's cannot be in the class data archive.
        if (mode != Mode.BAKED || Training.active() || !gameLayerPrepared.compareAndSet(false, true)) return;
        Thread thread = new Thread(() -> ModuleGraph.speedUp(instrumentation), "Prebake module graph");
        thread.setDaemon(true);
        thread.start();
    }

    /** First thing in FML's {@code CommonLaunchHandler.runTarget}: {@code {target class, arguments, game layer}}. */
    public static void beforeTarget(Object[] call) {
        synchronized (Hooks.class) {
            if (targetStarted) return;
            targetStarted = true;
        }

        String target = (String) call[0];
        ModuleLayer layer = (ModuleLayer) call[2];

        if (mode == Mode.BAKE) {
            int status = NeoForgeBake.run(bakeDir, side, target, layer, instrumentation);
            if (recordFor != null) record(bakeDir, recordFor, status);
            Runtime.getRuntime().halt(status); // not exit: no shutdown hooks of a game that never started
        }

        if (mode == Mode.BAKED && bakedClasses != null) {
            if (!mixinStarted.get()) startMixin(layer.findLoader("minecraft")); // no game class came before Minecraft's main class
            ModSearch.beforeGame();
        }
    }

    /**
     * For a mod that decides when the mods of other loaders start ({@code loader_mixer}), by reflection: whether Prebake
     * runs those loaders in this launch.
     */
    public static boolean hasGuests() {
        return ModSearch.runsGuests();
    }

    /** @param game Minecraft's main object, or null */
    public static void startGuests(Object game) {
        ModSearch.startGuests(game);
    }

    /**
     * Mixin creates its transformer and sets up its config plugins at the first class ModLauncher's class loader
     * offers it, and some mods initialize there (C2ME, Lithium and ModernFix load their configs). A baked launch never
     * runs Mixin, so this repeats that, at the same point: usually Minecraft's main class, but Sinytra Connector loads
     * classes earlier, for the {@code preLaunch} entrypoints of Fabric mods, which may use Mixin (MixinExtras' bootstrap
     * registers with Mixin's transformer). Other threads do not wait for it, as they do not before Minecraft's main
     * class either.
     */
    private static void startMixin(ClassLoader gameLoader) {
        if (mixinStarted.get() || !mixinStarted.compareAndSet(false, true)) return;
        ModSearch.loadGuests(gameLoader); // the plugins can ask for mods
        setUpMixinPlugins(gameLoader);
    }

    private static void setUpMixinPlugins(ClassLoader gameLoader) {
        try {
            createMixinTransformer(gameLoader);
        } catch (Throwable t) {
            Log.warn("cannot create Mixin's transformer; plugins that use it fail to set up", t);
        }

        try {
            List<MixinPlugins.Config> configs = MixinPlugins.read(bakeDir);

            for (MixinPlugins.Failure failure : MixinPlugins.setUp(configs, gameLoader)) {
                Log.warn("Mixin config " + failure.config().name() + ": plugin " + failure.config().pluginClass() + " failed in "
                        + failure.step(), failure.error());
            }
        } catch (Throwable t) {
            Log.warn("cannot set up Mixin config plugins", t);
        }
    }

    /**
     * Mixin creates its transformer when ModLauncher first offers it a class, and some plugins use it in their setup
     * (C2ME and MixinSquared register transformer extensions). Offers it nothing with the reason Mixin itself uses
     * for side-loading, which creates the transformer and returns without touching configs or classes.
     */
    private static void createMixinTransformer(ClassLoader loader) throws ReflectiveOperationException {
        Object service = Class.forName("org.spongepowered.asm.service.MixinService", true, loader).getMethod("getService").invoke(null);
        Method getHandler = service.getClass().getDeclaredMethod("getTransformationHandler");
        NeoForgeBake.openTo(instrumentation, service.getClass());
        getHandler.setAccessible(true);
        Object handler = getHandler.invoke(service);

        @SuppressWarnings({"unchecked", "rawtypes"})
        Class<Enum> phase = (Class<Enum>) Class.forName("cpw.mods.modlauncher.serviceapi.ILaunchPluginService$Phase", false, loader);
        @SuppressWarnings("unchecked")
        Object after = Enum.valueOf(phase, "AFTER");
        handler.getClass().getMethod("processClass", phase, ClassNode.class, Type.class, String.class)
                .invoke(handler, after, new ClassNode(), Type.getObjectType("prebake/neoforge/NoClass"), "mixin");
    }

    static void patchFailed(String className, Throwable error) {
        Log.warn("cannot patch " + className + (className.startsWith("org/spongepowered/")
                ? "; the bake report leaves out mixins that fail" : "; NeoForge starts as usual"), error);
    }
}
