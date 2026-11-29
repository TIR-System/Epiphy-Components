# Epiphy (`epiphy`) — Audiovisual & Server Infrastructure Mod Suite for Minecraft 1.20.1

[中文 (默认)](README.md) · [English](README_EN.md) · [AI Engineering Charter](AGENTS.md) · [Native Mod Migration Plan](docs/native-mod-migration-plan.md) · [Rendering Subsystem Spec](docs/rendering-subsystem-roadmap.md) · [LLM Handover Guide](README-LLM.md) · [License (RAL 1.6)](LICENSE.md)

A modular native mod suite for **Minecraft 1.20.1 (Forge 47.2+)** built on **Kotlin for Forge 4.12.0+** and **Sinytra MixinBooster**.  
It gives modpacks and mod authors **screen danmaku & custom 2D panels**, **3D item overlays & world geometric effects without CodeChickenLib**, **3D spatial audio controls**, and **crash-resilient external JSON storage with automatic save-copy fork detection**.

> [!IMPORTANT]
> **Installation & Compatibility Policy**
> - **Two distribution modes**: Drop the single **`epiphy-<version>-bundle.jar`** into `mods/` for everything in one file (Core + Surface2D + 3DFX), or install standalone `epiphy` plus only the peer modules you need (`epiphy-surface2d`, `epiphy-fx3d`).
> - **KubeJS workflow**: When KubeJS is present, `epiphy-core` exposes the **`EpiphyNative`** gateway. Calling native modules from KubeJS scripts is a supported long-term workflow.
> - **Legacy pure-KubeJS scripts**: Archived on **`legacy-kubejs`** (tag `v6.3.0-kubejs-eol`) and no longer maintained. **Downgrading data back to legacy scripts is not guaranteed** — back up saves and `epiphy-data/` before upgrading.
> - **Temporary V6 transition mapping**: Legacy **V6** syntax is temporarily translated onto the V7 core through a **standalone front-end mapping layer** for a few versions so existing scripts can migrate smoothly (enable `deprecationWarnings` in config for migration notices), and will be removed once the transition period ends.
> - **Forge only**: Targets **Forge 1.20.1**; no Fabric build is planned.

---

## Modules at a Glance

| Module | `modId` | What It Provides |
| :--- | :--- | :--- |
| **`epiphy-api`** | *(shared lib)* | Pure JVM contracts & algorithms (no Minecraft/Forge deps): V7 declarative base, dimensioned values, bounded caches, raycast math, interpolators, capability registry |
| **`epiphy-core`** | `epiphy` | Core infrastructure: atomic external JSON storage, save-copy auto-forking, async rate-limited logging, unified in-game config screen, shader registry, OpenAL 3D audio accessors, KubeJS `EpiphyNative` gateway |
| **`epiphy-surface2d`** | `epiphy_surface2d` | 2D rendering & text: per-character batched rich text (auto-adapts to ModernUI SDF when installed), off-screen FBO caching, Forge GUI/Screen hooks + slot sandwich Mixin, per-screen texture remapping, world-plane raycast |
| **`epiphy-fx3d`** | `epiphy_fx3d` | 3D item & world effects: layered 3D item rendering with 4-slot reentrant isolated buffers, declarative material presets, cached world-space 3D primitive batch renderer |
| **`epiphy-bundle`** | *(all-in-one)* | Single-file Forge Jar-in-Jar bundle packing the modules above for one-drop modpack distribution |

---

## Using the V7 Declarative API (`dev.epiphy.api.v7`)

V7 unifies 2D, 3D, and audio declarations into one consistent model. Mod developers write against a **strongly-typed Kotlin/Java API**, while KubeJS scripts pass plain configuration objects — both go through the same validation and loading pipeline:

- **Values carry their own units**: Write `"30 block"`, `"20 tick"`, `"1000 ms"`, `"90 deg/s"`, `"12 px@64"`, or `"#E89B24"`. Matching dimensions convert automatically; passing a duration into a distance field fails fast during validation.
- **No module version hunting, no hand-copied `requires`**: Just state which capability each step uses (e.g. `fx3d.item`, `audio.field`, `surface2d.hud`). The loader checks whether a providing module is installed and matches its capability major version.
- **Private vs. shared definitions stay separate**: Put file-local helpers in `locals` (`$locals.xxx`); put shared items in `define` (auto-scoped under `<owner>:`, protected against cross-owner overwrites, and revoked cleanly as a batch on reload).
- **Static bindings vs. runtime triggers stay separate**: Static bindings (like attaching 3D layers to an item or audio to a block) apply immediately on load. Runtime actions (like opening a HUD or emitting a world burst) are only registered as templates on load and run when explicitly triggered.
- **Concrete effects are presets, not standalone capabilities**: Specific shapes such as a 3-plane orthogonal star flare are registered as presets over the general `fx3d.point_instance` capability rather than hardcoded as separate capability types.

### Example 1: Strongly-Typed Kotlin / Java API

```kotlin
// Create a V7 manifest owned by "example_pack"
// programId lets you trigger runtime steps or revoke this manifest's definitions as a single unit
val manifest = V7Program.create(owner = "example_pack", programId = "demo_prog") {

    // 1. Local material: private to this manifest, never touches the global registry
    localMaterial("ribbon_glow", mapOf(
        "texture" to "epiphy:textures/effect/glow_ribbon.png",
        "blend" to "additive"
    ))

    // 2. Global definitions: exported under "example_pack:*" so other manifests can reference them
    //    Note: define entries cannot reference private $locals.* or $vars.* values
    defineMaterial("flare_mat", mapOf(
        "texture" to "epiphy:textures/effect/star_flare.png",
        "blend" to "additive"
    ))

    //    Register a 3-plane flare as a preset over the general point-instancing capability
    definePreset("cross3_flare", V7Capability.FX3D_POINT_INSTANCE.id, mapOf(
        "shape" to "cross3",                // Built-in shapes: quad / cross2 / cross3 / octa
        "mat" to "example_pack:flare_mat"   // References the exported material above
    ))

    // 3. Shared defaults: common grouping and default runtime envelope settings
    commonDefaults(namespace = "example_pack", group = "demo_group")
    runtimeDefaults(
        tier = "high",                      // low / normal / high / critical / system
        lifeMode = "timed",                 // timed / persistent / manual / channel
        priority = 80,
        cost = 2                            // Quota caps: <= 24 per step, <= 600 total per manifest
    )

    // 4. Dimensioned variables: checked against target field dimensions when referenced
    variable("effectRadius", V7Values.blocks(30.0)) // 30 blocks (WORLD_LENGTH)
    variable("fadeDur", V7Values.ticks(20.0))       // 20 ticks = 1000 ms (DURATION)

    // 5. Steps (all share the exact same shape: on / op / target / meta / params)

    // [Static] Binds 3D item layers as soon as the manifest loads
    step(
        on = V7Capability.FX3D_ITEM.id,
        op = "bind",
        target = "example_pack:demo_tool",
        params = mapOf(
            "mat" to "\$locals.materials.ribbon_glow"
        )
    )

    // [Static] Binds a spatial audio field to a block; variable units are checked automatically
    step(
        on = V7Capability.AUDIO_FIELD.id,
        op = "bind",
        target = "example_pack:demo_block",
        params = mapOf(
            "range" to "\$vars.effectRadius",
            "fadeIn" to "\$vars.fadeDur"
        )
    )

    // [Runtime template] Registered on load without popping up; runs when triggered later
    step(
        on = V7Capability.SURFACE2D_HUD.id,
        op = "open",
        target = "hud",
        meta = mapOf("includeOnce" to true),          // Per-step runtime override
        params = mapOf(
            "duration" to "3000 ms",
            "text" to "System ready"                  // Guarded as STRING so literals like "#FF0000" stay plain text
        )
    )
}

// Two-phase load: validates everything first, dispatches outside the state lock, and rolls back on failure
val report = runtime.loadBatch(listOf(manifest))

// Trigger the registered runtime HUD template when an actual gameplay event fires
runtime.triggerRuntimeSteps("demo_prog", mapOf("source" to "player_interact"))

// Cleanly revoke all global definitions and bindings owned by this manifest
runtime.revokeProgram("demo_prog")
```

### Example 2: KubeJS Usage via `EpiphyNative`

```js
// 1. Check whether a capability is ready
//    Returns a clear status: AVAILABLE / MODULE_MISSING / CLIENT_ONLY_ON_SERVER / EXECUTOR_NOT_REGISTERED / VERSION_MISMATCH
var status = EpiphyNative.checkCapability('fx3d.item', 2)

// 2. Access module bridges
//    - require*: throws an actionable error naming the missing modId instead of a cryptic null crash
//    - get*: returns null if missing, useful when you want a custom JS fallback
var item3d = EpiphyNative.requireItem3D()

// 3. Dry-run validate a pure-data V7 manifest without mutating runtime state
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
      on: 'audio.field',                    // Target capability domain
      op: 'bind',                           // Checked against the allowed operation matrix
      target: 'example_pack:demo_block',
      params: {
        range: '$vars.effectRadius',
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
> **Current rollout status**: The V7 base (parser, validator, two-phase loader, atomic revocation, and `EpiphyNative` hooks) is ready now, so `validateV7Program(...)` works out of the box. Concrete 2D/3D/audio module executors will be wired in upcoming milestones — calling `loadV7Programs(...)` before an executor is registered fails clearly with `EXECUTOR_NOT_REGISTERED` instead of silently dropping steps.

---

## Runtime Requirements & Building

- **Required**: `Minecraft 1.20.1` · `Forge 47.2.20+` · `Kotlin for Forge 4.12.0+` · `Sinytra MixinBooster 0.1.3+` (`MixinExtras` is bundled)
- **Optional Soft-Compat**: `KubeJS 2001.6.5+` · `ModernUI` · `Curios API`

### Build & Automated Checks (JDK 17)
```bash
./gradlew check build
```

`check` runs automated verification across all five subprojects:
1. **Protocol & V7 base tests (`epiphy-api:test`)**: V6 schema/aliases, unit conversions, V7 two-phase loading & rollback replay, `$locals`/`$vars` isolation, case normalization, and `cost` quotas.
2. **Core robustness & charter guards (`epiphy-core:test`)**: I/O corruption recovery & save forking, missing-module diagnostics, `PoseStackWatermark` empty-stack recovery, Dedicated Server bytecode safety, Mixin compatibility rules, and neutral documentation tone checks.
3. **2D / 3D equivalence & regression tests (`epiphy-surface2d:test`, `epiphy-fx3d:test`)**: Embedded Rhino JS-vs-Native comparisons for shake kinematics, typewriter slicing, 4-tier outlines, `split`/`blur` fades, item 3D fingerprints, declarative material presets, 4-slot reentrant buffers, and interpolated helix geometry.
4. **Packaging & modular architecture gates**: Confirms zero bundled `kotlin/`/`kotlinx/` stdlib classes, JPMS zero split-packages, zero horizontal peer coupling, valid `mods.toml` / `refmap` / UTF-8 resources, and `epiphy-bundle` assembly integrity.

---

## Authors & License

- **Epiphy-iLLUMs**: Creator, Gameplay Design, Lead Maintainer; core architecture, feature design & implementation.
- **Gemini 4 series** / **Claude 5.5 series**: Architecture Collaboration, Implementation & Optimization.
- **DeepSeek**: Mascot.

Licensed under **RAL 1.6 (Reciprocal Attribution License 1.6)** — see [`LICENSE.md`](LICENSE.md) for the authoritative Chinese text.

> [!TIP]
> **No License Declaration Required for Downstream KubeJS `.js` Scripts**  
> Because KubeJS `.js` scripts are inherently distributed as plain source files directly downloaded to players' computers, **downstream `.js` scripts built on KubeJS and Epiphy components do NOT need to declare a license**.
