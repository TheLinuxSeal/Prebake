package prebake.neoforge;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import prebake.agent.Log;

/**
 * Patches classes of NeoForge's loader as they are defined, so that they call the agent:
 * <ul>
 *   <li>BootstrapLauncher's {@code main}, the launch's main method, which starts by building the module layers: it
 *       first calls {@code prebake.agent.LaunchHook.neoForge(args)}, which decides whether to run the bake. In the
 *       agent's relaunch it takes its arguments from {@link Hooks#mainArguments} instead.</li>
 *   <li>in a bake, FML's {@code ImmediateWindowHandler.load}, which would open NeoForge's early loading window on a
 *       client: it is told the launch target is not a client one, as on a server.</li>
 *   <li>FML's {@code CommonLaunchHandler.runTarget}, which starts Minecraft's main class once ModLauncher and FML have
 *       set everything up: it first calls {@link Hooks#beforeTarget}, which bakes (and exits) in the bake JVM, and
 *       sets up Mixin config plugins in a baked launch.</li>
 *   <li>in a bake, the places in Mixin where something fails, which report it to {@link MixinProblems}.</li>
 *   <li>the places where FML and Sinytra Connector look for mods, which use the list of a bake ({@link ModSearch}).</li>
 *   <li>in a baked launch only, ModLauncher's {@code TransformingClassLoader.maybeTransformClassBytes}, which runs
 *       every game class through the transformers: it returns what {@link Hooks#classBytes} gives instead.</li>
 * </ul>
 *
 * <p>The patched code only uses {@code java.base} and reaches the hooks by reflection through the system class
 * loader, which has prebake.jar: these classes live in named modules (on the module path, or in ModLauncher's own
 * layers), which do not read the agent's unnamed module.
 *
 * <p>The patching itself is in {@link NeoForgePatches}, with the ASM that NeoForge puts on the module path. This class
 * must not use ASM: the JVM loads it in premain, and ASM loaded then comes from the class path, into the agent's
 * unnamed module. ForgeWrapper (Prism Launcher's NeoForge launcher) makes the module path jars modules only later, at
 * run time, and that fails for a package the class path has already defined.
 */
final class NeoForgePatcher implements ClassFileTransformer {
    static final String BOOTSTRAP_LAUNCHER = "cpw/mods/bootstraplauncher/BootstrapLauncher";
    static final String LAUNCH_HANDLER = "net/neoforged/fml/loading/targets/CommonLaunchHandler";
    static final String CLASS_LOADER = "cpw/mods/modlauncher/TransformingClassLoader";
    static final String WINDOW_HANDLER = "net/neoforged/fml/loading/ImmediateWindowHandler";
    static final String MIXIN_PROCESSOR = "org/spongepowered/asm/mixin/transformer/MixinProcessor";
    static final String MIXIN_INFO = "org/spongepowered/asm/mixin/transformer/MixinInfo";
    static final String INJECTION_INFO = "org/spongepowered/asm/mixin/injection/struct/InjectionInfo";
    static final String NESTED_JARS = "net/neoforged/fml/loading/moddiscovery/locators/JarInJarDependencyLocator";
    /** Sinytra Connector's, if it is installed. */
    static final String FABRIC_LOCATOR = "org/sinytra/connector/locator/ConnectorLocator";
    static final String FABRIC_DISCOVERER = "org/sinytra/connector/locator/FabricModsDiscoverer";
    static final String SERVICES = "net/neoforged/fml/loading/ModDirTransformerDiscoverer";
    static final String MODS_FOLDER = "net/neoforged/fml/loading/moddiscovery/locators/ModsFolderLocator";
    static final String LAUNCH_HOOK = "prebake.agent.LaunchHook";

    static final String RUN_TARGET_DESCRIPTOR = "(Ljava/lang/String;[Ljava/lang/String;Ljava/lang/ModuleLayer;)V";
    static final String TRANSFORM_METHOD = "maybeTransformClassBytes";
    static final String TRANSFORM_DESCRIPTOR = "([BLjava/lang/String;Ljava/lang/String;)[B";
    static final String HOOK_FIELD = "prebake$classBytes";
    static final String FUNCTION = "java/util/function/BiFunction";

    /** What FML's early window handler is told the launch target is, in a bake. */
    static final String BAKE_LAUNCH_TARGET = "prebake-bake";
    static final String LOGGING_METHOD = "overwriteLoggingConfiguration";
    static final String LOGGING_DESCRIPTOR = "(Ljava/lang/ModuleLayer;)V";

    private final Instrumentation instrumentation;
    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    private final boolean keepLogging;
    private final boolean relaunched;
    /** The one for a baked launch. */
    private static volatile NeoForgePatcher baked;

    private NeoForgePatcher(Instrumentation instrumentation, boolean keepLogging, boolean relaunched, String... classes) {
        this.instrumentation = instrumentation;
        this.keepLogging = keepLogging;
        this.relaunched = relaunched;
        pending.addAll(List.of(classes));
        if (ModSearch.hasGuests()) pending.addAll(Set.of(SERVICES, MODS_FOLDER));
    }

    /** For a launch the agent decides on: BootstrapLauncher's main method. */
    static NeoForgePatcher launch(Instrumentation instrumentation) {
        return new NeoForgePatcher(instrumentation, false, false, BOOTSTRAP_LAUNCHER);
    }

    /**
     * For a bake: FML's launch handler, its early window handler, so that a client bake opens no window, and Mixin. With
     * {@code keepLogging}, FML keeps the logging configuration the JVM started with, instead of putting its own in
     * place before Minecraft starts (which rotates the game's log files).
     */
    static NeoForgePatcher bake(Instrumentation instrumentation, boolean keepLogging) {
        return new NeoForgePatcher(instrumentation, keepLogging, false, LAUNCH_HANDLER, WINDOW_HANDLER,
                MIXIN_PROCESSOR, MIXIN_INFO, INJECTION_INFO, NESTED_JARS, FABRIC_LOCATOR, FABRIC_DISCOVERER);
    }

    /** For a baked launch: FML's launch handler and ModLauncher's class loader. */
    static NeoForgePatcher baked(Instrumentation instrumentation) {
        return baked = new NeoForgePatcher(instrumentation, false, false, LAUNCH_HANDLER, CLASS_LOADER, NESTED_JARS, FABRIC_DISCOVERER);
    }

    /**
     * For the agent's relaunch of a baked launch: also BootstrapLauncher's main method, for the game arguments. With
     * {@code keepLogging}, as for a bake.
     */
    static NeoForgePatcher relaunched(Instrumentation instrumentation, boolean keepLogging) {
        return baked = new NeoForgePatcher(instrumentation, keepLogging, true, BOOTSTRAP_LAUNCHER, LAUNCH_HANDLER, CLASS_LOADER, NESTED_JARS, FABRIC_DISCOVERER);
    }

    /** Every mod is found, so no class that looks for them comes any more, such as Connector's if it is not installed. */
    static void foundMods() {
        NeoForgePatcher patcher = baked;
        if (patcher == null) return;
        patcher.pending.removeAll(Set.of(NESTED_JARS, FABRIC_DISCOVERER, SERVICES, MODS_FOLDER));
        if (patcher.pending.isEmpty()) patcher.instrumentation.removeTransformer(patcher);
    }

    @Override
    public byte[] transform(Module module, ClassLoader loader, String className, Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (classBeingRedefined != null || className == null || !pending.remove(className)) return null;
        // Without a transformer, the JVM stops handing class bytes to Java (and class data sharing works fully).
        if (pending.isEmpty()) instrumentation.removeTransformer(this);

        try {
            return switch (className) {
                case BOOTSTRAP_LAUNCHER -> relaunched
                        ? NeoForgePatches.patchMain(classfileBuffer, Hooks.class.getName(), "mainArguments", true)
                        : NeoForgePatches.patchMain(classfileBuffer, LAUNCH_HOOK, "neoForge", false);
                case LAUNCH_HANDLER -> NeoForgePatches.patchLaunchHandler(classfileBuffer, keepLogging);
                case WINDOW_HANDLER -> NeoForgePatches.patchWindowHandler(classfileBuffer);
                case NESTED_JARS -> ModSearchPatches.patchLocator(classfileBuffer, true);
                case FABRIC_LOCATOR -> ModSearchPatches.patchLocator(classfileBuffer, false);
                case SERVICES -> ModSearchPatches.patchServices(classfileBuffer);
                case MODS_FOLDER -> ModSearchPatches.patchModsFolder(classfileBuffer);
                case FABRIC_DISCOVERER -> ModSearchPatches.patchFabricDiscoverer(classfileBuffer);
                case MIXIN_PROCESSOR, MIXIN_INFO, INJECTION_INFO -> NeoForgePatches.patchMixin(className, classfileBuffer);
                default -> NeoForgePatches.patchClassLoader(classfileBuffer);
            };
        } catch (Throwable t) {
            Hooks.patchFailed(className, t);
            return null;
        }
    }

    static {
        Log.class.getName(); // fail early (in premain) if the agent's classes are not reachable
    }
}
