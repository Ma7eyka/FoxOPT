package com.vulkanneoforge.config;

import com.mojang.renderpearl.api.device.GpuSurface;
import java.util.Collection;
import org.jspecify.annotations.Nullable;

/** Present mode override. AUTO keeps vanilla's choice, which follows the VSync option. */
public enum PresentModeChoice {
    AUTO(null),
    IMMEDIATE(GpuSurface.PresentMode.IMMEDIATE),
    MAILBOX(GpuSurface.PresentMode.MAILBOX),
    FIFO(GpuSurface.PresentMode.FIFO),
    FIFO_RELAXED(GpuSurface.PresentMode.FIFO_RELAXED);

    private final GpuSurface.@Nullable PresentMode mode;

    PresentModeChoice(GpuSurface.@Nullable PresentMode mode) {
        this.mode = mode;
    }

    public GpuSurface.@Nullable PresentMode mode() {
        return this.mode;
    }

    public String translationKey() {
        return "vulkanneoforge.presentMode." + this.name().toLowerCase(java.util.Locale.ROOT);
    }

    /** The mode to use, or null to keep vanilla's choice (AUTO, or the surface lacks the mode). */
    public GpuSurface.@Nullable PresentMode resolve(Collection<GpuSurface.PresentMode> supported) {
        return this.mode != null && supported.contains(this.mode) ? this.mode : null;
    }
}
