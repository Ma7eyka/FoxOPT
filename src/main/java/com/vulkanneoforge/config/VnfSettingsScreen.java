package com.vulkanneoforge.config;

import com.mojang.serialization.Codec;
import com.vulkanneoforge.VnfSettings;
import com.vulkanneoforge.device.DeviceExtras;
import com.vulkanneoforge.device.GpuRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import org.jspecify.annotations.Nullable;

/**
 * Vulkan settings: GPU, present mode, VRAM residency, and a switch per optimisation.
 * Edits are made on a copy and saved on Done. Live switches take effect at the next frame
 * boundary; restart-only ones are marked and the footer says when a restart is pending.
 */
public final class VnfSettingsScreen extends OptionsSubScreen {
    private static final Component TITLE = Component.translatable("vulkanneoforge.settings.title");
    private static final Component RESTART = Component.translatable("vulkanneoforge.settings.restartRequired").withStyle(ChatFormatting.GOLD);

    private final VnfConfig edited = VnfSettings.editableCopy();

    public VnfSettingsScreen(Screen lastScreen) {
        super(lastScreen, Minecraft.getInstance().options, TITLE);
    }

    @Override
    protected void addOptions() {
        if (this.list == null) {
            return;
        }
        if (com.vulkanneoforge.device.ActiveBackend.inactive()) {
            this.list.addHeader(com.vulkanneoforge.device.ActiveBackend.title());
            this.list.addHeader(com.vulkanneoforge.device.ActiveBackend.hint());
        }
        this.list.addBig(this.gpuOption());
        this.list.addBig(this.presentModeOption());
        this.list.addBig(this.toggle("aggressiveVramResidency", true, c -> c.aggressiveVramResidency, (c, v) -> c.aggressiveVramResidency = v,
            residencyTooltip()));
        this.list.addBig(this.vramTierOption());
        this.list.addSmall(
            this.toggle("pipelineCache", true, c -> c.pipelineCache, (c, v) -> c.pipelineCache = v, null),
            this.toggle("spirvCache", false, c -> c.spirvCache, (c, v) -> c.spirvCache = v, null),
            this.toggle("spirvOptimize", false, c -> c.spirvOptimize, (c, v) -> c.spirvOptimize = v, null),
            this.toggle("lazyStencilPipelines", true, c -> c.lazyStencilPipelines, (c, v) -> c.lazyStencilPipelines = v, null),
            this.toggle("batchBarriers", false, c -> c.batchBarriers, (c, v) -> c.batchBarriers = v, null),
            this.toggle("skipRedundantState", false, c -> c.skipRedundantState, (c, v) -> c.skipRedundantState = v, null),
            this.toggle("cacheTexelViews", false, c -> c.cacheTexelViews, (c, v) -> c.cacheTexelViews = v, null),
            this.toggle("asyncTerrainUploads", true, c -> c.asyncTerrainUploads, (c, v) -> c.asyncTerrainUploads = v, null),
            this.toggle("f3Telemetry", false, c -> c.f3Telemetry, (c, v) -> c.f3Telemetry = v, null)
        );
    }

    @Override
    public void removed() {
        // Saved however the screen is left (Done, Escape): like vanilla option screens.
        commitAndNotify(this.edited);
        super.removed();
    }

    /**
     * Saves edited settings from any settings UI (this screen, the Sodium page): live switches
     * apply at the next frame, a present-mode change reconfigures the swapchain, and a toast
     * says when a restart has become necessary.
     */
    public static void commitAndNotify(VnfConfig edited) {
        boolean presentChanged = edited.presentMode != VnfSettings.current().presentMode;
        boolean restartBefore = VnfSettings.restartRequired();
        VnfSettings.commit(edited);
        Minecraft mc = Minecraft.getInstance();
        if (presentChanged) {
            mc.windowSurfaceNeedsReconfiguring = true;
        }
        if (VnfSettings.restartRequired() && !restartBefore) {
            SystemToast.addOrUpdate(mc.gui.toastManager(), SystemToast.SystemToastId.PERIODIC_NOTIFICATION, TITLE,
                Component.translatable("vulkanneoforge.settings.restartToast"));
        }
    }

    /** The title carries a "restart required" note while saved settings await a restart. */
    @Override
    protected void addTitle() {
        this.layout.addTitleHeader(VnfSettings.restartRequired() ? TITLE.copy().append(" ").append(RESTART) : TITLE, this.font);
    }

    // ------------------------------------------------------------------ options

    /** "auto", every suitable GPU, and the configured one even if it is missing now. */
    public static List<String> gpuChoices(String configured) {
        List<String> keys = new ArrayList<>();
        keys.add(VnfConfig.GPU_AUTO);
        for (GpuRegistry.GpuInfo gpu : GpuRegistry.devices()) {
            if (gpu.suitable()) {
                keys.add(gpu.key());
            }
        }
        if (!keys.contains(configured)) {
            keys.add(configured); // configured but not present now: keep it selectable
        }
        return keys;
    }

    public static Component gpuTooltip() {
        GpuRegistry.GpuInfo running = GpuRegistry.selected();
        return Component.translatable("vulkanneoforge.option.gpu.tooltip", running != null ? deviceLabel(running) : "?", selectionNote());
    }

    private OptionInstance<String> gpuOption() {
        List<String> keys = gpuChoices(this.edited.gpu);
        Component tooltip = gpuTooltip();
        return new OptionInstance<>(
            "vulkanneoforge.option.gpu",
            OptionInstance.cachedConstantTooltip(withRestart(tooltip)),
            (caption, key) -> gpuLabel(key),
            new OptionInstance.Enum<>(keys, Codec.STRING),
            this.edited.gpu,
            key -> this.edited.gpu = key
        );
    }

    public static Component gpuLabel(String key) {
        if (VnfConfig.GPU_AUTO.equals(key)) {
            return Component.translatable("vulkanneoforge.option.gpu.auto");
        }
        GpuRegistry.GpuInfo info = GpuRegistry.find(key);
        if (info == null && GpuRegistry.devices().isEmpty()) {
            // Not on Vulkan, so GPUs were never listed: show the saved choice by name, not as missing.
            String[] parts = key.split(":", 3);
            return Component.literal(parts.length == 3 ? parts[2] : key);
        }
        return info != null ? deviceLabel(info) : Component.translatable("vulkanneoforge.option.gpu.missing", key);
    }

    /** "NVIDIA GeForce RTX 4060 Laptop GPU (discrete, 7956 MiB)", with the type translated. */
    public static Component deviceLabel(GpuRegistry.GpuInfo info) {
        return Component.translatable("vulkanneoforge.gpu.label", info.name(), Component.translatable("vulkanneoforge.gpu.type." + info.typeName()),
            info.vramBytes() >> 20);
    }

    /** Why the running GPU was picked, translated (the log keeps the English note). */
    public static Component selectionNote() {
        String note = GpuRegistry.selectionNote();
        return switch (note) {
            case "selected in settings" -> Component.translatable("vulkanneoforge.gpu.note.settings");
            case "automatic" -> Component.translatable("vulkanneoforge.gpu.note.auto");
            case "automatic (configured GPU unavailable)" -> Component.translatable("vulkanneoforge.gpu.note.unavailable");
            default -> Component.literal(note);
        };
    }

    /** Present modes the window surface supports, plus Automatic and the configured one. */
    public static List<PresentModeChoice> presentModeChoices(PresentModeChoice configured) {
        List<PresentModeChoice> choices = new ArrayList<>();
        var surface = Minecraft.getInstance().windowSurface();
        for (PresentModeChoice choice : PresentModeChoice.values()) {
            if (choice.mode() == null || surface.supportedPresentModes().contains(choice.mode()) || choice == configured) {
                choices.add(choice);
            }
        }
        return choices;
    }

    private OptionInstance<PresentModeChoice> presentModeOption() {
        List<PresentModeChoice> choices = presentModeChoices(this.edited.presentMode);
        return new OptionInstance<>(
            "vulkanneoforge.option.presentMode",
            choice -> net.minecraft.client.gui.components.Tooltip.create(Component.translatable(choice.translationKey() + ".tooltip")),
            (caption, choice) -> Component.translatable(choice.translationKey()),
            new OptionInstance.Enum<>(choices, Codec.STRING.xmap(PresentModeChoice::valueOf, Enum::name)),
            this.edited.presentMode,
            choice -> this.edited.presentMode = choice
        );
    }

    private OptionInstance<VramTier> vramTierOption() {
        return new OptionInstance<>(
            "vulkanneoforge.option.vramTier",
            tier -> net.minecraft.client.gui.components.Tooltip.create(withRestart(Component.translatable(tier.translationKey() + ".tooltip"))),
            (caption, tier) -> Component.translatable(tier.translationKey()),
            new OptionInstance.Enum<>(java.util.Arrays.asList(VramTier.values()), Codec.STRING.xmap(VramTier::valueOf, Enum::name)),
            this.edited.vramTier,
            tier -> this.edited.vramTier = tier
        );
    }

    public static Component residencyTooltip() {
        Component state = !DeviceExtras.memoryBudget() && DeviceExtras.device() == null ? Component.literal("?")
            : Component.translatable(DeviceExtras.memoryPriority() ? "vulkanneoforge.residency.active"
                : VnfSettings.AGGRESSIVE_VRAM_RESIDENCY ? "vulkanneoforge.residency.unsupported" : "vulkanneoforge.residency.off");
        return Component.translatable("vulkanneoforge.option.aggressiveVramResidency.tooltip", state);
    }

    private OptionInstance<Boolean> toggle(
        String name, boolean restartOnly, Function<VnfConfig, Boolean> getter, BiConsumer<VnfConfig, Boolean> setter, @Nullable Component extraTooltip
    ) {
        MutableComponent tooltip = Component.translatable("vulkanneoforge.option." + name + ".tooltip");
        if (extraTooltip != null) {
            tooltip = extraTooltip.copy();
        }
        if (VnfSettings.overridden(name)) {
            tooltip.append("\n").append(Component.translatable("vulkanneoforge.settings.overridden", "-Dvulkanneoforge." + name).withStyle(ChatFormatting.RED));
        }
        Component finalTooltip = restartOnly ? withRestart(tooltip) : tooltip;
        return OptionInstance.createBoolean(
            "vulkanneoforge.option." + name,
            OptionInstance.cachedConstantTooltip(finalTooltip),
            getter.apply(this.edited),
            value -> setter.accept(this.edited, value)
        );
    }

    public static Component withRestart(Component tooltip) {
        return tooltip.copy().append("\n").append(Component.translatable("vulkanneoforge.settings.needsRestart").withStyle(ChatFormatting.GRAY));
    }
}
