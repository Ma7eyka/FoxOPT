package com.vulkanneoforge.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.vulkanneoforge.VulkanNeoForge;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import net.neoforged.fml.loading.FMLPaths;

/**
 * User settings, stored as {@code config/foxopt-client.json} (read from the
 * pre-1.0 {@code config/vulkanneoforge-client.json} if only that exists). Plain fields so Gson can
 * (de)serialise them; unknown or missing keys fall back to the defaults below.
 */
public final class VnfConfig {
    public static final String GPU_AUTO = "auto";

    // ---- device / presentation (GPU and residency need a restart)
    /** "auto" or a {@link com.vulkanneoforge.device.GpuRegistry.GpuInfo#key()}. */
    public String gpu = GPU_AUTO;
    public PresentModeChoice presentMode = PresentModeChoice.AUTO;
    /**
     * Enable VK_EXT_memory_priority (+ pageable device-local memory where available) and give
     * long-lived GPU buffers and textures top residency priority, so under VRAM pressure the
     * driver demotes staging/transient memory first instead of terrain, textures and targets.
     */
    public boolean aggressiveVramResidency = false;
    /** Size of the top-priority resident pool; AUTO picks from the device-local heap size. */
    public VramTier vramTier = VramTier.AUTO;

    // ---- optimisations
    public boolean pipelineCache = true;
    public boolean spirvCache = true;
    public boolean spirvOptimize = true;
    public boolean lazyStencilPipelines = true;
    public boolean batchBarriers = true;
    public boolean skipRedundantState = true;
    public boolean cacheTexelViews = true;
    /** Off by default: measured neutral on NVIDIA/Windows, and cross-queue sync is driver-sensitive. */
    public boolean asyncTerrainUploads = false;

    // ---- overlay
    public boolean f3Telemetry = true;

    public static Path file() {
        return FMLPaths.CONFIGDIR.get().resolve("foxopt-client.json");
    }

    /** Where versions before 1.0.0 (named Vulkan NeoForge) kept the settings. */
    private static Path legacyFile() {
        return FMLPaths.CONFIGDIR.get().resolve(VulkanNeoForge.MODID + "-client.json");
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static VnfConfig load() {
        Path file = file();
        boolean migrating = false;
        if (!Files.isRegularFile(file) && Files.isRegularFile(legacyFile())) {
            // First start after the rename: take the old settings, save them under the new name
            // and leave the old file in place (harmless, and lets a downgrade keep its settings).
            file = legacyFile();
            migrating = true;
        }
        if (Files.isRegularFile(file)) {
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                VnfConfig config = GSON.fromJson(reader, VnfConfig.class);
                if (config != null) {
                    config.sanitize();
                    if (migrating) {
                        VulkanNeoForge.LOGGER.info("Migrated settings from {} to {}", file, file());
                        config.save();
                    }
                    return config;
                }
            } catch (IOException | JsonParseException e) {
                VulkanNeoForge.LOGGER.warn("Could not read {}, using defaults", file, e);
            }
        }
        VnfConfig config = new VnfConfig();
        config.save();
        return config;
    }

    public void save() {
        Path file = file();
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(this, writer);
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            VulkanNeoForge.LOGGER.warn("Could not save {}", file, e);
        }
    }

    public VnfConfig copy() {
        return GSON.fromJson(GSON.toJson(this), VnfConfig.class);
    }

    private void sanitize() {
        if (this.gpu == null || this.gpu.isBlank()) {
            this.gpu = GPU_AUTO;
        }
        if (this.presentMode == null) {
            this.presentMode = PresentModeChoice.AUTO;
        }
        if (this.vramTier == null) {
            this.vramTier = VramTier.AUTO;
        }
    }
}
