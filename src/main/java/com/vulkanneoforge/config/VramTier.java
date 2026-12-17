package com.vulkanneoforge.config;

/**
 * VRAM capacity tier. Sets the size of the resident pool: the memory that gets top residency
 * priority under Aggressive VRAM Residency. AUTO picks from the largest device-local heap.
 */
public enum VramTier {
    AUTO(0L),
    /** Up to ~4-5 GB cards and iGPU carve-outs. */
    LOW(640L << 20),
    /** 6-8 GB cards. */
    MEDIUM(2560L << 20),
    /** 12-16+ GB cards. */
    HIGH(5L << 30);

    public final long poolBytes;

    VramTier(long poolBytes) {
        this.poolBytes = poolBytes;
    }

    public static VramTier forHeap(long deviceLocalBytes) {
        long gib = deviceLocalBytes >> 30;
        if (deviceLocalBytes <= (5L << 30)) {
            return LOW;
        }
        return gib < 11 ? MEDIUM : HIGH;
    }

    public String translationKey() {
        return "vulkanneoforge.vramTier." + this.name().toLowerCase(java.util.Locale.ROOT);
    }

    public String displayName() {
        return switch (this) {
            case AUTO -> "Auto";
            case LOW -> "Low (4 GB)";
            case MEDIUM -> "Medium (8 GB)";
            case HIGH -> "High (12-16+ GB)";
        };
    }
}
