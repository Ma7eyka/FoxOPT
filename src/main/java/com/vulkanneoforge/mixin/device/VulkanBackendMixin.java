package com.vulkanneoforge.mixin.device;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.device.BackendCreationException;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.vulkanneoforge.device.DeviceExtras;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** GPU selection, optional device extensions and VMA flags (Phase 6). */
@Mixin(VulkanBackend.class)
public abstract class VulkanBackendMixin {
    @WrapMethod(method = "findPhysicalDevice")
    private static VulkanPhysicalDevice vulkanneoforge$selectGpu(
        VulkanInstance instance, Set<?> requiredFeatureSets, Set<?> requiredIfExtensionsAvailable, Operation<VulkanPhysicalDevice> original
    ) throws BackendCreationException {
        List<VkPhysicalDevice> devices = new ArrayList<>();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer count = stack.callocInt(1);
            if (VK12.vkEnumeratePhysicalDevices(instance.vkInstance(), count, null) == VK12.VK_SUCCESS && count.get(0) > 0) {
                PointerBuffer handles = stack.callocPointer(count.get(0));
                if (VK12.vkEnumeratePhysicalDevices(instance.vkInstance(), count, handles) == VK12.VK_SUCCESS) {
                    for (int i = 0; i < count.get(0); i++) {
                        if (handles.get(i) != 0L) {
                            devices.add(new VkPhysicalDevice(handles.get(i), instance.vkInstance()));
                        }
                    }
                }
            }
        }
        VulkanPhysicalDevice chosen = DeviceExtras.selectPhysicalDevice(devices, device -> {
            try {
                return VulkanBackendInvoker.vulkanneoforge$checkDeviceSuitability(device, requiredFeatureSets, requiredIfExtensionsAvailable);
            } catch (BackendCreationException e) {
                return e;
            }
        });
        boolean fromSettings = chosen != null;
        if (chosen == null) {
            chosen = original.call(instance, requiredFeatureSets, requiredIfExtensionsAvailable);
        }
        DeviceExtras.onPhysicalDeviceChosen(chosen, fromSettings);
        return chosen;
    }

    @WrapOperation(
        method = "createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VK12;vkCreateDevice(Lorg/lwjgl/vulkan/VkPhysicalDevice;Lorg/lwjgl/vulkan/VkDeviceCreateInfo;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Lorg/lwjgl/PointerBuffer;)I")
    )
    private static int vulkanneoforge$extendDevice(
        VkPhysicalDevice physicalDevice, VkDeviceCreateInfo info, VkAllocationCallbacks allocator, PointerBuffer device, Operation<Integer> original
    ) {
        DeviceExtras.extendDeviceCreateInfo(physicalDevice, info);
        return original.call(physicalDevice, info, allocator, device);
    }

    @WrapOperation(
        method = "createVma",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/util/vma/Vma;vmaCreateAllocator(Lorg/lwjgl/util/vma/VmaAllocatorCreateInfo;Lorg/lwjgl/PointerBuffer;)I")
    )
    private static int vulkanneoforge$extendVma(VmaAllocatorCreateInfo info, PointerBuffer allocator, Operation<Integer> original) {
        DeviceExtras.extendAllocatorCreateInfo(info);
        return original.call(info, allocator);
    }
}
