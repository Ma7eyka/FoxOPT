package com.vulkanneoforge.device;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

/**
 * Which graphics backend Minecraft actually started with. 26.3 can render with OpenGL or
 * Vulkan (Video Settings > Graphics API; "Default" tries OpenGL first), and FoxOPT only
 * optimizes the Vulkan backend. The backend is fixed for the session, so the answer does not
 * change once the device exists.
 */
public final class ActiveBackend {
    private ActiveBackend() {
    }

    /** "Vulkan", "OpenGL", or null before the device is created. */
    public static @Nullable String name() {
        GpuDevice device = RenderSystem.tryGetDevice();
        return device == null ? null : device.getDeviceInfo().backendName();
    }

    /** True once the game is known to render with something other than Vulkan. */
    public static boolean inactive() {
        String name = name();
        return name != null && !"Vulkan".equals(name);
    }

    /** The red one-line banner, for F3 and other wide places. */
    public static Component warning() {
        return Component.translatable("vulkanneoforge.inactive.opengl").withStyle(ChatFormatting.RED);
    }

    /** First half of the banner ("Inactive: game is running on OpenGL"), for narrow layouts. */
    public static Component title() {
        return Component.translatable("vulkanneoforge.inactive.title").withStyle(ChatFormatting.RED);
    }

    /** Second half ("(disable legacy Iris or set Graphics API to Vulkan)"). */
    public static Component hint() {
        return Component.translatable("vulkanneoforge.inactive.hint").withStyle(ChatFormatting.RED);
    }
}
