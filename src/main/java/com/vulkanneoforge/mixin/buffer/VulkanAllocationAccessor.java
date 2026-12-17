package com.vulkanneoforge.mixin.buffer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Reads the VkBuffer of the package-private transient allocation record. */
@Mixin(targets = "com.mojang.renderpearl.backend.vulkan.VulkanTransientMemory$VulkanAllocation")
public interface VulkanAllocationAccessor {
    @Accessor("vmaAllocation")
    long vulkanneoforge$vmaAllocation();

    @Accessor("vkBuffer")
    long vulkanneoforge$vkBuffer();
}
