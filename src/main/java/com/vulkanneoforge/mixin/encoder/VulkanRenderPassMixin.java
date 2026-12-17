package com.vulkanneoforge.mixin.encoder;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import com.vulkanneoforge.VnfSettings;
import com.vulkanneoforge.sync.TexelViewCache;
import com.vulkanneoforge.telemetry.VkCounters;
import it.unimi.dsi.fastutil.objects.ReferenceList;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkBufferViewCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Render-pass state filtering:
 * <ul>
 *   <li>Re-binding the pipeline that is already bound is skipped. Vanilla rebinds and marks every
 *       descriptor dirty, forcing a full descriptor push before the next draw.</li>
 *   <li>Setting a uniform to the value it already has no longer marks descriptors dirty.</li>
 *   <li>Vertex/index buffer binds that repeat the current binding are skipped.</li>
 *   <li>Texel-buffer views come from {@link TexelViewCache} instead of being created per push.</li>
 * </ul>
 * Each render pass is a new object, so all tracked state starts empty per pass.
 */
@Mixin(VulkanRenderPass.class)
public abstract class VulkanRenderPassMixin {
    @Shadow protected @Nullable VulkanRenderPipeline pipeline;
    @Shadow @Final protected ReferenceList<@Nullable Object> uniforms;
    @Shadow @Final private VulkanCommandEncoder encoder;

    @Unique private final long[] vulkanneoforge$vertexBuffers = vulkanneoforge$empty(32);
    @Unique private long vulkanneoforge$indexBuffer;
    @Unique private int vulkanneoforge$indexType = -1;
    /** Set while pushDescriptors creates a view that the cache now owns. */
    @Unique private boolean vulkanneoforge$viewFromCache;

    @Unique
    private static long[] vulkanneoforge$empty(int n) {
        long[] a = new long[n];
        Arrays.fill(a, -1L);
        return a;
    }

    // ---------------------------------------------------------------- counters

    @WrapOperation(
        method = "setPipeline",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VK12;vkCmdBindPipeline(Lorg/lwjgl/vulkan/VkCommandBuffer;IJ)V"),
        require = 2
    )
    private void vulkanneoforge$countBind(VkCommandBuffer cb, int bindPoint, long pipeline, Operation<Void> original) {
        VkCounters.PIPELINE_BINDS.inc();
        original.call(cb, bindPoint, pipeline);
    }

    @WrapOperation(
        method = "pushDescriptors",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/KHRPushDescriptor;vkCmdPushDescriptorSetKHR(Lorg/lwjgl/vulkan/VkCommandBuffer;IJILorg/lwjgl/vulkan/VkWriteDescriptorSet$Buffer;)V"
        )
    )
    private void vulkanneoforge$countPush(
        VkCommandBuffer cb, int bindPoint, long layout, int set, VkWriteDescriptorSet.Buffer writes, Operation<Void> original
    ) {
        VkCounters.DESCRIPTOR_PUSHES.inc();
        VkCounters.DESCRIPTOR_WRITES.add(writes.remaining());
        original.call(cb, bindPoint, layout, set, writes);
    }

    @Inject(
        method = {"drawIndexed", "multiDrawIndexed(Ljava/nio/IntBuffer;III)V", "drawIndexedIndirect", "draw", "multiDraw(Ljava/nio/IntBuffer;III)V", "drawIndirect"},
        at = @At("HEAD"),
        require = 6
    )
    private void vulkanneoforge$countDraw(CallbackInfo ci) {
        VkCounters.DRAWS.inc();
    }

    // ---------------------------------------------------------------- redundant state

    @Inject(method = "setPipeline", at = @At("HEAD"), cancellable = true)
    private void vulkanneoforge$skipSamePipeline(BackendRenderPipeline pipeline, CallbackInfo ci) {
        // Keeping the current uniforms is correct: they were valid for this same pipeline, and the
        // frontend re-sets every uniform after setPipeline anyway (now filtered by value below).
        if (VnfSettings.SKIP_REDUNDANT_STATE && pipeline == this.pipeline) {
            VkCounters.PIPELINE_BINDS_SKIPPED.inc();
            ci.cancel();
        }
    }

    @Inject(method = "setUniform", at = @At("HEAD"), cancellable = true)
    private void vulkanneoforge$skipSameUniform(int index, @Nullable Object value, CallbackInfo ci) {
        if (VnfSettings.SKIP_REDUNDANT_STATE && index < this.uniforms.size() && value != null && Objects.equals(this.uniforms.get(index), value)) {
            VkCounters.UNIFORM_SETS_SKIPPED.inc();
            ci.cancel();
        }
    }

    @Inject(method = "setVertexBuffer", at = @At("HEAD"), cancellable = true)
    private void vulkanneoforge$skipSameVertexBuffer(int slot, @Nullable GpuBufferSlice slice, CallbackInfo ci) {
        if (!VnfSettings.SKIP_REDUNDANT_STATE || slice == null || slot < 0 || slot >= 16) {
            return;
        }
        long handle = ((VulkanGpuBuffer) slice.buffer()).vkBuffer();
        long offset = slice.offset();
        if (this.vulkanneoforge$vertexBuffers[slot * 2] == handle && this.vulkanneoforge$vertexBuffers[slot * 2 + 1] == offset) {
            VkCounters.VERTEX_BINDS_SKIPPED.inc();
            ci.cancel();
            return;
        }
        this.vulkanneoforge$vertexBuffers[slot * 2] = handle;
        this.vulkanneoforge$vertexBuffers[slot * 2 + 1] = offset;
    }

    @Inject(method = "setIndexBuffer", at = @At("HEAD"), cancellable = true)
    private void vulkanneoforge$skipSameIndexBuffer(GpuBuffer buffer, IndexType type, CallbackInfo ci) {
        if (!VnfSettings.SKIP_REDUNDANT_STATE) {
            return;
        }
        long handle = ((VulkanGpuBuffer) buffer).vkBuffer();
        if (handle == this.vulkanneoforge$indexBuffer && type.ordinal() == this.vulkanneoforge$indexType) {
            VkCounters.VERTEX_BINDS_SKIPPED.inc();
            ci.cancel();
            return;
        }
        this.vulkanneoforge$indexBuffer = handle;
        this.vulkanneoforge$indexType = type.ordinal();
    }

    // ---------------------------------------------------------------- texel view cache

    @WrapOperation(
        method = "pushDescriptors",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VK12;vkCreateBufferView(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkBufferViewCreateInfo;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"
        )
    )
    private int vulkanneoforge$cachedView(
        VkDevice device, VkBufferViewCreateInfo info, @Nullable VkAllocationCallbacks alloc, LongBuffer out, Operation<Integer> original
    ) {
        this.vulkanneoforge$viewFromCache = false;
        if (!VnfSettings.CACHE_TEXEL_VIEWS) {
            VkCounters.TEXEL_VIEWS_CREATED.inc();
            return original.call(device, info, alloc, out);
        }
        long cached = TexelViewCache.get(info.buffer(), info.offset(), info.range(), info.format());
        if (cached == 0L) {
            int result = original.call(device, info, alloc, out);
            if (result != VK12.VK_SUCCESS) {
                return result;
            }
            VkCounters.TEXEL_VIEWS_CREATED.inc();
            cached = out.get(out.position());
            TexelViewCache.put(info.buffer(), info.offset(), info.range(), info.format(), cached);
        } else {
            out.put(out.position(), cached);
        }
        this.vulkanneoforge$viewFromCache = true;
        return VK12.VK_SUCCESS;
    }

    /** Vanilla queues every view it creates for destruction; cached views are owned by the cache. */
    @WrapOperation(
        method = "pushDescriptors",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;queueForDestroy(Lcom/mojang/renderpearl/backend/vulkan/Destroyable;)V")
    )
    private void vulkanneoforge$keepCachedView(VulkanCommandEncoder encoder, Destroyable destroyable, Operation<Void> original) {
        if (this.vulkanneoforge$viewFromCache) {
            this.vulkanneoforge$viewFromCache = false;
            return;
        }
        original.call(encoder, destroyable);
    }
}
