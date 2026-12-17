package com.vulkanneoforge.mixin.device;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.vulkanneoforge.device.Residency;
import java.nio.LongBuffer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Textures: atlases (block/item, including resource-pack HD atlases and their mipmaps), fonts
 * and animated-texture frames, plus render targets (including the lightmap). Classified, prioritised and tracked;
 * resource reloads close the old textures, which removes them from the accounting.
 */
@Mixin(VulkanGpuTexture.class)
public abstract class VulkanGpuTextureMixin {
    @Shadow @Final private long vmaAllocation;

    @WrapOperation(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/util/vma/Vma;vmaCreateImage(JLorg/lwjgl/vulkan/VkImageCreateInfo;Lorg/lwjgl/util/vma/VmaAllocationCreateInfo;Ljava/nio/LongBuffer;Lorg/lwjgl/PointerBuffer;Lorg/lwjgl/util/vma/VmaAllocationInfo;)I")
    )
    private int vulkanneoforge$residency(
        long allocator, VkImageCreateInfo info, VmaAllocationCreateInfo allocInfo, LongBuffer image, PointerBuffer allocation,
        VmaAllocationInfo allocationInfo, Operation<Integer> original, @Local(argsOnly = true, ordinal = 0) int usage
    ) {
        Residency.Category category = Residency.classifyTexture(usage);
        long estimate = (long) info.extent().width() * info.extent().height() * Math.max(1, info.arrayLayers()) * 4L;
        if (info.mipLevels() > 1) {
            estimate = estimate * 4 / 3;
        }
        Residency.prepare(allocInfo, category, estimate);
        int result = original.call(allocator, info, allocInfo, image, allocation, allocationInfo);
        if (result == VK12.VK_SUCCESS) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VmaAllocationInfo actual = VmaAllocationInfo.calloc(stack);
                Vma.vmaGetAllocationInfo(allocator, allocation.get(0), actual);
                Residency.created(allocation.get(0), category, actual.size());
            }
        }
        return result;
    }

    @Inject(method = "destroy", at = @At("HEAD"))
    private void vulkanneoforge$destroyed(CallbackInfo ci) {
        Residency.destroyed(this.vmaAllocation);
    }
}
