package com.vulkanneoforge;

import com.vulkanneoforge.config.VnfConfig;
import com.vulkanneoforge.config.VramTier;
import java.nio.file.Path;
import net.neoforged.fml.loading.FMLPaths;

/**
 * Effective feature switches. Values come from {@link VnfConfig} (the settings screen); a system
 * property ({@code -Dvulkanneoforge.<name>=true|false}, used by the benchmark A/B runs) overrides
 * the file.
 *
 * <p>Two kinds of switches:
 * <ul>
 *   <li>{@code final}: read once at startup because the state they control is created then
 *       (device extensions, buffer sharing mode, pipelines, the pipeline cache). Changing them in
 *       the screen takes effect after a restart.</li>
 *   <li>{@code volatile}: switchable live. The screen stores a pending value and
 *       {@link #applyLive()} publishes it at the end of a graphics submit, so a switch never
 *       happens in the middle of a frame (no half-batched barriers, no half-tracked pass state).</li>
 * </ul>
 */
public final class VnfSettings {
    private VnfSettings() {
    }

    private static final VnfConfig STARTUP = VnfConfig.load();
    private static volatile VnfConfig pending = STARTUP.copy();
    private static volatile boolean livePending;

    // ---- restart-only
    /** Persist VkPipelineCache to disk and pass it to every vkCreateGraphicsPipelines call. */
    public static final boolean PIPELINE_CACHE = flag("pipelineCache", STARTUP.pipelineCache);
    /** Create NeoForge's stencil pipeline variants on first use instead of for every pipeline. */
    public static final boolean LAZY_STENCIL_PIPELINES = flag("lazyStencilPipelines", STARTUP.lazyStencilPipelines);
    /** Phase 4: record terrain uploads on the dedicated transfer queue from a worker thread. */
    public static final boolean ASYNC_TERRAIN_UPLOADS = flag("asyncTerrainUploads", STARTUP.asyncTerrainUploads);
    /** Phase 6: memory priority / pageable device-local memory, top priority for long-lived GPU memory. */
    public static final boolean AGGRESSIVE_VRAM_RESIDENCY = flag("aggressiveVramResidency", STARTUP.aggressiveVramResidency);
    /** Resident pool size for Aggressive VRAM Residency. */
    public static final VramTier VRAM_TIER = tier(STARTUP.vramTier);
    /** "auto" or a GPU key; see {@link com.vulkanneoforge.device.GpuRegistry}. */
    public static final String GPU = System.getProperty("vulkanneoforge.gpu", STARTUP.gpu);
    /**
     * Strip OpLine/OpSource debug data from SPIR-V. Names (OpName) are kept because the
     * frontend reflects uniforms and vertex inputs by name. Off when validation is on, so
     * debuggers like RenderDoc still see source. Not exposed in the screen.
     */
    public static final boolean SPIRV_STRIP_DEBUG = flag("spirvStripDebug", !Boolean.getBoolean("vulkanneoforge.validation"));

    // ---- live
    /** Cache compiled SPIR-V on disk, keyed by source, includes, defines and compiler settings. */
    public static volatile boolean SPIRV_CACHE = flag("spirvCache", STARTUP.spirvCache);
    /** Compile SPIR-V with shaderc's performance optimisation level instead of -O0. */
    public static volatile boolean SPIRV_OPTIMIZE = flag("spirvOptimize", STARTUP.spirvOptimize);
    /** Phase 3: coalesce transfer barriers and skip redundant render-pass state. */
    public static volatile boolean BATCH_BARRIERS = flag("batchBarriers", STARTUP.batchBarriers);
    public static volatile boolean SKIP_REDUNDANT_STATE = flag("skipRedundantState", STARTUP.skipRedundantState);
    public static volatile boolean CACHE_TEXEL_VIEWS = flag("cacheTexelViews", STARTUP.cacheTexelViews);
    public static volatile boolean F3_TELEMETRY = STARTUP.f3Telemetry;

    public static Path cacheDir() {
        return FMLPaths.GAMEDIR.get().resolve("vulkanneoforge").resolve("cache");
    }

    /** The values the game started with (what restart-only switches are running with). */
    public static VnfConfig startup() {
        return STARTUP;
    }

    /** A copy of the latest saved settings, for the screen to edit. */
    public static VnfConfig editableCopy() {
        return pending.copy();
    }

    /** Called by the settings screen on Done: persist, and schedule live switches. */
    public static void commit(VnfConfig edited) {
        edited.save();
        pending = edited.copy();
        livePending = true;
    }

    /** True when a saved restart-only value differs from what the game is running with. */
    public static boolean restartRequired() {
        VnfConfig saved = pending;
        return saved.pipelineCache != STARTUP.pipelineCache
            || saved.lazyStencilPipelines != STARTUP.lazyStencilPipelines
            || saved.asyncTerrainUploads != STARTUP.asyncTerrainUploads
            || saved.aggressiveVramResidency != STARTUP.aggressiveVramResidency
            || saved.vramTier != STARTUP.vramTier
            || !saved.gpu.equals(STARTUP.gpu);
    }

    public static VnfConfig current() {
        return pending;
    }

    /**
     * Publish live switches. Called on the render thread at the end of the graphics submit,
     * after every deferred barrier of the frame has been flushed.
     */
    public static void applyLive() {
        if (!livePending) {
            return;
        }
        livePending = false;
        VnfConfig c = pending;
        SPIRV_CACHE = flag("spirvCache", c.spirvCache);
        SPIRV_OPTIMIZE = flag("spirvOptimize", c.spirvOptimize);
        BATCH_BARRIERS = flag("batchBarriers", c.batchBarriers);
        SKIP_REDUNDANT_STATE = flag("skipRedundantState", c.skipRedundantState);
        CACHE_TEXEL_VIEWS = flag("cacheTexelViews", c.cacheTexelViews);
        F3_TELEMETRY = c.f3Telemetry;
    }

    /** True when a system property pins this switch (the screen shows it as locked). */
    public static boolean overridden(String name) {
        return System.getProperty("vulkanneoforge." + name) != null;
    }

    private static VramTier tier(VramTier def) {
        String value = System.getProperty("vulkanneoforge.vramTier");
        if (value == null) {
            return def;
        }
        try {
            return VramTier.valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return def;
        }
    }

    private static boolean flag(String name, boolean def) {
        String value = System.getProperty("vulkanneoforge." + name);
        return value == null ? def : Boolean.parseBoolean(value);
    }
}
