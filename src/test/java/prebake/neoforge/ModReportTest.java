package prebake.neoforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import prebake.neoforge.MixinProblems.Kind;
import prebake.neoforge.MixinProblems.Problem;

/** The bake report for people: missing code, mods installed twice, and mixins that do not fit. */
class ModReportTest {
    private static final LoadedMods.Mod GAME = new LoadedMods.Mod("minecraft", List.of("minecraft"), "Minecraft", "1.21.1", false, "client.jar");
    private static final LoadedMods.Mod LIBRARY = new LoadedMods.Mod("library", List.of("some_library"), "Library", "2.0", false, "library-neoforge.jar");
    private static final LoadedMods.Mod ADDON = new LoadedMods.Mod("addon", List.of("addon"), "Addon", "1.0", true, "addon.jar");

    @TempDir
    Path dir;

    private final Map<String, byte[]> classes = new HashMap<>();
    private final Map<String, String> modules = new TreeMap<>();
    private final Map<String, String> broken = new HashMap<>();
    private ClientCode clientCode = new ClientCode(false);

    @Test
    void findsMissingClassesMethodsAndFields() {
        type("library", "lib.core.Base", "java.lang.Object", "kept()V", "field:I");
        type("library", "lib.core.Api", "lib.core.Base", "own()V");
        MissingReferences references = new MissingReferences(clientCode);
        references.add("addon", "addon.Main", user("addon.Main", "lib.core.Api.own()V", "lib.core.Api.kept()V", "lib.core.Api.gone(Llib/core/Base;I)V",
                "lib.core.Gone.call()V", "other.mod.NotInstalled.call()V", "java.lang.String.nothing()V"));

        String text = report(List.of(), List.of(), references).text();
        assertTrue(text.contains("uses lib.core.Api.gone(Base, int), which Library 2.0 does not have (in Main)"), text);
        assertTrue(text.contains("uses lib.core.Gone, which Library 2.0 does not have (in Main)"), text);
        assertFalse(text.contains("own("), text); // declared there
        assertFalse(text.contains("kept("), text); // inherited
        assertFalse(text.contains("NotInstalled"), text); // normal: a mod that is not there
        assertFalse(text.contains("nothing("), text); // the JDK
    }

    @Test
    void doesNotGuessAboutClassesItCannotReadCompletely() {
        type("library", "lib.core.Api", "elsewhere.Unknown");
        MissingReferences references = new MissingReferences(clientCode);
        references.add("addon", "addon.Main", user("addon.Main", "lib.core.Api.inherited()V", "lib.core.Hidden.call()V"));

        ModReport report = new ModReport(LoadedMods.of(List.of(LIBRARY, ADDON), List.of()), modules, List.of(), List.of(), Map.of(), clientCode);
        report.findMissing(references, name -> name.equals("lib.core.Hidden") ? List.of() : find(name));
        assertTrue(report.text().contains("Warnings: 0"), report.text());
    }

    /** The library once had the method, and the addon's class calls it on itself. */
    @Test
    void findsWhatAClassNoLongerInherits() {
        type("library", "lib.core.Base", "java.lang.Object");
        type("addon", "addon.Chest", "lib.core.Base", "own()V");
        MissingReferences references = new MissingReferences(clientCode);
        references.add("addon", "addon.Chest", user("addon.Chest", "addon.Chest.own()V", "addon.Chest.inherited()V", "addon.NotShipped.test()V"));

        String text = report(List.of(), List.of(), references).text();
        assertTrue(text.contains("- uses addon.Chest.inherited(), which Addon 1.0 does not have (in Chest)"), text);
        assertFalse(text.contains("own()"), text);
        assertFalse(text.contains("NotShipped"), text);
    }

    /** The classes of another mod by the same author, which is not installed. */
    @Test
    void doesNotBlameAModForAnAuthorsPackage() {
        type("library", "de.author.voice.Voice", "java.lang.Object");
        type("library", "de.author.config.Config", "java.lang.Object");
        MissingReferences references = new MissingReferences(clientCode);
        references.add("addon", "addon.A", user("addon.A", "de.author.camera.Camera.take()V", "de.author.voice.Gone.call()V"));

        String text = report(List.of(), List.of(), references).text();
        assertFalse(text.contains("camera"), text);
        assertTrue(text.contains("uses de.author.voice.Gone, which Library 2.0 does not have"), text);
    }

    /** FML removes what is only for the other side: the jar still has it. */
    @Test
    void whatIsInTheJarCounts() {
        type("library", "lib.core.Api", "java.lang.Object");
        MissingReferences references = new MissingReferences(clientCode);
        references.add("addon", "addon.Main", user("addon.Main", "lib.core.Api.serverOnly()V"));

        ModReport report = new ModReport(LoadedMods.of(List.of(LIBRARY, ADDON), List.of()), modules, List.of(), List.of(), Map.of(), clientCode);
        byte[] jar = classFile("lib.core.Api", "java.lang.Object", "serverOnly()V");
        report.findMissing(references, name -> name.equals("lib.core.Api") ? List.of(classes.get(name), jar) : find(name));
        assertTrue(report.text().contains("Warnings: 0"), report.text());
    }

    @Test
    void listsTheCopyOfAModThatIsNotUsedAndWhoNeedsIt() {
        type("library", "lib.core.Api", "java.lang.Object");
        ModJars.Mod fabric = new ModJars.Mod("some-library", "2.1", ModJars.FABRIC, "library-fabric.jar", "addon.jar",
                Set.of("lib.core.Api", "library.fabric.Events"));
        ModJars.Mod self = new ModJars.Mod("addon", "1.0", ModJars.FABRIC, "addon.jar", null, Set.of());
        MissingReferences references = new MissingReferences(clientCode);
        references.add("addon", "addon.Main", user("addon.Main", "library.fabric.Events.register()V"));

        ModReport report = report(List.of(fabric, fabric, self), List.of(), references);
        String text = report.text();
        assertTrue(text.contains("- Library: uses NeoForge (2.0), leaves out Fabric 2.1 (library-fabric.jar inside addon.jar)"), text);
        assertTrue(text.contains("Classes only the left out one has are used by: Addon 1.0"), text);
        assertTrue(text.contains("uses library.fabric.Events, which Library 2.0 (only in its Fabric build 2.1) does not have"), text);
        assertEquals("3 mods: 0 with errors, 1 with warnings, 1 installed twice", report.summary());
    }

    @Test
    void sortsMixinProblemsByWhatTheyMean() {
        type("addon", "addon.mixin.AMixin", "java.lang.Object");
        type("minecraft", "net.minecraft.Game", "java.lang.Object");
        List<Problem> problems = List.of(
                new Problem(Kind.BREAKS_CLASS, "addon.mixin.AMixin", "net.minecraft.Game", "no such method"),
                new Problem(Kind.SKIPPED, "addon.mixin.AMixin", "net.minecraft.Other", "no such field"),
                new Problem(Kind.NO_PLACE, "addon.mixin.AMixin", "net.minecraft.Game", "Callback addon$tick"),
                new Problem(Kind.NO_TARGET, "addon.mixin.AMixin", "net.minecraft.Gone", ""),
                new Problem(Kind.NO_TARGET, "addon.mixin.AMixin", "other.mod.NotInstalled", ""));

        String text = report(List.of(), problems, new MissingReferences(clientCode)).text();
        assertTrue(text.contains("Errors: 1"), text);
        assertTrue(text.contains("Addon 1.0 (Fabric, addon.jar)\n- net.minecraft.Game cannot load: mixin AMixin does not fit (no such method)"), text);
        assertTrue(text.contains("Warnings: 2"), text);
        assertTrue(text.contains("mixin AMixin was left out of net.minecraft.Other: no such field"), text);
        assertTrue(text.contains("mixin AMixin is for net.minecraft.Gone, which NeoForge's Minecraft 1.21.1 does not have"), text);
        assertTrue(text.contains("Notes: 1"), text);
        assertTrue(text.contains("mixin AMixin for net.minecraft.Game: Callback addon$tick"), text);
        assertFalse(text.contains("NotInstalled"), text);
    }

    /** Mixin only names the class that is missing. */
    @Test
    void findsTheModThatBreaksAClass() {
        type("library", "lib.core.Api", "java.lang.Object");
        type("minecraft", "net.minecraft.Game", "java.lang.Object");
        broken.put("net.minecraft.Game", "ClassNotFoundException: lib.core.Gone");
        broken.put("net.minecraft.Known", "InjectionError: no place");
        MissingReferences references = new MissingReferences(clientCode);
        references.add("addon", "addon.mixin.AMixin", user("addon.mixin.AMixin", "lib.core.Gone.call()V"));

        String text = report(List.of(), List.of(new Problem(Kind.BREAKS_CLASS, "addon.mixin.AMixin", "net.minecraft.Known", "Redirect a")), references).text();
        assertTrue(text.contains("Errors: 2"), text);
        assertTrue(text.contains("Addon 1.0 (Fabric, addon.jar)\n- net.minecraft.Game cannot load: ClassNotFoundException: lib.core.Gone"), text);
    }

    /** Mods have the same jar for both sides. */
    @Test
    void aServerDoesNotNeedWhatOnlyAClientCanRun() {
        clientCode = new ClientCode(true);
        type("library", "lib.core.Api", "java.lang.Object");
        type("library", "lib.gui.Screen", "net.minecraft.client.gui.Screen");
        type("library", "lib.gui.Overlay", "java.lang.Object");
        type("library", "lib.core.Chest", "java.lang.Object");
        MissingReferences references = new MissingReferences(clientCode);
        references.add("library", "lib.gui.Screen", classes.get("lib.gui.Screen"));
        references.add("library", "lib.gui.Overlay", user("lib.gui.Overlay", "net.minecraft.client.Minecraft.getInstance()V", "lib.core.Api.gone()V"));
        references.add("library", "lib.core.Chest", classes.get("lib.core.Chest"));
        references.add("addon", "addon.Page", classFile("addon.Page", "lib.gui.Screen", "a(Llib/core/Gone;)V"));
        references.add("addon", "addon.Main", user("addon.Main", "lib.gui.Screen.open()V", "net.minecraft.server.Gone.call()V"));
        type("addon", "addon.mixin.AMixin", "java.lang.Object");
        String gone = "ClassMetadataNotFoundException whilst transforming the mixin class: net.minecraft.client.gui.GuiGraphics";
        broken.put("lib.gui.Screen", "InjectionError: no place");
        broken.put("lib.gui.Overlay", "ClassNotFoundException: net.minecraft.client.Minecraft");

        ModReport report = report(List.of(), List.of(
                new Problem(Kind.NO_TARGET, "addon.mixin.AMixin", "net.minecraft.client.Gone", ""),
                new Problem(Kind.BREAKS_CLASS, "addon.mixin.AMixin", "lib.core.Chest", gone)), references);
        String text = report.text();
        assertTrue(text.contains("Not listed: code in 2 mods that only a client can run"), text);
        assertTrue(text.contains("Client code: 1\n"), text);
        assertTrue(text.contains("- lib.gui.Overlay cannot load: ClassNotFoundException: net.minecraft.client.Minecraft"), text);
        // A mixin brings the client's code into a class that has none: the server may need it.
        assertTrue(text.contains("Errors: 1\n"), text);
        assertTrue(text.contains("- lib.core.Chest cannot load: mixin AMixin does not fit (" + gone + ")"), text);
        assertTrue(text.contains("Warnings: 2\n"), text);
        assertTrue(text.contains("uses lib.core.Api.gone(), which Library 2.0 does not have (in Overlay)"), text); // it may run
        assertTrue(text.contains("uses net.minecraft.server.Gone, which NeoForge's Minecraft 1.21.1 does not have (in Main)"), text);
        assertEquals("3 mods: 1 with errors, 1 with warnings, 0 installed twice", report.summary());
    }

    @Test
    void aCircleOfClassesIsNoProblem() {
        clientCode = new ClientCode(true);
        byte[] a = classFile("a.A", "a.B"), b = classFile("a.B", "a.A");
        clientCode.add("a.A", a, new ClassReader(a));
        clientCode.add("a.B", b, new ClassReader(b));
        assertFalse(clientCode.isClientOnly("a.A"));
    }

    @Test
    void aMixinForTheClientIsClientCode() {
        clientCode = new ClientCode(true);
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "addon/mixin/AMixin", null, "java/lang/Object", null);
        AnnotationVisitor targets = writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false).visitArray("value");
        targets.visit(null, Type.getObjectType("net/minecraft/client/Minecraft"));
        targets.visitEnd();
        byte[] mixin = writer.toByteArray();
        clientCode.add("addon.mixin.AMixin", mixin, new ClassReader(mixin));

        assertTrue(clientCode.isClientOnly("addon.mixin.AMixin"));
        assertFalse(clientCode.isClientOnly("addon.mixin.Other"));
        ClientCode onClient = new ClientCode(false);
        onClient.add("addon.mixin.AMixin", mixin, new ClassReader(mixin));
        assertFalse(onClient.isClientOnly("addon.mixin.AMixin"));
        assertFalse(onClient.isClientOnly("net.minecraft.client.Minecraft"));
    }

    @Test
    void showsTheLoadersErrorsFirst() {
        List<LoadedMods.Problem> problems = new ArrayList<>();
        for (int i = 1; i <= 5; i++) problems.add(new LoadedMods.Problem(false, "fabric", "File " + i + " is a Fabric mod"));
        problems.add(new LoadedMods.Problem(true, "version", "Addon needs Library 3\nbut 2.0 is there"));

        ModReport report = new ModReport(LoadedMods.of(List.of(LIBRARY), problems), modules, List.of(), List.of(), Map.of(), clientCode);
        assertTrue(report.text().contains("- error: Addon needs Library 3\n  but 2.0 is there\n- warning: File 1 is a Fabric mod\n"), report.text());
        assertTrue(report.text().contains("- warning: File 3 is a Fabric mod\n  ... and the same for 2 more\n"), report.text());
        assertEquals("1 mod: the loader stops at an error, 0 with errors, 0 with warnings, 0 installed twice", report.summary());
    }

    @Test
    void readsModsFromJarsAndTheJarsInside() throws IOException {
        byte[] inner = jar(Map.of("fabric.mod.json", "{\"id\": \"inner-lib\", \"version\": \"3\",\n\"description\": \"two\nlines\"}", "inner/A.class", ""));
        Files.write(dir.resolve("outer.jar"), jar(Map.of("fabric.mod.json", "{\"id\": \"outer\", \"version\": \"1\"}", "META-INF/jars/inner.jar", inner)));
        Files.write(dir.resolve("neo.jar"), jar(Map.of("fabric.mod.json", "{\"id\": \"both\", \"version\": \"1\"}",
                "META-INF/neoforge.mods.toml", "[[mods]]\nmodId=\"both\"\nversion = '${file.jarVersion}'\n[[dependencies.both]]\nmodId=\"neoforge\"\nversion=\"9\"\n",
                "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nImplementation-Version: 4.5\n")));
        Files.writeString(dir.resolve("broken.jar"), "not a jar");

        List<String> found = ModJars.read(dir).stream().map(mod -> mod.id() + " " + mod.version() + " " + mod.loader() + " " + mod.where()).toList();
        assertEquals(List.of("both 4.5 NeoForge neo.jar", "outer 1 Fabric outer.jar", "inner-lib 3 Fabric inner.jar inside outer.jar"), found);
    }

    @Test
    void knowsTheOriginalNamesOfConvertedJars() {
        assertEquals("a-1.0.jar", LoadedMods.originalFile("a-1.0_mapped_moj_1.21.1.jar"));
        assertEquals("b.jar inside a.jar", LoadedMods.originalFile("a$b_mapped_moj_1.21.1.jar"));
        assertEquals("not$converted.jar", LoadedMods.originalFile("not$converted.jar"));
    }

    private ModReport report(List<ModJars.Mod> jars, List<Problem> problems, MissingReferences references) {
        ModReport report = new ModReport(LoadedMods.of(List.of(GAME, LIBRARY, ADDON), List.of()), modules, jars, problems, broken, clientCode);
        report.findMissing(references, this::find);
        return report;
    }

    private List<byte[]> find(String name) {
        if (classes.containsKey(name)) return List.of(classes.get(name));

        try (InputStream in = ClassLoader.getSystemResourceAsStream(name.replace('.', '/') + ".class")) {
            return in == null ? null : List.of(in.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void type(String module, String name, String superName, String... members) {
        modules.put(name, module);
        classes.put(name, classFile(name, superName, members));
    }

    /** A class with members given as {@code name()V} or {@code name:I}. */
    private static byte[] classFile(String name, String superName, String... members) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, name.replace('.', '/'), null, superName.replace('.', '/'), null);

        for (String member : members) {
            int type = member.indexOf('(') >= 0 ? member.indexOf('(') : member.indexOf(':');
            if (member.charAt(type) == ':') writer.visitField(Opcodes.ACC_PUBLIC, member.substring(0, type), member.substring(type + 1), null, null).visitEnd();
            else writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, member.substring(0, type), member.substring(type), null, null).visitEnd();
        }

        writer.visitEnd();
        return writer.toByteArray();
    }

    /** A class that calls static methods, given as {@code a.b.C.name()V}. */
    private static byte[] user(String name, String... calls) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_STATIC, "calls", "()V", null, null);
        method.visitCode();

        for (String call : calls) {
            int descriptor = call.indexOf('(');
            int member = call.lastIndexOf('.', descriptor);
            method.visitMethodInsn(Opcodes.INVOKESTATIC, call.substring(0, member).replace('.', '/'), call.substring(member + 1, descriptor), call.substring(descriptor), false);
        }

        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(9, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] jar(Map<String, Object> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, Object> entry : new TreeMap<>(entries).entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue() instanceof byte[] content ? content : ((String) entry.getValue()).getBytes(StandardCharsets.UTF_8));
            }
        }

        return bytes.toByteArray();
    }
}
