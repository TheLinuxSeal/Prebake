package prebake.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

class StartupPhasesTest {
    private static final List<String> CLIENT_MAIN = List.of("prebake.runtime.BakedClientMain.main",
            "prebake.runtime.BakedLauncher.launch", "net.minecraft.client.main.Main.main");

    private static List<String> under(List<String> root, String... frames) {
        return java.util.stream.Stream.concat(root.stream(), java.util.Arrays.stream(frames)).toList();
    }

    @Test
    void theMostSpecificCostWinsOverItsContext() {
        // The block shape cache runs inside the vanilla bootstrap, which runs inside the game's main method.
        assertEquals("block shape cache (BlockState.initCache)", StartupPhases.of(under(CLIENT_MAIN,
                "net.minecraft.server.Bootstrap.bootStrap", "net.minecraft.world.level.block.Blocks.<clinit>",
                "net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase.initCache",
                "net.minecraft.world.phys.shapes.Shapes.joinIsNotEmpty")));
        assertEquals("vanilla bootstrap (registries)", StartupPhases.of(under(CLIENT_MAIN,
                "net.minecraft.server.Bootstrap.bootStrap", "net.minecraft.world.level.block.Blocks.register")));
        assertEquals("game main method (other)", StartupPhases.of(CLIENT_MAIN));
        // Loading a class counts as class loading wherever it happens.
        assertEquals("class loading", StartupPhases.of(under(CLIENT_MAIN, "net.minecraft.server.Bootstrap.bootStrap",
                "java.lang.ClassLoader.loadClass")));
    }

    @Test
    void entrypointsGoByTheirMethodName() {
        List<String> client = under(CLIENT_MAIN, "net.minecraft.client.Minecraft.<init>",
                "net.fabricmc.loader.impl.FabricLoaderImpl.invokeEntrypoints", "com.example.ExampleClient.onInitializeClient",
                "com.example.Config.load");
        assertEquals("mods' client entrypoints (onInitializeClient)", StartupPhases.of(client));

        List<String> main = under(CLIENT_MAIN, "net.minecraft.client.Minecraft.<init>", "com.example.Example.onInitialize");
        assertEquals("mods' main entrypoints (onInitialize)", StartupPhases.of(main));
    }

    @Test
    void chunkMeshingIsNotModelLoading() {
        assertEquals("chunk meshing (client)", StartupPhases.of(List.of("java.lang.Thread.run",
                "net.caffeinemc.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask.execute",
                "net.minecraft.client.renderer.block.model.BakedQuad.vertices")));
        assertEquals("models", StartupPhases.of(List.of("java.lang.Thread.run",
                "net.minecraft.client.resources.model.ModelManager.lambda$reload$0",
                "net.minecraft.client.resources.model.ModelBakery.bakeModels")));
    }

    @Test
    void unknownSamplesNameTheirInnermostFrameOutsideTheJdk() {
        assertEquals("other: io.netty.channel.epoll.EpollEventLoop.run", StartupPhases.of(List.of(
                "java.lang.Thread.run", "io.netty.channel.epoll.EpollEventLoop.run", "sun.nio.ch.EPoll.wait")));
        assertEquals("other: java.lang.Object.wait", StartupPhases.of(List.of("java.lang.Thread.run", "java.lang.Object.wait")));
        assertEquals("other: (no stack)", StartupPhases.of(List.of()));
    }
}
