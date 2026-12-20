package loader_mixer.proto;

import java.util.Arrays;
import java.util.List;

import loader_mixer.proto.mixin.MinecraftAccess;
import loader_mixer.proto.mixin.ReloadableResourceManagerAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.ReloadableResourceManager;
import net.neoforged.fml.loading.ImmediateWindowHandler;
import net.neoforged.neoforge.common.util.LogicalSidedProvider;

/** Kept apart so that a dedicated server never loads client classes. */
public final class ClientSide {
    private static ReloadableResourceManager resourceManager;

    private ClientSide() {}

    /** What {@code ClientModLoader.begin} sets up before it constructs mods. Returns what keeps the early window alive. */
    static Runnable begin() {
        ImmediateWindowHandler.updateProgress("Loading mods");
        Minecraft minecraft = Minecraft.getInstance();
        LogicalSidedProvider.setClient(() -> minecraft);
        // GeckoLib adds its reload listener in its mod constructor, and does nothing at all if this is missing.
        resourceManager = new ReloadableResourceManager(PackType.CLIENT_RESOURCES);
        ((MinecraftAccess) minecraft).loader_mixer$setResourceManager(resourceManager);
        return ImmediateWindowHandler::renderTick;
    }

    /** Only a client has it this early. */
    public static Object game() {
        return Minecraft.getInstance();
    }

    /** The resource manager that mod constructors saw, for Minecraft's constructor to use, or null. */
    public static ReloadableResourceManager resourceManager() {
        return resourceManager;
    }

    /** Client things that mods add outside registries. */
    static void describe(List<String> lines) {
        Minecraft minecraft = Minecraft.getInstance();
        ((ReloadableResourceManagerAccess) minecraft.getResourceManager()).loader_mixer$listeners()
                .forEach(l -> lines.add("reload listener " + ProtoMod.name(l)));
        Arrays.stream(minecraft.options.keyMappings).map(k -> "key " + k.getCategory() + " / " + k.getName()).sorted().forEach(lines::add);
    }
}
