# Audit: Minecraft 26.3 Vulkan backend (`com.mojang.renderpearl.backend.vulkan`)

Source: NeoForge 26.3.0.119 patched sources (`build/moddev/artifacts/minecraft-patched-26.3.0.119-sources.jar`).
Mojang names are used at runtime under NeoForge, so mixins can target these classes directly.

## How it is put together

| Layer | Classes | Notes |
|---|---|---|
| Frontend (API-agnostic) | `frontend/FrontendGpuDevice`, `FrontendCommandEncoder`, `FrontendRenderPass`, `shaders/PipelineBuilder`, `shaders/GlslCompiler` | Validates calls, compiles GLSL to SPIR-V with shaderc, then hands work to a `GpuDeviceBackend`. |
| Backend contract | `backend/api/GpuDeviceBackend`, `CommandEncoderBackend`, `RenderPassBackend` | Small surface: create resources, one command encoder, render passes with draw / multi-draw / indirect. |
| Vulkan backend | `VulkanBackend` (instance/device creation), `VulkanDevice`, `VulkanCommandEncoder`, `VulkanRenderPass`, `VulkanRenderPipeline`, `VulkanTransientMemory`, `VulkanGpuSurface` | Vulkan 1.2 core, dynamic rendering, sync2, timeline semaphores, push descriptors, VMA, EXT_multi_draw. |
| Windowing | SDL3 (`SDLVulkan`), not GLFW | Matters for any window or surface hooks. |

The frontend already does a lot: pipelines are compiled on an executor (`PipelineBuilder.compilePipeline(..., Executor)`),
terrain is drawn with multi-draw-indirect from one large shared buffer (`ChunkSectionsToRender.DrawIndirect`, `UberGpuBuffer`),
and the game has Tracy zones throughout.

## Findings

Ordered by expected impact. "Hook" names the narrowest place to change it.

### F1. No `VkPipelineCache`; 4 pipelines built for every RenderPipeline  *(stutter, load time)*
- `VulkanRenderPipeline.compile` calls `vkCreateGraphicsPipelines(device, 0L /* no cache */, ...)` **four times** per
  RenderPipeline: depth, no-depth, depth+stencil and stencil-only. The last two are NeoForge additions.
- Every launch and resource reload pays the full driver compile for all four, even though most pipelines only ever use one.
- Hook: `@Redirect` the four `vkCreateGraphicsPipelines` calls to pass a shared cache. Load it from disk at device creation
  and save it on close / periodically, keyed by `pipelineCacheUUID`, vendor, device and driver version.
- Follow-up: build the variants only when first bound. With a warm cache that costs very little.

### F2. SPIR-V recompiled every launch, unoptimised  *(load time)*
- `GlslCompiler.compileToSpv` runs shaderc every time with optimisation level 0 and debug info always on.
- Hook: wrap `compileToSpv` with a disk cache keyed by SHA-256 of
  (source + resolved includes + defines + flags + depth-range/draw-params macros + shaderc version).
  Optionally an `-O` setting, tested separately because -O0 may be deliberate.

### F3. A full pipeline barrier after every transfer, clear and render pass  *(GPU and CPU)*
- `VulkanCommandEncoder.memoryBarrier` emits an `ALL_COMMANDS -> ALL_COMMANDS`, `MEMORY_READ|WRITE` barrier after
  `writeToBuffer`, `copyToBuffer`, `writeToTexture`, `copyBufferToTexture`, `copyTextureToBuffer`,
  `copyTextureToTexture`, every clear, and every `submitRenderPass`.
- Chunk uploads (`StagingBuffer` -> `copyToBuffer`) therefore emit **one global barrier per copied region**, many per frame
  while chunks stream in. Each one stalls the GPU pipeline.
- Hook: make barriers lazy. Transfers set a "pending transfer barrier" flag, and one barrier (TRANSFER -> the stages that
  actually read) is recorded before the next render pass or a non-transfer command. Consecutive copies then share one barrier.

### F4. Transfer and compute queues created but never used  *(frame-time spikes while chunks load)*
- `VulkanDevice` gets `transferQueue` and `computeQueue`, but no code uses them. All uploads are recorded inline on the
  render thread's graphics command buffer.
- Hook: send `SectionRenderDispatcher.uploadTerrainBuffersToGpu` copies to the dedicated transfer queue with
  its own command pool. A timeline semaphore makes the graphics submit wait for the upload, and queue-family ownership
  transfers (or `CONCURRENT` sharing on the uber buffers) keep it correct.
  This is the multithreading change with the clearest payoff.

### F5. Redundant state and descriptor work per draw  *(CPU)*
- `VulkanRenderPass.setPipeline` always calls `vkCmdBindPipeline` and marks **all** descriptors dirty, even for the same pipeline.
- `setUniform` marks dirty even when the value is unchanged, so `pushDescriptors` rewrites every binding.
- For `TEXEL_BUFFER` uniforms a new `VkBufferView` is created on every push and queued for destruction.
- `setVertexBuffer` and `setIndexBuffer` rebind without checking.
- Note: descriptors are **push descriptors** (`flags(1)` = `PUSH_DESCRIPTOR_BIT_KHR`), so there is no descriptor-set
  allocation to reuse. The win is in skipping unchanged state and caching buffer views.

### F6. One command encoder, one command buffer, one thread  *(CPU, but see below)*
- `VulkanDevice` owns a single `VulkanCommandEncoder`. All recording goes into one primary command buffer (two pools,
  two submits in flight). `submit()` blocks on submit N-2, with a 5 s timeout.
- **But terrain is already a handful of `vkCmdDrawIndexedIndirect` / `vkCmdDrawMultiIndexedEXT` calls per layer**, so
  recording terrain on several threads would split work that takes microseconds. The frontend `RenderPass` API is also
  render-thread only.
- Parallel recording (secondary command buffers with `VK_RENDERING_CONTENTS_SECONDARY_COMMAND_BUFFERS_BIT`, one
  `VkCommandPool` per worker) only pays off where draw counts are high: the `DrawSeparate` fallback (no MDI) and
  possibly entities. Do it only if profiling shows recording is a real cost.

### F7. No user control over GPU or present mode  *(feature gap)*
- `VulkanBackend.findPhysicalDevice` takes the first suitable device and prefers a discrete one. There is no override.
- `Minecraft` picks the present mode from a single VSync boolean through `GpuSurface.PresentMode.getSupportedVsyncMode`.
  Mailbox vs Immediate vs FIFO-relaxed can't be chosen. The swapchain image count is fixed at `max(3, min)`.
- Hooks: inject in `findPhysicalDevice` (by device UUID or name from config; restart required) and redirect
  `getSupportedVsyncMode` in `Minecraft` to the configured mode, falling back to supported ones.

### F8. VMA created with no flags; nothing reports memory  *(telemetry gap)*
- `VulkanBackend.createVma` sets no `VMA_ALLOCATOR_CREATE_EXT_MEMORY_BUDGET_BIT`, so budgets are estimates.
- `VulkanDevice.vma()` is public, so `vmaGetHeapBudgets` / `vmaCalculateStatistics` can feed an F3 section directly.
  Enabling `VK_EXT_memory_budget` means adding it to the device extensions (a `VulkanFeatureSets` hook).

### F9. Bugs in the NeoForge patches to `VulkanRenderPipeline`
- `destroy()` only destroys `withDepthPipeline` and `withoutDepthPipeline`. **`withStencilPipeline` and
  `withDepthStencilPipeline` are never destroyed**, so two `VkPipeline`s leak per RenderPipeline on every resource reload.
- The debug name for the stencil-only pipeline is set on the `withDepthStencilPipeline` handle (copy-paste slip).
- Worth fixing in the mod and reporting upstream to NeoForge.

### Lower priority / not recommended
- All images live in `VK_IMAGE_LAYOUT_GENERAL`, so there are no layout transitions. It is simple and correct, and on some
  GPUs it may cost colour compression. Changing it is invasive, so leave it unless profiling points at it.
- `VulkanTransientMemory` is already a per-submit linear block allocator (512 KiB blocks, staging / GPU / mapped pools).
  The staging "ring buffer" from the original plan is effectively already there. Only tune the block size if profiling says so.
- Frames in flight are fixed at 2. A third may smooth GPU-bound frames at the cost of latency; consider it as a setting later.

## Revised implementation plan

Every phase ends with `./gradlew build`, a dev-client run with `--vulkanValidation` and zero new validation errors,
and a before/after benchmark.

| Phase | Work | Addresses | Done when |
|---|---|---|---|
| **1. Foundation and measurement** | Mixin config and access wideners for `renderpearl`. Repeatable benchmark (fixed seed, scripted camera, frame-time p50/p99, chunk-load spikes, startup time) using the existing Tracy zones plus our own counters. Fix the pipeline leak. | F9, baseline | Mod boots on Vulkan, leak gone (validation shows no leaked pipelines at exit), baseline numbers recorded. |
| **2. Disk caches** | Persistent `VkPipelineCache` (versioned header, atomic writes, corrupt-file fallback) and SPIR-V cache. Then lazy pipeline variants. | F1, F2 | Second launch: fewer shader-compile zones, lower startup and first-render time. |
| **3. Per-frame CPU overhead** | Lazy, coalesced barriers; skip redundant pipeline / descriptor / vertex-buffer state; cache texel buffer views. | F3, F5 | Fewer `vkCmdPipelineBarrier2` and descriptor pushes per frame; render-thread time down in the benchmark. |
| **4. Async uploads on the transfer queue** | Transfer-queue command pool on a worker thread, timeline-semaphore handoff, ownership transfers. Fall back to inline uploads when there is no separate transfer family. | F4 | Fewer frame-time spikes while flying through new chunks. |
| **5. Parallel recording (conditional)** | Per-worker `VkCommandPool` with secondary command buffers inside dynamic rendering, starting with the `DrawSeparate` path. **Only if** Phase 1–4 profiling shows recording time matters. | F6 | Measurable gain on non-MDI devices or entity-heavy scenes, otherwise dropped. |
| **6. Settings and F3 telemetry** | NeoForge config plus a video-settings entry: GPU selector (restart), present mode, swapchain images, optional frames in flight. F3 section: VMA heap budget/usage, allocation counts, pipeline-cache hits, upload queue depth, barrier and push counts. | F7, F8 | Options persist and apply; F3 shows live numbers. |

Phase 6's telemetry plumbing (counters) starts in Phase 1, because every later phase needs it to prove its gain.

---

## Status after Phases 1–4, 6 and the release pass (2026-12-17)

Measured on RTX 4060 Laptop (driver 621.40) + AMD iGPU, render distance 12, `runBenchmark`.

### Phase 4 deadlock (fixed)
The first async-upload version hung during world load. Thread dumps: the render thread was
blocked in `vkQueuePresentKHR` and the transfer worker in its first `vkBeginCommandBuffer`. The
frame's graphics submit waited on a transfer timeline value that had not been submitted yet
(wait-before-signal). The spec allows this, but the NVIDIA driver held a lock in present and
starved the worker. The new ordering never waits on an unsubmitted signal:
1. copies are batched during the frame and a `progress` value is signalled at the upload point;
2. after the frame's `vkQueueSubmit2` returns, the worker records and submits the transfer
   (waiting `progress`, signalling `transfer = t`);
3. the next frame's first batch waits `transfer >= t`, followed by a full barrier, and the render
   thread joins the worker's submit before that graphics submit;
4. the CPU waits for `t` before transient memory recycles that frame's staging.

Sync validation also found a WAW hazard: two copies to the same range in one batch (re-sorted
translucent indices) were unordered. Overlapping copies now get a transfer barrier between them.
Verified with 0 SYNC-HAZARD messages and 15 hang-free runs with async uploads on (one of them on the AMD iGPU transfer family).

### Async uploads: measured effect
Tagged A/B (upload frames vs quiet frames within a run): with async on vs off, upload frames
averaged 2.19 vs 2.01 ms and quiet frames 1.56 vs 1.61 ms, so the effect is neutral here. Cross-queue
semaphore handoffs cost about as much as the tiny per-frame copies they move off the graphics queue.

### Flight stalls (resolved: benchmark artifact, not a lock)
About half of the runs showed ~33–36 ms frames during flight, and this happened with **all
optimizations off** too. A render-thread sampler (`-PvnfFlags=benchmark.stallSampler=true`,
1 ms stack samples while a frame exceeds 12 ms) settled it. In three stalled runs (492–592
frames over 33 ms), **86%** of over-threshold samples were in `FramerateLimiter.limitDisplayFPS`
(parked in `LockSupport.parkNanos`), and fewer than 0.1% were waiting on any lock.
`SectionRenderDispatcher.copyLock` did not appear among the top stacks.

Cause: vanilla `FramerateLimitTracker` caps the game at **30 fps** ("SHORT_AFK") 60 s after the
last keyboard/mouse input. The benchmark drives the player without input, so the cap landed
mid-flight in runs whose settle phase put it over 60 s. 33.3 ms is exactly 1/30 s. In real
play, the cap only applies when the player is idle.

Fix (benchmark only): the harness reports input every tick, as a player at the controls would.
Three runs afterwards: **0** frames over 33 ms in flight, p99 3.4–4.0 ms, 594–799 fps. The
remaining copyLock waits are rare (3 of 43 over-threshold samples in one run) and short, so no
lock change was made. Changing vanilla's locking without evidence of a problem would only add
risk.

### Phase 6
Settings screen (Video Settings "Vulkan..." button and the mod list Config button), saved to
`config/vulkanneoforge-client.json`: GPU selector, present mode override, Aggressive VRAM
Residency (VK_EXT_memory_priority + pageable device-local memory, priority 1.0 for
device-local buffers/textures, 0.25 for host-visible/transient memory), and one switch per
optimization (live ones apply at the next frame boundary; others after a restart). VK_EXT_memory_budget is
enabled whenever available. F3 block: device, present mode, VRAM/host budget and usage (VMA),
residency state, per-frame commands, uploads and transfer queue use, caches.

Async Terrain Uploads now default to **off** (neutral here, and cross-queue sync is the most
driver-sensitive feature). The toggle stays in the settings screen.

### Release pass: residency and VRAM tiers
**Allocation classes.** Every VMA allocation the backend makes is classified at creation and
tracked until it is freed:

| Class | What | Priority (aggressive on) |
|---|---|---|
| targets | render targets, depth, post-effect chains, lightmap | 1.0 |
| terrain | chunk geometry and index buffers (`UberBuffer ...`) | 1.0 |
| textures | atlases incl. resource-pack HD atlases and mipmaps, fonts, animated frames | 0.9 |
| geometry | other static device-local buffers | 0.75 |
| streaming | host-visible per-frame data: particles, entities and block entities, uniforms, staging | 0.25 |

Entities, block entities and particles are rebuilt every frame into host-visible streaming
buffers by vanilla. Moving them to device-local memory would add a copy per frame without
saving any PCIe traffic, so they stay where they are (with the lowest priority). Game logic
(block states, worldgen, AI, redstone, inventories) already lives in the JVM heap; the GPU
never sees it.

**VRAM tier.** `Auto`, `4 GB (Low)` 640 MiB, `8 GB (Medium)` 2.5 GiB and `12–16+ GB (High)` 5 GiB.
Auto picks the tier from the largest device-local heap (≤5 GiB Low, <11 GiB Medium, else High),
and the pool is capped at 70% of that heap. Allocations within the pool get their class
priority. Once the pool is full, new ones get 0.5 and the driver demotes them first under
pressure. Allocations of 8 MiB or more use dedicated memory so their priority is exact.
Nothing is evicted by the mod. Making VRAM hold *fewer* chunks than the render distance needs
would mean holes in the world, so a red VRAM line on F3 is the signal to lower render
distance.

**Vendors.** Optional extensions are enabled only when the device reports them; without
`VK_EXT_memory_priority` the toggle is a no-op and logged. ReBAR/UMA is detected (a
`DEVICE_LOCAL | HOST_VISIBLE | HOST_COHERENT` type on the largest device-local heap) and shown
on F3. Vanilla already places mapped staging there when available. Tested on NVIDIA (RTX 4060
Laptop) and AMD (Radeon iGPU, 256 MiB device-local heap → Low, pool 179 MiB). Intel was not
available for testing.

**Resource reload.** The reload test (`benchmark.reloadTest=true`) reloads resources three
times, like F3+T. Allocation counts stay flat (863 → 837 and 862 → 841), textures stay at
31 MiB, and the mod's tracking matches VMA's own allocation count exactly, so every
allocation is accounted for and freed.

**Bug found and fixed.** The reload test crashed the JVM (`EXCEPTION_ACCESS_VIOLATION` in
`MemoryUtil.strlenNT1` on the `resourceLoad` thread), first on AMD and then on NVIDIA. The
SPIR-V cache hashes shader includes, and LWJGL's `ShadercIncludeResult.source_name()` and
`content()` getters find the string end with `strlen`. Vanilla stores both strings *without*
a NUL terminator and with explicit length fields, so each read ran past its allocation. It
worked while the next heap byte happened to be zero, which made it intermittent. The cache now
reads both strings by their length fields.

### Final benchmark (default settings, RTX 4060 Laptop, render distance 12)
| Segment | avg fps | p50 ms | p99 ms | p99.9 ms | frames > 33 ms |
|---|---|---|---|---|---|
| static | 1022 | 0.85 | 2.46 | 6.19 | 1 of 10,269 |
| flight | 1191 | 0.60 | 3.29 | 7.75 | 3 of 47,679 |

For comparison, the Phase 1 baseline was 659 / 889 fps (static / flight), and stalled flights had
467–592 frames over 33 ms. The remaining few are one-off hitches while new chunks generate.
Run-to-run variance on this laptop is high (thermals, worldgen timing), so single runs are
indicative, not exact.
