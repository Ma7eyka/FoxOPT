package com.vulkanneoforge.mixin.buffer;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.vulkanneoforge.device.Residency;
import com.vulkanneoforge.upload.BufferSharing;
import com.mojang.renderpearl.backend.vulkan.VulkanTransientMemory;
import java.nio.LongBuffer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Transient staging blocks are read by the transfer queue, so they must be shareable too. */
@Mixin(VulkanTransientMemory.class)
public abstract class VulkanTransientMemorySharingMixin {
    @WrapOperation(
        method = "allocateVulkanBlock",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/util/vma/Vma;vmaCreateBuffer(JLorg/lwjgl/vulkan/VkBufferCreateInfo;Lorg/lwjgl/util/vma/VmaAllocationCreateInfo;Ljava/nio/LongBuffer;Lorg/lwjgl/PointerBuffer;Lorg/lwjgl/util/vma/VmaAllocationInfo;)I")
    )
    private int vulkanneoforge$shared(
        long allocator, VkBufferCreateInfo info, VmaAllocationCreateInfo allocInfo, LongBuffer buffer, PointerBuffer allocation,
        VmaAllocationInfo allocationInfo, Operation<Integer> original
    ) {
        Residency.prepare(allocInfo, Residency.Category.STREAMING, info.size());
        int result = BufferSharing.createShared(allocator, info, allocInfo, buffer, allocation, allocationInfo, original);
        if (result == org.lwjgl.vulkan.VK12.VK_SUCCESS) {
            Residency.created(allocation.get(0), Residency.Category.STREAMING, info.size());
        }
        return result;
    }
}
