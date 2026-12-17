package com.vulkanneoforge.compat.sodium;

import com.vulkanneoforge.VnfSettings;
import com.vulkanneoforge.config.PresentModeChoice;
import com.vulkanneoforge.config.VnfConfig;
import com.vulkanneoforge.config.VnfSettingsScreen;
import com.vulkanneoforge.config.VramTier;
import com.vulkanneoforge.device.ActiveBackend;
import java.util.EnumSet;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;
import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.StorageEventHandler;
import net.caffeinemc.mods.sodium.api.config.option.OptionFlag;
import net.caffeinemc.mods.sodium.api.config.structure.BooleanOptionBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.OptionGroupBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.OptionPageBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

/**
 * The mod's page in Sodium's video settings (sidebar entry, like Iris and Sodium Extra).
 *
 * <p>Only Sodium loads this class: it is named in neoforge.mods.toml under
 * {@code [modproperties.vulkanneoforge] "sodium:config_api_user"}, which Sodium reads when it
 * is installed, and nothing else in the mod references it. Without Sodium the class is never
 * loaded, so the Sodium API is not needed at runtime.
 *
 * <p>Sodium calls {@link #registerConfigLate} after the game has initialised, when the Vulkan
 * device exists, so the GPU list and the surface's present modes are known. The options edit
 * the same saved settings as the mod's own screen: bindings read the saved values, changes are
 * collected in a working copy, and Sodium's Apply calls {@link StorageEventHandler#afterSave}
 * once, which saves them through {@link VnfSettingsScreen#commitAndNotify}.
 */
public final class SodiumConfigPage implements ConfigEntryPoint {
    private static final String MOD_ID = "vulkanneoforge";
    private static final Identifier AGGRESSIVE = id("aggressiveVramResidency");
    private static final VnfConfig DEFAULTS = new VnfConfig();

    /** Changes since the last Apply, or null when there are none. */
    private @Nullable VnfConfig working;
    private final StorageEventHandler storage = this::save;

    @Override
    public void registerConfigLate(ConfigBuilder builder) {
        OptionPageBuilder page = builder.createOptionPage().setName(Component.translatable("vulkanneoforge.sodium.page"));
        if (ActiveBackend.inactive()) {
            // Sodium has no plain text rows and does not wrap headers: the banner's first half is
            // a red group header, and the row below opens vanilla's Video Settings, which has the
            // Graphics API option (Sodium only replaces the screen reached from Options). The
            // tooltip carries the whole banner and the steps.
            page.addOptionGroup(builder.createOptionGroup()
                .setName(ActiveBackend.title())
                .addOption(builder.createExternalButtonOption(id("graphicsApi"))
                    .setName(Component.translatable("vulkanneoforge.sodium.graphicsApi"))
                    .setTooltip(ActiveBackend.warning().copy().append("\n\n").append(
                        Component.translatable("vulkanneoforge.sodium.graphicsApi.tooltip", ActiveBackend.name()).withStyle(ChatFormatting.WHITE)))
                    .setScreenConsumer(parent -> Minecraft.getInstance().gui.setScreen(
                        new net.minecraft.client.gui.screens.options.VideoSettingsScreen(parent, Minecraft.getInstance(), Minecraft.getInstance().options)))));
        }
        page.addOptionGroup(this.deviceGroup(builder))
            .addOptionGroup(this.memoryGroup(builder))
            .addOptionGroup(this.optimizationGroup(builder))
            .addOptionGroup(builder.createOptionGroup()
                .setName(Component.translatable("vulkanneoforge.sodium.group.diagnostics"))
                .addOption(this.toggle(builder, "f3Telemetry", false, c -> c.f3Telemetry, (c, v) -> c.f3Telemetry = v, DEFAULTS.f3Telemetry))
                .addOption(builder.createExternalButtonOption(id("fullScreen"))
                    .setName(Component.translatable("vulkanneoforge.sodium.fullScreen"))
                    .setTooltip(Component.translatable("vulkanneoforge.sodium.fullScreen.tooltip"))
                    .setScreenConsumer(parent -> Minecraft.getInstance().gui.setScreen(new VnfSettingsScreen(parent)))));
        builder.registerOwnModOptions().setNonTintedIcon(id("textures/gui/foxopt.png")).addPage(page);
    }

    // ------------------------------------------------------------------ groups

    private OptionGroupBuilder deviceGroup(ConfigBuilder builder) {
        VnfConfig saved = VnfSettings.editableCopy();
        OptionGroupBuilder group = builder.createOptionGroup().setName(Component.translatable("vulkanneoforge.sodium.group.device"));

        // Sodium has no string option: the GPU is picked by index into the choice list, which
        // is fixed for the session (GPUs do not come and go while the game runs).
        List<String> gpus = VnfSettingsScreen.gpuChoices(saved.gpu);
        if (gpus.size() > 1) {
            group.addOption(builder.createIntegerOption(id("gpu"))
                .setName(Component.translatable("vulkanneoforge.option.gpu"))
                .setTooltip(note(VnfSettingsScreen.gpuTooltip(), "gpu"))
                .setRange(0, gpus.size() - 1, 1)
                .setValueFormatter(index -> shortGpuLabel(gpus.get(Math.clamp(index, 0, gpus.size() - 1))))
                .setDefaultValue(0)
                .setBinding(index -> this.edit().gpu = gpus.get(index), () -> Math.max(0, gpus.indexOf(this.current().gpu)))
                .setStorageHandler(this.storage)
                .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                .setEnabled(!VnfSettings.overridden("gpu")));
        }

        List<PresentModeChoice> modes = VnfSettingsScreen.presentModeChoices(saved.presentMode);
        group.addOption(builder.createEnumOption(id("presentMode"), PresentModeChoice.class)
            .setName(Component.translatable("vulkanneoforge.option.presentMode"))
            .setTooltip(mode -> Component.translatable(mode.translationKey() + ".tooltip"))
            .setElementNameProvider(mode -> Component.translatable(mode.translationKey()))
            .setAllowedValues(EnumSet.copyOf(modes))
            .setDefaultValue(DEFAULTS.presentMode)
            .setBinding(mode -> this.edit().presentMode = mode, () -> this.current().presentMode)
            .setStorageHandler(this.storage));
        return group;
    }

    private OptionGroupBuilder memoryGroup(ConfigBuilder builder) {
        return builder.createOptionGroup()
            .setName(Component.translatable("vulkanneoforge.sodium.group.memory"))
            .addOption(this.toggle(builder, "aggressiveVramResidency", true, c -> c.aggressiveVramResidency,
                (c, v) -> c.aggressiveVramResidency = v, DEFAULTS.aggressiveVramResidency)
                .setTooltip(note(VnfSettingsScreen.residencyTooltip(), "aggressiveVramResidency")))
            .addOption(builder.createEnumOption(id("vramTier"), VramTier.class)
                .setName(Component.translatable("vulkanneoforge.option.vramTier"))
                .setTooltip(tier -> note(Component.translatable(tier.translationKey() + ".tooltip"), "vramTier"))
                .setElementNameProvider(tier -> Component.translatable(tier.translationKey()))
                .setDefaultValue(DEFAULTS.vramTier)
                .setBinding(tier -> this.edit().vramTier = tier, () -> this.current().vramTier)
                .setStorageHandler(this.storage)
                .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                // The tier sizes the high-priority pool, which only exists with residency on.
                .setEnabledProvider(state -> state.readBooleanOption(AGGRESSIVE) && !VnfSettings.overridden("vramTier"), AGGRESSIVE));
    }

    private OptionGroupBuilder optimizationGroup(ConfigBuilder builder) {
        return builder.createOptionGroup()
            .setName(Component.translatable("vulkanneoforge.sodium.group.optimizations"))
            .addOption(this.toggle(builder, "pipelineCache", true, c -> c.pipelineCache, (c, v) -> c.pipelineCache = v, DEFAULTS.pipelineCache))
            .addOption(this.toggle(builder, "spirvCache", false, c -> c.spirvCache, (c, v) -> c.spirvCache = v, DEFAULTS.spirvCache))
            .addOption(this.toggle(builder, "spirvOptimize", false, c -> c.spirvOptimize, (c, v) -> c.spirvOptimize = v, DEFAULTS.spirvOptimize))
            .addOption(this.toggle(builder, "lazyStencilPipelines", true, c -> c.lazyStencilPipelines,
                (c, v) -> c.lazyStencilPipelines = v, DEFAULTS.lazyStencilPipelines))
            .addOption(this.toggle(builder, "batchBarriers", false, c -> c.batchBarriers, (c, v) -> c.batchBarriers = v, DEFAULTS.batchBarriers))
            .addOption(this.toggle(builder, "skipRedundantState", false, c -> c.skipRedundantState,
                (c, v) -> c.skipRedundantState = v, DEFAULTS.skipRedundantState))
            .addOption(this.toggle(builder, "cacheTexelViews", false, c -> c.cacheTexelViews, (c, v) -> c.cacheTexelViews = v, DEFAULTS.cacheTexelViews))
            .addOption(this.toggle(builder, "asyncTerrainUploads", true, c -> c.asyncTerrainUploads,
                (c, v) -> c.asyncTerrainUploads = v, DEFAULTS.asyncTerrainUploads));
    }

    // ------------------------------------------------------------------ helpers

    private BooleanOptionBuilder toggle(
        ConfigBuilder builder, String name, boolean restartOnly, Function<VnfConfig, Boolean> getter, BiConsumer<VnfConfig, Boolean> setter,
        boolean defaultValue
    ) {
        BooleanOptionBuilder option = builder.createBooleanOption(id(name))
            .setName(Component.translatable("vulkanneoforge.option." + name))
            .setTooltip(note(Component.translatable("vulkanneoforge.option." + name + ".tooltip"), name))
            .setDefaultValue(defaultValue)
            .setBinding(value -> setter.accept(this.edit(), value), () -> getter.apply(this.current()))
            .setStorageHandler(this.storage)
            .setEnabled(!VnfSettings.overridden(name));
        if (restartOnly) {
            option.setFlags(OptionFlag.REQUIRES_GAME_RESTART);
        }
        return option;
    }

    /**
     * Sodium draws the value inside the option row, so the full label ("NVIDIA GeForce RTX 4060
     * Laptop GPU (discrete, 7956 MiB)") would push the option name out. Show the model only; the
     * tooltip and the full screen keep the details.
     */
    private static Component shortGpuLabel(String key) {
        if (VnfConfig.GPU_AUTO.equals(key)) {
            return VnfSettingsScreen.gpuLabel(key);
        }
        com.vulkanneoforge.device.GpuRegistry.GpuInfo info = com.vulkanneoforge.device.GpuRegistry.find(key);
        String[] parts = key.split(":", 3);
        String full = info != null ? info.name() : parts.length == 3 ? parts[2] : key;
        // "NVIDIA GeForce RTX 4060 Laptop GPU" -> "RTX 4060 Laptop", "AMD Radeon(TM) Graphics" -> "Radeon Graphics"
        String name = full.replace("(TM)", "").replace("(R)", "").replaceFirst("^(NVIDIA GeForce |NVIDIA |AMD |Intel )", "")
            .replace(" Laptop GPU", " Laptop").trim();
        if (name.isBlank()) {
            name = full;
        }
        return Component.literal(name.length() > 20 ? name.substring(0, 19) + "\u2026" : name);
    }

    /** Adds the "set by a launch argument" note when a system property pins the value. */
    private static Component note(Component tooltip, String name) {
        if (!VnfSettings.overridden(name)) {
            return tooltip;
        }
        MutableComponent copy = tooltip.copy();
        return copy.append("\n").append(Component.translatable("vulkanneoforge.settings.overridden", "-Dvulkanneoforge." + name)
            .withStyle(ChatFormatting.RED));
    }

    /** Values the controls show: pending changes if any, else the saved settings. */
    private VnfConfig current() {
        return this.working != null ? this.working : VnfSettings.editableCopy();
    }

    private VnfConfig edit() {
        if (this.working == null) {
            this.working = VnfSettings.editableCopy();
        }
        return this.working;
    }

    private void save() {
        VnfConfig changes = this.working;
        this.working = null;
        if (changes != null) {
            VnfSettingsScreen.commitAndNotify(changes);
        }
    }

    /** Option ids: identifiers must be lowercase, so camelCase names become snake_case. */
    private static Identifier id(String name) {
        return Identifier.fromNamespaceAndPath(MOD_ID, name.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(java.util.Locale.ROOT));
    }
}
