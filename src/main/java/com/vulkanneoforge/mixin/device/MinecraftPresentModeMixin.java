package com.vulkanneoforge.mixin.device;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.vulkanneoforge.VnfSettings;
import java.util.Collection;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Present mode override; AUTO (or an unsupported pick) keeps vanilla's VSync-based choice. */
@Mixin(Minecraft.class)
public abstract class MinecraftPresentModeMixin {
    @WrapOperation(
        method = "renderFrame",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuSurface$PresentMode;getSupportedVsyncMode(Ljava/util/Collection;Z)Lcom/mojang/renderpearl/api/device/GpuSurface$PresentMode;")
    )
    private GpuSurface.PresentMode vulkanneoforge$presentMode(
        Collection<GpuSurface.PresentMode> supported, boolean vsync, Operation<GpuSurface.PresentMode> original
    ) {
        GpuSurface.PresentMode chosen = VnfSettings.current().presentMode.resolve(supported);
        return chosen != null ? chosen : original.call(supported, vsync);
    }
}
