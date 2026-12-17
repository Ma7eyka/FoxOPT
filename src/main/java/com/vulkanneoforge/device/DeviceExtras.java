package com.vulkanneoforge.device;

import com.mojang.renderpearl.api.device.BackendCreationException;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanUtils;
import com.vulkanneoforge.VnfSettings;
import com.vulkanneoforge.VulkanNeoForge;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.vulkan.EXTMemoryBudget;
import org.lwjgl.vulkan.EXTMemoryPriority;
import org.lwjgl.vulkan.EXTPageableDeviceLocalMemory;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryPriorityFeaturesEXT;
import org.lwjgl.vulkan.VkPhysicalDevicePageableDeviceLocalMemoryFeaturesEXT;

/**
 * Device-creation additions and what ended up enabled:
 * <ul>
 *   <li>GPU selection (the user's pick when suitable, else vanilla's choice);</li>
 *   <li>VK_EXT_memory_budget whenever available (real per-heap budget/usage for F3, and VMA
 *       allocates against the OS budget instead of the heap size);</li>
 *   <li>with Aggressive VRAM Residency: VK_EXT_memory_priority and, if present,
 *       VK_EXT_pageable_device_local_memory, plus per-allocation priorities.</li>
 * </ul>
 */
public final class DeviceExtras {
    private DeviceExtras() {
    }

    private static volatile @Nullable VulkanDevice device;
    private static volatile boolean memoryBudget;
    private static volatile boolean memoryPriority;
    private static volatile boolean pageableMemory;

    public static @Nullable VulkanDevice device() {
        return device;
    }

    public static void setDevice(@Nullable VulkanDevice value) {
        device = value;
    }

    public static boolean memoryBudget() {
        return memoryBudget;
    }

    public static boolean memoryPriority() {
        return memoryPriority;
    }

    public static boolean pageableMemory() {
        return pageableMemory;
    }

    /** Residency priority for long-lived device-local memory: buffers, textures, targets. */
    public static final float PRIORITY_RESIDENT = 1.0f;
    /** Priority for staging, transient and host-visible memory: the first to be demoted. */
    public static final float PRIORITY_TRANSIENT = 0.25f;

    // ------------------------------------------------------------------ GPU selection

    /**
     * Enumerates devices for the selector and returns the requested one if it is suitable, or
     * null to let vanilla choose.
     */
    public static @Nullable VulkanPhysicalDevice selectPhysicalDevice(
        List<VkPhysicalDevice> devices, Function<VkPhysicalDevice, @Nullable BackendCreationException> suitability
    ) throws BackendCreationException {
        GpuRegistry.clear();
        String requested = GpuRegistry.requestedKey();
        VkPhysicalDevice match = null;
        for (VkPhysicalDevice device : devices) {
            BackendCreationException problem = suitability.apply(device);
            GpuRegistry.record(device, problem == null ? null : problem.getMessage());
        }
        for (GpuRegistry.GpuInfo info : GpuRegistry.devices()) {
            VulkanNeoForge.LOGGER.info("GPU: {} [{}]{}", info.label(), info.key(), info.suitable() ? "" : " unsuitable: " + info.unsuitableReason());
        }
        if (requested == null) {
            return null;
        }
        List<GpuRegistry.GpuInfo> infos = GpuRegistry.devices();
        for (int i = 0; i < infos.size(); i++) {
            if (infos.get(i).key().equals(requested)) {
                if (infos.get(i).suitable()) {
                    match = devices.get(i);
                } else {
                    VulkanNeoForge.LOGGER.warn("Configured GPU {} is not suitable ({}); using automatic choice", requested, infos.get(i).unsuitableReason());
                }
                break;
            }
        }
        if (match == null) {
            VulkanNeoForge.LOGGER.warn("Configured GPU {} not found; using automatic choice", requested);
            return null;
        }
        return new VulkanPhysicalDevice(match);
    }

    public static void onPhysicalDeviceChosen(VulkanPhysicalDevice device, boolean fromSettings) {
        String requested = GpuRegistry.requestedKey();
        String note = fromSettings ? "selected in settings" : requested == null ? "automatic" : "automatic (configured GPU unavailable)";
        GpuRegistry.markSelected(device, note);
    }

    // ------------------------------------------------------------------ vkCreateDevice

    /**
     * Adds the optional extensions (and their feature structs) to vanilla's create info. The
     * extension name list and structs are allocated off-stack: LWJGL's VkDevice constructor reads
     * the create info after vkCreateDevice returns, to load extension function pointers.
     */
    public static void extendDeviceCreateInfo(VkPhysicalDevice physicalDevice, VkDeviceCreateInfo info) {
        configureResidency(physicalDevice);
        Set<String> available;
        try {
            available = VulkanUtils.enumerateExtensions(physicalDevice);
        } catch (BackendCreationException e) {
            VulkanNeoForge.LOGGER.warn("Could not enumerate device extensions; no optional extensions enabled", e);
            return;
        }
        List<String> existing = new ArrayList<>();
        PointerBuffer names = info.ppEnabledExtensionNames();
        if (names != null) {
            for (int i = 0; i < names.remaining(); i++) {
                existing.add(MemoryUtil.memUTF8(names.get(names.position() + i)));
            }
        }
        List<String> added = new ArrayList<>();
        boolean budget = available.contains(EXTMemoryBudget.VK_EXT_MEMORY_BUDGET_EXTENSION_NAME);
        if (budget && !existing.contains(EXTMemoryBudget.VK_EXT_MEMORY_BUDGET_EXTENSION_NAME)) {
            added.add(EXTMemoryBudget.VK_EXT_MEMORY_BUDGET_EXTENSION_NAME);
        }

        boolean priority = false;
        boolean pageable = false;
        if (VnfSettings.AGGRESSIVE_VRAM_RESIDENCY) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkPhysicalDeviceMemoryPriorityFeaturesEXT priorityQuery = VkPhysicalDeviceMemoryPriorityFeaturesEXT.calloc(stack).sType$Default();
                VkPhysicalDevicePageableDeviceLocalMemoryFeaturesEXT pageableQuery =
                    VkPhysicalDevicePageableDeviceLocalMemoryFeaturesEXT.calloc(stack).sType$Default();
                VkPhysicalDeviceFeatures2 features = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default();
                if (available.contains(EXTMemoryPriority.VK_EXT_MEMORY_PRIORITY_EXTENSION_NAME)) {
                    features.pNext(priorityQuery);
                    if (available.contains(EXTPageableDeviceLocalMemory.VK_EXT_PAGEABLE_DEVICE_LOCAL_MEMORY_EXTENSION_NAME)) {
                        priorityQuery.pNext(pageableQuery.address());
                    }
                    VK12.vkGetPhysicalDeviceFeatures2(physicalDevice, features);
                    priority = priorityQuery.memoryPriority();
                    pageable = priority && pageableQuery.pageableDeviceLocalMemory();
                }
            }
            if (priority) {
                VkPhysicalDeviceMemoryPriorityFeaturesEXT enable = VkPhysicalDeviceMemoryPriorityFeaturesEXT.calloc().sType$Default().memoryPriority(true);
                enable.pNext(info.pNext());
                info.pNext(enable.address());
                added.add(EXTMemoryPriority.VK_EXT_MEMORY_PRIORITY_EXTENSION_NAME);
            }
            if (pageable) {
                VkPhysicalDevicePageableDeviceLocalMemoryFeaturesEXT enable =
                    VkPhysicalDevicePageableDeviceLocalMemoryFeaturesEXT.calloc().sType$Default().pageableDeviceLocalMemory(true);
                enable.pNext(info.pNext());
                info.pNext(enable.address());
                added.add(EXTPageableDeviceLocalMemory.VK_EXT_PAGEABLE_DEVICE_LOCAL_MEMORY_EXTENSION_NAME);
            }
            if (!priority) {
                VulkanNeoForge.LOGGER.warn("Aggressive VRAM residency requested, but VK_EXT_memory_priority is not supported; using standard residency");
            }
        }

        if (!added.isEmpty()) {
            PointerBuffer all = MemoryUtil.memAllocPointer(existing.size() + added.size());
            for (String name : existing) {
                all.put(MemoryUtil.memUTF8(name));
            }
            for (String name : added) {
                all.put(MemoryUtil.memUTF8(name));
            }
            all.flip();
            info.ppEnabledExtensionNames(all);
        }
        memoryBudget = budget;
        memoryPriority = priority;
        pageableMemory = pageable;
        VulkanNeoForge.LOGGER.info("Optional device extensions: memory_budget={}, memory_priority={}, pageable_device_local_memory={}", budget, priority, pageable);
    }

    /**
     * Reads the heaps: the largest device-local heap sizes the VRAM tier, and ReBAR (or UMA) is
     * when that heap also has a HOST_VISIBLE | HOST_COHERENT memory type. Vanilla already places
     * mapped staging in such memory (VulkanTransientMemory), so this is reported, not changed.
     */
    private static void configureResidency(VkPhysicalDevice physicalDevice) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties memory = org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties.calloc(stack);
            VK12.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memory);
            int largest = -1;
            for (int i = 0; i < memory.memoryHeapCount(); i++) {
                if ((memory.memoryHeaps(i).flags() & VK12.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0
                    && (largest < 0 || memory.memoryHeaps(i).size() > memory.memoryHeaps(largest).size())) {
                    largest = i;
                }
            }
            boolean rebar = false;
            int hostMapped = VK12.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK12.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
            for (int i = 0; i < memory.memoryTypeCount(); i++) {
                int flags = memory.memoryTypes(i).propertyFlags();
                if (memory.memoryTypes(i).heapIndex() == largest && (flags & VK12.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0
                    && (flags & hostMapped) == hostMapped) {
                    rebar = true;
                }
            }
            org.lwjgl.vulkan.VkPhysicalDeviceProperties props = org.lwjgl.vulkan.VkPhysicalDeviceProperties.calloc(stack);
            VK12.vkGetPhysicalDeviceProperties(physicalDevice, props);
            Residency.configure(largest < 0 ? 0L : memory.memoryHeaps(largest).size(), rebar, props.vendorID());
        }
    }

    // ------------------------------------------------------------------ VMA

    public static void extendAllocatorCreateInfo(VmaAllocatorCreateInfo info) {
        int flags = info.flags();
        if (memoryBudget) {
            flags |= Vma.VMA_ALLOCATOR_CREATE_EXT_MEMORY_BUDGET_BIT;
        }
        if (memoryPriority) {
            flags |= Vma.VMA_ALLOCATOR_CREATE_EXT_MEMORY_PRIORITY_BIT;
        }
        info.flags(flags);
    }
}
