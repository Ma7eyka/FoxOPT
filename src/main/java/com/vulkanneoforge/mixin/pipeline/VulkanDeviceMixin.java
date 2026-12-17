package com.vulkanneoforge.mixin.pipeline;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.vulkanneoforge.cache.PipelineCacheManager;
import com.vulkanneoforge.device.DeviceExtras;
import com.vulkanneoforge.upload.AsyncTerrainUploader;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VulkanDevice.class)
public abstract class VulkanDeviceMixin {
    @Shadow @Final private VkDevice vkDevice;

    /** Queues exist but no buffer does yet: decide buffer sharing before the encoder allocates any. */
    @Inject(method = "<init>", at = @At(value = "NEW", target = "com/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder"))
    private void vulkanneoforge$configureQueues(CallbackInfo ci) {
        AsyncTerrainUploader.configureQueues((VulkanDevice) (Object) this);
    }

    /** The pipeline cache must exist before the first pipeline compiles. */
    @Inject(method = "<init>", at = @At("TAIL"))
    private void vulkanneoforge$createPipelineCache(CallbackInfo ci) {
        PipelineCacheManager.init(this.vkDevice);
        AsyncTerrainUploader.init((VulkanDevice) (Object) this);
        DeviceExtras.setDevice((VulkanDevice) (Object) this);
    }

    /** Save and destroy the cache while the device is still alive. */
    @Inject(method = "close", at = @At("HEAD"))
    private void vulkanneoforge$savePipelineCache(CallbackInfo ci) {
        DeviceExtras.setDevice(null);
        PipelineCacheManager.shutdown();
    }
}
