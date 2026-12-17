package com.vulkanneoforge.mixin.pipeline;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanDebug;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import com.vulkanneoforge.VnfSettings;
import com.vulkanneoforge.cache.PipelineCacheManager;
import com.vulkanneoforge.pipeline.LazyVariantHolder;
import com.vulkanneoforge.pipeline.PipelineVariantFactory;
import com.vulkanneoforge.telemetry.VkCounters;
import it.unimi.dsi.fastutil.longs.LongList;
import java.nio.LongBuffer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Pipeline creation changes:
 * <ul>
 *   <li>Every vkCreateGraphicsPipelines call uses the persistent {@link PipelineCacheManager} cache.</li>
 *   <li>Variants are built on first use instead of all four up front. {@code compile} still builds
 *       the depth variant, and the no-depth variant only for pipelines without depth state (Mojang's
 *       own rule before NeoForge made it unconditional). The rest are created from the pipeline's
 *       existing shader modules and layout the first time a render pass binds them.</li>
 *   <li>The NeoForge leak of the stencil variants on destroy is fixed.</li>
 * </ul>
 */
@Mixin(VulkanRenderPipeline.class)
public abstract class VulkanRenderPipelineMixin implements LazyVariantHolder {
    /** Index of the vkCreateGraphicsPipelines call inside the current {@code compile}. */
    @Unique private static final ThreadLocal<int[]> vulkanneoforge$callIndex = new ThreadLocal<>();
    @Unique private static final ThreadLocal<BackendRenderPipeline.CreateInfo> vulkanneoforge$compiling = new ThreadLocal<>();

    @Shadow @Final private VulkanDevice device;
    @Shadow @Final private long withStencilPipeline;
    @Shadow @Final private long withDepthStencilPipeline;
    @Shadow @Final private long withDepthPipeline;
    @Shadow @Final private long withoutDepthPipeline;
    @Shadow @Final private long pipelineLayout;
    @Shadow @Final private LongList shaderModules;

    @Unique private BackendRenderPipeline.@Nullable CreateInfo vulkanneoforge$info;
    @Unique private PipelineVariantFactory.@Nullable Stages vulkanneoforge$stages;
    @Unique private long vulkanneoforge$withoutDepth;
    @Unique private long vulkanneoforge$withStencil;
    @Unique private long vulkanneoforge$withDepthStencil;

    @Override
    public void vulkanneoforge$enableLazyVariants(BackendRenderPipeline.CreateInfo info, PipelineVariantFactory.Stages stages) {
        this.vulkanneoforge$info = info;
        this.vulkanneoforge$stages = stages;
    }

    @WrapMethod(method = "compile")
    private static VulkanRenderPipeline vulkanneoforge$compile(
        VulkanDevice device, BackendRenderPipeline.CreateInfo info, Operation<VulkanRenderPipeline> original
    ) {
        // Capture stage data now: the SPIR-V buffers are freed after compile returns.
        PipelineVariantFactory.Stages stages = VnfSettings.LAZY_STENCIL_PIPELINES ? PipelineVariantFactory.Stages.capture(info) : null;
        vulkanneoforge$callIndex.set(new int[1]);
        vulkanneoforge$compiling.set(info);
        try {
            VulkanRenderPipeline pipeline = original.call(device, info);
            if (stages != null) {
                ((LazyVariantHolder) (Object) pipeline).vulkanneoforge$enableLazyVariants(info, stages);
            }
            return pipeline;
        } finally {
            vulkanneoforge$callIndex.remove();
            vulkanneoforge$compiling.remove();
        }
    }

    @WrapOperation(
        method = "compile",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VK12;vkCreateGraphicsPipelines(Lorg/lwjgl/vulkan/VkDevice;JLorg/lwjgl/vulkan/VkGraphicsPipelineCreateInfo$Buffer;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"
        ),
        require = 4
    )
    private static int vulkanneoforge$createPipeline(
        VkDevice vkDevice, long cache, VkGraphicsPipelineCreateInfo.Buffer infos, VkAllocationCallbacks alloc, LongBuffer out,
        Operation<Integer> original
    ) {
        int[] index = vulkanneoforge$callIndex.get();
        int call = index == null ? -1 : index[0]++;
        if (VnfSettings.LAZY_STENCIL_PIPELINES && call >= 0 && vulkanneoforge$isDeferred(call)) {
            out.put(out.position(), 0L); // built on first bind instead
            return VK12.VK_SUCCESS;
        }
        long start = System.nanoTime();
        int result = original.call(vkDevice, PipelineCacheManager.handle(), infos, alloc, out);
        VkCounters.PIPELINE_CREATE_NANOS.add(System.nanoTime() - start);
        VkCounters.VK_PIPELINES_CREATED.inc();
        PipelineCacheManager.onPipelineCreated();
        return result;
    }

    /** Call order in compile: 0 depth, 1 no-depth, 2 depth+stencil, 3 stencil-only. */
    @Unique
    private static boolean vulkanneoforge$isDeferred(int call) {
        if (call >= 2) {
            return true;
        }
        if (call == 1) {
            BackendRenderPipeline.CreateInfo info = vulkanneoforge$compiling.get();
            return info != null && info.depthStencilState() != null;
        }
        return false;
    }

    /** Vanilla names every pipeline right after creating it; skip the ones we deferred. */
    @WrapOperation(
        method = "compile",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanDebug;setObjectName(Lorg/lwjgl/vulkan/VkDevice;IJLjava/util/function/Supplier;)V"
        ),
        require = 0
    )
    private static void vulkanneoforge$skipNullNames(
        VulkanDebug debug, VkDevice vkDevice, int type, long handle, Supplier<String> label, Operation<Void> original
    ) {
        if (handle != 0L) {
            original.call(debug, vkDevice, type, handle, label);
        }
    }

    @Inject(method = "withoutDepthPipeline", at = @At("HEAD"), cancellable = true)
    private void vulkanneoforge$lazyWithoutDepth(CallbackInfoReturnable<Long> cir) {
        if (this.vulkanneoforge$info != null && this.withoutDepthPipeline == 0L) {
            cir.setReturnValue(this.vulkanneoforge$variant(0));
        }
    }

    @Inject(method = "withStencilPipeline", at = @At("HEAD"), cancellable = true)
    private void vulkanneoforge$lazyWithStencil(CallbackInfoReturnable<Long> cir) {
        if (this.vulkanneoforge$info != null) {
            cir.setReturnValue(this.vulkanneoforge$variant(1));
        }
    }

    @Inject(method = "withDepthStencilPipeline", at = @At("HEAD"), cancellable = true)
    private void vulkanneoforge$lazyWithDepthStencil(CallbackInfoReturnable<Long> cir) {
        if (this.vulkanneoforge$info != null) {
            cir.setReturnValue(this.vulkanneoforge$variant(2));
        }
    }

    @Unique
    private synchronized long vulkanneoforge$variant(int which) {
        long existing = switch (which) {
            case 0 -> this.vulkanneoforge$withoutDepth;
            case 1 -> this.vulkanneoforge$withStencil;
            default -> this.vulkanneoforge$withDepthStencil;
        };
        if (existing != 0L) {
            return existing;
        }
        int depthFormat = switch (which) {
            case 0, 1 -> VK12.VK_FORMAT_UNDEFINED;
            default -> VK12.VK_FORMAT_D32_SFLOAT_S8_UINT;
        };
        int stencilFormat = switch (which) {
            case 0 -> VK12.VK_FORMAT_UNDEFINED;
            case 1 -> VK12.VK_FORMAT_S8_UINT;
            default -> VK12.VK_FORMAT_D32_SFLOAT_S8_UINT;
        };
        long created = PipelineVariantFactory.create(
            this.device, this.vulkanneoforge$info, this.vulkanneoforge$stages, this.shaderModules, this.pipelineLayout, depthFormat, stencilFormat
        );
        switch (which) {
            case 0 -> this.vulkanneoforge$withoutDepth = created;
            case 1 -> this.vulkanneoforge$withStencil = created;
            default -> this.vulkanneoforge$withDepthStencil = created;
        }
        return created;
    }

    /**
     * Vanilla destroy frees only the depth and no-depth pipelines. Free the stencil variants
     * (NeoForge leaks them) and anything we created lazily.
     */
    @Inject(method = "destroy", at = @At("TAIL"))
    private void vulkanneoforge$destroyRemaining(CallbackInfo ci) {
        VkDevice vkDevice = this.device.vkDevice();
        if (this.withDepthPipeline != 0L) {
            VkCounters.VK_PIPELINES_DESTROYED.add(this.withoutDepthPipeline != 0L ? 2 : 1);
        }
        long[] extra = {
            this.withStencilPipeline, this.withDepthStencilPipeline,
            this.vulkanneoforge$withoutDepth, this.vulkanneoforge$withStencil, this.vulkanneoforge$withDepthStencil
        };
        for (long pipeline : extra) {
            if (pipeline != 0L) {
                VK12.vkDestroyPipeline(vkDevice, pipeline, null);
                VkCounters.VK_PIPELINES_DESTROYED.inc();
            }
        }
        this.vulkanneoforge$withoutDepth = 0L;
        this.vulkanneoforge$withStencil = 0L;
        this.vulkanneoforge$withDepthStencil = 0L;
        this.vulkanneoforge$info = null;
    }
}
