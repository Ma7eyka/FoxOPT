package com.vulkanneoforge.mixin.buffer;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.vulkanneoforge.device.Residency;
import java.util.function.Supplier;
import com.vulkanneoforge.upload.BufferSharing;
import org.lwjgl.vulkan.VK12;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import java.nio.LongBuffer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(VulkanGpuBuffer.Direct.class)
public abstract class VulkanGpuBufferSharingMixin {
    @WrapOperation(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/util/vma/Vma;vmaCreateBuffer(JLorg/lwjgl/vulkan/VkBufferCreateInfo;Lorg/lwjgl/util/vma/VmaAllocationCreateInfo;Ljava/nio/LongBuffer;Lorg/lwjgl/PointerBuffer;Lorg/lwjgl/util/vma/VmaAllocationInfo;)I")
    )
    private static int vulkanneoforge$shared(
        long allocator, VkBufferCreateInfo info, VmaAllocationCreateInfo allocInfo, LongBuffer buffer, PointerBuffer allocation,
        VmaAllocationInfo allocationInfo, Operation<Integer> original, @Local(argsOnly = true) Supplier<String> name
    ) {
        // Host-visible buffers (uploads, readback, mapped UBOs, per-frame data) are streaming memory.
        boolean hostVisible = (allocInfo.requiredFlags() & VK12.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) != 0;
        Residency.Category category = Residency.classifyBuffer(name.get(), hostVisible);
        Residency.prepare(allocInfo, category, info.size());
        int result = BufferSharing.createShared(allocator, info, allocInfo, buffer, allocation, allocationInfo, original);
        if (result == VK12.VK_SUCCESS) {
            Residency.created(allocation.get(0), category, info.size());
        }
        return result;
    }
}
