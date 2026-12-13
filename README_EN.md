# Epiphy (`epiphy`)

**Modular audiovisual & server infrastructure mod suite for Minecraft 1.20.1**

Built for **Minecraft 1.20.1 · Forge 47.2.20+ · Kotlin for Forge 4.12.0+ · Sinytra MixinBooster** (Kotlin 2.2.21 + Java 17). Install it as one bundled JAR, or pick individual modules.

| I want to… | Start here |
| :--- | :--- |
| Drop into a modpack or server | [Installation](#installation) · [Compatibility & lifecycle](#compatibility--lifecycle) · [Modpack & server quick reference](#license-quick-reference-modpack-makers-server-operators--mod-developers) |
| Call features from KubeJS, DataPacks or Kotlin/Java | [V7 declarative API](#v7-declarative-api) · [KubeJS gateway](#example-2-kubejs-script-long-term-supported) |
| Write managed Mixins in a feature module | [EOM managed object model](#eom-managed-object-model--mixin-governance) · [EOM guide](docs/eom-guide-and-examples.md) |
| Understand architecture & roadmaps | [Architecture at a glance](#architecture-at-a-glance) · [Control-bus spec](docs/control-bus-architecture-proposal.md) · [Next-stage roadmap](docs/next-stage-evolution-roadmap.md) · [2D GUI takeover roadmap](docs/surface2d-gui-takeover-and-v7-preset-roadmap.md) |
| Contribute | [Contributing & release lifecycle](CONTRIBUTING.md) · [Build & gates](#build--automated-gates) · [AI collaboration charter](AGENTS.md) · [Engineering charter](.agent/rules/epiphy-engineering-charter.md) |

[中文](README.md) · [Contributing & releases](CONTRIBUTING.md) · [Next-stage roadmap](docs/next-stage-evolution-roadmap.md) · [2D GUI takeover roadmap](docs/surface2d-gui-takeover-and-v7-preset-roadmap.md) · [LLM handover guide](README-LLM.md) · [License (RAL 1.6)](LICENSE.md) · [Ecosystem Addendum (RAL-ECO-MC)](LICENSE-ECO-MC.md)

---

## Feature Overview

| Area | What it provides | Module |
| :--- | :--- | :--- |
| **2D surfaces & UI** | Screen danmaku and custom panels, per-character rich-text animation (optional ModernUI SDF outlines), physical-resolution offscreen FBO compositing, container slot overlays, in-world floating panels, plus the `Num Lock` console and Studio exporter | `epiphy-surface2d` |
| **3D items & world effects** | 3D item layers without `CodeChickenLib` (custom materials, shaders & procedural meshes) and batched world-space rings / spheres / helices aligned to vanilla and common shader pipelines | `epiphy-fx3d` |
| **Spatial audio** | Server sound-field scheduling, block/entity anchors & cluster merging, streaming WAV/OGG/MP3/FLAC decode & 3D OpenAL channel control, vanilla music ducking, `audio.field@1` executor & `/epiphy audio` | `epiphy-audio` |
| **Server spatial operations** | Server-only, zero-Mixin, zero-reflection budgeted spatial batching (fluid purge, weighted block replacement, surface contours, crater carving, `.nbt` structure placement & undo rollback), `world.ops@1` executor & `/epiphy worldops` | `epiphy-worldops` |
| **Storage, assets & diagnostics** | External atomic JSON storage with copied-save forking, `shared-assets/` content-addressed asset distribution, server-wide block tracker, rate-limited async logging, DataPack V7 auto-loading & performance reports | `epiphy-core` |
| **Governance & extension** | Control bus with tri-state permission valve (`/epiphy` command hub), V7 declarative protocol, pure Java 17 zero-dependency EOM managed object model, 5-tier Mod-attributed zero-classload Mixin coexistence graph | `epiphy-bus` · `epiphy-object-model` · `epiphy-api` |
| **KubeJS integration (long-term supported)** | Governed facades `EpiphyNative`, `EpiphyMath`, `EpiphyControlBus` and pure-data module facades exposed automatically when KubeJS is installed; calling native mod features from KubeJS is long-term supported and contributions / feedback are welcome | `compat` source sets of `epiphy-core` · `epiphy-bus` |

---

## Installation

**Required**: `Minecraft 1.20.1` · `Forge 47.2.20+` · `Kotlin for Forge 4.12.0+` · `Sinytra MixinBooster 0.1.3+` (`MixinExtras` is bundled)  
**Optional soft dependencies** (enabled automatically when present): `KubeJS 2001.6.5+` · `ModernUI` · `Curios API`

| Mode | Files in `mods/` | When to use |
| :--- | :--- | :--- |
| **Bundle** | `epiphy-<version>-bundle.jar` | Install everything at once (`core-bus` + Surface2D + 3DFX + Audio + WorldOps) |
| **Per module** | One base: `epiphy-<version>-core-bus.jar` (with control bus and permission governance) or `epiphy-<version>-core-lite.jar` (minimal base without governance); then add `epiphy-surface2d` / `epiphy-fx3d` / `epiphy-audio` / `epiphy-worldops` as needed (plus standalone pure-Java `epiphy-<version>-object-model.jar`) | Dedicated servers, partial setups |

> [!NOTE]
> `core-bus` and `core-lite` share `modId = "epiphy"`, so install only one. Feature modules run on either base without separate builds.

---

## Compatibility & Lifecycle

> [!IMPORTANT]
> 1. **Forge only**: no Fabric version is planned.
> 2. **V7 as sole native protocol**: `dev.epiphy.api.v7.*` is the single declarative protocol SSOT across the codebase; historical `PROTO v6` documentation is archived under `docs/archive/proto_v6_schema.json` without legacy script-era adapters in native modules.
> 3. **Per-component localization merged via Control Bus**: all command outputs, error notices, and UI labels live in each component's own `assets/<modid>/lang/{en_us,zh_cn}.json` and merge into `ControlBusSpi.textCatalog` (`BusTextCatalog`) with zero hardcoded single-language strings in source code.
> 4. **The KubeJS-script feature edition is formally EOL, while calling this native mod from KubeJS is long-term supported**:
>    - **EOL (unmaintained)**: The legacy pure-KubeJS script edition that implemented Epiphy components in `.js` scripts is archived on the `legacy-kubejs` branch (tag `v6.3.0-kubejs-eol`) with no coexistence period or maintenance. **Downgrading data back to the script edition is not guaranteed** — back up saves and `epiphy-data/` before upgrading.
>    - **Long-term supported (contributions & feedback welcome)**: With this native mod installed, **calling Epiphy's native mod APIs from KubeJS scripts (`EpiphyNative` / `EpiphyControlBus` / V7) is an officially supported long-term workflow and welcomes contributions and feedback** — unless KubeJS itself ceases to be a mainstream scripting tool for newer Minecraft versions.

### Release Channels (see [`CONTRIBUTING.md`](CONTRIBUTING.md))

| Channel | Version / Tag pattern | Audience & compatibility expectations |
| :--- | :--- | :--- |
| **Stable (`Release`)** | `X.Y.Z` / `vX.Y.Z` | Players, public modpacks & production servers; passes all automated gates plus core in-game checks with backward compatibility on Stable surfaces |
| **Release Candidate (`RC` / `Pre-release`)** | `X.Y.Z-rc.N` | Modpack authors & final verifiers preparing to upgrade; feature-frozen, critical bugfixes only |
| **Public Beta (`Beta`)** | `X.Y.Z-beta.N` | Early-adopter modpack authors & testers; milestone features complete and gate-verified, while Experimental surfaces may still evolve |
| **Early Alpha (`Alpha`)** | `X.Y.Z-alpha.N` | Developers & early testers; curated checkpoint with basic smoke checks (**slightly safer than `Nightly Build`**), no compatibility guarantee — back up first |
| **Nightly Build** | `X.Y.Z-nightly.<date>.<sha>` | Core developers & advanced testers; automated snapshots from `main` with **no stability, compatibility, or save-readability guarantee** — back up saves and `epiphy-data/` first |

---

## V7 Declarative API

V7 puts 2D, 3D, audio, server spatial batching and object-model declarations under one set of rules. Mods call a **strongly-typed Kotlin / Java API**; modpacks ship **vanilla DataPack JSON** or pass **plain configuration objects from KubeJS**. All three go through the same static validator and two-phase loader.

| Design rule | What it means for you |
| :--- | :--- |
| **Values carry units** | Distances `"30 block"` / `"12 px@64"`, durations `"20 tick"` / `"1000 ms"`, angular speed `"90 deg/s"`, colors `"#E89B24"`; matching dimensions convert automatically, and a duration in a distance field fails at load time |
| **Dependencies by capability** | Name the capability a step uses (e.g. `fx3d.item`); the loader infers dependencies and checks capability major versions, so no hand-written `requires` |
| **Private vs. exported** | File-local helpers go in `locals` (`$locals.*`); shared definitions go in `define` (forced `<owner>:` namespace, no cross-owner overwrite, revoked per manifest) |
| **Static vs. runtime** | Binding layers to an item or audio to a block applies on load; danmaku and world effects register as templates and run only when triggered |
| **Results as presets, mechanisms as capabilities** | A 3-plane star flare is a preset of the general `fx3d.point_instance` capability, not a capability of its own |

### Entry Points & Hot Reload

V7 manifests share one validation and dispatch pipeline across three long-term supported official entry points:
1. **Vanilla DataPack auto-loading**: place `.json` manifests under `data/<namespace>/epiphy_v7/<file>.json` for automatic loading and `/reload` updates without extra glue scripts;
2. **KubeJS script gateway (long-term supported · contributions & feedback welcome)**: both `core-bus` and `core-lite` support `EpiphyNative.submitV7Program(...)` and idempotent `EpiphyNative.upsertV7Program(...)` (`core-bus` also provides `EpiphyControlBus.upsertV7(...)`), allowing `/kubejs reload` without duplicate `programId` rejections;
3. **Strongly-typed Kotlin / Java API**: construct via `V7Program.create(...)` and submit with `loadBatch` / `upsertBatch` / `reloadAll`.

### Capability executors

All native module capabilities have registered executors. When running a partial per-module setup without a required module, manifest loading returns `EXECUTOR_NOT_REGISTERED` instead of silently dropping steps.

| Capability | Executor |
| :--- | :--- |
| `object_model@1` | Registered (`epiphy-core`, active when `epiphy-object-model` is present) |
| `fx3d.item` · `fx3d.world` | Registered (`epiphy-fx3d`) |
| `fx3d.point_instance` | Preset only. Declare it in `define.presets` and consume it through `fx3d.world`. |
| `surface2d.hud` · `surface2d.block` | Registered (`epiphy-surface2d`) |
| `audio.field` | Registered (`epiphy-audio`) |
| `world.ops` | Registered (`epiphy-worldops`) |

### Example 1: Strongly-typed Kotlin / Java API

```kotlin
// A V7 manifest owned by "example_pack"; programId lets you trigger runtime templates or revoke as a unit
val manifest = V7Program.create(owner = "example_pack", programId = "demo_prog") {

    // 1. Local material: visible only inside this manifest
    localMaterial("ribbon_glow", mapOf(
        "texture" to "epiphy:textures/effect/glow_ribbon.png",
        "blend" to "additive"
    ))

    // 2. Exported as "example_pack:flare_mat"; define entries cannot reference $locals.* / $vars.*
    defineMaterial("flare_mat", mapOf(
        "texture" to "epiphy:textures/effect/star_flare.png",
        "blend" to "additive"
    ))

    //    A concrete shape registered as a preset of fx3d.point_instance
    definePreset("cross3_flare", V7Capability.FX3D_POINT_INSTANCE.id, mapOf(
        "shape" to "cross3",                // quad / cross2 / cross3 / octa
        "mat" to "example_pack:flare_mat"
    ))

    // 3. Shared defaults and runtime-only envelope defaults
    commonDefaults(namespace = "example_pack", group = "demo_group")
    runtimeDefaults(
        tier = "high",                      // low / normal / high / critical / system
        lifeMode = "timed",                 // timed / persistent / manual / channel / once / active / screen_session
        priority = 8,
        cost = 2                            // <= 24 per step, <= 600 runtime total per manifest
    )

    // 4. Dimensioned variables, checked where referenced
    variable("effectRadius", V7Values.blocks(30.0))
    variable("fadeDur", V7Values.ticks(20.0))

    // 5. Steps (uniform shape: on / op / target / meta / params)

    // [static] bind 3D layers to an item on load
    step(
        on = V7Capability.FX3D_ITEM.id,
        op = "bind",
        target = "example_pack:demo_tool",
        params = mapOf("mat" to "\$locals.materials.ribbon_glow")
    )

    // [static] bind a periodic 2D surface broadcast to a block
    step(
        on = V7Capability.SURFACE2D_BLOCK.id,
        op = "bind",
        target = "example_pack:demo_block",
        params = mapOf(
            "radius" to "\$vars.effectRadius",
            "interval" to "\$vars.fadeDur",
            "title" to "Local energy surge"
        )
    )

    // [runtime] registered as a template on load; nothing pops up yet
    step(
        on = V7Capability.SURFACE2D_HUD.id,
        op = "open",
        target = "hud",
        meta = mapOf("includeOnce" to true),
        params = mapOf(
            "duration" to "3000 ms",
            "text" to "System ready"          // explicitly STRING, never parsed as a color
        )
    )
}

val report = runtime.loadBatch(listOf(manifest))                               // two-phase load, rolls back on failure
runtime.triggerRuntimeSteps("demo_prog", mapOf("source" to "player_interact")) // run runtime templates on an event
runtime.revokeProgram("demo_prog")                                             // revoke as a unit
```

### Example 2: KubeJS Script (Long-Term Supported)

```js
// 1. Check capability availability (module & executor presence)
//    AVAILABLE / MODULE_MISSING / CLIENT_ONLY_ON_SERVER / EXECUTOR_NOT_REGISTERED / VERSION_MISMATCH / NOT_BOOTSTRAPPED
var status = EpiphyNative.checkCapability('fx3d.item', 1)

// 2. Optional direct facade probe (direct-access permission: available on core-lite / -Depiphy.devMode=true; returns null on core-bus — use V7 in step 3)
var item3d = EpiphyNative.getItem3D()
if (item3d == null) {
  // Under governed core-bus, submit V7 manifests or EpiphyControlBus.submitV7(...) instead of calling requireItem3D()
}

// 3. Idempotent submission or dry-run validation (upsertV7Program works across /kubejs reload; validateV7Program checks syntax/units/refs only)
var checkRes = EpiphyNative.validateV7Program({
  format: 7,
  owner: 'example_pack',
  defaults: {
    common: { namespace: 'example_pack', group: 'demo_group' },
    vars: { effectRadius: '30 block', fadeInTime: '20 tick' }
  },
  run: [
    {
      on: 'audio.field',
      op: 'bind',
      target: 'example_pack:demo_block',
      params: { range: '$vars.effectRadius', fadeIn: '$vars.fadeInTime' }
    }
  ]
})
if (!checkRes.valid) {
  console.warn('[Epiphy V7] validation failed: ' + checkRes.errors.join('; '))
}
```

> Equivalent JSON manifests can also be dropped directly into vanilla DataPacks at `data/<namespace>/epiphy_v7/<file>.json` for automatic `/reload` updates.

> [!TIP]
> **Semantic layers**:
> - **Capability availability ≠ direct engine access**: `checkCapability(...) == 'AVAILABLE'` only reports module/executor presence. On the `core-bus` base (including the default `bundle` JAR), `EpiphyNative.get*` returns `null` and `require*` throws `SecurityException` by default. Submit manifests via `EpiphyNative.submitV7Program(...)` / `upsertV7Program(...)` (available on both `core-lite` and `core-bus`) or `EpiphyControlBus.upsertV7(...)` (use `-Depiphy.devMode=true` only for local debugging, or check `EpiphyNative.isDirectEngineAccessAllowed()`).
> - **Dry-run validation ≠ runtime loading**: `validateV7Program(...)` checks schema and dimensional contracts even when a capability executor is not yet registered; `loadV7Programs(...)` / `upsertV7Programs(...)` enforce executor registration and bus permission gates.

### `/epiphy` Command Hub & Interactive Console

- **Unified commands**: parsed and suggested via `V7FlatSpecParser`, covering `/epiphy help`, `auth` (tri-state permissions & fine-grained `AUTHORIZED` grants), `debug` (`log` & `renderperf`), `surface2d` (alias `danmaku`), `fx3d`, `audio`, and `worldops` (`purge` / `sweep` / `replace` / `contour` / `carve` / `structure` / `undo` / `cancel` / `list` / `status`).
- **Interactive console & topology graphs**: press `Num Lock` (default) or run `/epiphy surface2d panel` to open `EpiphyControlPanelScreen` (all module config buttons upgrade automatically). Built-in views inspect EOM managed injection chains and the Mixin host coexistence graph with 5-tier Mod attribution, zero-classload ASM method details, node dragging, hide/restore, and an expandable inspector.
- **Standalone Visual Studio Workbench**: open `EpiphyStudioScreen` from the Overview page or `/epiphy surface2d studio` (automatically read-only under quarantine mode). Covers all 8 capability targets (`surface2d.hud`, `surface2d.block`, `fx3d.world`, `fx3d.point_instance`, `fx3d.item`, `audio.field`, `world.ops`, `object_model`) with built-in HSVA color picker, block/item picker, 3-source audio browser, world-passthrough 2D drag canvas, 3D mini previews, external draft storage, and round-trip V7 JSON / `define` preset / flat command / KubeJS snippet import/export.

---

## EOM: Managed Object Model & Mixin Governance

**Epiphyllum oxypetalum [昙]** (engineering name **Epiphy Object Model / EOM**) is a governance and composition layer on top of Mixin and MixinExtras. It does not replace Mixin syntax; it gives every injection point an identity, conflict rules and a fault switch, plus an object model that is evaluated only at load time.

### What it solves

| Common pain with raw Mixin | What EOM does |
| :--- | :--- |
| When several mods touch the same spot, one integer `priority` decides both "who wins" and "who runs first" | **Admission separated from ordering**: sovereignty, intrusiveness and arbitration weight decide who is admitted; explicit `before` / `after` topology decides order |
| One injector that keeps throwing takes down the whole feature | **Per-method circuit breaker**: each injector has its own switch slot and fault counter; only that method is disabled after repeated failures, and paired hooks can share a `faultGroup` |
| No way to turn a patch off at runtime | **Runtime revocation**: the control bus can revoke a node or a whole owner; it takes effect the next time the method is entered, without unloading bytecode |
| Hard to tell who changed what, or why something did not apply | **Decision-tree export**: `/epiphy debug` or `getEomDecisionTrees()` lists admission results and rejection reasons per injection point |
| Downstream mods can only copy-paste to reuse or override upstream presets | **Cold-path object model**: preset redirects, injection-point redefinition, cross-module field inheritance and relation rewrites, compiled at load / reload |

### What you can do

- **Compose and modify**: the default `COMPOSABLE` scope lets downstream modules add behavior at upstream injection points; upstream can seal key slots with `sealedSlots` or declare `ISOLATED` for exclusivity.
- **Intercept and replace**: `@Inject`, `@WrapMethod`, `@WrapOperation`, `@WrapWithCondition` and `@Modify*` are supported; when a node is revoked or tripped it falls back to vanilla behavior (`@WrapOperation` passes through, `@WrapWithCondition` returns `true`).
- **Choose a fault policy**: ordinary hooks swallow the exception and fall back by default; hooks touching the matrix stack or cancellation can use `RECORD_AND_RETHROW` to count and still rethrow, so broken state is not hidden.
- **Redirect upstream presets**: declare `domain:oldPreset->newPreset` and `PresetRegistry` follows it automatically; revoking restores the original.
- **Cold-path inheritance and relation rewrites**: objects can declare several parents and merge fields (looked up across injection points), add / remove / replace parents, or add typed links.
- **Non-linear topology**: on the V7 `object_model@1` dispatch path, branches can join a `mergeGroup` whose results are reduced once all of them finish.

### Minimal example: a managed Mixin

```java
@V7Envelope(owner = "example_mod", programId = "item_overlay", side = EomMixinSide.CLIENT)
public final class ItemOverlayV7 {
    private ItemOverlayV7() {}

    @Mixin(ItemRenderer.class)
    public static abstract class RenderHooks {

        @EomNode(
            id = "tail_layer",
            targetPoint = "minecraft.item_renderer.tail_overlay",
            intrusiveness = EomIntrusiveness.APPEND
        )
        @Inject(method = "render(...)V", at = @At("TAIL"))
        private void appendOverlay(/* same parameters as plain Mixin */ CallbackInfo ci) {
            ItemOverlayHooks.renderTailLayer(/* ... */);   // shared state lives outside the mixin package
        }
    }
}
```

Three layers, three jobs: `@V7Envelope` declares ownership and defaults, each inner `static @Mixin` picks a target class, and each `@EomNode` declares that method's slots, topology and fault policy. `.mixins.json` keeps empty class lists; inner Mixins are discovered by the plugin. Full rules, per-annotation fallbacks and known limits are in the **[EOM guide](docs/eom-guide-and-examples.md)**.

> [!NOTE]
> Known limits: the physical order between Java Mixin injection points is still decided by Mixin itself; on that path `before` / `after` are used for dependency checks, decision-tree export and `EomFastGate` runtime lookups (`getUnitOrderRank` / `resolveActiveInjectionRedirect` / thread-local shared state). Strict topological execution and `mergeGroup` reduction happen on the `object_model@1` dispatch path. Physical Mixin weaving and Stage-A slot activation are separate dimensions — rejected nodes remain woven but are bypassed immediately at method entry via their integer slot. Inheritance and relation rewrites are evaluated at load time only and never change the JVM class hierarchy.

---

## Architecture at a Glance

```mermaid
flowchart TB
    EXT["External callers<br/>KubeJS scripts · DataPacks · admin commands"]
    BUS["Control bus epiphy-bus<br/>permission valve · V7 validation & quotas · EOM orchestration · audit"]
    FEAT["Feature modules (no lateral coupling)<br/>epiphy-surface2d · epiphy-fx3d · epiphy-audio · epiphy-worldops"]
    CORE["Core epiphy-core<br/>storage · logging · diagnostics · shader pool · shared block tracker"]
    EOM["Object-model library epiphy-object-model (pure Java 17, zero subproject deps)<br/>EOM declarations · arbitration & topology compiler · managed Mixin weaver"]
    API["Thin contract epiphy-api (no game dependency)<br/>V7 IR · ControlBusSpi · BusTextCatalog · primitives"]

    EXT -- "submit manifests / commands" --> BUS
    BUS -- "dispatch after approval" --> FEAT
    BUS -. "controlled read/write" .-> CORE
    FEAT -. "privileged window / shared block tracker" .-> CORE
    FEAT -. "status reports bus.signal" .-> BUS
    FEAT -. "compile-time dependency" .-> API
    FEAT -. "compile-time AP & managed Mixins (when needed)" .-> EOM
    BUS & CORE -. "compile-time dependency" .-> API
```

Runtime requests flow top-down through the control bus; peer feature modules have no lateral dependencies on each other or on `epiphy-bus`, and `epiphy-object-model` has no dependency on any other subproject, so feature modules install separately and run unchanged on `core-bus` or `core-lite`. See the [control-bus spec](docs/control-bus-architecture-proposal.md) for the five layers, three controlled connection types and fault isolation.

<details>
<summary><b>Repository layout</b></summary>

```text
.
├── epiphy-api/            # Thin contract: V7 base & units, V7CanonicalExporter, GUI host SPI (panel.*), ControlBusSpi & BusTextCatalog, DirectCoreWindow, EomGovernanceBridge
├── epiphy-object-model/   # Standalone pure Java 17 EOM library (zero subproject/Kotlin deps): EOM declarations, five-tier arbitration, Kahn DAG, cross-env inspector (inspect.*), @V7Envelope processor & weaver
├── epiphy-core/           # Core infrastructure (modId: epiphy); merged with the object-model compiler it forms the core-lite base
│   ├── src/main/          #   atomic storage, data manager, async logging, config, CoreEomPanelContributors, telemetry, shaders, shared NativeBlockTrackerService, kernel claim & handshake isolation
│   └── src/compat/        #   KubeJS gateway EpiphyNative & EpiphyMath (with ScriptDataNormalizer, long-term supported)
├── epiphy-bus/            # Control bus; merged with core + object-model at packaging time into the core-bus base
│   ├── src/main/          #   GovernedControlBus, tri-state permission valve & revocation tombstones, IMixinConfig foreign Mixin audit & BusMixinPanelContributor
│   └── src/compat/        #   KubeJS gateway EpiphyControlBus (long-term supported)
├── epiphy-surface2d/      # 2D feature module (modId: epiphy_surface2d): text batching, FBO compositing, managed UI Mixins, pure-host control panel (EpiphyControlPanelScreen / SmoothVectorRenderer / ScissorStack) & world-plane interaction
├── epiphy-fx3d/           # 3D feature module (modId: epiphy_fx3d): item 3D engine, fx3d.item / fx3d.world executors, procedural meshes, world batch primitives
├── epiphy-audio/          # Spatial audio module (modId: epiphy_audio): server sound-field scheduler & cluster merging, client 3D OpenAL accessors & music ducking, audio.field@1 executor & /epiphy audio
├── epiphy-worldops/       # Server-only spatial module (modId: epiphy_worldops, zero Mixin / zero client classes / zero reflection): budgeted fluid purge, block replace, surface contour, carve, .nbt structure placement, undo rollback, world.ops@1 executor & /epiphy worldops
├── epiphy-bundle/         # Aggregate build: bundle (core-bus + surface2d + fx3d + audio + worldops), core-bus, core-lite & standalone object-model JAR
├── kubejs/                # Retained KubeJS scripts (bugfix, creative tab, pure-data recipes & examples)
└── docs/                  # Architecture spec, EOM guide, next-stage roadmap, 2D GUI takeover roadmap & historical archive/
```

</details>

<details>
<summary><b>Core subsystem mechanisms & known limits</b></summary>

1. **Storage, config, asset delivery, block tracking, logging & diagnostics (`epiphy-core`)**
   - **`AtomicJsonStore<T>`**: writes to a sibling `.tmp`, calls `FileChannel.force(true)`, then replaces; distinguishes "missing" from "corrupt"; restores from `.bak` when the primary is damaged, and if both are damaged renames to `.corrupt.<ts>.bak` and persists a `.corrupt.lock` quarantine marker so restarts never reset defaults or clear revocation tombstones. Single-process writes only; no cross-process file lock.
   - **Directory layout (`epiphy-data/` vs `config/`)**:
     - `<gameDir>/epiphy-data/` stores runtime and per-world data: `worlds/<worldSlug>/` (`permissions.json`, `revocations.json`, `auth_mode.json`, `meta.json`, `logs/`), `worlds_index.json`, `shared-assets/` (allowlisted server asset root), and `client-asset-cache/` (256 MB client LRU cache);
     - `<gameDir>/config/` stores 6 independent `ForgeConfigSpec` files: `epiphy-common.toml`, `epiphy-client.toml`, `epiphy_surface2d-client.toml`, `epiphy_fx3d-client.toml`, `epiphy_audio-client.toml`, and `epiphy_worldops-common.toml`.
     - `EpiphyDataManager` validates path containment and drive specifiers, blocks security paths inside `saves/<world>/`, and forks a separate directory when `epiphy_world_id.json` reveals a copied save.
   - **`EpiphyAssetDistributionService`**: distributes allowlisted files from `shared-assets/` using `SHA-256` offers, per-offer download quotas, global per-tick chunk caps, and `toRealPath` symlink boundary enforcement; clients verify and write on a bounded background I/O thread with a 256 MB LRU cache.
   - **`EpiphyConfig` & console upgrade**: `EpiphyConfigScreen` provides the fallback screen when `epiphy-surface2d` is absent; when installed, all modules upgrade automatically via `EpiphyPanelHostBridge.createBestConfigScreen` to `EpiphyControlPanelScreen` (default `Num Lock` or `/epiphy surface2d panel`).
   - **`NativeBlockTrackerService`**: single server-wide physical block tracker and progressive chunk-section scanner (`LevelChunkBlockChangeMixin` + `NativeBlockTrackerSavedData`), shared by `epiphy-surface2d`, `epiphy-audio` and scripts to avoid duplicate chunk scans.
   - **`EpiphyLogEngine`, `EpiphyDebugHub` & `EpiphyRenderPerfReporter`**: bounded queue + daemon writer thread with ordered directory switches and time-window folding of repeated lines; per-provider exception isolation in the diagnostics hub; performance reports export asynchronously on a daemon thread (with cooldown) with the environment five-tuple and 512-frame P50/P95/Max CPU submission statistics.
   - **V7 runtime**: `V7ProgramRuntime` performs shadow dry-run and per-batch rollback under the lock (with a `$locals` expansion budget against exponential DAG blowup), supporting `loadBatch` / `upsertBatch` / `reloadAll` and vanilla DataPack loading (`data/<ns>/epiphy_v7/*.json`); capability IDs are normalized with `Locale.ROOT` lowercase end to end.
2. **2D compositing & rich text (`epiphy-surface2d`)**
   - **`NativeTextBatchEngine`**: deduplicates glyph capture per frame for identical text and SDF preference (refreshed across frames to follow atlas repacking), buckets submissions by `RenderType` within each depth phase, with 4 outline quality levels, optional ModernUI SDF and per-glyph `shatter` fade; disabling the batcher falls back cleanly to vanilla `Font` rendering.
   - **`FboCachePool` & `SurfaceFboCompositor`**: offscreen buffers scaled by physical `guiScale` and bucketed in 32px steps, flushing buffered draws before `unbindWrite` with premultiplied alpha to reduce darkened translucent edges, and rebinding main `RenderTarget` and blend state in `finally`. Safe for 2D HUD/Screen phases; world-plane FBO use with shader packs follows [archived migration plan](docs/archive/native-mod-migration-plan.md) §5.4.
   - **UI layering & texture remapping**: container backgrounds/foregrounds and plain `Screen` sandwiching use Forge events; per-slot overlays and `enableGuiTextureRemap`-gated `innerBlit` remapping use managed Mixins isolated per active `Screen` instance and cleaned up on expiry.
3. **3D items & world effects (`epiphy-fx3d`)**
   - **`NativeItem3DEngine` & `NativeItem3DBridge`**: supports V7 `define.materials` / `define.shaders`, vanilla `ShaderInstance`, `NEW_ENTITY` vertex format and a 4-slot reentrant local buffer pool, supporting nested BEWLR with automatic flushing across custom uniform passes and distinct `RenderType`s; `RenderType` cache bounded by LRU 256.
   - **`NativeWorld3DBatchRenderer`**: pre-baked unit circle and sphere templates, 64-entry interpolated helix emitter; vertices aligned to `DefaultVertexFormat.NEW_ENTITY` for vanilla and Oculus / Monocle shader pipelines.
4. **Spatial audio & sound-field scheduling (`epiphy-audio`)**
   - Server `AudioServerScheduler` manages spatial handles, player-tier unidirectional eviction quotas, entity/block anchors (subscribing to `NativeBlockTrackerService`) and cluster merging (expanding range by cluster radius) over binary wire frames; client `AudioClientPlayerEngine`, `ExternalAudioDecoder` & `NativeAudioClientAccess` support streaming OGG/WAV/MP3/FLAC decoding with multi-channel downmix, `SoundEngineLoadEvent` OpenAL context reset cleanup, external audio fade-out and vanilla background-music ducking.
5. **Server-only budgeted spatial batching & structure placement (`epiphy-worldops`)**
   - `WorldOpsScheduler` and pure Java 17 `NativeWorldOpsKernels` execute an orthogonal `Volume × Filter × Action` pipeline bounded by `tickBudgetMs`, `maxColsPerTick`, `maxActiveJobs` and `maxRadius`; vanilla/datapack `.nbt` structures are extracted via public `StructureTemplate.save(CompoundTag)` with zero reflection for budgeted placement; optional compact `WorldOpsUndoJournal` records pre-write states for budgeted rollback by `jobId`; completion notices broadcast over the pure-data `world_ops.job_done` bus channel without accepting script closures.

</details>

---

## Build & Automated Gates

Requires **JDK 17** (Gradle detects it under `~/.jdks`):

```bash
./gradlew check build
```

`check` runs tests and artifact gates across all 9 subprojects:

| Gate | Main checks |
| :--- | :--- |
| `epiphy-api:test` | V7 base contracts (units, two-phase load & rollback, missing-executor rejection, quotas), max-2 official aliases, `BusTextCatalog` merging, `BinaryWire`, `SphereClusterMerger` & `WorldOpsGeometry` primitives, `object_model@1` / `world.ops@1` capability matrices |
| `epiphy-object-model:test` | Pure Java 17 zero-dependency core: five-tier sovereignty and anti-squatting arbitration, Kahn DAG & `mergeGroup` reduction, cross-target inheritance and relation rewrites, `@V7Envelope` processor checks, per-method switch and fault-policy bytecode weaving |
| `epiphy-core:test` | Engineering charter guard (case isolation, banned wording, anti-script-ism, Java 17 Mixin ecosystem, anti-fragmentation, per-component locale symmetry & zero hardcoded CJK literals), core reflection allowlist & hot-path bytecode guards, shared block tracker regression, storage fault injection, handshake isolation, Dedicated Server bytecode isolation |
| `epiphy-bus:test` | Permission valve, revocation tombstones, single claim, foreign Mixin audit, single active engine binding |
| `epiphy-surface2d:test` · `epiphy-fx3d:test` · `epiphy-audio:test` · `epiphy-worldops:test` | Pure native module regressions, binary codec, Dedicated Server / zero-client / zero-reflection bytecode isolation, `surface2d.*` / `fx3d.*` / `audio.field` / `world.ops` executor bindings |
| Artifact gates | No bundled Kotlin stdlib, no AP service file in runtime JARs, no JPMS split packages, no lateral coupling between peer modules, complete Mixin `refmap`, bundle internal ABI linkage guard, UTF-8 encoding, valid bundle & standalone `object-model` metadata |

Read the [AI collaboration charter](AGENTS.md) and [engineering charter](.agent/rules/epiphy-engineering-charter.md) before contributing.

---

## Authors & License

- **Epiphy-iLLUMs**: project founder, gameplay design, core maintainer; responsible for core feature design and implementation, project structure, modularization, debugging and refactoring direction.
- **Art Contributors**: *Dedicated attribution section; all art asset contributors are credited here (see [`CONTRIBUTING.md`](CONTRIBUTING.md) §6.2 for art contribution licensing).*
- **Gemini 4 series** / **Claude 5.5 series**: architecture assistance, component development, debugging and optimization suggestions.
- **DeepSeek**: mascot.

```text
Licensed under RAL v1.6.
Additional Terms: RAL-ECO-MC v1.0 (see LICENSE-ECO-MC.md)
```
*(Short identifier: `RAL-1.6 WITH RAL-ECO-MC-1.0`)*

**Source code and technical documentation** are licensed under **RAL 1.6 (Reciprocal Attribution License 1.6, r7)** with the standalone Minecraft ecosystem addendum **[`RAL-ECO-MC v1.0`](LICENSE-ECO-MC.md)** explicitly enabled by the original rights holder; **art assets (textures, models, icons, audio, etc.) are excluded from open-source licensing and remain All Rights Reserved by the author** (modifications and forks may continue using original art assets strictly within fork/competitive development, and never elsewhere without written permission). The Chinese texts in [`LICENSE.md`](LICENSE.md) and [`LICENSE-ECO-MC.md`](LICENSE-ECO-MC.md) are authoritative.

> [!NOTE]
> **Monetization stance & donations**: This project is not profit-driven, and the author/team are equally bound by RAL 1.6's prohibition on direct standalone monetization/resale of the project. Donations made to an individual belong to that individual; donations made to the project team go entirely toward project development.

> [!TIP]
> **Downstream KubeJS `.js` scripts need no license notice**: KubeJS scripts are already shipped to players as plain source, so downstream `.js` scripts built on KubeJS and Epiphy do not need to declare a license.

### License Quick Reference: Modpack Makers, Server Operators & Mod Developers

> **Note on legal effect:** This quick reference is an informal summary for modpack makers, server operators, players, and mod developers. In case of any ambiguity or discrepancy, the formal Chinese text in [`LICENSE.md`](LICENSE.md) prevails.

#### For Modpack Makers, Players & Server Operators

| Common scenario | Allowed? | Key notes |
| :--- | :--- | :--- |
| **Include in a modpack or mirror/redistribute files** | **Yes** (with conditions) | Distribute the unmodified release package with original attribution and license intact; do not resell this mod as a standalone product (§6.2); **except on GitHub, distribution channels must not directly or indirectly require payment, account registration, or login to download or view RAL-licensed files** (§13.2). |
| **Showcase or demonstrate this mod on video platforms** | **Yes** (link required) | **Include a direct link to the original project**; requiring likes, follows/subscriptions, private-group funneling, or similar engagement gates before revealing the project or link is prohibited (§13.2). |
| **Write datapacks, configs, or modpack scripts** | **Yes** | Normal configuration, recipes, and datapacks count as ordinary use; standalone programs or extensions that cannot run without this mod fall under "Technical Dependency" below. |
| **Create & share ecosystem outputs (e.g., UI / audiovisual presets)** | **Yes** (governed by `RAL-ECO-MC`; no direct charging or split-pack paywalls) | This project enables the standalone addendum **[`RAL-ECO-MC v1.0`](LICENSE-ECO-MC.md)** (grounded in downward copyleft, license conditions, and §6.6 substance-over-form): non-art parts are open-sourced under RAL with no direct monetization (including affiliate split-charging or points/virtual currency/membership conversions); **decoupled split charging ("free preset + paid textures") is prohibited**, as are public paid commissions and "donate-to-access" paywalls (independent works with no substantive dependency on Epiphy are unaffected). Paid tutorials are allowed (must not act as a disguised preset-sales channel). Private commissions are restricted to one-off, non-public paid creations requiring all of: no ongoing solicitation/promotion (**non-commercial showcasing is not promotion**), no encryption, no private mod-code changes, no reselling the same commission to separate buyers (single-order group buys allowed), personal use only (**publishing publicly or deliberate bulk copying triggers full RAL open-source duties**), and transfer/buyout of legally transferable economic copyrights in original art. Reusing protected concrete expression of other commercial games, projects, fonts, or music without authorization (general art-style imitation and public EULAs explicitly permitting fan-project/mod monetization excluded) prohibits all paid commissions and requires attribution as a **"Fan-made Derivative Project (同人二创项目)"**. |
| **Extract textures, models, icons, or audio for reuse or derivatives** | **No** (unless separately authorized in writing) | **Open-source licensing covers source code only; art assets remain All Rights Reserved (§3.2).** You may bundle the unmodified mod for play, but not unpack, modify, or repurpose its art assets. |
| **Run on private or non-commercial servers** | **Yes** | Ordinary server operation does not require publishing private internal server configs (§5.6). |
| **Run on commercial servers** | **Yes** | **Commercial servers are permitted to use this mod.** Whether a server's monetization model complies with the Mojang EULA depends on how it charges players, and the project author offers no advice or opinion on EULA compliance. *(Packaging this work itself as a standalone managed SaaS/cloud offering remains subject to §6.2 and §6.3; §6.3 open-stack rules exempt private keys, customer data, and sensitive security configs while forbidding hiding core functional logic under trade secrets, and distinguish commodity third-party infrastructure from irreplaceable closed-source core services.)* |

> [!NOTE]
> **Server recommendation (optional):** If you run a server using this mod, **inviting the original project author into your server group/community is recommended** — this is not a mandatory requirement; the author simply enjoys watching.

#### For Other Mod Developers

| Relationship to this project | Criterion | Authorization needed? | Copyleft / viral effect? | Key requirements |
| :--- | :--- | :--- | :--- | :--- |
| **Modify or fork this project** | Modifying or deriving from this project's source code | No extra permission | **Yes (downward)** | Derivative source code must be released under RAL with first attribution and original author attribution preserved; **original art assets may be used strictly within fork/competitive development and nowhere else without written permission** (§3.2, §4). |
| **Hard dependency / addon mod (Technical Dependency)** | **Cannot run independently without functionality provided by this project** (static or dynamic linking; wrapper evasion is prohibited) | No extra permission | **Yes (downward)** | Your mod's full source code must be open-sourced under RAL (§5.2); no automatic license to original art assets. |
| **Parallel integration (soft compat) — source-visible & free mod** | **Runs independently without this project**, enabling optional integration only when present; your mod's source code is publicly visible and free | **No permission needed** | **No** | Do not copy this project's source code, reuse its art assets without permission, or misrepresent official affiliation (§5.3.1). |
| **Parallel integration (soft compat) — closed-source or non-free mod** | **Runs independently without this project**, but your mod is closed-source, proprietary, or restricts modification/forking | **Prior written permission from the author required** | **No** | Permitted within the non-dependent boundary once authorized; if it later becomes a hard dependency, §5.2 applies (§5.3.2–3). |
| **Data exchange only / independent reimplementation** | Exchanging standard data formats or implementing similar functionality independently from scratch | No permission needed | **No** | Does not constitute substantive reference or technical dependency (§2.7, §5.2). |

#### Five-Point Summary

1. **Downward-only copyleft:** Reciprocity applies only to modifications, derivatives, and hard downstream dependencies that cannot run without this project — never upstream, and never to non-dependent parallel integrations.
2. **Parallel integration depends on freedom:** Source-visible, free programs may integrate in parallel without permission; closed-source or non-free programs need prior written permission from the author. Neither triggers copyleft while remaining independently runnable.
3. **Source code only; art assets All Rights Reserved:** Textures, models, icons, and audio are not open-sourced; modifications and forks may keep using original art assets strictly within fork/competitive development, and nowhere else without permission.
4. **Commercial integration & servers allowed; standalone resale prohibited:** Integration into independent commercial products and use on commercial servers are allowed (operators are solely responsible for Mojang EULA compliance); standalone resale is prohibited and managed SaaS offerings require an open stack.
5. **No download gates or video funneling:** Except on GitHub, distribution channels may not require or indirectly require payment, registration, or login to view or download RAL files; video showcases must attach a direct project link without gating it behind likes, follows, or private-group funneling.
