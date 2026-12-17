package com.vulkanneoforge;

import com.mojang.logging.LogUtils;
import com.vulkanneoforge.bench.Benchmark;
import com.vulkanneoforge.cache.PipelineCacheManager;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import com.vulkanneoforge.config.VnfSettingsScreen;
import com.vulkanneoforge.telemetry.VulkanDebugEntry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.debug.DebugScreenEntryStatus;
import net.minecraft.client.gui.components.debug.DebugScreenProfile;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterDebugEntriesEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;

/**
 * Client-only entrypoint. The optimisations themselves live in mixins on Mojang's Vulkan
 * backend ({@code com.mojang.renderpearl.backend.vulkan}); this class only wires up tooling.
 */
@Mod(value = VulkanNeoForge.MODID, dist = Dist.CLIENT)
public final class VulkanNeoForge {
    public static final String MODID = "vulkanneoforge";
    public static final Logger LOGGER = LogUtils.getLogger();

    public VulkanNeoForge(IEventBus modBus, ModContainer container) {
        // Settings: mod list "Config" button, plus a button on the vanilla Video Settings screen.
        container.registerExtensionPoint(IConfigScreenFactory.class, (mod, parent) -> new VnfSettingsScreen(parent));
        NeoForge.EVENT_BUS.addListener(ScreenEvent.Init.Post.class, event -> {
            if (event.getScreen() instanceof VideoSettingsScreen video) {
                event.addListener(Button.builder(Component.translatable("vulkanneoforge.settings.button"),
                        button -> Minecraft.getInstance().gui.setScreen(new VnfSettingsScreen(video)))
                    .bounds(video.width - 86, 6, 80, 20)
                    .build());
            }
        });
        // F3: Vulkan/VRAM block, on by default in both F3 profiles (toggleable in F3 options).
        modBus.addListener(RegisterDebugEntriesEvent.class, event -> {
            event.register(VulkanDebugEntry.ID, new VulkanDebugEntry());
            event.includeInProfile(VulkanDebugEntry.ID, DebugScreenProfile.DEFAULT, DebugScreenEntryStatus.IN_OVERLAY);
            event.includeInProfile(VulkanDebugEntry.ID, DebugScreenProfile.PERFORMANCE, DebugScreenEntryStatus.IN_OVERLAY);
        });
        // Persist new pipelines a few seconds after a burst of compiles (resource reloads).
        NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, event -> PipelineCacheManager.maybeSave(5.0));
        if (Benchmark.enabled()) {
            LOGGER.info("Benchmark mode enabled");
            NeoForge.EVENT_BUS.register(new Benchmark());
        }
    }
}
