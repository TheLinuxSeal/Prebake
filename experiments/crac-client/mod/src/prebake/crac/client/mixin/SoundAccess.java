package prebake.crac.client.mixin;

import com.mojang.blaze3d.audio.DeviceList;
import com.mojang.blaze3d.audio.DeviceTracker;
import net.minecraft.client.sounds.SoundEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SoundEngine.class)
public interface SoundAccess {
    @Accessor("deviceTracker")
    DeviceTracker prebake$deviceTracker();

    @Mutable
    @Accessor("lastSeenDevices")
    void prebake$setLastSeenDevices(DeviceList devices);
}
