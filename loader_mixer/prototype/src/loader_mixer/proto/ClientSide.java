package loader_mixer.proto;

import net.minecraft.client.Minecraft;
import net.neoforged.fml.loading.ImmediateWindowHandler;
import net.neoforged.neoforge.common.util.LogicalSidedProvider;

/** Kept apart so that a dedicated server never loads client classes. */
final class ClientSide {
    private ClientSide() {}

    /** What {@code ClientModLoader.begin} sets up before it constructs mods. Returns what keeps the early window alive. */
    static Runnable begin() {
        ImmediateWindowHandler.updateProgress("Loading mods");
        Minecraft minecraft = Minecraft.getInstance();
        LogicalSidedProvider.setClient(() -> minecraft);
        return ImmediateWindowHandler::renderTick;
    }
}
