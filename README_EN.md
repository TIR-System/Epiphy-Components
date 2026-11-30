# Epiphy (`epiphy`) — Modular Audiovisual & Server Infrastructure Mod Suite for Minecraft 1.20.1

[中文 (默认)](README.md) · [English](README_EN.md) · [AI Engineering Charter](AGENTS.md) · [EOM & Managed Mixin Guide](docs/eom-guide-and-examples.md) · [Control-Bus Spec](docs/control-bus-architecture-proposal.md) · [Native Mod Migration Plan](docs/native-mod-migration-plan.md) · [Rendering Subsystem Spec](docs/rendering-subsystem-roadmap.md) · [LLM Handover Guide](README-LLM.md) · [License (RAL 1.6)](LICENSE.md)

A modular native mod suite (**Kotlin 2.2.21 + Java 17**) built for **Minecraft 1.20.1 · Forge 47.2+ · Kotlin for Forge 4.12.0+ · Sinytra MixinBooster**.  
It provides modpacks and mod authors with **screen danmaku & custom 2D panels**, **3D item overlays & world geometric effects without `CodeChickenLib`**, **OpenAL 3D spatial audio controls**, and **crash-resilient external JSON storage with automatic save-copy fork detection** — distributed either as a **single bundled JAR (`epiphy-bundle`)** or as **standalone per-module JARs**.

> [!IMPORTANT]
> **Installation, Branch Layout & Compatibility Policy**
> 1. **Two distribution modes**: Drop the single **`epiphy-<version>-bundle.jar`** into `mods/` (bundles Core + Surface2D + 3DFX), or install standalone `epiphy` plus only the peer modules you need (`epiphy-surface2d`, `epiphy-fx3d`).
> 2. **KubeJS workflow**: When KubeJS is installed, `epiphy-core` activates its soft-compat plugin and exposes **`EpiphyNative`** (providing both fail-fast `require*` diagnostics that name missing `modId`s and optional `get*` probes for custom fallbacks). Calling native modules from KubeJS scripts is a supported long-term workflow.
> 3. **Temporary V6 mapping notice**: Legacy **PROTO v6** syntax is bridged onto the single V7 core through a **standalone front-end mapping layer** for a multi-version transition period rather than maintaining two parallel engines. Once migration stabilizes, the v6 adapter will be removed (enable `deprecationWarnings` in config to view migration notices).
> 4. **Legacy pure-KubeJS archive & one-way upgrade**: Transitional pure-KubeJS scripts and V8 sandbox tests are archived on **`legacy-kubejs`** (tag `v6.3.0-kubejs-eol`) and have entered **EOL** (no Maintenance LTS). **Downgrading data back to legacy scripts is NOT guaranteed** — back up saves and `epiphy-data/` beforehand.
> 5. **Forge only**: Targets **Forge 47.2+** and **Kotlin for Forge**; no Fabric version is planned.

---

## Quick Start: V7 Declarative API (`dev.epiphy.api.v7`)

V7 brings 2D, 3D, and audio declarations under one model. Mod developers write against a **strongly-typed Kotlin/Java API**, while KubeJS scripts pass plain configuration objects — both flow through the same static validator and two-phase loader:

- **Values carry their own units**: Write `"30 block"`, `"12 px@64"`, `"20 tick"`, `"1000 ms"`, `"90 deg/s"` (fixed per-second `rateBase: "s"`), or `"#E89B24"`. Matching dimensions convert automatically; passing a duration into a distance field fails during validation.
- **No module version hunting, no hand-copied `requires`**: Simply state the capability each step uses (e.g. `fx3d.item`, `audio.field`, `surface2d.hud`). The loader infers dependencies automatically and verifies capability major versions against installed modules.
- **Private vs. shared definitions stay separate**: Keep file-local helpers in `locals` (`$locals.*`); export shared definitions in `define` (auto-scoped under `<owner>:`, protected against cross-owner overwrites, forbidden from referencing private `$locals.*` / `$vars.*`, and revoked atomically by `programId` on reload).
- **Static bindings vs. runtime triggers stay separate**: Static bindings (attaching 3D layers to an item or audio to a block) apply immediately on load. Runtime actions (opening a HUD or emitting a world burst) register as templates on load without popping up prematurely, and execute when explicitly triggered.
- **Capabilities as primitives, visual results as presets**: Specific shapes such as a 3-plane orthogonal flare are registered as presets over the general `fx3d.point_instance` capability rather than hardcoded as standalone capabilities.

### Example 1: Strongly-Typed Kotlin / Java API

```kotlin
// Create a V7 manifest owned by "example_pack"
// programId lets you trigger runtime templates or revoke all definitions from this manifest as a unit
val manifest = V7Program.create(owner = "example_pack", programId = "demo_prog") {

    // 1. Local material: private to this manifest, never written to the global registry
    localMaterial("ribbon_glow", mapOf(
        "texture" to "epiphy:textures/effect/glow_ribbon.png",
        "blend" to "additive"
    ))

    // 2. Global definitions: exported under "example_pack:*" for other manifests to share
    //    Rule: define entries cannot reference private $locals.* or $vars.* values
    defineMaterial("flare_mat", mapOf(
        "texture" to "epiphy:textures/effect/star_flare.png",
        "blend" to "additive"
    ))

    //    Register a 3-plane star flare as a preset over the general point-instancing capability
    definePreset("cross3_flare", V7Capability.FX3D_POINT_INSTANCE.id, mapOf(
        "shape" to "cross3",                // Built-in shapes: quad / cross2 / cross3 / octa
        "mat" to "example_pack:flare_mat"   // References the global material exported above
    ))

    // 3. Shared defaults: common grouping and runtime-only envelope defaults
    commonDefaults(namespace = "example_pack", group = "demo_group")
    runtimeDefaults(
        tier = "high",                      // Allowed: low / normal / high / critical / system
        lifeMode = "timed",                 // Allowed: timed / persistent / manual / channel
        priority = 80,
        cost = 2                            // Quotas: <= 24 per step, <= 600 total per manifest
    )

    // 4. Dimensioned variables: validated against target field dimensions on reference
    variable("effectRadius", V7Values.blocks(30.0)) // 30 blocks (WORLD_LENGTH)
    variable("fadeDur", V7Values.ticks(20.0))       // 20 ticks = 1000 ms (DURATION)

    // 5. Execution steps (all share the exact shape: on / op / target / meta / params)

    // [STATIC_LOAD] Applied immediately on load: binds 3D layers to an item
    step(
        on = V7Capability.FX3D_ITEM.id,
        op = "bind",
        target = "example_pack:demo_tool",
        params = mapOf(
            "mat" to "\$locals.materials.ribbon_glow" // References the local material above
        )
    )

    // [STATIC_LOAD] Applied immediately on load: binds a spatial audio field to a block
    step(
        on = V7Capability.AUDIO_FIELD.id,
        op = "bind",
        target = "example_pack:demo_block",
        params = mapOf(
            "range" to "\$vars.effectRadius",         // Validated as WORLD_LENGTH
            "fadeIn" to "\$vars.fadeDur"              // Validated as DURATION & converted to ms
        )
    )

    // [RUNTIME_DISPATCH] Registered as a template on load; does not pop up until triggered
    step(
        on = V7Capability.SURFACE2D_HUD.id,
        op = "open",
        target = "hud",
        meta = mapOf("includeOnce" to true),          // Per-step runtime meta override
        params = mapOf(
            "duration" to "3000 ms",                  // Dimensioned string literal
            "text" to "System ready"                  // Guarded as STRING so literals like "#FF0000" stay plain text
        )
    )
}

// Two-phase load: Phase 1 validates/stages inside lock -> Phase 2 dispatches outside lock with rollback on failure
val report = runtime.loadBatch(listOf(manifest))

// Explicitly trigger the registered runtime HUD template when a gameplay event occurs
runtime.triggerRuntimeSteps("demo_prog", mapOf("source" to "player_interact"))

// Atomically revoke all global definitions and runtime templates registered by this manifest
runtime.revokeProgram("demo_prog")
```

### Example 2: KubeJS Usage via `EpiphyNative`

```js
// 1. Check whether a capability or accelerator domain is ready
//    Returns: AVAILABLE / MODULE_MISSING / CLIENT_ONLY_ON_SERVER / EXECUTOR_NOT_REGISTERED / VERSION_MISMATCH
var status = EpiphyNative.checkCapability('fx3d.item', 2)

// 2. Access native module bridges
//    - require*: throws an actionable error naming the missing modId instead of a cryptic null crash
//    - get*: returns null if missing (with a one-time warning), useful for scripts with pure-JS fallbacks
var item3d = EpiphyNative.requireItem3D()

// 3. Dry-run validate an untrusted pure-data V7 manifest without mutating runtime state
var checkRes = EpiphyNative.validateV7Program({
  format: 7,
  owner: 'example_pack',
  defaults: {
    common: { namespace: 'example_pack', group: 'demo_group' },
    runtime: { tier: 'normal', lifeMode: 'timed', cost: 1 },
    vars: {
      effectRadius: '30 block',             // Carries distance units; rejected if used as a duration
      fadeInTime: '20 tick'                 // Converts cleanly to 1000 ms
    }
  },
  run: [
    {
      on: 'audio.field',                    // Capability domain (case-normalized across all layers)
      op: 'bind',                           // Operation verb (validated against the on x op matrix)
      target: 'example_pack:demo_block',
      params: {
        range: '$vars.effectRadius',        // Dimensioned variable reference
        fadeIn: '$vars.fadeInTime'
      }
    }
  ]
})

if (!checkRes.valid) {
  console.warn('[Epiphy V7] Validation failed: ' + checkRes.errors.join('; '))
}
```

> [!NOTE]
> **Current executor rollout status**: The V7 base (parser, validator, two-phase loader with rollback replay, atomic revocation, and `EpiphyNative` hooks) is ready now for `validateV7Program(...)`. Concrete 2D/3D/audio `V7CapabilityExecutor` implementations will be wired per module in upcoming milestones — calling `loadV7Programs(...)` before an executor is registered fails explicitly with `EXECUTOR_NOT_REGISTERED` instead of silently dropping steps.

---

## Project Structure & Core Subsystem Architecture

```text
.
├── AGENTS.md                 # AI collaboration charter (mechanism-first workflow, neutral comment, telemetry, 4 Mixin rules & clean-break policy)
├── epiphy-api/               # Thin public contracts (zero Minecraft/Forge dependencies, free of heavy compiler implementations)
│   └── dev.epiphy.api.*      #   V7 declarative base & object_model@1 (v7.*), ControlBusSpi & DirectCoreWindow (bus.*), Epiphy Object Model / EOM contracts (objectmodel.*), PROTO v6 contracts, BoundedCache, TrackInterpolator, PlaneRayProjector
├── epiphy-object-model/      # Epiphyllum oxypetalum [昙] (Epiphy Object Model / EOM): standalone pure-JVM 5-tier arbitration, Kahn DAG compiler, cold MI flattener & fault circuit-breaker (embedded into base JARs)
├── epiphy-core/              # Core infrastructure subproject (modId: epiphy; fused with epiphy-object-model to form minimal core-lite)
│   ├── src/main/             #   AtomicJsonStore, EpiphyDataManager, Async Log, Pluggable Config Hub, 5-Tuple Telemetry Aggregator, Shader Registry, Audio Accessors, handshake-isolated CoreKernelBridge
│   └── src/compat/           #   EpiphyKubeJSPlugin exposing governed `EpiphyNative` (-Depiphy.devMode=true gate, 6-state capability policy, V7 & EOM entrypoints)
├── epiphy-bus/               # Standalone Control Bus subproject (fused with epiphy-core + epiphy-object-model at build time into governed core-bus)
│   └── src/main/             #   GovernedControlBus, NativePermissionValve & external revocation tombstones, post-prepare non-empty ForeignMixinAuditor
├── epiphy-surface2d/         # Standalone peer module (modId: epiphy_surface2d, EOM-guarded feature Mixins, runs unmodified on both core-bus and core-lite)
│   ├── src/main/             #   NativeTextBatchEngine, FboCachePool & SurfaceFboCompositor, Forge GUI/Screen hooks + EOM-guarded Mixins, Masked Fill, World-Plane Raycast
│   └── src/compat/           #   ModernUiGlyphCaptureBackend for optional ModernUI SDF glyph capture
├── epiphy-fx3d/              # Standalone peer module (modId: epiphy_fx3d, native fx3d.item V7 executor & EOM-guarded Mixin, runs unmodified on both core-bus and core-lite)
│   └── src/main/             #   NativeItem3DEngine (4-slot reentrant buffer + bounded LRU RenderType cache + declarative Material registry), Fx3DItemV7Executor, ProceduralItemMeshBuilder, NativeWorld3DBatchRenderer
├── epiphy-bundle/            # Assembly subproject producing core-bus, core-lite, and the single-JAR bundle (core-bus + surface2d + fx3d + mixinextras via Forge Jar-in-Jar)
└── docs/                     # PROTO v6 Schema (proto_v6_schema.json), roadmaps, migration plan (§5.4 shader-pack layering & §5.5 V7 base spec) & historical archives
```

### Core Subsystem Mechanics & Known Boundaries

1. **Storage, Config, Logging & Diagnostics (`epiphy-core` · `dev.epiphy.core.*`)**
   - **`AtomicJsonStore<T>`**: Writes to a sibling `.tmp` file with `FileChannel.force(true)` before atomic replacement; distinguishes "missing" from "corrupt"; restores from `.bak` on primary corruption, or quarantines as `.corrupt.<ts>.bak` with a `corruptLocked` write guard when both fail (single-process scope, no cross-process lock).
   - **`EpiphyDataManager` & `EpiphyConfig`**: Manages `<gameDir>/epiphy-data/` and `<gameDir>/config/epiphy-*.toml`, blocks security configs inside `saves/<world>/`, and auto-forks external directories when copied saves are detected via `epiphy_world_id.json` vs `meta.json`.
   - **`EpiphyLogEngine`, `EpiphyDebugHub` & `EpiphyRenderPerfReporter`**: Bounded-queue daemon writer with time-window log folding, world-scoped log switching, `RollingNanoSampler`, fault-isolated health providers, and 5-tuple 512-frame P50/P95/Max CPU submission report export (`epiphy-data/logs/render-perf-report.md`).
   - **Unified Capability Registry & V7 Runtime**: `EpiphyModuleRegistry` and `EpiphyBridgeRegistry` share strongly-typed `AcceleratorDomain` / `V7Capability` identifiers normalized via `Locale.ROOT` lowercase; `V7ProgramRuntime` stages inside its lock and dispatches outside its lock with `reloadAll` snapshot replay on failure.
2. **2D Surface & Rich Text Module (`epiphy-surface2d` · `dev.epiphy.surface2d.*`)**
   - **`NativeTextBatchEngine`**: Deduplicates glyph capture within each render frame (refreshed across frames to track dynamic font atlas packing and resize), computes per-character offsets in Java, buckets submissions by `RenderType`, supports 4 outline quality tiers, and adapts to ModernUI SDF when present.
   - **`FboCachePool` & `SurfaceFboCompositor`**: 32px-aligned `TextureTarget` off-screen pooling with premultiplied alpha (`GL_ONE, GL_ONE_MINUS_SRC_ALPHA`) and `finally` main-target rebinding (safe in 2D HUD/Screen passes; shader-pack world-plane FBO policy documented in [`docs/native-mod-migration-plan.md`](docs/native-mod-migration-plan.md) §5.4).
   - **GUI Layer Hooks & Texture Remapping**: Container background/foreground and general `Screen` passes hook Forge events (`ContainerScreenEvent` / `ScreenEvent`), normalizing `Foreground` back to absolute screen coordinates inside an isolated `pushPose / popPose`; only per-slot underlay/overlay keeps a lightweight `AbstractContainerScreenSlotMixin`; `GuiGraphicsMixin` scopes `innerBlit` texture remaps per active `Screen` instance.
3. **3D Item & World Effects Module (`epiphy-fx3d` · `dev.epiphy.fx3d.*`)**
   - **`NativeItem3DEngine` & `NativeItem3DBridge`**: Renders declarative 3D item layers via vanilla `ShaderInstance` and a 4-slot reentrant isolated `BufferSource` pool without breaking shared container slot batching; uses a bounded LRU `RenderType` cache (cap 256) and exposes controlled declarative `registerMaterial(id, spec)` presets without raw `RenderStateShard` callbacks.
   - **`NativeWorld3DBatchRenderer`**: Pre-baked bounded unit circle/sphere template caches and 64-entry linearly interpolated helices, aligned to `DefaultVertexFormat.NEW_ENTITY` and vanilla emissive shaders for compatibility with vanilla and Oculus / Monocle shader pipelines.
4. **Client Audio Accessors & In-Game Config UI (`epiphy-core` · `dev.epiphy.client.*`)**
   - Compile-time Mixin `@Accessor` hooks into `SoundEngine` channels and `AbstractSoundInstance` pause `minecraft:` background music during managed playback; `EpiphyConfigScreen` automatically aggregates config sections contributed by installed peer modules.

---

## Runtime Requirements & Verification Gates

- **Required**: `Minecraft 1.20.1` · `Forge 47.2.20+` · `Kotlin for Forge 4.12.0+` · `Sinytra MixinBooster 0.1.3+` (`MixinExtras` is embedded via Jar-in-Jar)
- **Optional Soft-Compat**: `KubeJS 2001.6.5+` · `ModernUI` · `Curios API`

### Build & Automated Checks (JDK 17)
```bash
./gradlew check build
```

`check` runs automated verification across all seven subprojects (including `epiphy-object-model:test` and `epiphy-bus:test`):
1. `epiphy-api:test` (`ProtoV6ContractAndAliasTest`, `ApiPrimitivesAndPlaneRaycastTest`, `V7ProgramBaseTest`): Validates PROTO v6 schema/aliases, SemVer 2.0 pre-release ordering, module capability contracts, and the V7 base (typed quantities, API/IR isomorphism, missing-executor rejection, `STATIC`/`RUNTIME` separation, unlocked dispatch deadlock check, `reloadAll` rollback replay, `$locals`/`$vars` escape guards, cross-layer case normalization, `V7Capability` matrix binding, and vocab/cost quotas);
2. `epiphy-core:test` (`EngineeringCharterGuardTest`, `CoreInfrastructureRobustnessTest`, `ClientSubsystemsRegressionTest`, `BytecodeSafetyGuardTest`): Enforces dynamic reverse case-isolation, neutral comment/doc tone, Mixin compatibility rules, file I/O fault injection, `requireAccelerator` & `checkCapabilityAvailability` diagnostics, `PoseStackWatermark` empty-stack recovery, audio monotonic stop tracking, and Dedicated Server bytecode safety;
3. `epiphy-surface2d:test` (`Surface2DModuleRegressionTest`): Verifies `Screen`-isolated texture remaps, atlas bucketing, and embedded `rhino-forge` JS-vs-Native equivalence across shake styles, `typewriter` merged slicing, `outline` quality tiers & color inheritance, and `fade` (`split`/`blur`) cutoffs;
4. `epiphy-fx3d:test` (`Fx3DModuleRegressionTest`): Verifies 4-slot reentrant item buffers, declarative material presets, bounded `renderTypeCache`, `acquireWorldBuffer` `NEW_ENTITY` vertex format alignment, 64-entry interpolated `emitHelix`, and JS-vs-Native item 3D fingerprint parity;
5. Packaging & architecture gates (`verifyNoBundledKotlin`, `verifySurface2DJar`, `verifyFx3DJar`, `verifyModularArchitectureAndBundle`): Verifies zero bundled `kotlin/`/`kotlinx/` stdlib classes, JPMS zero split-packages, zero horizontal peer coupling, `mods.toml` dependencies, complete Mixin `refmap` entries, strict UTF-8 decoding, and valid `epiphy-bundle` Jar-in-Jar assembly.

---

## Authors & License

- **Epiphy-iLLUMs**: Creator, Gameplay Design, Lead Maintainer; core architecture, feature design & implementation.
- **Gemini 4 series** / **Claude 5.5 series**: Architecture Collaboration, Implementation & Optimization.
- **DeepSeek**: Mascot.

Licensed under **RAL 1.6 (Reciprocal Attribution License 1.6)** — see [`LICENSE.md`](LICENSE.md) for the authoritative Chinese text.

> [!TIP]
> **No License Declaration Required for Downstream KubeJS `.js` Scripts**  
> Because KubeJS `.js` scripts are inherently distributed as plain source files directly downloaded to players' computers, **downstream `.js` scripts built on KubeJS and Epiphy components do NOT need to declare a license**.
