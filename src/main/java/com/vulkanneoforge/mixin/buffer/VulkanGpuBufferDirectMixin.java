package com.vulkanneoforge.mixin.buffer;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.vulkanneoforge.sync.TexelViewCache;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Drop cached texel views before VMA can recycle this buffer's handle. */
@Mixin(VulkanGpuBuffer.Direct.class)
public abstract class VulkanGpuBufferDirectMixin {
    @Shadow @Final protected VulkanDevice device;
    @Shadow @Final private long vmaAllocation;

    @Inject(method = "destroy", at = @At("HEAD"))
    private void vulkanneoforge$evictViews(CallbackInfo ci) {
        com.vulkanneoforge.device.Residency.destroyed(this.vmaAllocation);
        TexelViewCache.evictBuffer(this.device.createCommandEncoder(), this.device.vkDevice(), ((VulkanGpuBuffer) (Object) this).vkBuffer());
    }
}
