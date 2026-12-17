package com.vulkanneoforge.mixin.encoder;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanTransientMemory;
import com.vulkanneoforge.VnfSettings;
import com.vulkanneoforge.sync.TexelViewCache;
import com.vulkanneoforge.sync.TransferHazardTracker;
import com.vulkanneoforge.telemetry.VkCounters;
import com.vulkanneoforge.upload.AsyncTerrainUploader;
import java.nio.ByteBuffer;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Barrier batching for transfers (see {@link TransferHazardTracker}) plus upload counters.
 *
 * <p>Each tracked transfer method first checks its reads and writes against the pending
 * transfers and flushes the deferred barrier on a hazard; the barrier vanilla records at the end
 * of the method is then deferred. Render passes, clears and ending the command buffer flush.
 */
@Mixin(VulkanCommandEncoder.class)
public abstract class VulkanCommandEncoderMixin {
    @Shadow @Final private VulkanDevice device;
    @Shadow private @Nullable VkCommandBuffer currentCommandBuffer;
    @Shadow @Final private VulkanTransientMemory transientMemory;

    @Shadow
    private VkCommandBuffer commandBuffer() {
        throw new AssertionError();
    }

    @Unique private final TransferHazardTracker vulkanneoforge$hazards = new TransferHazardTracker();

    @Inject(method = "memoryBarrier(Lorg/lwjgl/vulkan/VkCommandBuffer;Lorg/lwjgl/system/MemoryStack;)V", at = @At("HEAD"))
    private static void vulkanneoforge$countBarrier(VkCommandBuffer commandBuffer, MemoryStack stack, CallbackInfo ci) {
        VkCounters.BARRIERS_EMITTED.inc();
    }

    // ---------------------------------------------------------------- flushing

    @Unique
    private void vulkanneoforge$flush() {
        if (this.vulkanneoforge$hazards.hasPending()) {
            VkCommandBuffer cb = this.currentCommandBuffer;
            if (cb != null) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    VulkanCommandEncoder.memoryBarrier(cb, stack);
                }
            }
        }
        this.vulkanneoforge$hazards.clear();
    }

    @Inject(
        method = {
            "endCommandBuffer", "clearColorTexture",
            "clearColorAndDepthTextures(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/renderpearl/api/textures/GpuTexture;D)V",
            "clearDepthTexture", "clearStencilTexture"
        },
        at = @At("HEAD"),
        require = 5
    )
    private void vulkanneoforge$flushBeforeNonTransfer(CallbackInfo ci) {
        this.vulkanneoforge$flush();
    }

    @Inject(method = "createRenderPass", at = @At("HEAD"))
    private void vulkanneoforge$flushBeforeRenderPass(RenderPassDescriptor descriptor, CallbackInfoReturnable<RenderPassBackend> cir) {
        this.vulkanneoforge$flush();
    }

    /** Replaces vanilla's per-transfer barrier with a deferred one. */
    @WrapOperation(
        method = {
            "writeToBuffer", "copyToBuffer", "writeToTexture", "copyBufferToTexture",
            "copyTextureToBuffer(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lcom/mojang/renderpearl/api/buffers/GpuBuffer;JLjava/lang/Runnable;IIIII)V",
            "copyTextureToTexture"
        },
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V"),
        require = 6
    )
    private void vulkanneoforge$deferTransferBarrier(VulkanCommandEncoder self, MemoryStack stack, Operation<Void> original) {
        if (!VnfSettings.BATCH_BARRIERS) {
            original.call(self, stack);
            return;
        }
        this.vulkanneoforge$hazards.markPending();
        VkCounters.BARRIERS_ELIDED.inc();
        if (this.vulkanneoforge$hazards.isFull()) {
            this.vulkanneoforge$flush();
        }
    }

    // ---------------------------------------------------------------- hazard registration

    @Unique
    private void vulkanneoforge$readBuffer(long handle, long start, long end) {
        if (this.vulkanneoforge$hazards.conflictsBufferRead(handle, start, end)) {
            this.vulkanneoforge$flush();
        }
        this.vulkanneoforge$hazards.addBufferRead(handle, start, end);
    }

    @Unique
    private void vulkanneoforge$writeBuffer(long handle, long start, long end) {
        if (this.vulkanneoforge$hazards.conflictsBufferWrite(handle, start, end)) {
            this.vulkanneoforge$flush();
        }
        this.vulkanneoforge$hazards.addBufferWrite(handle, start, end);
    }

    @Unique
    private void vulkanneoforge$readImage(GpuTexture texture) {
        long image = ((VulkanGpuTexture) texture).vkImage();
        if (this.vulkanneoforge$hazards.conflictsImageRead(image)) {
            this.vulkanneoforge$flush();
        }
        this.vulkanneoforge$hazards.addImageRead(image);
    }

    @Unique
    private void vulkanneoforge$writeImage(GpuTexture texture) {
        long image = ((VulkanGpuTexture) texture).vkImage();
        if (this.vulkanneoforge$hazards.conflictsImageWrite(image)) {
            this.vulkanneoforge$flush();
        }
        this.vulkanneoforge$hazards.addImageWrite(image);
    }

    @Unique
    private static long vulkanneoforge$handle(GpuBufferSlice slice) {
        return ((VulkanGpuBuffer) slice.buffer()).vkBuffer();
    }

    @Inject(method = "writeToBuffer", at = @At("HEAD"), cancellable = true)
    private void vulkanneoforge$onWrite(GpuBufferSlice destination, ByteBuffer data, CallbackInfo ci) {
        VkCounters.UPLOAD_COPIES.inc();
        VkCounters.UPLOAD_BYTES.add(data.remaining());
        AsyncTerrainUploader async = AsyncTerrainUploader.active();
        if (async != null) {
            // Same staging copy vanilla makes; the GPU copy goes to the transfer queue instead.
            GpuBufferSlice staging = this.transientMemory.uploadStaging(data, 1L, 16);
            async.add(new AsyncTerrainUploader.Copy(
                vulkanneoforge$handle(staging), staging.offset(), vulkanneoforge$handle(destination), destination.offset(), data.remaining()
            ));
            ci.cancel();
            return;
        }
        if (VnfSettings.BATCH_BARRIERS) {
            // The source is fresh transient staging memory, so only the destination can conflict.
            long start = destination.offset();
            this.vulkanneoforge$writeBuffer(vulkanneoforge$handle(destination), start, TransferHazardTracker.end(start, data.remaining()));
        }
    }

    @Inject(method = "copyToBuffer", at = @At("HEAD"), cancellable = true)
    private void vulkanneoforge$onCopy(GpuBufferSlice source, GpuBufferSlice target, CallbackInfo ci) {
        VkCounters.UPLOAD_COPIES.inc();
        VkCounters.UPLOAD_BYTES.add(source.length());
        AsyncTerrainUploader async = AsyncTerrainUploader.active();
        if (async != null) {
            async.add(new AsyncTerrainUploader.Copy(
                vulkanneoforge$handle(source), source.offset(), vulkanneoforge$handle(target), target.offset(), source.length()
            ));
            ci.cancel();
            return;
        }
        if (VnfSettings.BATCH_BARRIERS) {
            this.vulkanneoforge$readBuffer(vulkanneoforge$handle(source), source.offset(), TransferHazardTracker.end(source.offset(), source.length()));
            this.vulkanneoforge$writeBuffer(vulkanneoforge$handle(target), target.offset(), TransferHazardTracker.end(target.offset(), source.length()));
        }
    }

    @Inject(method = "writeToTexture", at = @At("HEAD"))
    private void vulkanneoforge$onWriteTexture(GpuTexture destination, ByteBuffer source, int mip, int layer, int x, int y, int w, int h, CallbackInfo ci) {
        if (VnfSettings.BATCH_BARRIERS) {
            this.vulkanneoforge$writeImage(destination);
        }
    }

    @Inject(method = "copyBufferToTexture", at = @At("HEAD"))
    private void vulkanneoforge$onCopyBufferToTexture(
        GpuBufferSlice source, int sx, int sy, int sw, int sh, GpuTexture destination, int dx, int dy, int cw, int ch, int mip, int layer,
        CallbackInfo ci
    ) {
        if (VnfSettings.BATCH_BARRIERS) {
            // Row pitch and skip make the exact byte range awkward; the slice bounds it.
            this.vulkanneoforge$readBuffer(vulkanneoforge$handle(source), source.offset(), TransferHazardTracker.end(source.offset(), source.length()));
            this.vulkanneoforge$writeImage(destination);
        }
    }

    @Inject(
        method = "copyTextureToBuffer(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lcom/mojang/renderpearl/api/buffers/GpuBuffer;JLjava/lang/Runnable;IIIII)V",
        at = @At("HEAD")
    )
    private void vulkanneoforge$onCopyTextureToBuffer(
        GpuTexture source, GpuBuffer destination, long offset, Runnable callback, int mip, int x, int y, int w, int h, CallbackInfo ci
    ) {
        if (VnfSettings.BATCH_BARRIERS) {
            this.vulkanneoforge$readImage(source);
            this.vulkanneoforge$writeBuffer(((VulkanGpuBuffer) destination).vkBuffer(), offset, TransferHazardTracker.WHOLE);
        }
    }

    @Inject(method = "copyTextureToTexture", at = @At("HEAD"))
    private void vulkanneoforge$onCopyTextureToTexture(
        GpuTexture source, GpuTexture destination, int mip, int dx, int dy, int sx, int sy, int w, int h, CallbackInfo ci
    ) {
        if (VnfSettings.BATCH_BARRIERS) {
            this.vulkanneoforge$readImage(source);
            this.vulkanneoforge$writeImage(destination);
        }
    }

    // ---------------------------------------------------------------- texel view cache housekeeping

    @Inject(method = "submit", at = @At("HEAD"))
    private void vulkanneoforge$joinTransferSubmit(CallbackInfo ci) {
        AsyncTerrainUploader.beforeGraphicsSubmit();
    }

    @Inject(
        method = "submit",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanTransientMemory;beginSubmit()V")
    )
    private void vulkanneoforge$beforeStagingRecycle(CallbackInfo ci) {
        AsyncTerrainUploader.beforeTransientRecycle();
    }

    @Inject(method = "submit", at = @At("TAIL"))
    private void vulkanneoforge$submitTransfers(CallbackInfo ci) {
        VkCounters.FRAMES.inc();
        // Frame boundary: every deferred barrier was flushed by endCommandBuffer.
        VnfSettings.applyLive();
        if (AsyncTerrainUploader.afterGraphicsSubmit((VulkanCommandEncoder) (Object) this)) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VulkanCommandEncoder.memoryBarrier(this.commandBuffer(), stack);
            }
        }
    }

    /** The graphics queue is idle here, so pending transfer batches can drain before teardown. */
    @Inject(
        method = "destroy",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanQueue;waitIdle()V", shift = At.Shift.AFTER)
    )
    private void vulkanneoforge$stopUploader(CallbackInfo ci) {
        AsyncTerrainUploader.shutdown();
    }

    @Inject(method = "submit", at = @At("TAIL"))
    private void vulkanneoforge$afterSubmit(CallbackInfo ci) {
        TexelViewCache.onSubmit((VulkanCommandEncoder) (Object) this, this.device.vkDevice());
    }

    /** Runs after vanilla waited for the GPU to go idle and drained the destroy queue. */
    @Inject(method = "destroy", at = @At("TAIL"))
    private void vulkanneoforge$destroyViews(CallbackInfo ci) {
        TexelViewCache.destroyAll(this.device.vkDevice());
    }
}
