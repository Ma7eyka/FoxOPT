package com.vulkanneoforge.upload;

import java.nio.LongBuffer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;

/** Shared by the buffer-creation mixins: make a buffer usable from both queue families. */
public final class BufferSharing {
    private BufferSharing() {
    }

    public static int createShared(
        long allocator, VkBufferCreateInfo info, VmaAllocationCreateInfo allocInfo, LongBuffer buffer, PointerBuffer allocation,
        VmaAllocationInfo allocationInfo, com.llamalad7.mixinextras.injector.wrapoperation.Operation<Integer> original
    ) {
        int[] families = AsyncTerrainUploader.sharingFamilies();
        if (families == null) {
            return original.call(allocator, info, allocInfo, buffer, allocation, allocationInfo);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            info.sharingMode(VK12.VK_SHARING_MODE_CONCURRENT).pQueueFamilyIndices(stack.ints(families));
            return original.call(allocator, info, allocInfo, buffer, allocation, allocationInfo);
        }
    }
}
