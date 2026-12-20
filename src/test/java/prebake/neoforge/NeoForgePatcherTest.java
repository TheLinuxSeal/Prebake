package prebake.neoforge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import prebake.runtime.MixinPlugins;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Patches stand-ins for ModLauncher's {@code TransformingClassLoader} and FML's {@code CommonLaunchHandler} with
 * the same method shapes (branches, a static initializer), and runs them through the verifier.
 */
class NeoForgePatcherTest {
    private static final String LOADER = "test/TransformingClassLoader";
    private static final String HANDLER = "test/CommonLaunchHandler";
    private static final String MAIN = "test/BootstrapLauncher";
    private static final String WINDOW = "test/ImmediateWindowHandler";

    @TempDir
    Path dir;

    @AfterEach
    void reset() {
        Hooks.setUp(null, null, null, null);
    }

    @Test
    void classLoaderUsesTheBakeWhenThereIsOne() throws Exception {
        writeBake(dir, "server", "a.Changed", new byte[] {1, 2, 3}, "a.Refused\terror\ta.Refused is invalid\n");
        Hooks.setUp(Hooks.Mode.BAKED, dir, "server", null);
        Object loader = define(LOADER, NeoForgePatches.patchClassLoader(transformingClassLoader())).getDeclaredConstructor().newInstance();
        Method transform = loader.getClass().getDeclaredMethod("maybeTransformClassBytes", byte[].class, String.class, String.class);
        transform.setAccessible(true);

        assertArrayEquals(new byte[] {1, 2, 3}, (byte[]) transform.invoke(loader, new byte[] {9}, "a.Changed", null));
        assertArrayEquals(new byte[] {9}, (byte[]) transform.invoke(loader, new byte[] {9}, "a.Unchanged", null));
        InvocationTargetException refused = assertThrows(InvocationTargetException.class, () -> transform.invoke(loader, new byte[] {9}, "a.Refused", null));
        assertEquals(NoClassDefFoundError.class, refused.getCause().getClass());
        assertEquals("a.Refused is invalid", refused.getCause().getMessage());
    }

    @Test
    void classLoaderTransformsAsUsualWithoutABake() throws Exception {
        Object loader = define(LOADER, NeoForgePatches.patchClassLoader(transformingClassLoader())).getDeclaredConstructor().newInstance();
        Method transform = loader.getClass().getDeclaredMethod("maybeTransformClassBytes", byte[].class, String.class, String.class);
        transform.setAccessible(true);

        // The stand-in's own body: the context, or "classloading" when there is none, as bytes.
        assertArrayEquals("classloading".getBytes(), (byte[]) transform.invoke(loader, new byte[] {9}, "a.B", null));
        assertArrayEquals("frames".getBytes(), (byte[]) transform.invoke(loader, new byte[] {9}, "a.B", "frames"));
    }

    @Test
    void launchHandlerCallsTheHookFirst() throws Exception {
        Class<?> handler = define(HANDLER, NeoForgePatches.patchLaunchHandler(launchHandler(), true));
        Method runTarget = handler.getDeclaredMethod("runTarget", String.class, String[].class, ModuleLayer.class);
        runTarget.setAccessible(true);

        // Not set up: the hook returns, and the original body runs.
        Object instance = handler.getDeclaredConstructor().newInstance();
        runTarget.invoke(instance, "net.minecraft.server.Main", new String[] {"nogui"}, ModuleLayer.boot());
        assertEquals("net.minecraft.server.Main", handler.getField("lastTarget").get(null));
    }

    @Test
    void backgroundBakeKeepsItsLogging() throws Exception {
        for (boolean keep : new boolean[] {true, false}) {
            Class<?> handler = define(HANDLER, NeoForgePatches.patchLaunchHandler(launchHandler(), keep));
            Method logging = handler.getDeclaredMethod("overwriteLoggingConfiguration", ModuleLayer.class);
            logging.setAccessible(true);

            logging.invoke(handler.getDeclaredConstructor().newInstance(), ModuleLayer.boot());
            assertEquals(!keep, handler.getField("loggingReplaced").get(null));
        }
    }

    @Test
    void mainCallsTheLaunchHookFirst() throws Exception {
        Class<?> main = define(MAIN, NeoForgePatches.patchMain(bootstrapLauncher(), MainHook.class.getName(), "call", false));
        String[] args = {"--launchTarget", "forgeserver", "nogui"};

        main.getMethod("main", String[].class).invoke(null, (Object) args);
        assertSame(args, MainHook.seen);
        assertEquals(3, main.getField("ran").get(null)); // then the original body
    }

    @Test
    void relaunchedMainTakesItsArgumentsFromTheHook() throws Exception {
        Class<?> main = define(MAIN, NeoForgePatches.patchMain(bootstrapLauncher(), MainHook.class.getName(), "replace", true));
        main.getMethod("main", String[].class).invoke(null, (Object) new String[0]);
        assertEquals(2, main.getField("ran").get(null)); // the body sees MainHook.replace's two arguments
    }

    @Test
    void bakeOpensNoEarlyWindow() throws Exception {
        Class<?> handler = define(WINDOW, NeoForgePatches.patchWindowHandler(windowHandler()));
        handler.getMethod("load", String.class, String[].class).invoke(null, "forgeclient", new String[0]);
        assertEquals(NeoForgePatcher.BAKE_LAUNCH_TARGET, handler.getField("target").get(null));
    }

    /** Mixin's own classes, of the version the tests run with. */
    @Test
    void patchedMixinClassesLink() throws Exception {
        for (String name : List.of(NeoForgePatcher.MIXIN_PROCESSOR, NeoForgePatcher.MIXIN_INFO, NeoForgePatcher.INJECTION_INFO)) {
            byte[] original;

            try (InputStream in = getClass().getResourceAsStream("/" + name + ".class")) {
                original = in.readAllBytes();
            }

            byte[] bytes = NeoForgePatches.patchMixin(name, original);
            String className = name.replace('/', '.');
            Class<?> patched = Class.forName(className, false, new ClassLoader(getClass().getClassLoader()) {
                @Override
                protected Class<?> loadClass(String wanted, boolean resolve) throws ClassNotFoundException {
                    if (!wanted.equals(className)) return super.loadClass(wanted, resolve);
                    Class<?> loaded = findLoadedClass(wanted);
                    return loaded != null ? loaded : defineClass(wanted, bytes, 0, bytes.length);
                }
            });
            assertTrue(patched.getClassLoader() != getClass().getClassLoader());
            assertTrue(patched.getDeclaredMethods().length > 0); // this links, and so verifies, the class
        }
    }

    @Test
    void mixinProblemsAreNoted() {
        MixinProblems.clear();
        MixinProblems.injected(new Object[] {new FakeInjectionInfo(), 1, 1});
        assertEquals(List.of(), MixinProblems.all());

        MixinProblems.injected(new Object[] {new FakeInjectionInfo(), 0, 0});
        MixinProblems.injected(new Object[] {new FakeInjectionInfo(), 0, 0}); // a class can be transformed more than once
        MixinProblems.injected(new Object[] {new FakeInjectionInfo(), 0, 1});
        MixinProblems.noTarget(new Object[] {new FakeMixin(), "@Mixin target a.Gone was not found mod.mixins.json:AMixin"});
        assertEquals(List.of(
                new MixinProblems.Problem(MixinProblems.Kind.NO_PLACE, "mod.AMixin", "a.Target", "Fake onTick"),
                new MixinProblems.Problem(MixinProblems.Kind.BREAKS_CLASS, "mod.AMixin", "a.Target", "Fake onTick"),
                new MixinProblems.Problem(MixinProblems.Kind.NO_TARGET, "mod.AMixin", "a.Gone",
                        "@Mixin target a.Gone was not found mod.mixins.json:AMixin")), MixinProblems.all());
        MixinProblems.clear();
    }

    @Test
    void mixinMessagesAreShortened() {
        assertEquals("could not find any targets matching 'draw*(PoseStack, int, float[])' in a/Layer.", MixinProblems.brief(
                "could not find any targets matching 'draw*(Lcom/mojang/PoseStack;I[F)V' in a/Layer. No refMap loaded. [INJECT_PREPARE Applicator Phase -> "
                + "a.mixins.json:AMixin from mod a -> Prepare Injections -> handler$a(Lb/C;)V -> Validate Targets]"));
        assertEquals("cannot overwrite method in a.B (it is final)", MixinProblems.brief(
                "cannot overwrite method in a.B (it is final) [ -> MAIN Applicator Phase -> a.mixins.json:AMixin -> Apply Methods]"));
        assertEquals("ClassMetadataNotFoundException whilst transforming the mixin class: gone.Type", MixinProblems.message(new RuntimeException(
                "ClassMetadataNotFoundException whilst transforming the mixin class: [MAIN Applicator Phase -> a.mixins.json:AMixin]", new RuntimeException("gone.Type"))));
    }

    /** The methods that {@link MixinProblems} calls on Mixin's {@code InjectionInfo}, {@code MixinTargetContext} and {@code MixinInfo}. */
    public static final class FakeInjectionInfo {
        public FakeContext getMixin() {
            return new FakeContext();
        }

        public String getMethodName() {
            return "onTick";
        }
    }

    public static final class FakeContext {
        public FakeMixin getMixin() {
            return new FakeMixin();
        }

        public String getTargetClassRef() {
            return "a/Target";
        }
    }

    public static final class FakeMixin {
        public String getClassName() {
            return "mod.AMixin";
        }
    }

    @Test
    void patchingFailsLoudlyWithoutTheMethods() {
        assertThrows(IllegalStateException.class, () -> NeoForgePatches.patchClassLoader(emptyClass(LOADER)));
        assertThrows(IllegalStateException.class, () -> NeoForgePatches.patchLaunchHandler(emptyClass(HANDLER), false));
        assertThrows(IllegalStateException.class, () -> NeoForgePatches.patchMain(emptyClass(MAIN), MainHook.class.getName(), "call", false));
        assertThrows(IllegalStateException.class, () -> NeoForgePatches.patchWindowHandler(emptyClass(WINDOW)));
    }

    /**
     * Mixin sets up its config plugins at the first class ModLauncher's class loader offers it, which with Sinytra
     * Connector comes before Minecraft's main class (Fabric mods' preLaunch entrypoints): so does a baked launch.
     */
    @Test
    void firstGameClassSetsUpMixinPluginsOnce() throws Exception {
        writeBake(dir, "client", "a.Changed", new byte[] {1, 2, 3}, "");
        MixinPlugins.write(dir, List.of(new MixinPlugins.Config("first.mixins.json", FirstClassPlugin.class.getName(), "first.mixin.", List.of())));
        FirstClassPlugin.CALLS.clear();
        Hooks.setUp(Hooks.Mode.BAKED, dir, "client", null);
        Object loader = define(LOADER, NeoForgePatches.patchClassLoader(transformingClassLoader("java/lang/ClassLoader"))).getDeclaredConstructor().newInstance();
        Method transform = loader.getClass().getDeclaredMethod("maybeTransformClassBytes", byte[].class, String.class, String.class);
        transform.setAccessible(true);

        assertTrue(FirstClassPlugin.CALLS.isEmpty());
        assertArrayEquals(new byte[] {1, 2, 3}, (byte[]) transform.invoke(loader, new byte[] {9}, "a.Changed", null));
        assertEquals(List.of("onLoad first.mixin."), FirstClassPlugin.CALLS.subList(0, 1));
        int calls = FirstClassPlugin.CALLS.size();
        assertArrayEquals(new byte[] {9}, (byte[]) transform.invoke(loader, new byte[] {9}, "a.Unchanged", null));
        Hooks.beforeTarget(new Object[] {"a.Main", new String[0], ModuleLayer.boot()});
        assertEquals(calls, FirstClassPlugin.CALLS.size());
    }

    /** Records the setup calls of a Mixin config plugin. */
    public static final class FirstClassPlugin implements IMixinConfigPlugin {
        static final List<String> CALLS = new CopyOnWriteArrayList<>();

        @Override
        public void onLoad(String mixinPackage) {
            CALLS.add("onLoad " + mixinPackage);
        }

        @Override
        public String getRefMapperConfig() {
            return null;
        }

        @Override
        public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
            return true;
        }

        @Override
        public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
            CALLS.add("acceptTargets");
        }

        @Override
        public List<String> getMixins() {
            return null;
        }

        @Override
        public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        }

        @Override
        public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        }
    }

    /**
     * The transformer the agent installs in premain loads without ASM: ForgeWrapper (Prism Launcher) makes NeoForge's
     * ASM a module only later, which fails if ASM came from the class path first.
     */
    @Test
    void launchPatcherNeedsNoAsmUntilItPatches() throws Exception {
        URL classes = NeoForgePatcher.class.getProtectionDomain().getCodeSource().getLocation();

        try (URLClassLoader withoutAsm = new URLClassLoader(new URL[] {classes}, ClassLoader.getPlatformClassLoader())) {
            Class<?> patcher = Class.forName(NeoForgePatcher.class.getName(), true, withoutAsm); // links: verifies
            Method launch = patcher.getDeclaredMethod("launch", Instrumentation.class);
            launch.setAccessible(true);
            ClassFileTransformer transformer = (ClassFileTransformer) launch.invoke(null, (Object) null);

            assertNull(transformer.transform(null, withoutAsm, "java/lang/Object", null, null, new byte[0]));
            assertThrows(ClassNotFoundException.class, () -> withoutAsm.loadClass("org.objectweb.asm.ClassVisitor"));
        }
    }

    /** Stands in for {@code prebake.agent.LaunchHook}; found through the system class loader, as the patch does. */
    public static final class MainHook {
        static volatile String[] seen;

        public static void call(String[] args) {
            seen = args;
        }

        public static String[] replace(String[] args) {
            return new String[] {"--launchTarget", "forgeclient"};
        }
    }

    @Test
    void refusalsAreThoseOfModLauncher() {
        assertTrue(NeoForgeBake.rejection("a.Mixin", new NoClassDefFoundError("a.Mixin is invalid")).error());
        NeoForgeBakeFiles.Rejection dist = NeoForgeBake.rejection("a.Client",
                new RuntimeException("Attempted to load class a/Client for invalid dist DEDICATED_SERVER"));
        assertEquals(false, dist.error());
        assertNull(NeoForgeBake.rejection("a.Broken", new IllegalStateException("boom")));
        assertNull(NeoForgeBake.rejection("a.Other", new NoClassDefFoundError("b.Other is invalid")));
    }

    @Test
    void rejectedFileRoundTrip() throws IOException {
        NeoForgeBakeFiles files = new NeoForgeBakeFiles(dir, "client");
        TreeMap<String, NeoForgeBakeFiles.Rejection> rejected = new TreeMap<>();
        rejected.put("a.B", new NeoForgeBakeFiles.Rejection(true, "a.B is\tinvalid\nreally"));
        rejected.put("a.C", new NeoForgeBakeFiles.Rejection(false, "Attempted to load class a/C for invalid dist CLIENT"));
        files.writeRejected(rejected);

        assertEquals(new NeoForgeBakeFiles.Rejection(true, "a.B is invalid really"), files.readRejected().get("a.B"));
        assertEquals(rejected.get("a.C"), files.readRejected().get("a.C"));
    }

    // --- stand-ins ---

    /**
     * {@code static { marker = 1; }} and
     * {@code protected byte[] maybeTransformClassBytes(byte[] b, String n, String c) { return (c != null ? c : "classloading").getBytes(); }}
     */
    private static byte[] transformingClassLoader() {
        return transformingClassLoader("java/lang/Object");
    }

    private static byte[] transformingClassLoader(String superName) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, LOADER, null, superName, null);
        writer.visitField(Opcodes.ACC_STATIC, "marker", "I", null, null).visitEnd();
        constructor(writer, superName);

        MethodVisitor clinit = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        clinit.visitInsn(Opcodes.ICONST_1);
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, LOADER, "marker", "I");
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(0, 0);
        clinit.visitEnd();

        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PROTECTED, "maybeTransformClassBytes", "([BLjava/lang/String;Ljava/lang/String;)[B", null, null);
        method.visitCode();
        Label none = new Label();
        Label done = new Label();
        method.visitVarInsn(Opcodes.ALOAD, 3);
        method.visitJumpInsn(Opcodes.IFNULL, none);
        method.visitVarInsn(Opcodes.ALOAD, 3);
        method.visitJumpInsn(Opcodes.GOTO, done);
        method.visitLabel(none);
        method.visitLdcInsn("classloading");
        method.visitLabel(done);
        method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "getBytes", "()[B", false);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    /** {@code public static String target; public static void load(String t, String[] a) { target = t; }} */
    private static byte[] windowHandler() {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, WINDOW, null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "target", "Ljava/lang/String;", null, null).visitEnd();
        constructor(writer);

        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "load", "(Ljava/lang/String;[Ljava/lang/String;)V", null, null);
        method.visitCode();
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitFieldInsn(Opcodes.PUTSTATIC, WINDOW, "target", "Ljava/lang/String;");
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    /** {@code public static int ran; public static void main(String[] args) { ran = args.length; }} */
    private static byte[] bootstrapLauncher() {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, MAIN, null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "ran", "I", null, null).visitEnd();
        constructor(writer);

        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "main", "([Ljava/lang/String;)V", null, null);
        method.visitCode();
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitInsn(Opcodes.ARRAYLENGTH);
        method.visitFieldInsn(Opcodes.PUTSTATIC, MAIN, "ran", "I");
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    /**
     * {@code protected void runTarget(String t, String[] a, ModuleLayer l) { if (t != null) lastTarget = t; }} and
     * {@code private void overwriteLoggingConfiguration(ModuleLayer l) { loggingReplaced = true; }}
     */
    private static byte[] launchHandler() {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, HANDLER, null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "lastTarget", "Ljava/lang/String;", null, null).visitEnd();
        writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "loggingReplaced", "Z", null, null).visitEnd();
        constructor(writer);

        MethodVisitor logging = writer.visitMethod(Opcodes.ACC_PRIVATE, "overwriteLoggingConfiguration", "(Ljava/lang/ModuleLayer;)V", null, null);
        logging.visitCode();
        logging.visitInsn(Opcodes.ICONST_1);
        logging.visitFieldInsn(Opcodes.PUTSTATIC, HANDLER, "loggingReplaced", "Z");
        logging.visitInsn(Opcodes.RETURN);
        logging.visitMaxs(0, 0);
        logging.visitEnd();

        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PROTECTED, "runTarget", "(Ljava/lang/String;[Ljava/lang/String;Ljava/lang/ModuleLayer;)V", null, null);
        method.visitCode();
        Label skip = new Label();
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitJumpInsn(Opcodes.IFNULL, skip);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitFieldInsn(Opcodes.PUTSTATIC, HANDLER, "lastTarget", "Ljava/lang/String;");
        method.visitLabel(skip);
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] emptyClass(String name) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        constructor(writer);
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void constructor(ClassWriter writer) {
        constructor(writer, "java/lang/Object");
    }

    private static void constructor(ClassWriter writer, String superName) {
        MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
    }

    private static Class<?> define(String internalName, byte[] bytes) throws ClassNotFoundException {
        String name = internalName.replace('/', '.');
        ClassLoader loader = new ClassLoader(NeoForgePatcherTest.class.getClassLoader()) {
            @Override
            protected Class<?> findClass(String className) throws ClassNotFoundException {
                if (!className.equals(name)) throw new ClassNotFoundException(className);
                return defineClass(className, bytes, 0, bytes.length);
            }
        };
        Class<?> type = Class.forName(name, true, loader); // initializes: runs the patched static initializer
        assertEquals(loader, type.getClassLoader());
        return type;
    }

    private static void writeBake(Path dir, String side, String changed, byte[] bytes, String rejectedLines) throws IOException {
        NeoForgeBakeFiles files = new NeoForgeBakeFiles(dir, side);

        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(files.classes()))) {
            out.putNextEntry(new ZipEntry(changed.replace('.', '/') + ".class"));
            out.write(bytes);
            out.closeEntry();
        }

        Files.writeString(files.rejected(), "# test\n" + rejectedLines);
    }
}
