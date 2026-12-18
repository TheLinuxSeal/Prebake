package prebake.crac.neo;

import com.mojang.blaze3d.platform.GlUtil;

import net.minecraft.client.gui.screens.TitleScreen;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;
import net.neoforged.fml.event.lifecycle.FMLLoadCompleteEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;

/** Marks the setup events, the first title screen and joining a world, with the wall-clock time for the test script. */
@Mod(value = "prebake_crac_neo", dist = Dist.CLIENT)
public final class ProtoMod {
    private static volatile boolean titleSeen;

    public ProtoMod(IEventBus modBus) {
        Times.mark("prototype mod constructed");
        modBus.addListener(FMLCommonSetupEvent.class, e -> Times.mark("common setup"));
        modBus.addListener(FMLClientSetupEvent.class, e -> Times.mark("client setup"));
        modBus.addListener(FMLLoadCompleteEvent.class, e -> Times.mark("load complete"));
        NeoForge.EVENT_BUS.addListener(ScreenEvent.Opening.class, e -> {
            if (e.getNewScreen() instanceof TitleScreen && !titleSeen) {
                titleSeen = true;
                Times.mark("title screen, " + GlUtil.getOpenGLVersion() + " on " + GlUtil.getRenderer());
                System.out.println("[prebake-crac] title-epoch-ms=" + System.currentTimeMillis());
            }
        });
        NeoForge.EVENT_BUS.addListener(ClientPlayerNetworkEvent.LoggingIn.class, e -> {
            Times.mark("joined the world");
            System.out.println("[prebake-crac] join-epoch-ms=" + System.currentTimeMillis());
        });
    }
}
