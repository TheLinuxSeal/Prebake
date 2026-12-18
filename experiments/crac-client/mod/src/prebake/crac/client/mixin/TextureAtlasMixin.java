package prebake.crac.client.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.DeviceLimits;
import com.mojang.renderpearl.api.device.GpuDevice;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import prebake.crac.client.EarlyReload;

/** Atlases created before the GPU device take their largest texture size from EarlyReload. */
@Mixin(TextureAtlas.class)
public class TextureAtlasMixin {
    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;getDevice()Lcom/mojang/renderpearl/api/device/GpuDevice;"))
    private GpuDevice prebake$device() {
        return RenderSystem.tryGetDevice();
    }

    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuDevice;getDeviceInfo()Lcom/mojang/renderpearl/api/device/DeviceInfo;"))
    private DeviceInfo prebake$info(GpuDevice device) {
        return device == null ? null : device.getDeviceInfo();
    }

    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/DeviceInfo;limits()Lcom/mojang/renderpearl/api/device/DeviceLimits;"))
    private DeviceLimits prebake$limits(DeviceInfo info) {
        return info == null ? null : info.limits();
    }

    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/DeviceLimits;maxTextureSizeForFormat(Lcom/mojang/renderpearl/api/GpuFormat;)I"))
    private int prebake$maxSize(DeviceLimits limits, GpuFormat format) {
        return limits == null ? EarlyReload.assumedMaxTextureSize() : limits.maxTextureSizeForFormat(format);
    }
}
