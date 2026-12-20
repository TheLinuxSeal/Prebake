package prebake.neoforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import cpw.mods.jarhandling.JarContents;
import cpw.mods.modlauncher.api.NamedPath;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.fml.loading.LoadingModList;
import net.neoforged.fml.loading.ModDirTransformerDiscoverer;
import net.neoforged.fml.loading.moddiscovery.locators.JarInJarDependencyLocator;
import net.neoforged.fml.loading.moddiscovery.locators.ModsFolderLocator;
import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.neoforgespi.language.IModInfo;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFile;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;
import org.sinytra.connector.locator.FabricModsDiscoverer;
import prebake.modlist.BaseLoader;
import prebake.modlist.ModList;

/**
 * Patches stand-ins for the classes of FML and Connector that look for mods, and bakes and launches with them. A "jar"
 * of theirs is a folder, so that a file can be inside of one without a file system for it.
 */
class ModSearchTest {
    @TempDir
    Path dir;
    private Path game, bake;

    @BeforeEach
    void createMods() throws IOException {
        game = dir.resolve("game");
        bake = dir.resolve("bake");
        FMLPaths.game = game;
        Files.createDirectories(bake);
        Files.createDirectories(game.resolve("mods"));
        Files.createDirectories(game.resolve("opened/a.jar/inner"));
        Files.writeString(game.resolve("opened/a.jar/inner/lib.jar"), "library");
        Files.writeString(game.resolve("opened/a.jar/inner/other.jar"), "another");
        Files.writeString(game.resolve("mods/a.jar"), "x");
        writeJar(game.resolve("mods/fabric-b.jar"), """
                {"id": "b", "version": "2", "entrypoints": {"main": ["b.B", {"adapter": "kotlin", "value": "b.Kt::init"}], "client": []}}""");
        Files.copy(game.resolve("mods/fabric-b.jar"), game.resolve("fabric-b_mapped_moj_1.21.1.jar"));
    }

    @AfterEach
    void reset() {
        Hooks.setUp(null, null, null, null);
        System.clearProperty(ModSearch.PROPERTY);
        System.clearProperty(ModSearch.GUESTS_PROPERTY);
    }

    @Test
    void aBakedLaunchGetsWhatTheBakeFound() throws Exception {
        List<String> found = launch(Hooks.Mode.BAKE);
        assertEquals(List.of("lib.jar in a.jar", "other.jar in a.jar", "fabric-b.jar", "fabric-b_mapped_moj_1.21.1.jar"), found);
        ModSearch.write();

        ModList list = ModList.read(bake.resolve("client-mods.json"));
        assertEquals(List.of("neoforge mods/a.jar", "neoforge mods/a.jar!/inner/lib.jar", "neoforge mods/a.jar!/inner/other.jar", "fabric mods/fabric-b.jar"),
                list.entries().stream().map(entry -> entry.loader() + " " + entry.jar()).toList());
        assertEquals("library", Files.readString(Path.of(list.entries().get(1).file())));
        assertEquals(List.of(new ModList.Mod("a", "1")), list.entries().get(0).mods());
        assertEquals(List.of(true, true, true, true), list.entries().stream().map(ModList.Entry::loaded).toList());
        assertEquals(List.of(new ModList.Mod("b", "2")), list.entries().get(3).mods());
        assertEquals("fabric-b_mapped_moj_1.21.1.jar", list.entries().get(3).file());
        assertEquals(Map.of("main", List.of("b.B", "b.Kt::init")), list.entries().get(3).start());

        FMLPaths.nestedSearches = FMLPaths.fabricSearches = 0;
        assertEquals(found, launch(Hooks.Mode.BAKED));
        assertEquals(0, FMLPaths.nestedSearches + FMLPaths.fabricSearches);
    }

    /** A library can come from a mod inside of another one that is there in a newer version, so that it is not loaded itself. */
    @Test
    void aLibraryOfAModThatIsNotTakenBelongsToTheOneAround() throws Exception {
        Files.writeString(game.resolve("opened/a.jar/inner/old-mod.jar"), "a mod");
        Files.createDirectories(game.resolve("opened/old-mod.jar/inner"));
        Files.writeString(game.resolve("opened/old-mod.jar/inner/deep.jar"), "a library");
        assertTrue(launch(Hooks.Mode.BAKE).contains("deep.jar in old-mod.jar"));
        ModSearch.write();

        FMLPaths.nestedSearches = 0;
        List<String> found = launch(Hooks.Mode.BAKED);
        assertTrue(found.contains("deep.jar in a.jar"), found.toString());
        assertEquals(0, FMLPaths.nestedSearches);
    }

    @Test
    void looksForModsItselfWhenTheListDoesNotFit() throws Exception {
        List<String> found = launch(Hooks.Mode.BAKE);
        ModSearch.write();

        System.setProperty(ModSearch.PROPERTY, "false");
        assertLooksItself(found);
        System.clearProperty(ModSearch.PROPERTY);

        Path copy = Path.of(ModList.read(bake.resolve("client-mods.json")).entries().get(1).file());
        Files.move(copy, dir.resolve("lib.jar"));
        Files.delete(copy.getParent());
        assertLooksItself(found);
        Files.createDirectory(copy.getParent());
        Files.move(dir.resolve("lib.jar"), copy);
        assertEquals(found, launch(Hooks.Mode.BAKED));

        Files.writeString(game.resolve("mods/c.jar"), "new");
        assertLooksItself(found);
        Files.delete(game.resolve("mods/c.jar"));

        Files.writeString(bake.resolve("client-mods.json"), "{");
        assertLooksItself(found);
        Files.delete(bake.resolve("client-mods.json"));
        assertLooksItself(found);
    }

    private void assertLooksItself(List<String> found) throws Exception {
        FMLPaths.nestedSearches = FMLPaths.fabricSearches = 0;
        assertEquals(found, launch(Hooks.Mode.BAKED));
        assertTrue(FMLPaths.nestedSearches > 0 && FMLPaths.fabricSearches > 0);
    }

    @Test
    void aNewBakeDeletesCopiesThatAreNotNeeded() throws Exception {
        launch(Hooks.Mode.BAKE);
        ModSearch.write();
        Files.writeString(game.resolve("opened/a.jar/inner/lib.jar"), "a newer library");
        launch(Hooks.Mode.BAKE);
        ModSearch.write();

        try (Stream<Path> copies = Files.walk(bake.resolve("client-jars")).filter(Files::isRegularFile)) {
            assertEquals(List.of("a newer library", "another"), copies.map(copy -> {
                try {
                    return Files.readString(copy);
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
            }).sorted().toList());
        }
    }

    @Test
    void marksAModThatIsLeftOut() throws Exception {
        launch(Hooks.Mode.BAKE);
        LoadingModList.files = List.of();
        ModSearch.write();
        assertEquals(List.of(false, true, true, true), ModList.read(bake.resolve("client-mods.json")).entries().stream().map(ModList.Entry::loaded).toList());
    }

    /** The original Fabric Loader starts the mods, so neither Connector nor the mods that it converted are for NeoForge. */
    @Test
    void hidesWhatAGuestTakesCareOf() throws Exception {
        Files.writeString(game.resolve("mods/connector.jar"), "x");
        ModList.Builder list = new ModList.Builder(game);
        list.add(new ModList.Entry("neoforge", "mods/connector.jar!/mod.jar", "copies/mod.jar", List.of(new ModList.Mod("connector", "2")), Map.of(), true));
        list.add(new ModList.Entry("fabric", "mods/fabric-b.jar", "fabric-b_mapped_moj_1.21.1.jar", List.of(new ModList.Mod("b", "2")), Map.of(), true));
        list.build(game.resolve("mods")).write(bake.resolve("client-mods.json"));
        assertEquals(List.of("a.jar", "connector.jar", "fabric-b.jar"), services());

        Files.createDirectories(bake.resolve("client-fabric"));
        assertEquals(List.of("a.jar", "fabric-b.jar"), services());
        assertEquals(List.of("a.jar"), modsFolder());

        System.setProperty(ModSearch.GUESTS_PROPERTY, "false");
        assertEquals(List.of("a.jar", "connector.jar", "fabric-b.jar"), services());
        assertEquals(List.of("a.jar", "connector.jar", "fabric-b.jar"), modsFolder());
        System.clearProperty(ModSearch.GUESTS_PROPERTY);

        Files.writeString(game.resolve("mods/c.jar"), "new since the bake");
        assertEquals(List.of("a.jar", "c.jar", "connector.jar", "fabric-b.jar"), services());
        assertEquals(List.of("a.jar", "c.jar", "connector.jar", "fabric-b.jar"), modsFolder());
    }

    /** The jars that FML looks for services in, at the start of a baked launch. */
    private List<String> services() throws Exception {
        Hooks.setUp(Hooks.Mode.BAKED, bake, "client", null);
        Class<?> discoverer = patched(ModDirTransformerDiscoverer.class, ModSearchPatches::patchServices);
        List<?> found = (List<?>) discoverer.getMethod("candidates", Path.class, String.class).invoke(discoverer.getConstructor().newInstance(), game, "client");
        return found.stream().map(jar -> ((NamedPath) jar).name()).toList();
    }

    /** The jars that FML then reads as mods. */
    private static List<String> modsFolder() throws Exception {
        Set<Path> located = new HashSet<>();
        List<String> read = new ArrayList<>();
        IDiscoveryPipeline pipeline = new IDiscoveryPipeline() {
            @Override
            public IModFile readModFile(JarContents contents, ModFileDiscoveryAttributes attributes) {
                read.add(contents.getPrimaryPath().getFileName().toString());
                return null;
            }

            @Override
            public boolean addModFile(IModFile file) {
                throw new AssertionError();
            }
        };
        Class<?> locator = patched(ModsFolderLocator.class, ModSearchPatches::patchModsFolder);
        locator.getMethod("findCandidates", ILaunchContext.class, IDiscoveryPipeline.class)
                .invoke(locator.getConstructor().newInstance(), (ILaunchContext) located::add, pipeline);
        return read;
    }

    @Test
    void describesAGuestsModForNeoForge() throws Exception {
        NeoForgeMods neoForge = new NeoForgeMods(new ModFiles(getClass().getClassLoader()), new NeoForgeBakeFiles(bake, "client"));
        Map<String, Object> custom = new LinkedHashMap<>();
        custom.put("modmenu", Map.of("badges", List.of("library", 1L, true)));
        custom.put("nothing", null);
        Map<String, byte[]> files = neoForge.metadata(new BaseLoader.GuestMod("b", "2", "B \"quoted\"", "two\nlines", "MIT", "icon.png", custom));
        assertEquals(Set.of("META-INF/neoforge.mods.toml"), files.keySet());
        assertEquals("""
                modLoader = "javafml"
                loaderVersion = "[1,)"
                license = "MIT"

                [[mods]]
                modId = "b"
                version = "2"
                displayName = "B \\"quoted\\""
                description = "two\\u000alines"
                logoFile = "icon.png"

                [modproperties.b]
                "modmenu" = {"badges" = ["library", 1, true]}
                """, new String(files.get("META-INF/neoforge.mods.toml"), StandardCharsets.UTF_8));
    }

    @Test
    void aJarOnlyHasServicesWithAClass() {
        Map<String, byte[]> contents = new LinkedHashMap<>();
        contents.put("a/A.class", new byte[0]);
        contents.put("META-INF/services/x.Service", "# made by hand\na.A # ours\nb.B\n".getBytes(StandardCharsets.UTF_8));
        contents.put("META-INF/services/x.Other", "b.B".getBytes(StandardCharsets.UTF_8));
        contents.put("META-INF/services/more/x.Text", "b.B".getBytes(StandardCharsets.UTF_8));
        FabricMods.removeMissingServices(contents);
        assertEquals(Set.of("a/A.class", "META-INF/services/x.Service", "META-INF/services/more/x.Text"), contents.keySet());
        assertEquals("a.A\n", new String(contents.get("META-INF/services/x.Service"), StandardCharsets.UTF_8));
    }

    @Test
    void readsOtherIdsFromConnectorsSettings() throws Exception {
        assertEquals(Map.of(), FabricMods.aliases(game));
        Files.createDirectories(game.resolve("config"));
        Files.writeString(game.resolve("config/connector.json"), """
                {"version": 1, "globalModAliases": {"cloth_config": "cloth-config2", "a": ["b", "c"]}}""");
        assertEquals(Map.of("cloth_config", Set.of("cloth-config2"), "a", Set.of("b", "c")), FabricMods.aliases(game));
        Files.writeString(game.resolve("config/connector.json"), "{");
        assertEquals(Map.of(), FabricMods.aliases(game));
    }

    @Test
    void aModFromAnOpenedJarHasItsFileAsPath() {
        assertEquals(dir.resolve("a.jar"), ModFiles.onDisk(dir.resolve("a.jar")));
    }

    @Test
    void patchingFailsLoudlyWithoutTheMethods() {
        ClassWriter empty = new ClassWriter(0);
        empty.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "test/Empty", null, "java/lang/Object", null);
        empty.visitEnd();
        assertThrows(IllegalStateException.class, () -> ModSearchPatches.patchLocator(empty.toByteArray(), true));
        assertThrows(IllegalStateException.class, () -> ModSearchPatches.patchLocator(empty.toByteArray(), false));
        assertThrows(IllegalStateException.class, () -> ModSearchPatches.patchFabricDiscoverer(empty.toByteArray()));
        assertThrows(IllegalStateException.class, () -> ModSearchPatches.patchServices(empty.toByteArray()));
        assertThrows(IllegalStateException.class, () -> ModSearchPatches.patchModsFolder(empty.toByteArray()));
    }

    /** What NeoForge and Connector find, in order. */
    private List<String> launch(Hooks.Mode mode) throws Exception {
        Hooks.setUp(mode, bake, "client", null);
        Pipeline pipeline = new Pipeline();
        Jar mod = new Jar(game.resolve("mods/a.jar"), null);
        LoadingModList.files = List.of(() -> mod);
        Class<?> locator = patched(JarInJarDependencyLocator.class, file -> ModSearchPatches.patchLocator(file, true));
        locator.getMethod("scanMods", List.class, IDiscoveryPipeline.class)
                .invoke(locator.getConstructor().newInstance(), List.of(mod), pipeline);
        Class<?> discoverer = patched(FabricModsDiscoverer.class, ModSearchPatches::patchFabricDiscoverer);

        try (Stream<?> fabric = (Stream<?>) discoverer.getMethod("scanFabricMods").invoke(null)) {
            fabric.forEach(file -> pipeline.added.add(((Path) file).getFileName().toString()));
        }

        // Connector adds the mods it converted.
        IDiscoveryPipeline target = (IDiscoveryPipeline) ModSearch.scan(new Object[] {this, List.of(mod), pipeline});
        target.addModFile(new Jar(game.resolve("fabric-b_mapped_moj_1.21.1.jar"), null));
        return pipeline.added;
    }

    private interface Patch {
        byte[] apply(byte[] classFile);
    }

    /** The class under its own name in a class loader of its own. */
    private static Class<?> patched(Class<?> type, Patch patch) throws Exception {
        byte[] original;

        try (InputStream in = type.getResourceAsStream(type.getSimpleName() + ".class")) {
            original = in.readAllBytes();
        }

        byte[] bytes = patch.apply(original);
        return new ClassLoader(type.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(type.getName())) return super.loadClass(name, resolve);
                Class<?> loaded = findLoadedClass(name);
                return loaded != null ? loaded : defineClass(name, bytes, 0, bytes.length);
            }
        }.loadClass(type.getName());
    }

    private record Jar(Path getFilePath, IModFile outer) implements IModFile {
        @Override
        public Path findResource(String... path) {
            return FMLPaths.GAMEDIR.get().resolve("opened").resolve(getFilePath.getFileName()).resolve(String.join("/", path));
        }

        @Override
        public List<IModInfo> getModInfos() {
            return !getFilePath.endsWith("a.jar") ? List.of() : List.of(new IModInfo() {
                @Override
                public String getModId() {
                    return "a";
                }

                @Override
                public Object getVersion() {
                    return 1;
                }
            });
        }

        @Override
        public Object getScanResult() {
            return null;
        }
    }

    private static final class Pipeline implements IDiscoveryPipeline {
        final List<String> added = new ArrayList<>();

        @Override
        public IModFile readModFile(JarContents contents, ModFileDiscoveryAttributes attributes) {
            if (!Files.exists(contents.getPrimaryPath())) throw new IllegalStateException("no " + contents.getPrimaryPath());
            if (attributes.parent() == null) throw new IllegalStateException("No mod reader felt responsible"); // as FML for a library
            return new Jar(contents.getPrimaryPath(), attributes.parent());
        }

        @Override
        public boolean addModFile(IModFile file) {
            Jar jar = (Jar) file;
            return added.add(jar.getFilePath.getFileName() + (jar.outer == null ? "" : " in " + jar.outer.getFilePath().getFileName()));
        }
    }

    private static void writeJar(Path file, String metadata) throws IOException {
        try (OutputStream out = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("fabric.mod.json"));
            zip.write(metadata.getBytes());
            zip.closeEntry();
        }
    }
}
