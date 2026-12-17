package com.vulkanneoforge.cache;

import com.vulkanneoforge.VnfSettings;
import com.vulkanneoforge.VulkanNeoForge;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo;

/**
 * One {@code VkPipelineCache} per device, persisted between runs.
 *
 * <p>The file has our own header in front of the driver blob: magic, format version, vendor and
 * device IDs, driver version, the driver's {@code pipelineCacheUUID}, blob length and a CRC32.
 * A file that does not match the current GPU and driver, or is corrupt, is ignored, so a driver
 * never sees data it did not produce (some drivers crash on that). Writes go to a temp file
 * and are moved into place, so a crash mid-save cannot leave a truncated cache.
 */
public final class PipelineCacheManager {
    private static final int MAGIC = 0x564E4650; // "VNFP"
    private static final int FORMAT_VERSION = 1;
    private static final int HEADER_SIZE = 4 + 4 + 4 + 4 + 4 + 16 + 8 + 8;

    private static volatile @Nullable PipelineCacheManager instance;

    private final VkDevice device;
    private final long cache;
    private final Path file;
    private final int vendorId;
    private final int deviceId;
    private final int driverVersion;
    private final byte[] uuid = new byte[16];
    private final AtomicBoolean dirty = new AtomicBoolean();
    private final AtomicBoolean saving = new AtomicBoolean();
    private volatile long lastPipelineCreatedNanos;

    private PipelineCacheManager(VkDevice device) {
        this.device = device;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK12.vkGetPhysicalDeviceProperties(device.getPhysicalDevice(), props);
            this.vendorId = props.vendorID();
            this.deviceId = props.deviceID();
            this.driverVersion = props.driverVersion();
            props.pipelineCacheUUID().get(this.uuid);
        }
        this.file = VnfSettings.cacheDir().resolve(
            String.format("pipelines-%04x-%04x.bin", this.vendorId & 0xFFFF, this.deviceId & 0xFFFF)
        );

        ByteBuffer initial = this.readValidBlob();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineCacheCreateInfo info = VkPipelineCacheCreateInfo.calloc(stack).sType$Default();
            if (initial != null) {
                info.pInitialData(initial);
            }
            var out = stack.callocLong(1);
            int result = VK12.vkCreatePipelineCache(device, info, null, out);
            if (result != VK12.VK_SUCCESS && initial != null) {
                VulkanNeoForge.LOGGER.warn("Driver rejected pipeline cache ({}), starting empty", result);
                info.pInitialData(null);
                result = VK12.vkCreatePipelineCache(device, info, null, out);
            }
            if (result != VK12.VK_SUCCESS) {
                throw new IllegalStateException("vkCreatePipelineCache failed: " + result);
            }
            this.cache = out.get(0);
        } finally {
            if (initial != null) {
                MemoryUtil.memFree(initial);
            }
        }
    }

    private static volatile long lastKnownBytes;

    /** Size of the cache as last loaded or saved, for the F3 screen. */
    public static String describe() {
        return instance == null ? "off" : lastKnownBytes / 1024 + " KiB";
    }

    /** Called once the logical device exists. */
    public static void init(VkDevice device) {
        if (!VnfSettings.PIPELINE_CACHE) {
            return;
        }
        instance = new PipelineCacheManager(device);
    }

    /** The cache handle to pass to vkCreateGraphicsPipelines, or 0 when disabled. */
    public static long handle() {
        PipelineCacheManager manager = instance;
        return manager == null ? 0L : manager.cache;
    }

    public static void onPipelineCreated() {
        PipelineCacheManager manager = instance;
        if (manager != null) {
            manager.dirty.set(true);
            manager.lastPipelineCreatedNanos = System.nanoTime();
        }
    }

    /**
     * Saves if pipelines were created and none for {@code quietSeconds}. Call once per frame;
     * it is a cheap check unless it actually saves.
     */
    public static void maybeSave(double quietSeconds) {
        PipelineCacheManager manager = instance;
        if (manager != null && manager.dirty.get()
            && System.nanoTime() - manager.lastPipelineCreatedNanos > (long) (quietSeconds * 1e9)
            && manager.saving.compareAndSet(false, true)) {
            // Off the render thread: the blob can be several MiB.
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    manager.save();
                } finally {
                    manager.saving.set(false);
                }
            });
        }
    }

    /** Called just before the device is destroyed. */
    public static void shutdown() {
        PipelineCacheManager manager = instance;
        if (manager == null) {
            return;
        }
        instance = null;
        if (manager.dirty.get()) {
            manager.save();
        }
        VK12.vkDestroyPipelineCache(manager.device, manager.cache, null);
    }

    private synchronized void save() {
        if (!this.dirty.getAndSet(false)) {
            return;
        }
        long start = System.nanoTime();
        ByteBuffer blob = null;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer size = stack.callocPointer(1);
            check(VK12.vkGetPipelineCacheData(this.device, this.cache, size, null), "size");
            blob = MemoryUtil.memAlloc((int) size.get(0));
            check(VK12.vkGetPipelineCacheData(this.device, this.cache, size, blob), "data");
            blob.limit((int) size.get(0));
            lastKnownBytes = size.get(0);

            CRC32 crc = new CRC32();
            crc.update(blob.duplicate());
            ByteBuffer out = ByteBuffer.allocate(HEADER_SIZE + blob.remaining()).order(ByteOrder.LITTLE_ENDIAN);
            out.putInt(MAGIC).putInt(FORMAT_VERSION).putInt(this.vendorId).putInt(this.deviceId).putInt(this.driverVersion);
            out.put(this.uuid).putLong(blob.remaining()).putLong(crc.getValue());
            out.put(blob.duplicate());

            Files.createDirectories(this.file.getParent());
            Path tmp = this.file.resolveSibling(this.file.getFileName() + ".tmp");
            Files.write(tmp, out.array());
            Files.move(tmp, this.file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            VulkanNeoForge.LOGGER.info(
                "Saved pipeline cache ({} KiB) in {} ms", blob.remaining() / 1024, (System.nanoTime() - start) / 1_000_000
            );
        } catch (IOException | RuntimeException e) {
            VulkanNeoForge.LOGGER.warn("Could not save pipeline cache to {}", this.file, e);
        } finally {
            if (blob != null) {
                MemoryUtil.memFree(blob);
            }
        }
    }

    private @Nullable ByteBuffer readValidBlob() {
        if (!Files.isRegularFile(this.file)) {
            VulkanNeoForge.LOGGER.info("No pipeline cache yet at {}", this.file);
            return null;
        }
        try {
            ByteBuffer in = ByteBuffer.wrap(Files.readAllBytes(this.file)).order(ByteOrder.LITTLE_ENDIAN);
            if (in.remaining() < HEADER_SIZE || in.getInt() != MAGIC || in.getInt() != FORMAT_VERSION) {
                return this.reject("unrecognised header");
            }
            if (in.getInt() != this.vendorId || in.getInt() != this.deviceId || in.getInt() != this.driverVersion) {
                return this.reject("different GPU or driver");
            }
            byte[] fileUuid = new byte[16];
            in.get(fileUuid);
            if (!java.util.Arrays.equals(fileUuid, this.uuid)) {
                return this.reject("pipelineCacheUUID changed (" + HexFormat.of().formatHex(fileUuid) + ")");
            }
            long length = in.getLong();
            long expectedCrc = in.getLong();
            if (length != in.remaining()) {
                return this.reject("truncated");
            }
            CRC32 crc = new CRC32();
            crc.update(in.duplicate());
            if (crc.getValue() != expectedCrc) {
                return this.reject("checksum mismatch");
            }
            ByteBuffer blob = MemoryUtil.memAlloc((int) length);
            blob.put(in).flip();
            VulkanNeoForge.LOGGER.info("Loaded pipeline cache ({} KiB) from {}", length / 1024, this.file);
            lastKnownBytes = length;
            return blob;
        } catch (IOException e) {
            VulkanNeoForge.LOGGER.warn("Could not read pipeline cache {}", this.file, e);
            return null;
        }
    }

    private @Nullable ByteBuffer reject(String why) {
        VulkanNeoForge.LOGGER.info("Ignoring pipeline cache {}: {}", this.file, why);
        return null;
    }

    private static void check(int result, String what) {
        if (result != VK12.VK_SUCCESS && result != VK12.VK_INCOMPLETE) {
            throw new IllegalStateException("vkGetPipelineCacheData(" + what + ") failed: " + result);
        }
    }
}
