package com.vulkanneoforge.device;

import com.vulkanneoforge.VnfSettings;
import com.vulkanneoforge.VulkanNeoForge;
import com.vulkanneoforge.config.VramTier;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;

/**
 * Residency policy for GPU allocations, applied when VK_EXT_memory_priority is enabled
 * (Aggressive VRAM Residency); allocation accounting runs always, for F3.
 *
 * <p>Every buffer and texture the backend creates is classified by usage and label. The
 * <em>resident pool</em> (sized by the VRAM tier) is the amount of memory that gets top
 * priority: render targets, chunk geometry, textures (atlases, fonts, lightmap, animated
 * frames) and other static GPU data, in that order of importance. Once the pool is full,
 * further allocations get a normal priority instead of failing: the driver keeps them in VRAM
 * while it fits and pages them out before pool memory when it doesn't. Host-visible streaming
 * memory (per-frame uniforms, particles, entity vertices, staging) has the lowest priority:
 * it is rewritten every frame and lives where the CPU writes it.
 *
 * <p>Memory priority belongs to a VkDeviceMemory block, which VMA shares between small
 * allocations; so pool allocations of at least {@link #DEDICATED_MIN_BYTES} get their own
 * memory, making their priority exact. Smaller ones inherit their block's priority (best effort).
 */
public final class Residency {
    private Residency() {
    }

    public enum Category {
        RENDER_TARGET("targets", 1.0f, true),
        TERRAIN("terrain", 1.0f, true),
        TEXTURE("textures", 0.9f, true),
        GEOMETRY("geometry", 0.75f, true),
        STREAMING("streaming", 0.25f, false);

        public final String label;
        final float priority;
        final boolean pooled;

        Category(String label, float priority, boolean pooled) {
            this.label = label;
            this.priority = priority;
            this.pooled = pooled;
        }
    }

    /** Priority for pool-eligible memory once the resident pool is full. */
    static final float PRIORITY_OVERFLOW = 0.5f;
    static final long DEDICATED_MIN_BYTES = 8L << 20;

    private record Entry(Category category, long bytes, boolean inPool) {
    }

    private static final Map<Long, Entry> ALLOCATIONS = new ConcurrentHashMap<>();
    private static final Map<Category, AtomicLong> BYTES = new EnumMap<>(Category.class);
    private static final AtomicLong POOL_USED = new AtomicLong();
    private static volatile VramTier activeTier = VramTier.MEDIUM;
    private static volatile long poolCap = VramTier.MEDIUM.poolBytes;
    private static volatile long deviceLocalBytes;
    private static volatile boolean resizableBar;

    static {
        for (Category c : Category.values()) {
            BYTES.put(c, new AtomicLong());
        }
    }

    // ------------------------------------------------------------------ setup

    /**
     * Picks the tier: the configured one, or for Auto the one matching the largest device-local
     * heap. The pool never exceeds 70% of that heap (so a manual High on a small card is clamped).
     */
    public static void configure(long largestDeviceLocalHeap, boolean rebar, int vendorId) {
        deviceLocalBytes = largestDeviceLocalHeap;
        resizableBar = rebar;
        VramTier configured = VnfSettings.VRAM_TIER;
        VramTier tier = configured == VramTier.AUTO ? VramTier.forHeap(largestDeviceLocalHeap) : configured;
        activeTier = tier;
        poolCap = Math.min(tier.poolBytes, (long) (largestDeviceLocalHeap * 0.7));
        VulkanNeoForge.LOGGER.info("VRAM tier {} ({}): device-local heap {} MiB, resident pool {} MiB, ReBAR/UMA {}, vendor {}",
            tier, configured == VramTier.AUTO ? "auto" : "manual", largestDeviceLocalHeap >> 20, poolCap >> 20, rebar,
            String.format(Locale.ROOT, "0x%04x", vendorId));
    }

    // ------------------------------------------------------------------ allocation hooks

    public static Category classifyBuffer(String name, boolean hostVisible) {
        if (hostVisible) {
            return Category.STREAMING;
        }
        return name.startsWith("UberBuffer") ? Category.TERRAIN : Category.GEOMETRY;
    }

    public static Category classifyTexture(int usage) {
        return (usage & 8 /* USAGE_RENDER_ATTACHMENT */) != 0 ? Category.RENDER_TARGET : Category.TEXTURE;
    }

    /** Sets priority (and dedicated memory for large pool allocations) before vmaCreate*. */
    public static void prepare(VmaAllocationCreateInfo info, Category category, long bytes) {
        if (!DeviceExtras.memoryPriority()) {
            return;
        }
        float priority = category.priority;
        if (category.pooled && POOL_USED.get() + bytes > poolCap && category != Category.RENDER_TARGET) {
            priority = PRIORITY_OVERFLOW;
        }
        info.priority(priority);
        if (category.pooled && priority >= Category.GEOMETRY.priority && bytes >= DEDICATED_MIN_BYTES) {
            info.flags(info.flags() | Vma.VMA_ALLOCATION_CREATE_DEDICATED_MEMORY_BIT);
        }
    }

    /** Records a successful allocation (handle = VmaAllocation). */
    public static void created(long allocation, Category category, long bytes) {
        if (allocation == 0L) {
            return;
        }
        boolean inPool = category.pooled && DeviceExtras.memoryPriority()
            && (category == Category.RENDER_TARGET || POOL_USED.get() + bytes <= poolCap);
        if (inPool) {
            POOL_USED.addAndGet(bytes);
        }
        BYTES.get(category).addAndGet(bytes);
        ALLOCATIONS.put(allocation, new Entry(category, bytes, inPool));
    }

    public static void destroyed(long allocation) {
        Entry entry = ALLOCATIONS.remove(allocation);
        if (entry != null) {
            BYTES.get(entry.category).addAndGet(-entry.bytes);
            if (entry.inPool) {
                POOL_USED.addAndGet(-entry.bytes);
            }
        }
    }

    // ------------------------------------------------------------------ telemetry

    public static long bytes(Category category) {
        return BYTES.get(category).get();
    }

    public static int trackedAllocations() {
        return ALLOCATIONS.size();
    }

    public static String describeTier() {
        String state = DeviceExtras.memoryPriority() ? String.format(Locale.ROOT, "pool %d / %d MiB", POOL_USED.get() >> 20, poolCap >> 20)
            : "priorities inactive";
        return String.format(Locale.ROOT, "VRAM tier: %s%s (heap %.1f GiB%s), %s",
            activeTier.displayName(), VnfSettings.VRAM_TIER == VramTier.AUTO ? " [auto]" : " [manual]",
            deviceLocalBytes / (double) (1L << 30), resizableBar ? ", ReBAR/UMA" : "", state);
    }

    public static String describeCategories() {
        StringBuilder sb = new StringBuilder("GPU data:");
        for (Category c : Category.values()) {
            sb.append(' ').append(c.label).append(' ').append(bytes(c) >> 20).append(" MiB");
            if (c.ordinal() < Category.values().length - 1) {
                sb.append(',');
            }
        }
        return sb.toString();
    }
}
