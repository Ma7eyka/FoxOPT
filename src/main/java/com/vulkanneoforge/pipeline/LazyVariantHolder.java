package com.vulkanneoforge.pipeline;

import com.mojang.renderpearl.backend.api.BackendRenderPipeline;

/** Duck interface implemented on {@code VulkanRenderPipeline} by the pipeline mixin. */
public interface LazyVariantHolder {
    void vulkanneoforge$enableLazyVariants(BackendRenderPipeline.CreateInfo info, PipelineVariantFactory.Stages stages);
}
