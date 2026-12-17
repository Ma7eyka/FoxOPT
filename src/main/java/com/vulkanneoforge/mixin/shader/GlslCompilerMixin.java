package com.vulkanneoforge.mixin.shader;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.frontend.shaders.GlslCompiler;
import com.mojang.renderpearl.frontend.shaders.SPIRVModule;
import com.vulkanneoforge.VnfSettings;
import com.vulkanneoforge.shader.SpirvCache;
import com.vulkanneoforge.shader.SpirvStripper;
import com.vulkanneoforge.telemetry.VkCounters;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.ShaderDefines;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * SPIR-V compile changes: a disk cache in front of shaderc, shaderc's performance optimisation
 * level instead of -O0, and stripping of source/line debug data (names are kept, see
 * {@link SpirvStripper}).
 */
@Mixin(GlslCompiler.class)
public abstract class GlslCompilerMixin {
    @Shadow @Final private boolean isZeroToOne;
    @Shadow @Final private boolean shaderDrawParameters;

    @WrapMethod(method = "compileToSpv")
    private SpvModule vulkanneoforge$cachedCompile(
        String name, String source, ShaderType type, ShaderDefines defines, ShaderSource shaderSource, Operation<SpvModule> original
    ) {
        String key = null;
        if (VnfSettings.SPIRV_CACHE) {
            key = SpirvCache.key(name, source, type.name(), defines.values(), List.copyOf(defines.flags()), this.vulkanneoforge$switches());
            ByteBuffer cached = SpirvCache.load(key, shaderSource);
            if (cached != null) {
                VkCounters.SPIRV_CACHE_HITS.inc();
                return vulkanneoforge$module(cached, type);
            }
        }

        SpirvCache.beginRecording();
        SpvModule compiled;
        long start = System.nanoTime();
        try {
            compiled = original.call(name, source, type, defines, shaderSource);
        } finally {
            VkCounters.SPIRV_COMPILE_NANOS.add(System.nanoTime() - start);
            VkCounters.SPIRV_COMPILES.inc();
        }
        Map<String, byte[]> includes = SpirvCache.endRecording();

        if (VnfSettings.SPIRV_STRIP_DEBUG) {
            ByteBuffer stripped = SpirvStripper.strip(compiled.spv());
            if (stripped != null) {
                compiled.close();
                compiled = vulkanneoforge$module(stripped, type);
            }
        }
        if (key != null) {
            // Store before the frontend patches descriptor bindings into the module.
            SpirvCache.store(key, includes, compiled.spv());
        }
        return compiled;
    }

    /** Record every include shaderc resolves, so cache entries can be validated against them. */
    @WrapMethod(method = "processInclude")
    private ShaderSource.CachedIncludeSource vulkanneoforge$recordInclude(
        ShaderSource shaderSource, String requested, Operation<ShaderSource.CachedIncludeSource> original
    ) {
        ShaderSource.CachedIncludeSource result = original.call(shaderSource, requested);
        SpirvCache.recordInclude(requested, result);
        return result;
    }

    @WrapOperation(
        method = "createBaseShaderOptions",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/util/shaderc/Shaderc;shaderc_compile_options_set_optimization_level(JI)V")
    )
    private void vulkanneoforge$optimize(long options, int level, Operation<Void> original) {
        original.call(options, VnfSettings.SPIRV_OPTIMIZE ? Shaderc.shaderc_optimization_level_performance : level);
    }

    /** Everything about the compiler that changes its output for the same source. */
    @Unique
    private String vulkanneoforge$switches() {
        boolean explicitDepth = RenderSystem.getDevice().getDeviceInfo().hintsAndWorkarounds().isExplicitDepthRequired();
        return "z01=" + this.isZeroToOne + ",drawParams=" + this.shaderDrawParameters + ",explicitDepth=" + explicitDepth;
    }

    /** SPIRVModule owns native memory it frees on close, so copy into a fresh native buffer. */
    @Unique
    private static SpvModule vulkanneoforge$module(ByteBuffer words, ShaderType type) {
        ByteBuffer copy = MemoryUtil.memCalloc(words.remaining());
        copy.put(words.duplicate()).flip();
        return new SPIRVModule(copy, type);
    }
}
