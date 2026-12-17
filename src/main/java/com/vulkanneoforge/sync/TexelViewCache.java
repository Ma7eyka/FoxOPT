package com.vulkanneoforge.sync;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.vulkanneoforge.telemetry.VkCounters;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import java.util.Iterator;
import java.util.Map;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;

/**
 * Reuses {@code VkBufferView}s for texel-buffer uniforms across draws and frames instead of
 * creating one per descriptor push and destroying it two frames later.
 *
 * <p>Views are keyed by (buffer, offset, range, format). A view is evicted when its buffer is
 * destroyed (VMA may hand the same VkBuffer handle to a new buffer) or after going unused for
 * {@link #MAX_IDLE_SUBMITS} submits. Evicted views are destroyed through the encoder's destroy
 * queue, i.e. only after the GPU is done with the frames that may still use them.
 *
 * <p>Render thread only, like the encoder.
 */
public final class TexelViewCache {
    private static final int MAX_IDLE_SUBMITS = 120;

    private record Key(long buffer, long offset, long range, int format) {
    }

    private static final class Entry {
        final long view;
        long lastUsedSubmit;

        Entry(long view, long lastUsedSubmit) {
            this.view = view;
            this.lastUsedSubmit = lastUsedSubmit;
        }
    }

    private static final Map<Key, Entry> VIEWS = new Object2ObjectOpenHashMap<>();
    private static long submitCounter;

    private TexelViewCache() {
    }

    /** @return the cached view, or 0 if none. */
    public static long get(long buffer, long offset, long range, int format) {
        Entry entry = VIEWS.get(new Key(buffer, offset, range, format));
        if (entry == null) {
            return 0L;
        }
        entry.lastUsedSubmit = submitCounter;
        VkCounters.TEXEL_VIEW_CACHE_HITS.inc();
        return entry.view;
    }

    public static void put(long buffer, long offset, long range, int format, long view) {
        VIEWS.put(new Key(buffer, offset, range, format), new Entry(view, submitCounter));
    }

    /** A VkBuffer is about to be destroyed: drop (and later destroy) every view of it. */
    public static void evictBuffer(VulkanCommandEncoder encoder, VkDevice device, long buffer) {
        if (VIEWS.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<Key, Entry>> it = VIEWS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Key, Entry> e = it.next();
            if (e.getKey().buffer() == buffer) {
                long view = e.getValue().view;
                encoder.queueForDestroy(() -> VK12.vkDestroyBufferView(device, view, null));
                it.remove();
            }
        }
    }

    public static void onSubmit(VulkanCommandEncoder encoder, VkDevice device) {
        submitCounter++;
        if (VIEWS.isEmpty() || submitCounter % 30 != 0) {
            return;
        }
        Iterator<Entry> it = VIEWS.values().iterator();
        while (it.hasNext()) {
            Entry e = it.next();
            if (submitCounter - e.lastUsedSubmit > MAX_IDLE_SUBMITS) {
                long view = e.view;
                encoder.queueForDestroy(() -> VK12.vkDestroyBufferView(device, view, null));
                it.remove();
            }
        }
    }

    /** Device shutdown: the GPU is idle by then. */
    public static void destroyAll(VkDevice device) {
        for (Entry e : VIEWS.values()) {
            VK12.vkDestroyBufferView(device, e.view, null);
        }
        VIEWS.clear();
    }
}
