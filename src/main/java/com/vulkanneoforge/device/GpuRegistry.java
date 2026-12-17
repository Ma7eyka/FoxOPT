package com.vulkanneoforge.device;

import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.vulkanneoforge.VnfSettings;
import com.vulkanneoforge.VulkanNeoForge;
import com.vulkanneoforge.config.VnfConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;

/**
 * Physical devices seen at startup, for the GPU selector, plus the one in use. The list is
 * filled when the backend enumerates devices, before the window exists.
 */
public final class GpuRegistry {
    private GpuRegistry() {
    }

    public record GpuInfo(String name, int vendorId, int deviceId, int type, long vramBytes, boolean suitable, @Nullable String unsuitableReason) {
        /** Stable across runs and driver updates; survives device order changes. */
        public String key() {
            return String.format(Locale.ROOT, "%04x:%04x:%s", this.vendorId, this.deviceId, this.name);
        }

        public String typeName() {
            return switch (this.type) {
                case VK12.VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU -> "integrated";
                case VK12.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU -> "discrete";
                case VK12.VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU -> "virtual";
                case VK12.VK_PHYSICAL_DEVICE_TYPE_CPU -> "cpu";
                default -> "other";
            };
        }

        public String label() {
            return String.format(Locale.ROOT, "%s (%s, %d MiB)", this.name, this.typeName(), this.vramBytes >> 20);
        }
    }

    private static final List<GpuInfo> DEVICES = new ArrayList<>();
    private static @Nullable GpuInfo selected;
    private static String selectionNote = "";

    public static synchronized List<GpuInfo> devices() {
        return List.copyOf(DEVICES);
    }

    public static synchronized @Nullable GpuInfo selected() {
        return selected;
    }

    /** Why the configured GPU was or wasn't used; shown in the screen and on F3. */
    public static synchronized String selectionNote() {
        return selectionNote;
    }

    public static @Nullable GpuInfo find(String key) {
        for (GpuInfo info : devices()) {
            if (info.key().equals(key)) {
                return info;
            }
        }
        return null;
    }

    static synchronized void record(VkPhysicalDevice device, @Nullable String unsuitableReason) {
        DEVICES.add(describe(device, unsuitableReason));
    }

    static synchronized void clear() {
        DEVICES.clear();
    }

    static synchronized void markSelected(VulkanPhysicalDevice device, String note) {
        GpuInfo info = describe(device.vkPhysicalDevice(), null);
        selected = info;
        selectionNote = note;
        VulkanNeoForge.LOGGER.info("Using GPU {} [{}] ({})", info.label(), info.key(), note);
    }

    /** The key the user asked for, or null for automatic choice. */
    static @Nullable String requestedKey() {
        String gpu = VnfSettings.GPU;
        return VnfConfig.GPU_AUTO.equals(gpu) ? null : gpu;
    }

    private static GpuInfo describe(VkPhysicalDevice device, @Nullable String unsuitableReason) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK12.vkGetPhysicalDeviceProperties(device, props);
            VkPhysicalDeviceMemoryProperties memory = VkPhysicalDeviceMemoryProperties.calloc(stack);
            VK12.vkGetPhysicalDeviceMemoryProperties(device, memory);
            long vram = 0;
            for (int i = 0; i < memory.memoryHeapCount(); i++) {
                if ((memory.memoryHeaps(i).flags() & VK12.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) {
                    vram += memory.memoryHeaps(i).size();
                }
            }
            return new GpuInfo(
                props.deviceNameString(), props.vendorID(), props.deviceID(), props.deviceType(), vram, unsuitableReason == null, unsuitableReason
            );
        }
    }
}
