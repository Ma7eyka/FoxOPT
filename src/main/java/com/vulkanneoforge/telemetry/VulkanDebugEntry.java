package com.vulkanneoforge.telemetry;

import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.vulkanneoforge.VnfSettings;
import com.vulkanneoforge.VulkanNeoForge;
import com.vulkanneoforge.cache.PipelineCacheManager;
import com.vulkanneoforge.device.DeviceExtras;
import com.vulkanneoforge.device.GpuRegistry;
import com.vulkanneoforge.upload.AsyncTerrainUploader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.debug.DebugScreenDisplayer;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaBudget;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

/**
 * F3 block: device and presentation, VRAM budget/usage from VMA (real OS numbers when
 * VK_EXT_memory_budget is on), residency mode, and per-frame command/upload/cache counters.
 * Lines are rebuilt at most every {@value #REFRESH_NANOS} ns; rates are averaged over the last
 * sampling window so the numbers are readable.
 */
public final class VulkanDebugEntry implements DebugScreenEntry {
    public static final Identifier ID = Identifier.fromNamespaceAndPath(VulkanNeoForge.MODID, "vulkan");
    private static final Identifier GROUP = Identifier.fromNamespaceAndPath(VulkanNeoForge.MODID, "vulkan");
    private static final long REFRESH_NANOS = 500_000_000L;

    private long lastRefresh;
    private long[] lastCounters = VkCounters.snapshot();
    private List<String> lines = List.of();

    @Override
    public void display(DebugScreenDisplayer displayer, @Nullable Level level, @Nullable LevelChunk clientChunk, @Nullable LevelChunk serverChunk) {
        if (!VnfSettings.F3_TELEMETRY) {
            return;
        }
        long now = System.nanoTime();
        if (now - this.lastRefresh >= REFRESH_NANOS) {
            long[] counters = VkCounters.snapshot();
            this.lines = this.build(counters);
            this.lastCounters = counters;
            this.lastRefresh = now;
        }
        displayer.addToGroup(GROUP, this.lines);
    }

    @Override
    public boolean isAllowed(boolean reducedDebugInfo) {
        return true;
    }

    private List<String> build(long[] counters) {
        List<String> out = new ArrayList<>();
        VulkanDevice device = DeviceExtras.device();
        if (com.vulkanneoforge.device.ActiveBackend.inactive()) {
            out.add(ChatFormatting.GOLD + "[FoxOPT] " + ChatFormatting.RED
                + net.minecraft.locale.Language.getInstance().getOrDefault("vulkanneoforge.inactive.opengl"));
            return out;
        }
        if (device == null) {
            out.add(ChatFormatting.GOLD + "[FoxOPT]" + ChatFormatting.RESET + " Vulkan device not created yet");
            return out;
        }
        GpuRegistry.GpuInfo gpu = GpuRegistry.selected();
        out.add(ChatFormatting.GOLD + "[FoxOPT]" + ChatFormatting.RESET
            + (gpu != null ? " " + gpu.name() + " [" + GpuRegistry.selectionNote() + "]" : ""));

        Minecraft mc = Minecraft.getInstance();
        String present = mc.windowSurface().currentConfiguration().map(GpuSurface.Configuration::presentMode).map(Enum::name).orElse("?");
        out.add("Present: " + present + " (setting " + VnfSettings.current().presentMode.name().toLowerCase(Locale.ROOT) + ")");

        this.addMemory(out, device.vma());

        // Per-frame rates over the last window.
        double frames = Math.max(1, delta(counters, VkCounters.FRAMES));
        out.add(String.format(Locale.ROOT, "Cmds/f: %.0f draws, %.0f binds (+%.0f skip), %.0f pushes, %.0f barriers (+%.0f elided)",
            delta(counters, VkCounters.DRAWS) / frames,
            delta(counters, VkCounters.PIPELINE_BINDS) / frames,
            delta(counters, VkCounters.PIPELINE_BINDS_SKIPPED) / frames,
            delta(counters, VkCounters.DESCRIPTOR_PUSHES) / frames,
            delta(counters, VkCounters.BARRIERS_EMITTED) / frames,
            delta(counters, VkCounters.BARRIERS_ELIDED) / frames));
        out.add(String.format(Locale.ROOT, "Uploads/f: %.1f copies, %.1f KiB; terrain %.1f µs render thread",
            delta(counters, VkCounters.UPLOAD_COPIES) / frames,
            delta(counters, VkCounters.UPLOAD_BYTES) / frames / 1024.0,
            delta(counters, VkCounters.TERRAIN_UPLOAD_NANOS) / frames / 1000.0));
        out.add(AsyncTerrainUploader.describe(delta(counters, VkCounters.TRANSFER_SUBMITS), delta(counters, VkCounters.TRANSFER_COPIES), frames));
        out.add(String.format(Locale.ROOT, "Caches: %d live VkPipelines, pipeline cache %s, SPIR-V %d hits / %d compiles",
            VkCounters.VK_PIPELINES_CREATED.get() - VkCounters.VK_PIPELINES_DESTROYED.get(),
            VnfSettings.PIPELINE_CACHE ? PipelineCacheManager.describe() : "off",
            VkCounters.SPIRV_CACHE_HITS.get(),
            VkCounters.SPIRV_COMPILES.get()));
        return out;
    }

    private void addMemory(List<String> out, long vma) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer pProps = stack.callocPointer(1);
            Vma.vmaGetMemoryProperties(vma, pProps);
            VkPhysicalDeviceMemoryProperties props = VkPhysicalDeviceMemoryProperties.create(pProps.get(0));
            VmaBudget.Buffer budgets = VmaBudget.calloc(VK12.VK_MAX_MEMORY_HEAPS, stack);
            Vma.vmaGetHeapBudgets(vma, budgets);
            long devUsage = 0, devBudget = 0, devAlloc = 0, hostUsage = 0, hostBudget = 0;
            int blocks = 0, allocs = 0;
            for (int i = 0; i < props.memoryHeapCount(); i++) {
                VmaBudget b = budgets.get(i);
                blocks += b.statistics().blockCount();
                allocs += b.statistics().allocationCount();
                if ((props.memoryHeaps(i).flags() & VK12.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) {
                    devUsage += b.usage();
                    devBudget += b.budget();
                    devAlloc += b.statistics().allocationBytes();
                } else {
                    hostUsage += b.usage();
                    hostBudget += b.budget();
                }
            }
            double pct = devBudget > 0 ? 100.0 * devUsage / devBudget : 0;
            ChatFormatting color = pct > 90 ? ChatFormatting.RED : pct > 75 ? ChatFormatting.GOLD : ChatFormatting.RESET;
            out.add(String.format(Locale.ROOT, "VRAM: %s%d / %d MiB (%.0f%%)%s, mod allocs %d MiB%s",
                color, devUsage >> 20, devBudget >> 20, pct, ChatFormatting.RESET, devAlloc >> 20,
                DeviceExtras.memoryBudget() ? "" : " (estimated: no VK_EXT_memory_budget)"));
            out.add(String.format(Locale.ROOT, "Host-visible: %d / %d MiB; VMA %d blocks, %d allocations",
                hostUsage >> 20, hostBudget >> 20, blocks, allocs));
        }
        String residency;
        if (!VnfSettings.AGGRESSIVE_VRAM_RESIDENCY) {
            residency = "standard";
        } else if (DeviceExtras.memoryPriority()) {
            residency = "aggressive (memory_priority" + (DeviceExtras.pageableMemory() ? " + pageable)" : ")");
        } else {
            residency = ChatFormatting.GOLD + "aggressive requested, unsupported" + ChatFormatting.RESET;
        }
        out.add("Residency: " + residency);
        out.add(com.vulkanneoforge.device.Residency.describeTier());
        out.add(com.vulkanneoforge.device.Residency.describeCategories());
    }

    private double delta(long[] now, VkCounters counter) {
        return now[counter.ordinal()] - this.lastCounters[counter.ordinal()];
    }
}
