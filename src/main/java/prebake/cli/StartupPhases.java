package prebake.cli;

import java.util.Arrays;
import java.util.List;

/**
 * Sorts a stack sample of a Minecraft launch into the phase of the launch it belongs to, by the frames on its stack.
 *
 * <p>Rules go from the most specific cost (Mixin at run time, class loading, the block shape cache) to the broadest
 * context (the game's main method); the first rule with a marker anywhere on the stack wins. A marker matches a
 * frame ({@code package.Class.method}) that contains it, or, written {@code #name}, a frame whose method is
 * {@code name}. Names are Mojang's, which Minecraft 26.1 and later ship and Fabric uses for 1.21.x in development
 * only: with intermediary names (a 1.21.x Fabric game) the game's own phases fall under "other".
 */
final class StartupPhases {
    record Rule(String phase, List<String> markers) {
    }

    static final List<Rule> RULES = List.of(
            rule("Mixin applying mixins at run time", "org.spongepowered.asm.mixin.transformer."),
            rule("class loading", "java.lang.ClassLoader.loadClass", "java.lang.ClassLoader.defineClass",
                    "jdk.internal.loader.BuiltinClassLoader.", "net.fabricmc.loader.impl.launch.knot.KnotClassLoader.",
                    "net.fabricmc.loader.impl.launch.knot.KnotClassDelegate.", "cpw.mods.cl.ModuleClassLoader.",
                    "cpw.mods.modlauncher.TransformingClassLoader."),
            rule("Prebake's launcher", "prebake.runtime.BakedLauncher.init", "prebake.runtime.MixinPlugins."),
            rule("Fabric Loader finding and reading mods", "net.fabricmc.loader.impl.discovery.",
                    "net.fabricmc.loader.impl.metadata.", "net.fabricmc.loader.impl.FabricLoaderImpl.setup",
                    "net.fabricmc.loader.impl.FabricLoaderImpl.load"),
            rule("NeoForge mod loading and mods' events (FML)", "net.neoforged.fml."),
            rule("block shape cache (BlockState.initCache)", "#initCache", "Blocks.rebuildCache"),
            rule("DataFixerUpper (DFU)", "com.mojang.datafixers.", "net.minecraft.util.datafix."),
            rule("mods' preLaunch entrypoints", "#onPreLaunch"),
            rule("mods' main entrypoints (onInitialize)", "#onInitialize"),
            rule("mods' client entrypoints (onInitializeClient)", "#onInitializeClient"),
            rule("mods' server entrypoints (onInitializeServer)", "#onInitializeServer"),
            rule("vanilla bootstrap (registries)", "net.minecraft.server.Bootstrap.bootStrap"),
            rule("shaders", "ShaderManager", "CompiledShader", "GlProgram", "ShaderProgram", "com.mojang.blaze3d.shaders.",
                    "GlShaderModule", "GlslPreprocessor", "net.irisshaders.iris.gl.shader.", "net.irisshaders.iris.pipeline.",
                    "#compileShader"),
            rule("textures and atlases", "SpriteLoader", "TextureAtlas", "Stitcher", "SpriteContents", "NativeImage.read",
                    "MipmapGenerator"),
            // Before models: meshing chunks reads the models' quads.
            rule("chunk meshing (client)", "net.caffeinemc.mods.sodium.client.render.chunk.compile.",
                    "me.jellysquid.mods.sodium.client.render.chunk.compile.", "SectionRenderDispatcher",
                    "ChunkRenderDispatcher", "SectionCompiler"),
            rule("models", "ModelManager", "ModelBakery", "ModelDiscovery", "BlockStateModelLoader", "ModelBaker",
                    "UnbakedModel", "BlockModelDefinition", "net.fabricmc.fabric.impl.client.model.loading."),
            rule("fonts", "FontManager", "font.providers.", "FontSet.reload"),
            rule("sounds", "net.minecraft.client.sounds."),
            rule("language files", "LanguageManager", "ClientLanguage"),
            rule("resource packs: listing and reading files", "PackResources", "FallbackResourceManager",
                    "MultiPackResourceManager", "ModNioResourcePack", "GroupResourcePack",
                    "net.fabricmc.fabric.impl.resource.loader.", "net.neoforged.neoforge.resource."),
            rule("other resource reload work", "SimpleReloadInstance", "ReloadableResourceManager",
                    "PreparableReloadListener", "ResourceManagerReloadListener"),
            rule("datapacks (recipes, tags, loot, advancements)", "ReloadableServerResources", "ReloadableServerRegistries",
                    "RecipeManager", "TagLoader", "LootDataManager", "ServerAdvancementManager", "ServerFunctionLibrary",
                    "WorldLoader", "RegistryDataLoader"),
            rule("world generation", "net.minecraft.world.level.levelgen.", "net.minecraft.world.level.biome.",
                    "ChunkGenerator", "net.minecraft.world.level.chunk.status."),
            rule("chunk loading and saving", "ChunkMap", "ServerChunkCache", "RegionFile", "SerializableChunkData",
                    "ChunkSerializer", "IOWorker", "net.minecraft.world.level.chunk.storage."),
            rule("server ticks (gameplay)", "MinecraftServer.tickServer", "MinecraftServer.tickChildren"),
            rule("server startup", "MinecraftServer.loadLevel", "MinecraftServer.initServer", "IntegratedServer.initServer",
                    "DedicatedServer.initServer", "MinecraftServer.prepareLevels", "MinecraftServer.createLevels"),
            rule("server (other)", "net.minecraft.server.MinecraftServer."),
            rule("window and graphics setup", "com.mojang.blaze3d.platform.Window.<init>", "GLFW.glfwInit",
                    "GLFW.glfwCreateWindow", "GL.createCapabilities", "RenderSystem.initRenderer", "#createDevice",
                    "GlDevice.<init>"),
            rule("client main loop (frames and ticks)", "net.minecraft.client.Minecraft.runTick"),
            rule("Minecraft constructor (other)", "net.minecraft.client.Minecraft.<init>"),
            rule("game main method (other)", "net.minecraft.client.main.Main.main", "net.minecraft.server.Main.main"));

    private StartupPhases() {
    }

    private static Rule rule(String phase, String... markers) {
        return new Rule(phase, Arrays.asList(markers));
    }

    /** The phase of a sample whose stack holds these frames ({@code package.Class.method}), in any order. */
    static String of(List<String> frames) {
        for (Rule rule : RULES) {
            for (String marker : rule.markers()) {
                if (marker.startsWith("#")) {
                    String method = "." + marker.substring(1);
                    for (String frame : frames) if (frame.endsWith(method)) return rule.phase();
                } else {
                    for (String frame : frames) if (frame.contains(marker)) return rule.phase();
                }
            }
        }

        return "other: " + innermostOwn(frames);
    }

    /**
     * For a sample no rule knows: the frame nearest the leaf outside the JDK, which says more than the JDK method it
     * was in ({@code frames} leaf last).
     */
    private static String innermostOwn(List<String> frames) {
        for (int i = frames.size() - 1; i >= 0; i--) {
            String frame = frames.get(i);
            if (!isJdk(frame)) return frame;
        }
        return frames.isEmpty() ? "(no stack)" : frames.getLast();
    }

    static boolean isJdk(String frame) {
        return frame.startsWith("java.") || frame.startsWith("javax.") || frame.startsWith("jdk.") || frame.startsWith("sun.")
                || frame.startsWith("com.sun.");
    }
}
