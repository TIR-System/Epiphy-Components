# Epiphy (`epiphy`) — Modular Audiovisual & Server Infrastructure Mod for Minecraft 1.20.1

[中文 (默认)](README.md) · [English](README_EN.md) · [AI Engineering Charter](AGENTS.md) · [Native Mod Migration Plan](docs/native-mod-migration-plan.md) · [Rendering Subsystem Spec](docs/rendering-subsystem-roadmap.md) · [LLM Handover Guide](README-LLM.md) · [License (RAL 1.6)](LICENSE.md)

A modular native mod suite (**Kotlin 2.2.21 + Java 17**) built for **Minecraft 1.20.1 · Forge 47.2+ · Kotlin for Forge 4.12.0+ · Sinytra MixinBooster**, supporting both **standalone per-module installation** and **single-JAR bundled distribution (`epiphy-bundle`)**.  
Provides the V7 declarative protocol & typed API base, a 2D/3D presentation pipeline, off-screen FBO cache pools, Forge GUI/Screen layer hooks with slot sandwich Mixins, `Screen`-isolated `innerBlit` texture remapping, native 3D item rendering layers without `CodeChickenLib`, compile-time Mixin `@Accessor` OpenAL 3D audio controls, an extensible in-game configuration hub, and an external JSON storage base with backup recovery and save-copy fork detection.

> [!IMPORTANT]
> **Branch Layout & Compatibility Policy**
> 1. **Legacy Pure-KubeJS Archive**: Transitional pure-KubeJS scripts and V8 sandbox tests are archived on the **`legacy-kubejs`** branch (tag `v6.3.0-kubejs-eol`). **`main` is the primary repository for the native mod suite.**
> 2. **No Coexistence Period & One-Way Upgrade**: Once the native mod releases, the pure KubeJS version enters **EOL** (no Maintenance LTS). **Downgrading data from the native mod back to legacy KubeJS scripts is NOT guaranteed** — please back up saves and `epiphy-data/` beforehand.
> 3. **Calling Native Modules from KubeJS**: When KubeJS is installed, `epiphy-core` exposes the `EpiphyNative` gateway (with fail-fast `require*` diagnostics and optional `get*` probes). Calling native mod APIs from KubeJS scripts remains a supported scripting workflow.
> 4. **Temporary V6 Mapping Notice**: Legacy **PROTO v6** declarations are temporarily bridged into the single V7 core through a **standalone front-end mapping layer** for a multi-version transition period, rather than maintaining two divergent engines. Once migration stabilizes, the v6 mapping adapter will be removed (enable `deprecationWarnings` in config to inspect migration notices).
> 5. **Forge Only**: Targets `Forge 47.2+` and `Kotlin for Forge`. **No Fabric version is planned.**

---

## Project Structure & Core Modules

```text
.
├── AGENTS.md                 # AI collaboration charter (mechanism-first workflow, neutral comment, telemetry & Mixin rules)
├── epiphy-api/               # Public contracts & pure JVM primitives (zero Minecraft/Forge dependencies)
│   └── dev.epiphy.api.*      #   V7 declarative base (v7.*), PROTO v6 contracts, AcceleratorDomain, EpiphyModuleRegistry, BoundedCache, TrackInterpolator, PlaneRayProjector, SPIs
├── epiphy-core/              # Shared infrastructure core mod (modId: epiphy)
│   ├── src/main/             #   AtomicJsonStore, EpiphyDataManager, Async Log, Pluggable Config Hub, 5-Tuple Telemetry Aggregator, Shader Registry, Audio Accessors, shared V7ProgramRuntime
│   └── src/compat/           #   EpiphyKubeJSPlugin exposing `EpiphyNative` (require* diagnostics, capability availability & V7 entrypoints)
├── epiphy-surface2d/         # Standalone peer module (modId: epiphy_surface2d, depends on api + core)
│   ├── src/main/             #   NativeTextBatchEngine, FboCachePool & SurfaceFboCompositor, Forge GUI/Screen hooks + Slot Mixin, Masked Fill, World-Plane Raycast
│   └── src/compat/           #   ModernUiGlyphCaptureBackend for optional ModernUI SDF glyph capture
├── epiphy-fx3d/              # Standalone peer module (modId: epiphy_fx3d, depends on api + core)
│   └── src/main/             #   NativeItem3DEngine (4-slot reentrant buffer + bounded RenderType cache + declarative Material registry), ProceduralItemMeshBuilder, NativeWorld3DBatchRenderer
├── epiphy-bundle/            # Single-JAR bundle artifact (packs core + surface2d + fx3d + mixinextras via native Forge Jar-in-Jar)
└── docs/                     # PROTO v6 Schema (proto_v6_schema.json), roadmaps, migration plan (§5.4 shader-pack layering & §5.5 V7 base spec) & archives
```

---

## V7 Declarative Protocol & API Base (`dev.epiphy.api.v7`)

V7 exposes a **strongly-typed API frontend** (`V7Program.create(...)`) for mod/script authors and compiles down to an **untrusted-input-verifiable pure-data IR (`V7ProgramManifest`)** for engine validation, networking, and future DataPack JSON loading.

- **Capabilities as primitives, outcomes as presets**: Specific visual forms (e.g. a 3-plane orthogonal flare) are registered as presets over a general capability (`fx3d.point_instance`) rather than named as standalone capabilities.
- **No module release versions in syntax, no manual `requires`**: Dependencies are inferred automatically from `run[].on` and `define.presets[].capability` and resolved against the module capability registry using exact major-version matching (unique supported major binds automatically; multi-major providers require explicit `<capability>@<major>`).
- **Namespace isolation & private reference guards**: `locals` are private to the manifest (`$locals.*`, with cycle detection); `define` exports require `<owner>:` prefixes, reject cross-owner overwrites and private `$locals.*` / `$vars.*` references, honor `onConflict` (`REJECT` / `REPLACE`), and revoke atomically by `sourceProgramId`.
- **Typed physical quantities & quotas**: Supports dimensioned values (`"30 block"`, `"20 tick"`, `"1000 ms"`, `"90 deg/s"`, `"32 px@64"`, `"#E89B24"`) with fixed per-second `rateBase: "s"`, lossless intra-dimension conversion, cross-dimension rejection, explicit `STRING` text guards, `tier`/`lifeMode` vocabularies, and `cost` quotas (`<= 24` per step, `<= 600` per manifest).
- **Two-phase loading with unlocked dispatch & rollback replay**: Phase 1 stages and validates inside the state lock (verifying registered executors on `loadBatch`/`reloadAll`); Phase 2 dispatches outside the lock, separating `STATIC_LOAD` (`applyStatic`) from `RUNTIME_DISPATCH` (`registerRuntimeTemplate`, explicitly invoked later via `triggerRuntimeSteps`), with snapshot restore and previous-program replay if `reloadAll` fails mid-dispatch.

```kotlin
val manifest = V7Program.create(owner = "example_pack", programId = "demo_prog") {
    defineMaterial("flare_mat", mapOf("texture" to "epiphy:textures/effect/star_flare.png", "blend" to "additive"))
    definePreset("cross3_flare", V7Capability.FX3D_POINT_INSTANCE.id, mapOf("shape" to "cross3", "mat" to "example_pack:flare_mat"))
    variable("effectRadius", V7Values.blocks(30.0))
    step(on = V7Capability.AUDIO_FIELD.id, op = "bind", target = "example_pack:demo_block", params = mapOf("range" to "\$vars.effectRadius"))
    step(on = V7Capability.SURFACE2D_HUD.id, op = "open", target = "hud", params = mapOf("duration" to "3000 ms", "text" to "Ready"))
}
```

From KubeJS, use `EpiphyNative.checkCapability(id, major?)`, `EpiphyNative.validateV7Program(raw)`, `EpiphyNative.loadV7Programs(list)`, `EpiphyNative.triggerV7RuntimeSteps(programId, ctx?)`, and `EpiphyNative.revokeV7Program(programId)`. *(Note: the V7 runtime base and static validator are ready now; concrete 2D/3D business executors will be wired per module in upcoming milestones — calling `loadV7Programs` before a capability's executor is registered fails explicitly instead of silently dropping steps.)*

---

## Runtime Requirements & Building

- **Required**: `Minecraft 1.20.1` · `Forge 47.2.20+` · `Kotlin for Forge 4.12.0+` · `Sinytra MixinBooster 0.1.3+` (`MixinExtras` is embedded via Jar-in-Jar)
- **Distribution**: Install either the single-file `epiphy-<ver>-bundle.jar` or standalone `epiphy` + `epiphy-surface2d` / `epiphy-fx3d` jars as needed
- **Optional Soft-Compat**: `KubeJS 2001.6.5+` · `ModernUI` · `Curios API`

### Build & Verification Gates (JDK 17)
```bash
./gradlew check build
```

`check` runs automated verification across all five subprojects:
1. `epiphy-api:test` (`ProtoV6ContractAndAliasTest`, `ApiPrimitivesAndPlaneRaycastTest`, `V7ProgramBaseTest`): Validates PROTO v6 schema/aliases, SemVer 2.0 pre-release ordering, module capability contracts, and the V7 base (typed quantities, API/IR isomorphism, missing-executor rejection, `STATIC`/`RUNTIME` separation, unlocked dispatch deadlock check, `reloadAll` rollback replay, `$locals`/`$vars` escape guards, cross-layer case normalization, `V7Capability` matrix binding, and vocab/cost quotas);
2. `epiphy-core:test` (`EngineeringCharterGuardTest`, `CoreInfrastructureRobustnessTest`, `ClientSubsystemsRegressionTest`, `BytecodeSafetyGuardTest`): Enforces reverse case-isolation, neutral comment/doc tone, Mixin compatibility rules, file I/O fault injection, `requireAccelerator` & `checkCapabilityAvailability` diagnostics, `PoseStackWatermark` empty-stack recovery, audio monotonic stop tracking, and Dedicated Server bytecode safety;
3. `epiphy-surface2d:test` (`Surface2DModuleRegressionTest`): Verifies `Screen`-isolated texture remaps, atlas bucketing, and JS-vs-Native equivalence across shake styles, `typewriter` merged slicing, `outline` quality tiers & color inheritance, and `fade` (`split`/`blur`) cutoffs;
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
