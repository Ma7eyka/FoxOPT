package com.vulkanneoforge.bench;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.vulkanneoforge.VulkanNeoForge;
import com.vulkanneoforge.telemetry.VkCounters;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;

/**
 * Repeatable in-game benchmark, enabled with {@code -Dvulkanneoforge.benchmark=true}.
 *
 * <p>From the title screen it creates a fresh spectator world with a fixed seed, waits for the
 * spawn area to settle, measures a stationary segment, then flies in a straight line at a fixed
 * speed so chunks stream in continuously. Frame times and {@link VkCounters} deltas for each
 * segment are written to {@code <gameDir>/vulkanneoforge/bench/*.json}, then the game quits.
 *
 * <p>Tunables (system properties, all optional):
 * {@code vulkanneoforge.benchmark.label}, {@code .renderDistance} (12), {@code .settleSeconds} (20),
 * {@code .staticSeconds} (10), {@code .flightSeconds} (40), {@code .speed} blocks per tick (1.0).
 */
public final class Benchmark {
    private static final String WORLD_ID = "vkbench";
    private static final long SEED = "vulkanneoforge".hashCode();
    private static final double START_Y = 120.0;

    private enum State { WAIT_TITLE, LOADING, SETTLE, STATIC, FLIGHT, DONE }

    private final String label = System.getProperty("vulkanneoforge.benchmark.label", "run");
    private final int renderDistance = Integer.getInteger("vulkanneoforge.benchmark.renderDistance", 12);
    private final int settleSeconds = Integer.getInteger("vulkanneoforge.benchmark.settleSeconds", 20);
    private final int staticSeconds = Integer.getInteger("vulkanneoforge.benchmark.staticSeconds", 10);
    private final int flightSeconds = Integer.getInteger("vulkanneoforge.benchmark.flightSeconds", 40);
    private final double speed = Double.parseDouble(System.getProperty("vulkanneoforge.benchmark.speed", "1.0"));

    private State state = State.WAIT_TITLE;
    private long stateStartNanos;
    private long worldRequestedNanos;
    private long titleScreenUptimeMs = -1;
    private long worldLoadMs = -1;
    private int flightTicks;

    private Segment current;
    private final Map<String, Object> segments = new LinkedHashMap<>();

    /** Dev check of the Phase 6 UI: screenshots of the settings screen and the F3 block. */
    private static final boolean SELFTEST = Boolean.getBoolean("vulkanneoforge.benchmark.selftest");
    private int selftestStep;

    private void selftest(Minecraft mc, double t) {
        switch (this.selftestStep) {
            case 0 -> {
                if (t >= 4) {
                    mc.gui.setScreen(new com.vulkanneoforge.config.VnfSettingsScreen(null));
                    this.selftestStep++;
                }
            }
            case 1 -> {
                if (t >= 7) {
                    net.minecraft.client.Screenshot.grab(mc, false);
                    this.selftestStep++;
                }
            }
            case 2 -> {
                if (t >= 8) {
                    mc.gui.setScreen(null);
                    mc.debugEntries.toggleDebugOverlay();
                    this.selftestStep++;
                }
            }
            case 3 -> {
                if (t >= 12) {
                    net.minecraft.client.Screenshot.grab(mc, false);
                    this.selftestStep++;
                }
            }
            case 4 -> {
                if (t >= 13) {
                    mc.debugEntries.toggleDebugOverlay();
                    this.selftestStep++;
                }
            }
            case 5 -> {
                // With Sodium installed: open Sodium's video settings on this mod's page.
                if (t >= 14) {
                    this.selftestStep += openSodiumPage(mc) ? 1 : 3;
                }
            }
            case 6 -> {
                if (t >= 17) {
                    net.minecraft.client.Screenshot.grab(mc, false);
                    this.selftestStep++;
                }
            }
            case 7 -> {
                if (t >= 18) {
                    mc.gui.setScreen(null);
                    this.selftestStep++;
                }
            }
            default -> {
            }
        }
    }

    /** Dev-only, by reflection so the benchmark never links against Sodium. */
    private static boolean openSodiumPage(Minecraft mc) {
        if (!net.neoforged.fml.ModList.get().isLoaded("sodium")) {
            return false;
        }
        try {
            Object config = Class.forName("net.caffeinemc.mods.sodium.client.config.ConfigManager").getField("CONFIG").get(null);
            for (Object mod : (java.util.List<?>) config.getClass().getMethod("getModOptions").invoke(config)) {
                if ("vulkanneoforge".equals(mod.getClass().getMethod("configId").invoke(mod))) {
                    Object page = ((java.util.List<?>) mod.getClass().getMethod("pages").invoke(mod)).get(0);
                    Class<?> screen = Class.forName("net.caffeinemc.mods.sodium.client.gui.VideoSettingsScreen");
                    Class<?> optionPage = Class.forName("net.caffeinemc.mods.sodium.client.config.structure.OptionPage");
                    Object opened = screen.getMethod("createScreen", net.minecraft.client.gui.screens.Screen.class, optionPage).invoke(null, null, page);
                    mc.gui.setScreen((net.minecraft.client.gui.screens.Screen) opened);
                    com.vulkanneoforge.VulkanNeoForge.LOGGER.info("[benchmark] opened Sodium page {} of mod {}", page,
                        mod.getClass().getMethod("name").invoke(mod));
                    return true;
                }
            }
            com.vulkanneoforge.VulkanNeoForge.LOGGER.error("[benchmark] Sodium is loaded but has no vulkanneoforge page");
        } catch (ReflectiveOperationException | RuntimeException e) {
            com.vulkanneoforge.VulkanNeoForge.LOGGER.error("[benchmark] could not open the Sodium page", e);
        }
        return false;
    }

    /**
     * Resource reload leak check (-Dvulkanneoforge.benchmark.reloadTest=true): reloads resources
     * like F3+T several times and records GPU allocation counts after each; with no leak, they
     * return to the same level.
     */
    private static final boolean RELOAD_TEST = Boolean.getBoolean("vulkanneoforge.benchmark.reloadTest");
    private static final int RELOAD_COUNT = 3;
    private int reloads;
    private java.util.concurrent.@org.jspecify.annotations.Nullable CompletableFuture<Void> reload;
    private long reloadSettledAt;
    private final java.util.List<Map<String, Object>> reloadStats = new java.util.ArrayList<>();

    private void reloadTest(Minecraft mc) {
        if (this.reload == null) {
            if (this.reloadStats.isEmpty()) {
                this.reloadStats.add(gpuStats("before"));
            }
            this.reload = mc.reloadResourcePacks();
            return;
        }
        if (!this.reload.isDone() || mc.gui.overlay() != null) {
            this.reloadSettledAt = System.nanoTime();
            return;
        }
        // Let deferred destruction run for a moment (resources are freed frames after close).
        if (System.nanoTime() - this.reloadSettledAt < 2_000_000_000L) {
            return;
        }
        this.reloads++;
        this.reloadStats.add(gpuStats("after reload " + this.reloads));
        this.reload = null;
        this.stateStartNanos = System.nanoTime(); // settle again after the last reload
    }

    private static Map<String, Object> gpuStats(String when) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("when", when);
        com.mojang.renderpearl.backend.vulkan.VulkanDevice device = com.vulkanneoforge.device.DeviceExtras.device();
        if (device != null) {
            try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
                org.lwjgl.util.vma.VmaBudget.Buffer budgets = org.lwjgl.util.vma.VmaBudget.calloc(org.lwjgl.vulkan.VK12.VK_MAX_MEMORY_HEAPS, stack);
                org.lwjgl.util.vma.Vma.vmaGetHeapBudgets(device.vma(), budgets);
                long allocations = 0;
                long bytes = 0;
                for (int i = 0; i < org.lwjgl.vulkan.VK12.VK_MAX_MEMORY_HEAPS; i++) {
                    allocations += budgets.get(i).statistics().allocationCount();
                    bytes += budgets.get(i).statistics().allocationBytes();
                }
                out.put("vmaAllocations", allocations);
                out.put("vmaAllocationMiB", bytes >> 20);
            }
        }
        out.put("trackedAllocations", com.vulkanneoforge.device.Residency.trackedAllocations());
        for (com.vulkanneoforge.device.Residency.Category c : com.vulkanneoforge.device.Residency.Category.values()) {
            out.put(c.label + "MiB", com.vulkanneoforge.device.Residency.bytes(c) >> 20);
        }
        out.put("liveVkPipelines", com.vulkanneoforge.telemetry.VkCounters.VK_PIPELINES_CREATED.get()
            - com.vulkanneoforge.telemetry.VkCounters.VK_PIPELINES_DESTROYED.get());
        return out;
    }

    public static boolean enabled() {
        return Boolean.getBoolean("vulkanneoforge.benchmark");
    }

    @SubscribeEvent
    public void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        // Act like a player at the controls. Without input, vanilla's FramerateLimitTracker caps
        // the game at 30 fps ("SHORT_AFK") 60 s after the last input; that landed mid-flight and
        // showed up as ~33 ms frames in runs where nobody happened to move the mouse.
        mc.getFramerateLimitTracker().onInputReceived();
        switch (this.state) {
            case WAIT_TITLE -> {
                if (mc.gui.screen() instanceof TitleScreen) {
                    this.titleScreenUptimeMs = ManagementFactory.getRuntimeMXBean().getUptime();
                    this.configureOptions(mc);
                    this.createWorld(mc);
                    this.worldRequestedNanos = System.nanoTime();
                    this.enter(State.LOADING);
                }
            }
            case LOADING -> {
                if (mc.level != null && mc.player != null && mc.gui.screen() == null) {
                    this.worldLoadMs = (System.nanoTime() - this.worldRequestedNanos) / 1_000_000L;
                    this.placePlayer(mc.player, 0.0);
                    this.enter(State.SETTLE);
                }
            }
            case SETTLE -> {
                this.placePlayer(mc.player, 0.0);
                if (SELFTEST) {
                    this.selftest(mc, this.elapsedSeconds());
                    if (this.selftestStep < 8) {
                        return; // stay in SETTLE until every selftest step has run
                    }
                }
                if (RELOAD_TEST && this.reloads < RELOAD_COUNT) {
                    this.reloadTest(mc);
                    return;
                }
                if (this.elapsedSeconds() >= this.settleSeconds) {
                    this.current = new Segment();
                    this.enter(State.STATIC);
                }
            }
            case STATIC -> {
                this.placePlayer(mc.player, 0.0);
                if (this.elapsedSeconds() >= this.staticSeconds) {
                    this.segments.put("static", this.current.finish());
                    this.current = new Segment();
                    this.flightTicks = 0;
                    this.enter(State.FLIGHT);
                }
            }
            case FLIGHT -> {
                this.flightTicks++;
                this.placePlayer(mc.player, this.flightTicks * this.speed);
                if (this.elapsedSeconds() >= this.flightSeconds) {
                    this.segments.put("flight", this.current.finish());
                    this.current = null;
                    this.writeReport(mc);
                    this.enter(State.DONE);
                    mc.stop();
                }
            }
            case DONE -> {
            }
        }
    }

    /** Frames left in the current "upload-affected" window; render thread only. */
    private static int uploadWindow;

    /**
     * Called when a frame uploads terrain. That frame and the next two are tagged: with async
     * uploads the GPU-side wait lands in the following frame, and CPU frame pacing can show it
     * one frame later still. Comparing tagged vs untagged frames within one run separates the
     * cost of uploading from how much terrain a particular run happened to stream.
     */
    public static void markTerrainUpload() {
        uploadWindow = 3;
    }

    private static final boolean SAMPLE_STALLS = Boolean.getBoolean("vulkanneoforge.benchmark.stallSampler");
    private @org.jspecify.annotations.Nullable StallSampler sampler;

    @SubscribeEvent
    public void onFrameStart(RenderFrameEvent.Pre event) {
        if (SAMPLE_STALLS && this.sampler == null) {
            // Created here: this event fires on the render thread, the one to sample.
            this.sampler = new StallSampler(Thread.currentThread());
            this.sampler.start();
        }
        if (this.sampler != null) {
            this.sampler.frameStarted(this.state == State.FLIGHT);
        }
        if (this.current != null) {
            this.current.frame(System.nanoTime());
        }
    }

    private void enter(State next) {
        VulkanNeoForge.LOGGER.info("[benchmark] {} -> {}", this.state, next);
        this.state = next;
        this.stateStartNanos = System.nanoTime();
    }

    private double elapsedSeconds() {
        return (System.nanoTime() - this.stateStartNanos) / 1e9;
    }

    private void configureOptions(Minecraft mc) {
        mc.options.renderDistance().set(this.renderDistance);
        mc.options.simulationDistance().set(Math.min(this.renderDistance, 12));
        mc.options.enableVsync().set(false);
        mc.options.framerateLimit().set(260); // 260 = unlimited
    }

    private void createWorld(Minecraft mc) {
        LevelStorageSource source = mc.getLevelSource();
        if (source.levelExists(WORLD_ID)) {
            try (LevelStorageSource.LevelStorageAccess access = source.createAccess(WORLD_ID)) {
                access.deleteLevel();
            } catch (IOException e) {
                throw new IllegalStateException("Could not delete previous benchmark world", e);
            }
        }
        LevelSettings settings = new LevelSettings(
            WORLD_ID, GameType.SPECTATOR, new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false), true,
            WorldDataConfiguration.DEFAULT
        );
        WorldOpenFlows flows = mc.createWorldOpenFlows();
        flows.createFreshLevel(WORLD_ID, settings, new WorldOptions(SEED, true, false), WorldPresets::createNormalWorldDimensions, new TitleScreen());
    }

    private void placePlayer(LocalPlayer player, double distance) {
        if (player == null) {
            return;
        }
        player.getAbilities().flying = true;
        player.setDeltaMovement(0.0, 0.0, 0.0);
        player.setPos(0.5 + distance, START_Y, 0.5);
        player.setYRot(-90.0F); // facing +X
        player.setXRot(20.0F);
    }

    private void writeReport(Minecraft mc) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("label", this.label);
        report.put("time", LocalDateTime.now().toString());
        DeviceInfo info = RenderSystem.getDevice().getDeviceInfo();
        report.put("backend", info.backendName());
        report.put("device", info.name());
        report.put("driver", info.driverInfo());
        report.put("renderDistance", this.renderDistance);
        report.put("speedBlocksPerTick", this.speed);
        report.put("validation", System.getProperty("vulkanneoforge.validation", "false"));
        report.put("startupToTitleMs", this.titleScreenUptimeMs);
        report.put("worldLoadMs", this.worldLoadMs);
        report.put("segments", this.segments);
        if (!this.reloadStats.isEmpty()) {
            report.put("reloadTest", this.reloadStats);
        }
        if (this.sampler != null) {
            this.sampler.stop();
            report.put("stallSampler", this.sampler.report());
        }
        report.put("totals", VkCounters.diff(new long[VkCounters.values().length], VkCounters.snapshot()));

        Gson gson = new GsonBuilder().setPrettyPrinting().create();
        Path dir = FMLPaths.GAMEDIR.get().resolve("vulkanneoforge").resolve("bench");
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path file = dir.resolve(stamp + "-" + this.label + ".json");
        try {
            Files.createDirectories(dir);
            Files.writeString(file, gson.toJson(report));
            VulkanNeoForge.LOGGER.info("[benchmark] report written to {}", file.toAbsolutePath());
        } catch (IOException e) {
            VulkanNeoForge.LOGGER.error("[benchmark] could not write report", e);
        }
    }

    /** Frame times and counter deltas for one measured segment. */
    private static final class Segment {
        private final long[] countersBefore = VkCounters.snapshot();
        private final long startNanos = System.nanoTime();
        private long lastFrameNanos = -1;
        private float[] frameMs = new float[4096];
        private boolean[] uploadAffected = new boolean[4096];
        private int frames;

        void frame(long now) {
            if (this.lastFrameNanos >= 0) {
                if (this.frames == this.frameMs.length) {
                    this.frameMs = Arrays.copyOf(this.frameMs, this.frames * 2);
                    this.uploadAffected = Arrays.copyOf(this.uploadAffected, this.frames * 2);
                }
                this.uploadAffected[this.frames] = uploadWindow > 0;
                this.frameMs[this.frames++] = (now - this.lastFrameNanos) / 1e6F;
            }
            if (uploadWindow > 0) {
                uploadWindow--;
            }
            this.lastFrameNanos = now;
        }

        private Map<String, Object> split(boolean affected) {
            float[] picked = new float[this.frames];
            int n = 0;
            for (int i = 0; i < this.frames; i++) {
                if (this.uploadAffected[i] == affected) {
                    picked[n++] = this.frameMs[i];
                }
            }
            float[] sorted = Arrays.copyOf(picked, n);
            Arrays.sort(sorted);
            double sum = 0;
            for (float f : sorted) {
                sum += f;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("frames", n);
            out.put("frameMsAvg", round(n == 0 ? 0 : sum / n));
            out.put("frameMsP50", round(percentile(sorted, 0.50)));
            out.put("frameMsP99", round(percentile(sorted, 0.99)));
            out.put("framesOver33ms", countOver(sorted, 33.3F));
            return out;
        }

        Map<String, Object> finish() {
            Map<String, Object> out = new LinkedHashMap<>();
            double seconds = (System.nanoTime() - this.startNanos) / 1e9;
            float[] sorted = Arrays.copyOf(this.frameMs, this.frames);
            Arrays.sort(sorted);
            double sum = 0;
            for (float f : sorted) {
                sum += f;
            }
            out.put("seconds", round(seconds));
            out.put("frames", this.frames);
            out.put("avgFps", round(this.frames / seconds));
            out.put("frameMsAvg", round(this.frames == 0 ? 0 : sum / this.frames));
            out.put("frameMsP50", round(percentile(sorted, 0.50)));
            out.put("frameMsP95", round(percentile(sorted, 0.95)));
            out.put("frameMsP99", round(percentile(sorted, 0.99)));
            out.put("frameMsP999", round(percentile(sorted, 0.999)));
            out.put("frameMsMax", round(sorted.length == 0 ? 0 : sorted[sorted.length - 1]));
            out.put("framesOver33ms", countOver(sorted, 33.3F));
            out.put("uploadFrames", this.split(true));
            out.put("quietFrames", this.split(false));
            Map<String, Long> counters = VkCounters.diff(this.countersBefore, VkCounters.snapshot());
            out.put("counters", counters);
            Map<String, Object> perFrame = new LinkedHashMap<>();
            for (Map.Entry<String, Long> e : counters.entrySet()) {
                perFrame.put(e.getKey(), round(this.frames == 0 ? 0 : (double) e.getValue() / this.frames));
            }
            out.put("countersPerFrame", perFrame);
            return out;
        }

        private static double percentile(float[] sorted, double p) {
            if (sorted.length == 0) {
                return 0;
            }
            int idx = (int) Math.ceil(p * sorted.length) - 1;
            return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
        }

        private static int countOver(float[] sorted, float threshold) {
            int n = 0;
            for (int i = sorted.length - 1; i >= 0 && sorted[i] > threshold; i--) {
                n++;
            }
            return n;
        }

        private static double round(double v) {
            return Math.round(v * 1000.0) / 1000.0;
        }
    }
}
