package com.vulkanneoforge.bench;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Dev-only profiler for long frames (-Dvulkanneoforge.benchmark.stallSampler=true). While a
 * frame has run longer than {@value #THRESHOLD_MS} ms, samples the render thread's stack every
 * millisecond. When the render thread is blocked or parked on a lock, it also records the lock
 * and the stack of the thread that owns it. Aggregated stacks are written into the benchmark
 * report: the most frequent ones show where stalled frames spend their time.
 */
final class StallSampler implements Runnable {
    private static final long THRESHOLD_MS = 12;
    private static final int DEPTH = 14;

    private final Thread renderThread;
    private final ThreadMXBean threads = ManagementFactory.getThreadMXBean();
    private volatile long frameStartNanos = System.nanoTime();
    private volatile boolean active;
    private volatile boolean stopped;
    private final Map<String, Integer> renderStacks = new HashMap<>();
    private final Map<String, Integer> ownerStacks = new HashMap<>();
    private int samples;

    StallSampler(Thread renderThread) {
        this.renderThread = renderThread;
    }

    void start() {
        Thread t = new Thread(this, "VulkanNeoForge stall sampler");
        t.setDaemon(true);
        t.setPriority(Thread.MAX_PRIORITY);
        t.start();
    }

    void frameStarted(boolean measuring) {
        this.frameStartNanos = System.nanoTime();
        this.active = measuring;
    }

    void stop() {
        this.stopped = true;
    }

    @Override
    public void run() {
        while (!this.stopped) {
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                return;
            }
            if (!this.active || (System.nanoTime() - this.frameStartNanos) / 1_000_000L < THRESHOLD_MS) {
                continue;
            }
            ThreadInfo info = this.threads.getThreadInfo(this.renderThread.threadId(), DEPTH);
            if (info == null) {
                continue;
            }
            String key = info.getThreadState() + " " + format(info.getStackTrace());
            String ownerKey = null;
            if (info.getLockName() != null) {
                key = "waiting on " + info.getLockName() + " | " + key;
                if (info.getLockOwnerId() > 0) {
                    ThreadInfo owner = this.threads.getThreadInfo(info.getLockOwnerId(), DEPTH);
                    if (owner != null) {
                        ownerKey = owner.getThreadName().replaceAll("\\d+", "#") + " " + owner.getThreadState() + " " + format(owner.getStackTrace());
                    }
                }
            }
            synchronized (this) {
                this.samples++;
                this.renderStacks.merge(key, 1, Integer::sum);
                if (ownerKey != null) {
                    this.ownerStacks.merge(ownerKey, 1, Integer::sum);
                }
            }
        }
    }

    synchronized Map<String, Object> report() {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("samplesOverThreshold", this.samples);
        out.put("renderThreadTop", top(this.renderStacks, 12));
        out.put("lockOwnerTop", top(this.ownerStacks, 8));
        return out;
    }

    private static List<String> top(Map<String, Integer> counts, int n) {
        return counts.entrySet().stream()
            .sorted((a, b) -> b.getValue() - a.getValue())
            .limit(n)
            .map(e -> String.format(Locale.ROOT, "%5d  %s", e.getValue(), e.getKey()))
            .collect(Collectors.toList());
    }

    private static String format(@Nullable StackTraceElement[] stack) {
        if (stack == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (StackTraceElement e : stack) {
            String cls = e.getClassName();
            sb.append(cls.substring(cls.lastIndexOf('.') + 1)).append('.').append(e.getMethodName()).append(" < ");
        }
        return sb.toString();
    }
}
