package com.vulkanneoforge.mixin.buffer;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanTransientMemory;
import com.vulkanneoforge.sync.TexelViewCache;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Transient blocks are VkBuffers too; evict cached texel views of a block before it is freed. */
@Mixin(VulkanTransientMemory.class)
public abstract class VulkanTransientMemoryMixin {
    @Shadow @Final private VulkanDevice device;
    @Shadow @Final private VulkanCommandEncoder encoder;

    @Inject(method = "freeVulkanBlock", at = @At("HEAD"))
    private void vulkanneoforge$evictViews(@Coerce Object allocation, CallbackInfo ci) {
        TexelViewCache.evictBuffer(this.encoder, this.device.vkDevice(), ((VulkanAllocationAccessor) allocation).vulkanneoforge$vkBuffer());
        com.vulkanneoforge.device.Residency.destroyed(((VulkanAllocationAccessor) allocation).vulkanneoforge$vmaAllocation());
    }
}
