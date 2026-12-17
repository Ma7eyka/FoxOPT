<p align="center"><img src="src/main/resources/foxopt.png" width="96" alt="FoxOPT icon"></p>

# FoxOPT

**Performance optimizations for Minecraft's Vulkan renderer, as a NeoForge mod.**

Minecraft 26.3 ships Mojang's own Vulkan backend next to OpenGL. FoxOPT builds on that
backend instead of replacing it. It caches pipelines and shaders on disk, cuts per-frame CPU
work, controls how GPU memory is kept resident, and adds the device and present-mode
settings and telemetry the vanilla backend lacks.

| | |
|---|---|
| Minecraft | 26.3 (declared range `[26.3, 27.0)`; tested on 26.3 only) |
| Loader | NeoForge 26.3.0.119 or newer |
| Side | Client only |
| Java | 25 |
| License | GNU LGPL v3 ([LICENSE](LICENSE), with the GPL v3 text in [COPYING](COPYING)) |

## Turn on the Vulkan backend first

FoxOPT only does anything when Minecraft renders with **Vulkan**. In 26.3 the *Default*
graphics API tries **OpenGL first**, so most installs run on OpenGL and FoxOPT stays idle.

Open **Options → Video Settings → Graphics API**, choose **Prefer Vulkan (Experimental)**,
and restart the game. With Sodium installed, the same option is in Sodium's video settings.
To check, press **F3**: the right-hand side shows an orange **`[FoxOPT]`** block with your GPU.

If the game is running on OpenGL, FoxOPT says so in red at the top of its settings page (both
the standalone screen and the Sodium page) and on F3:
*"Inactive: game is running on OpenGL (disable legacy Iris or set Graphics API to Vulkan)"*.

## Features

- **Disk caches.** Saves compiled `VkPipelineCache` data and SPIR-V shaders on disk, so later
  launches skip most compile stutter. Shaders can be compiled with optimization, and debug
  info is stripped in release.
- **Lazy pipeline variants.** Creates rarely used pipeline variants on first use instead of
  up front. Also fixes a pipeline leak in NeoForge's stencil patches.
- **Less per-frame CPU work.** Merges transfer barriers, skips pipeline, buffer and uniform
  re-binds that would not change anything, and reuses texel buffer views.
- **Aggressive VRAM Residency** (optional). Uses `VK_EXT_memory_priority` and
  pageable device-local memory to tell the driver what to keep in VRAM. See
  [VRAM residency and tiers](#vram-residency-and-tiers).
- **Async terrain uploads** (optional, off by default). Copies chunk meshes on the dedicated
  transfer queue. It measured neutral on the test machine, so it ships off.
- **GPU selector.** Picks which GPU renders, for laptops with integrated and discrete graphics.
- **Present-mode override.** Immediate, Mailbox, FIFO or FIFO Relaxed, limited to the modes
  your display supports.
- **F3 telemetry.** Shows the device, present mode, VRAM and host-memory budget and usage,
  residency tier, memory by type, commands and uploads per frame, and cache statistics.
- **Sodium integration.** With Sodium installed, FoxOPT gets its own page in Sodium's video
  settings. Sodium stays optional.
- **English and Russian** translations.

## Settings

Open them from **Video Settings → FoxOPT...**, from the **Config** button in the NeoForge mods
list, or from the **FoxOPT** page in Sodium's video settings.

| Setting | Default | Applies |
|---|---|---|
| GPU | Automatic (prefers a discrete GPU) | after restart |
| Present Mode | Auto (follows the VSync option) | immediately |
| Aggressive VRAM Residency | off | after restart |
| VRAM Tier | Auto | after restart |
| Pipeline Cache | on | after restart |
| Shader Cache | on | next frame |
| Optimize Shaders | on | next frame |
| Lazy Pipeline Variants | on | after restart |
| Batch Barriers | on | next frame |
| Skip Redundant State | on | next frame |
| Cache Texel Views | on | next frame |
| Async Terrain Uploads | off | after restart |
| F3 Vulkan Info | on | next frame |

Settings are saved in `config/foxopt-client.json`. Settings from versions before 1.0.0
(`config/vulkanneoforge-client.json`) are imported automatically on first start.

Any setting can be pinned from the command line with a JVM argument, for example
`-Dvulkanneoforge.batchBarriers=false` or `-Dvulkanneoforge.vramTier=LOW`. The settings screen
then shows the option as pinned.

## VRAM residency and tiers

With **Aggressive VRAM Residency** on, every GPU allocation is put in a class and given a memory
priority. When VRAM runs short, the driver moves the lowest-priority memory out first.

| Class | Contents | Priority |
|---|---|---|
| Render targets | framebuffers, depth, post-processing chains, lightmap | 1.0 |
| Terrain | chunk geometry and index buffers | 1.0 |
| Textures | block and item atlases (including HD resource packs and mipmaps), fonts, animated textures | 0.9 |
| Geometry | other static GPU buffers | 0.75 |
| Streaming | data rebuilt every frame: particles, entities, block entities, uniforms, staging | 0.25 |

The **VRAM tier** sets how much memory gets these class priorities. Anything allocated once the
pool is full gets priority 0.5.

| Tier | Pool with top priority | Auto picks it when VRAM is |
|---|---|---|
| 4 GB (Low) | 640 MiB | 5 GB or less |
| 8 GB (Medium) | 2.5 GiB | under 11 GB |
| 12–16+ GB (High) | 5 GiB | 11 GB or more |

The pool is also capped at 70% of the GPU's largest device-local memory heap.

Some things this feature deliberately does not do:

- FoxOPT never evicts memory itself. Dropping chunks the render distance still needs would
  leave holes in the world. If the F3 VRAM line turns red, lower the render distance.
- Particles and entities stay in host-visible memory. Minecraft rewrites them every frame,
  so moving them to VRAM would add a copy without saving bandwidth.
- Game logic (blocks, world generation, AI, redstone, inventories) never touches the GPU, so
  this setting does not affect it.

**Vendor support.** Optional Vulkan extensions are enabled only when the driver reports them.
Without `VK_EXT_memory_priority` the toggle does nothing and the log says so. ReBAR and
unified memory are detected and shown on F3. Tested on NVIDIA (RTX 4060 Laptop) and AMD
(Radeon integrated graphics). Intel has not been tested.

## Benchmark summary

The numbers come from a built-in, repeatable benchmark. It loads a fixed world and stands still,
then flies along a fixed path that generates new terrain. Test setup: RTX 4060 Laptop, driver
621.40, render distance 12, default settings.

| Segment | Avg FPS | p50 | p99 | p99.9 | Frames over 33 ms |
|---|---|---|---|---|---|
| Standing still | 1022 | 0.85 ms | 2.46 ms | 6.19 ms | 1 of 10,269 |
| Flying, new terrain | 1191 | 0.60 ms | 3.29 ms | 7.75 ms | 3 of 47,679 |

For comparison, an early development build without these optimizations averaged 659 FPS
standing and 889 FPS flying on the same machine. Run-to-run variance on a laptop is high (temperature, world-generation timing), so
treat single runs as indicative.

Validation with the Khronos validation layers, including synchronization validation, reports
no errors or hazards beyond messages that vanilla itself produces. GPU allocation counts
stay flat across repeated resource reloads (F3+T).

[docs/vulkan-backend-audit.md](docs/vulkan-backend-audit.md) has the details: the backend
audit, each optimization, the measurements, and how a flight stall was traced to
Minecraft's 30 FPS idle limiter in the benchmark rather than a lock.

## Compatibility

- **Sodium 0.9.4.** Works on the Vulkan backend. FoxOPT adds its own page to Sodium's settings.
- **Iris 1.12.3.** Loads alongside FoxOPT. Shader packs on the Vulkan backend have not been tested.
- **OpenGL.** FoxOPT loads but does nothing (see [Turn on the Vulkan backend first](#turn-on-the-vulkan-backend-first)).

## Building

You need JDK 25. Gradle and all dependencies are downloaded by the wrapper.

```sh
./gradlew build
```

The jar is written to `build/libs/foxopt-1.0.0.jar`. Sodium is only needed to compile the
optional integration: it is fetched from Modrinth's Maven, used at compile time only, and is
not included in the jar.

### Development runs

All dev runs force the Vulkan backend.

| Task | Purpose |
|---|---|
| `./gradlew runClient` | Normal client with the Vulkan validation layer |
| `./gradlew runClientValidate` | Runs the benchmark under the validation layer in `run-validate/` |
| `./gradlew runBenchmark` | Timed benchmark without validation in `run-bench/` |

Useful options:

- `-PbenchLabel=name` labels the benchmark report.
- `-PvnfFlags=batchBarriers=false,vramTier=LOW` overrides settings for A/B runs.
- `-PsyncValidation=true` turns on synchronization validation.
- `-PwithSodium=true` loads Sodium in the dev run.
- `-PgraphicsBackend=OPENGL` starts the dev run on OpenGL, to check the inactive warning.
- `-PvnfFlags=benchmark.selftest=true` opens each settings UI and takes screenshots.
- `-PvnfFlags=benchmark.reloadTest=true` reloads resources three times and records GPU allocations.

The validation runs expect the Khronos validation layer (`VkLayer_khronos_validation`) in
`.tools/vk-layers`, for example copied from the Vulkan SDK.

Benchmark reports are JSON files in `<run dir>/vulkanneoforge/bench/`. To compare runs:

```sh
python tools/bench_summary.py run-bench/vulkanneoforge/bench/*.json
```

## License

FoxOPT is free software under the **GNU Lesser General Public License v3**; see
[LICENSE](LICENSE). The LGPL builds on the GNU General Public License v3, whose text is in
[COPYING](COPYING).

FoxOPT is not affiliated with Mojang, Microsoft, the NeoForged project or CaffeineMC.
Minecraft is a trademark of Mojang Synergies AB.
