package com.vulkanneoforge.pipeline;

import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.vulkanneoforge.cache.PipelineCacheManager;
import com.vulkanneoforge.telemetry.VkCounters;
import it.unimi.dsi.fastutil.longs.LongList;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.List;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * Builds one graphics pipeline variant (a particular depth/stencil attachment format) for an
 * existing {@code VulkanRenderPipeline}, reusing its shader modules and pipeline layout.
 *
 * <p>This mirrors the create-info built by {@code VulkanRenderPipeline.compile} field for field;
 * only the attachment formats in {@link VkPipelineRenderingCreateInfoKHR} differ. Keep it in sync
 * with that method when updating Minecraft.
 */
public final class PipelineVariantFactory {
    private PipelineVariantFactory() {
    }

    /** Per-shader-stage data captured at compile time, before the SPIR-V buffers are freed. */
    public record Stages(int[] stageBits, String[] entryPoints) {
        public static Stages capture(BackendRenderPipeline.CreateInfo info) {
            int n = info.shaders().size();
            int[] bits = new int[n];
            String[] entries = new String[n];
            for (int i = 0; i < n; i++) {
                BackendRenderPipeline.CreateInfo.Shader shader = info.shaders().get(i);
                bits[i] = VulkanConst.toVk(shader.module().type());
                entries[i] = shader.entryPoint();
            }
            return new Stages(bits, entries);
        }
    }

    public static long create(
        VulkanDevice device, BackendRenderPipeline.CreateInfo info, Stages stages, LongList shaderModules, long layout,
        int depthFormat, int stencilFormat
    ) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineShaderStageCreateInfo.Buffer shaderStages = VkPipelineShaderStageCreateInfo.calloc(stages.stageBits().length, stack);
            for (int i = 0; i < stages.stageBits().length; i++) {
                shaderStages.get(i)
                    .sType$Default()
                    .stage(stages.stageBits()[i])
                    .module(shaderModules.getLong(i))
                    .pName(stack.UTF8(stages.entryPoints()[i]));
            }

            List<BackendRenderPipeline.CreateInfo.VertexBuffer> vertexBindings = info.vertexBuffers();
            VkVertexInputBindingDescription.Buffer bindingDescriptions = VkVertexInputBindingDescription.calloc(vertexBindings.size(), stack);
            VkVertexInputBindingDivisorDescriptionEXT.Buffer divisors = VkVertexInputBindingDivisorDescriptionEXT.calloc(vertexBindings.size(), stack);
            int divisorCount = 0;
            for (int i = 0; i < vertexBindings.size(); i++) {
                BackendRenderPipeline.CreateInfo.VertexBuffer binding = vertexBindings.get(i);
                bindingDescriptions.get(i)
                    .binding(binding.bufferSlot())
                    .stride(binding.stride())
                    .inputRate(binding.stepRate() > 0 ? VK12.VK_VERTEX_INPUT_RATE_INSTANCE : VK12.VK_VERTEX_INPUT_RATE_VERTEX);
                if (binding.stepRate() > 0) {
                    divisors.get(divisorCount++).binding(binding.bufferSlot()).divisor(binding.stepRate());
                }
            }
            divisors.limit(divisorCount);

            VkVertexInputAttributeDescription.Buffer attributes = VkVertexInputAttributeDescription.calloc(info.attribBindings().size(), stack);
            for (int i = 0; i < info.attribBindings().size(); i++) {
                BackendRenderPipeline.CreateInfo.AttribBinding attrib = info.attribBindings().get(i);
                attributes.get(i)
                    .location(attrib.location())
                    .binding(attrib.bufferSlot())
                    .offset(attrib.offset())
                    .format(VulkanConst.toVk(attrib.format()));
            }

            VkPipelineVertexInputStateCreateInfo vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack)
                .sType$Default()
                .pVertexAttributeDescriptions(attributes)
                .pVertexBindingDescriptions(bindingDescriptions);
            if (divisorCount > 0) {
                vertexInput.pNext(VkPipelineVertexInputDivisorStateCreateInfoEXT.calloc(stack).sType$Default().pVertexBindingDivisors(divisors));
            }

            VkPipelineInputAssemblyStateCreateInfo inputAssembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
                .sType$Default()
                .topology(VulkanConst.toVk(info.primitiveTopology()));
            VkPipelineRasterizationStateCreateInfo raster = VkPipelineRasterizationStateCreateInfo.calloc(stack)
                .sType$Default()
                .polygonMode(VulkanConst.toVk(info.polygonMode()))
                .cullMode(info.cull() ? VK12.VK_CULL_MODE_BACK_BIT : VK12.VK_CULL_MODE_NONE)
                .frontFace(VK12.VK_FRONT_FACE_CLOCKWISE)
                .lineWidth(1.0F);

            VkPipelineDepthStencilStateCreateInfo depthStencil = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default();
            DepthStencilState state = info.depthStencilState();
            if (state != null) {
                raster.depthBiasEnable(state.depthBiasConstant() != 0.0F || state.depthBiasScaleFactor() != 0.0F);
                raster.depthBiasConstantFactor(state.depthBiasConstant());
                raster.depthBiasSlopeFactor(state.depthBiasScaleFactor());
                depthStencil.depthTestEnable(true);
                depthStencil.depthWriteEnable(state.writeDepth());
                depthStencil.depthCompareOp(VulkanConst.toVk(state.depthTest()));
                var stencilTest = state.stencilTest();
                if (stencilTest != null) {
                    depthStencil.stencilTestEnable(true);
                    VkStencilOpState front = depthStencil.front();
                    front.failOp(VulkanConst.toVk(stencilTest.front().fail()));
                    front.passOp(VulkanConst.toVk(stencilTest.front().pass()));
                    front.depthFailOp(VulkanConst.toVk(stencilTest.front().depthFail()));
                    front.compareOp(VulkanConst.toVk(stencilTest.front().compare()));
                    front.compareMask(stencilTest.readMask());
                    front.writeMask(stencilTest.writeMask());
                    front.reference(stencilTest.referenceValue());
                    VkStencilOpState back = depthStencil.back();
                    back.failOp(VulkanConst.toVk(stencilTest.back().fail()));
                    back.passOp(VulkanConst.toVk(stencilTest.back().pass()));
                    back.depthFailOp(VulkanConst.toVk(stencilTest.back().depthFail()));
                    back.compareOp(VulkanConst.toVk(stencilTest.back().compare()));
                    back.compareMask(stencilTest.readMask());
                    back.writeMask(stencilTest.writeMask());
                    back.reference(stencilTest.referenceValue());
                }
            }

            List<ColorTargetState> targets = info.colorTargetStates();
            VkPipelineColorBlendAttachmentState.Buffer blend = VkPipelineColorBlendAttachmentState.calloc(targets.size(), stack);
            IntBuffer colorFormats = stack.mallocInt(targets.size());
            for (int i = 0; i < targets.size(); i++) {
                ColorTargetState target = targets.get(i);
                VkPipelineColorBlendAttachmentState attachment = blend.get(i);
                attachment.colorWriteMask(target != null ? VulkanConst.toVk(target) : 0);
                if (target != null && target.blendFunction().isPresent()) {
                    BlendFunction fn = target.blendFunction().get();
                    attachment.blendEnable(true)
                        .colorBlendOp(VulkanConst.toVk(fn.color().op()))
                        .alphaBlendOp(VulkanConst.toVk(fn.alpha().op()))
                        .dstAlphaBlendFactor(VulkanConst.toVk(fn.alpha().destFactor()))
                        .dstColorBlendFactor(VulkanConst.toVk(fn.color().destFactor()))
                        .srcAlphaBlendFactor(VulkanConst.toVk(fn.alpha().sourceFactor()))
                        .srcColorBlendFactor(VulkanConst.toVk(fn.color().sourceFactor()));
                }
                colorFormats.put(i, target != null ? VulkanConst.toVk(target.format()) : VK12.VK_FORMAT_UNDEFINED);
            }

            VkPipelineRenderingCreateInfoKHR rendering = VkPipelineRenderingCreateInfoKHR.calloc(stack)
                .sType$Default()
                .pColorAttachmentFormats(colorFormats)
                .depthAttachmentFormat(depthFormat)
                .stencilAttachmentFormat(stencilFormat);

            VkGraphicsPipelineCreateInfo.Buffer createInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack)
                .sType$Default()
                .pStages(shaderStages)
                .pVertexInputState(vertexInput)
                .pInputAssemblyState(inputAssembly)
                .pRasterizationState(raster)
                .pDepthStencilState(depthStencil)
                .pColorBlendState(VkPipelineColorBlendStateCreateInfo.calloc(stack).sType$Default().pAttachments(blend))
                .pViewportState(VkPipelineViewportStateCreateInfo.calloc(stack).sType$Default().scissorCount(1).viewportCount(1))
                .pMultisampleState(VkPipelineMultisampleStateCreateInfo.calloc(stack).sType$Default().rasterizationSamples(VK12.VK_SAMPLE_COUNT_1_BIT))
                .pDynamicState(VkPipelineDynamicStateCreateInfo.calloc(stack).sType$Default()
                    .pDynamicStates(stack.ints(VK12.VK_DYNAMIC_STATE_SCISSOR, VK12.VK_DYNAMIC_STATE_VIEWPORT)))
                .layout(layout)
                .pNext(rendering);

            LongBuffer out = stack.callocLong(1);
            long start = System.nanoTime();
            int result = VK12.vkCreateGraphicsPipelines(device.vkDevice(), PipelineCacheManager.handle(), createInfo, null, out);
            VkCounters.PIPELINE_CREATE_NANOS.add(System.nanoTime() - start);
            if (result != VK12.VK_SUCCESS) {
                throw new IllegalStateException("Can't create pipeline variant for " + info.name() + ": " + result);
            }
            VkCounters.VK_PIPELINES_CREATED.inc();
            PipelineCacheManager.onPipelineCreated();
            device.instance().debug().setObjectName(device.vkDevice(), VK12.VK_OBJECT_TYPE_PIPELINE, out.get(0), () -> "Pipeline " + info.name() + " (lazy variant)");
            return out.get(0);
        }
    }
}
