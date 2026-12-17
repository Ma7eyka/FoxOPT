package com.vulkanneoforge.upload;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import com.vulkanneoforge.VnfSettings;
import com.vulkanneoforge.VulkanNeoForge;
import com.vulkanneoforge.telemetry.VkCounters;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandBufferSubmitInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreSubmitInfo;
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.lwjgl.vulkan.VkSubmitInfo2;

/**
 * Executes terrain mesh uploads on the dedicated transfer queue, recorded and submitted by a
 * worker thread.
 *
 * <p>Vanilla uploads terrain at the end of level rendering, after the frame's terrain draws have
 * been recorded; the data is first drawn next frame. Ordering used here (no semaphore is ever
 * waited on before its signal has been submitted):
 * <ol>
 *   <li>At the upload point the render thread signals {@code progress = g} on the graphics queue
 *       (a submission stage boundary), so a copy into space just freed by the allocator can't
 *       overwrite data that earlier draws of this frame are still reading.</li>
 *   <li>After frame N's vkQueueSubmit2 returned, the worker records the copies and submits them
 *       to the transfer queue, waiting {@code progress >= g} and signalling {@code transfer = t}.
 *       The copies overlap the rest of frame N on the GPU.</li>
 *   <li>Frame N+1's first batch waits {@code transfer >= t}, followed by a full barrier. The
 *       render thread joins the worker's submit before frame N+1's vkQueueSubmit2.</li>
 *   <li>Before transient memory recycles frame N's staging, the CPU waits {@code transfer >= t}.</li>
 * </ol>
 * Buffers are created with {@code VK_SHARING_MODE_CONCURRENT} across the graphics and transfer
 * families so no ownership transfers are needed. Disabled when there is no separate transfer family.
 */
public final class AsyncTerrainUploader {
    private static final int SLOTS = 8;
    private static final long WAIT_TIMEOUT_NS = 5_000_000_000L;

    private static volatile @Nullable AsyncTerrainUploader instance;
    private static int graphicsFamily = -1;
    private static int transferFamily = -1;
    private static @Nullable VulkanCommandEncoder encoder;

    /** One recorded copy: staging (or old heap) -> destination heap. */
    public record Copy(long srcBuffer, long srcOffset, long dstBuffer, long dstOffset, long size) {
    }

    private final VkDevice device;
    private final VulkanQueue transferQueue;
    private final long commandPool;
    private final VkCommandBuffer[] slots = new VkCommandBuffer[SLOTS];
    private final long[] slotValue = new long[SLOTS];
    private final long progressSemaphore; // signalled by the graphics queue
    private final long transferSemaphore; // signalled by the transfer queue
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "VulkanNeoForge transfer");
        t.setDaemon(true);
        return t;
    });

    // Render-thread state.
    private int scopeDepth;
    private final List<Copy> batch = new ArrayList<>();
    private long nextProgress;
    private long nextTransfer;
    private long pendingProgress;
    private long lastTransfer;
    private long lastTransferWaited;
    private @Nullable CompletableFuture<Void> inFlight;
    private int nextSlot;

    private AsyncTerrainUploader(VulkanDevice device) {
        this.device = device.vkDevice();
        this.transferQueue = device.transferQueue();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack).sType$Default()
                .flags(VK12.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT | VK12.VK_COMMAND_POOL_CREATE_TRANSIENT_BIT)
                .queueFamilyIndex(this.transferQueue.queueFamilyIndex());
            LongBuffer out = stack.callocLong(1);
            check(VK12.vkCreateCommandPool(this.device, poolInfo, null, out), "vkCreateCommandPool");
            this.commandPool = out.get(0);

            PointerBuffer buffers = stack.callocPointer(SLOTS);
            VkCommandBufferAllocateInfo alloc = VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                .commandPool(this.commandPool).level(VK12.VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(SLOTS);
            check(VK12.vkAllocateCommandBuffers(this.device, alloc, buffers), "vkAllocateCommandBuffers");
            for (int i = 0; i < SLOTS; i++) {
                this.slots[i] = new VkCommandBuffer(buffers.get(i), this.device);
            }
            this.progressSemaphore = createTimeline(stack, this.device);
            this.transferSemaphore = createTimeline(stack, this.device);
        }
    }

    // ------------------------------------------------------------------ lifecycle

    /**
     * Called while the device is being constructed, before any buffer exists, so every buffer
     * can be created shareable between the two families.
     */
    public static void configureQueues(VulkanDevice device) {
        int graphics = device.graphicsQueue().queueFamilyIndex();
        int transfer = device.transferQueue().queueFamilyIndex();
        if (VnfSettings.ASYNC_TERRAIN_UPLOADS && graphics != transfer) {
            graphicsFamily = graphics;
            transferFamily = transfer;
            VulkanNeoForge.LOGGER.info("Async terrain uploads: graphics family {}, transfer family {}", graphics, transfer);
        } else {
            VulkanNeoForge.LOGGER.info("Async terrain uploads disabled ({})",
                VnfSettings.ASYNC_TERRAIN_UPLOADS ? "no separate transfer queue family" : "turned off");
        }
    }

    /** Called once the device is fully constructed. */
    public static void init(VulkanDevice device) {
        if (graphicsFamily >= 0) {
            encoder = device.createCommandEncoder();
            instance = new AsyncTerrainUploader(device);
        }
    }

    /** Families to share buffers between, or null when buffers stay exclusive. */
    public static int @Nullable [] sharingFamilies() {
        return graphicsFamily >= 0 ? new int[] {graphicsFamily, transferFamily} : null;
    }

    /**
     * Called after the graphics queue went idle during encoder teardown: let queued batches
     * finish, then free everything.
     */
    public static void shutdown() {
        AsyncTerrainUploader uploader = instance;
        if (uploader == null) {
            return;
        }
        instance = null;
        uploader.worker.shutdown();
        try {
            uploader.worker.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        uploader.transferQueue.waitIdle();
        VK12.vkDestroyCommandPool(uploader.device, uploader.commandPool, null);
        VK12.vkDestroySemaphore(uploader.device, uploader.progressSemaphore, null);
        VK12.vkDestroySemaphore(uploader.device, uploader.transferSemaphore, null);
    }

    // ------------------------------------------------------------------ render thread API

    public static void beginScope() {
        AsyncTerrainUploader uploader = instance;
        if (uploader != null) {
            uploader.scopeDepth++;
        }
    }

    /** True while inside {@code uploadTerrainBuffersToGpu}: buffer writes/copies are redirected here. */
    public static @Nullable AsyncTerrainUploader active() {
        AsyncTerrainUploader uploader = instance;
        return uploader != null && uploader.scopeDepth > 0 ? uploader : null;
    }

    public void add(Copy copy) {
        this.batch.add(copy);
    }

    /**
     * End of an upload scope: mark how far the graphics queue must get before the copies may
     * overwrite memory (regions freed this frame may still be read by this frame's draws). The
     * copies themselves are only submitted after this frame's graphics submission, see
     * {@link #afterGraphicsSubmit}.
     */
    public static void endScope() {
        AsyncTerrainUploader uploader = instance;
        VulkanCommandEncoder encoder = AsyncTerrainUploader.encoder;
        if (uploader == null || encoder == null || --uploader.scopeDepth > 0 || uploader.batch.isEmpty()) {
            return;
        }
        long progress = ++uploader.nextProgress;
        encoder.signalSemaphore(uploader.progressSemaphore, progress, VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT);
        uploader.pendingProgress = progress;
    }

    /**
     * Called at the start of the encoder's submit(). If the frame's first batch waits on last
     * frame's transfer, that transfer must already have been handed to the driver: a
     * graphics wait on a timeline value whose signal is not yet submitted (wait-before-signal)
     * deadlocked the NVIDIA driver inside vkQueuePresentKHR, holding a lock the transfer thread
     * needed. Joining here only waits for the worker's vkQueueSubmit2 call, which itself never
     * waits on anything unsubmitted.
     */
    public static void beforeGraphicsSubmit() {
        AsyncTerrainUploader uploader = instance;
        if (uploader != null && uploader.inFlight != null) {
            long start = System.nanoTime();
            uploader.inFlight.join();
            uploader.inFlight = null;
            VkCounters.TRANSFER_JOIN_NANOS.add(System.nanoTime() - start);
        }
    }

    /**
     * Called before transient memory recycles the blocks of an older submission: staging
     * written two frames ago may still be read by its transfer. Almost always already complete.
     */
    public static void beforeTransientRecycle() {
        AsyncTerrainUploader uploader = instance;
        // submit(N+1) has just waited for frame N, so frame N's staging may be recycled: wait for
        // t_N, the only transfer that reads it (it started at frame N's upload point).
        if (uploader != null && uploader.lastTransfer > uploader.lastTransferWaited) {
            long start = System.nanoTime();
            uploader.waitTransfer(uploader.lastTransfer, "staging recycle");
            uploader.lastTransferWaited = uploader.lastTransfer;
            VkCounters.TRANSFER_WAIT_NANOS.add(System.nanoTime() - start);
        }
    }

    /**
     * Called at the end of the encoder's submit(). This frame's progress signal is now in the
     * driver, so the transfer can be submitted without waiting on anything unsubmitted. The new
     * frame's first batch waits on it; returns true so the caller records a full memory barrier
     * into that batch (a semaphore wait only orders its own batch; the barrier chains the copies
     * to every later batch, i.e. the vertex/index fetches that use the new meshes).
     */
    public static boolean afterGraphicsSubmit(VulkanCommandEncoder encoder) {
        AsyncTerrainUploader uploader = instance;
        if (uploader == null) {
            return false;
        }
        if (uploader.batch.isEmpty()) {
            return false;
        }
        long transfer = ++uploader.nextTransfer;
        long progress = uploader.pendingProgress;
        List<Copy> copies = List.copyOf(uploader.batch);
        uploader.batch.clear();
        int slot = uploader.nextSlot;
        uploader.nextSlot = (slot + 1) % SLOTS;
        uploader.lastTransfer = transfer;
        uploader.inFlight = CompletableFuture.runAsync(() -> uploader.submit(slot, copies, progress, transfer), uploader.worker);
        encoder.waitSemaphore(uploader.transferSemaphore, transfer, VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT);
        return true;
    }

    private void waitTransfer(long value, String what) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack).sType$Default()
                .semaphoreCount(1).pSemaphores(stack.longs(this.transferSemaphore)).pValues(stack.longs(value));
            check(VK12.vkWaitSemaphores(this.device, waitInfo, WAIT_TIMEOUT_NS), "vkWaitSemaphores(" + what + ")");
        }
    }

    /** One F3 line: mode, queue family and per-frame transfer activity. */
    public static String describe(double submits, double copies, double frames) {
        AsyncTerrainUploader uploader = instance;
        if (uploader == null) {
            return "Terrain uploads: graphics queue (" + (VnfSettings.ASYNC_TERRAIN_UPLOADS ? "no separate transfer family" : "async off") + ")";
        }
        return String.format(java.util.Locale.ROOT, "Terrain uploads: transfer queue (family %d, worker thread), %.2f submits/f, %.1f copies/f",
            transferFamily, submits / frames, copies / frames);
    }

    // ------------------------------------------------------------------ worker thread

    private void submit(int slot, List<Copy> copies, long waitProgress, long signalTransfer) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // The slot's previous batch must be done before its command buffer is reset.
            if (this.slotValue[slot] > 0) {
                this.waitTransfer(this.slotValue[slot], "transfer slot");
            }
            VkCommandBuffer cb = this.slots[slot];
            check(VK12.vkResetCommandBuffer(cb, 0), "vkResetCommandBuffer");
            check(VK12.vkBeginCommandBuffer(cb, VkCommandBufferBeginInfo.calloc(stack).sType$Default()
                .flags(VK12.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer");
            VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
            VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack);
            barrier.get(0).sType$Default()
                .srcStageMask(VK13.VK_PIPELINE_STAGE_2_COPY_BIT).srcAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COPY_BIT).dstAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT);
            VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier);
            // Copies within a batch are unordered. The same range can be written twice in one batch
            // (translucent index buffers are re-sorted and re-uploaded): order those with a barrier
            // so the newest data lands last. Vanilla had a barrier after every copy.
            List<Copy> written = new ArrayList<>();
            for (Copy copy : copies) {
                for (Copy prior : written) {
                    if (prior.dstBuffer() == copy.dstBuffer()
                        && prior.dstOffset() < copy.dstOffset() + copy.size() && copy.dstOffset() < prior.dstOffset() + prior.size()) {
                        KHRSynchronization2.vkCmdPipelineBarrier2KHR(cb, dependency);
                        VkCounters.BARRIERS_EMITTED.inc();
                        written.clear();
                        break;
                    }
                }
                region.srcOffset(copy.srcOffset()).dstOffset(copy.dstOffset()).size(copy.size());
                VK12.vkCmdCopyBuffer(cb, copy.srcBuffer(), copy.dstBuffer(), region);
                written.add(copy);
            }
            check(VK12.vkEndCommandBuffer(cb), "vkEndCommandBuffer");

            VkSemaphoreSubmitInfo.Buffer wait = VkSemaphoreSubmitInfo.calloc(1, stack);
            wait.get(0).sType$Default().semaphore(this.progressSemaphore).value(waitProgress).stageMask(VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT);
            VkSemaphoreSubmitInfo.Buffer signal = VkSemaphoreSubmitInfo.calloc(1, stack);
            signal.get(0).sType$Default().semaphore(this.transferSemaphore).value(signalTransfer).stageMask(VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT);
            VkCommandBufferSubmitInfo.Buffer cbInfo = VkCommandBufferSubmitInfo.calloc(1, stack);
            cbInfo.get(0).sType$Default().commandBuffer(cb);
            VkSubmitInfo2.Buffer submit = VkSubmitInfo2.calloc(1, stack);
            submit.get(0).sType$Default().pWaitSemaphoreInfos(wait).pCommandBufferInfos(cbInfo).pSignalSemaphoreInfos(signal);
            check(KHRSynchronization2.vkQueueSubmit2KHR(this.transferQueue.vkQueue(), submit, 0L), "vkQueueSubmit2KHR(transfer)");

            this.slotValue[slot] = signalTransfer;
            VkCounters.TRANSFER_SUBMITS.inc();
            VkCounters.TRANSFER_COPIES.add(copies.size());
        } catch (RuntimeException e) {
            // A missing signal would hang the graphics queue on its wait; make that loud.
            VulkanNeoForge.LOGGER.error("Transfer submit failed; the next frame will stall on its wait", e);
            throw e;
        }
    }

    private static long createTimeline(MemoryStack stack, VkDevice device) {
        VkSemaphoreTypeCreateInfo type = VkSemaphoreTypeCreateInfo.calloc(stack).sType$Default()
            .semaphoreType(VK12.VK_SEMAPHORE_TYPE_TIMELINE).initialValue(0L);
        VkSemaphoreCreateInfo info = VkSemaphoreCreateInfo.calloc(stack).sType$Default().pNext(type);
        LongBuffer out = stack.callocLong(1);
        check(VK12.vkCreateSemaphore(device, info, null, out), "vkCreateSemaphore(timeline)");
        return out.get(0);
    }

    private static void check(int result, String what) {
        if (result != VK12.VK_SUCCESS) {
            throw new IllegalStateException(what + " failed: " + result);
        }
    }
}
