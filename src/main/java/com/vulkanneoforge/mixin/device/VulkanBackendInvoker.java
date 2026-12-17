package com.vulkanneoforge.mixin.device;

import com.mojang.renderpearl.api.device.BackendCreationException;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(VulkanBackend.class)
public interface VulkanBackendInvoker {
    @Invoker("checkDeviceSuitability")
    static @Nullable BackendCreationException vulkanneoforge$checkDeviceSuitability(
        VkPhysicalDevice device, Set<?> requiredFeatureSets, Set<?> requiredIfExtensionsAvailable
    ) throws BackendCreationException {
        throw new AssertionError();
    }
}
