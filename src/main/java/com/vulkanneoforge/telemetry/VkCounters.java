package com.vulkanneoforge.telemetry;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * Cheap, thread-safe counters for the Vulkan backend. They are monotonic: callers
 * take a {@link #snapshot()} before and after a period of interest and diff them.
 *
 * <p>Every optimisation in this mod reports here so the benchmark can show its effect.
 */
public enum VkCounters {
    // Synchronisation
    BARRIERS_EMITTED("Pipeline barriers recorded"),
    BARRIERS_ELIDED("Pipeline barriers skipped or merged"),

    // Render pass state
    PIPELINE_BINDS("vkCmdBindPipeline calls"),
    PIPELINE_BINDS_SKIPPED("Redundant pipeline binds skipped"),
    UNIFORM_SETS_SKIPPED("Unchanged uniforms not re-marked dirty"),
    DESCRIPTOR_PUSHES("vkCmdPushDescriptorSetKHR calls"),
    DESCRIPTOR_WRITES("Descriptor writes pushed"),
    VERTEX_BINDS_SKIPPED("Redundant vertex/index buffer binds skipped"),
    TEXEL_VIEWS_CREATED("Texel buffer views created"),
    TEXEL_VIEW_CACHE_HITS("Texel buffer view cache hits"),
    DRAWS("Draw calls (any kind)"),

    // Pipelines and shaders
    VK_PIPELINES_CREATED("VkPipeline objects created"),
    VK_PIPELINES_DESTROYED("VkPipeline objects destroyed"),
    PIPELINE_CREATE_NANOS("Time spent in vkCreateGraphicsPipelines (ns)"),
    SPIRV_COMPILES("GLSL to SPIR-V compiles"),
    SPIRV_COMPILE_NANOS("Time spent compiling GLSL (ns)"),
    SPIRV_CACHE_HITS("SPIR-V disk cache hits"),

    // Uploads
    UPLOAD_COPIES("Buffer copy/write commands"),
    UPLOAD_BYTES("Bytes copied by buffer copy/write commands"),
    TERRAIN_UPLOAD_NANOS("Render-thread time in terrain upload (ns)"),
    TRANSFER_SUBMITS("Submissions to the transfer queue"),
    TRANSFER_COPIES("Copies executed on the transfer queue"),
    TRANSFER_JOIN_NANOS("Render-thread time waiting for the transfer worker's submit (ns)"),
    TRANSFER_WAIT_NANOS("Render-thread time waiting for transfer completion before staging reuse (ns)"),
    FRAMES("Graphics submits");

    public final String description;
    private final LongAdder adder = new LongAdder();

    VkCounters(String description) {
        this.description = description;
    }

    public void inc() {
        this.adder.increment();
    }

    public void add(long n) {
        this.adder.add(n);
    }

    public long get() {
        return this.adder.sum();
    }

    public static long[] snapshot() {
        VkCounters[] values = values();
        long[] out = new long[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = values[i].get();
        }
        return out;
    }

    /** {@code after - before}, keyed by counter name, in declaration order. */
    public static Map<String, Long> diff(long[] before, long[] after) {
        Map<String, Long> out = new LinkedHashMap<>();
        VkCounters[] values = values();
        for (int i = 0; i < values.length; i++) {
            out.put(values[i].name(), after[i] - before[i]);
        }
        return out;
    }
}
