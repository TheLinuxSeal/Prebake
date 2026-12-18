package prebake.crac.client.mixin;

import com.mojang.blaze3d.audio.DeviceList;
import com.mojang.blaze3d.audio.DeviceTracker;
import com.mojang.blaze3d.audio.Library;
import net.minecraft.client.sounds.SoundEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import prebake.crac.client.Checkpoint;

/**
 * The audio device tracker asks OpenAL for the devices and installs a callback for changes, which connects to
 * PulseAudio (a socket, a pipe, shared memory): before a checkpoint it is created on first use instead.
 */
@Mixin(SoundEngine.class)
public class SoundEngineMixin {
    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/audio/Library;createDeviceTracker()Lcom/mojang/blaze3d/audio/DeviceTracker;"))
    private DeviceTracker prebake$deviceTracker() {
        if (!"checkpoint-late".equals(Checkpoint.mode()) || Checkpoint.restored) return Library.createDeviceTracker();
        return new DeviceTracker() {
            private DeviceTracker tracker;

            private synchronized DeviceTracker tracker() {
                if (tracker == null) tracker = Library.createDeviceTracker();
                return tracker;
            }

            // the constructor's call, before the checkpoint: EarlyReload.afterGpu sets the real list
            @Override public DeviceList currentDevices() { return Checkpoint.restored ? tracker().currentDevices() : DeviceList.EMPTY; }
            @Override public void tick() { tracker().tick(); }
            @Override public void forceRefresh() { tracker().forceRefresh(); }
        };
    }
}
