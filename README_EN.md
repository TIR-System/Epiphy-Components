<img align="right" width="184" alt="Epiphy" src="docs/epiphy-emblem-a.png">

# Epiphy

**Epiphy is a modular framework for audiovisual effects and server infrastructure in Minecraft.** Mod and modpack developers can select modules for 2D interfaces, 3D rendering, spatial audio and world editing. Server operators can manage permissions, schedule jobs and inspect diagnostics.

[中文](README.md) · [Releases](https://github.com/TIR-System/Epiphy-Components/releases) · [Compatibility](#compatibility--lifecycle) · [Installation](#installation) · [Contribute](#contributions-and-feedback)

<br clear="right">

| Topic | Direct links |
| --- | --- |
| Setup and use | [Features](#feature-overview) · [Deployment options](#deployment-options) · [Commands and console](#commands-and-console) · [Studio](#studio-editing-and-export) |
| Mods and scripts | [V7 API](#v7-declarative-api) · [Data packs and reloads](#entry-points--hot-reload) · [Kotlin / Java example](#example-1-strongly-typed-kotlin--java-api) · [KubeJS example](#example-2-kubejs-script) |
| Object model | [What is EOM?](#eom-managed-object-model--mixin-governance) · [Managed Mixin example](#minimal-example-a-managed-mixin) · [EOM guide](docs/eom-guide-and-examples.md) |
| Engineering | [Architecture](#architecture-at-a-glance) · [Control bus](docs/control-bus-architecture-proposal.md) · [Build and checks](#build--automated-gates) · [Roadmap](docs/next-stage-evolution-roadmap.md) · [GUI plans](docs/surface2d-gui-takeover-and-v7-preset-roadmap.md) |
| Collaboration | [Report an issue](#reporting-issues) · [Contributing](CONTRIBUTING.md) · [AI guidance](AGENTS.md) · [Engineering charter](.agent/rules/epiphy-engineering-charter.md) · [Handover](README-LLM.md) |
| Licensing | [Credits and license](#authors--license) · [Modpacks and servers](#for-modpack-makers-players--server-operators) · [Mod developers](#for-other-mod-developers) · [RAL 1.6](LICENSE.md) · [Ecosystem addendum](LICENSE-ECO-MC.md) |

## Compatibility & Lifecycle

| Minecraft version | Loader | Support |
| --- | --- | --- |
| 1.20.1 | Forge (LexForge) 47.2.20+ | Current implementation. This document covers installation, builds and examples for this target. |
| Future versions | NeoForge and Fabric | Development will target both loaders. Specific Minecraft versions and dependencies will be listed in the corresponding release notes. |
| Future versions | LexForge | No further ports. The existing 1.20.1 target is unaffected. |

The current Forge build cannot be installed directly on NeoForge or Fabric. Translation layers are outside the scope of native support.

**KubeJS integration.** Scripts can call the native Epiphy API. Barring unforeseen circumstances, support will continue until KubeJS is no longer a primary scripting tool for newer Minecraft versions.

**Legacy script edition.** The script-only edition of Epiphy is no longer maintained. It is archived on the `legacy-kubejs` branch at tag `v6.3.0-kubejs-eol`. The two editions cannot coexist. Downgrading may leave the older edition unable to read newer data.

<details>
<summary>Current acquisition status & planned five-tier release channels</summary>

**Current status**: No public release of Epiphy has been published yet (there are currently no GitHub Releases and no automated CI artifact workflows). Today, the mod is obtained solely by cloning this repository and building from source as described under [Build & Automated Gates](#build--automated-gates). `0.1.0-alpha.1` in `gradle.properties` is an internal development identifier, and tag `v6.3.0-kubejs-eol` archives the discontinued script-only edition.

The five-tier table below defines the release channel policy for future public distributions; see the [contribution guide](CONTRIBUTING.md) for full details.

| Channel | Version / Tag pattern | Audience & compatibility expectations |
| :--- | :--- | :--- |
| **Stable (`Release`)** | `X.Y.Z` / `vX.Y.Z` | Players, public modpacks & production servers; passes all automated gates plus core in-game checks with backward compatibility on Stable surfaces |
| **Release Candidate (`RC` / `Pre-release`)** | `X.Y.Z-rc.N` | Modpack authors & final verifiers preparing to upgrade; feature-frozen, critical bugfixes only |
| **Public Beta (`Beta`)** | `X.Y.Z-beta.N` | Early-adopter modpack authors & testers; milestone features complete and gate-verified, while Experimental surfaces may still evolve |
| **Early Alpha (`Alpha`)** | `X.Y.Z-alpha.N` | Developers & early testers; curated checkpoint with basic smoke checks (**slightly safer than `Nightly Build`**), no compatibility guarantee — back up first |
| **Nightly Build** | `X.Y.Z-nightly.<date>.<sha>` | Core developers & advanced testers; planned automated snapshots from `main` once CI release pipelines are enabled (not yet active — build locally from `main`), with **no stability, compatibility, or save-readability guarantee** |

</details>

## Feature Overview

- **2D interfaces** · `epiphy-surface2d`　HUD overlays, animated text, inventory slot overlays, floating panels, the console and Studio.
- **3D rendering** · `epiphy-fx3d`　Item materials, shaders and procedural meshes, plus batched world geometry such as rings, shells and helices.
- **Spatial audio** · `epiphy-audio`　Block and entity sound sources, distance falloff, music ducking and external WAV, OGG, MP3 and FLAC files.
- **World operations** · `epiphy-worldops`　Server-side fluid removal, block replacement, surface contours, terrain carving and structure placement under a processing budget.

**Shared services.** `epiphy-core` provides storage, networking, asset distribution, block tracking and diagnostics. `epiphy-bus` manages permissions, quotas and auditing. See [Architecture](#architecture-at-a-glance) for dependencies.

**[Epiphy Object Model (EOM)](#eom-managed-object-model--mixin-governance).** When several modules modify the same method, EOM records which injection points are admitted or excluded and why.

## Installation

### Requirements

| Dependency | Minecraft 1.20.1 build |
| --- | --- |
| Runtime | Java 17 and Forge 47.2.20 or a later build for 1.20.1 |
| Required mods | Kotlin for Forge `[4.12.0, 5)` (4.12.0 or newer, below 5.0), Sinytra MixinBooster 0.1.3+ |
| Included | MixinExtras |
| Optional integrations | KubeJS 2001.6.5+, ModernUI, Curios API |

### Deployment options

Place the required mods and the files from **one** of the following configurations in the instance’s `mods/` directory.

| Configuration | Files | Scope |
| --- | --- | --- |
| Bundle | `epiphy-<version>-bundle.jar` | Governed base and all four feature modules. |
| Modular | `epiphy-<version>-core-bus.jar` + selected modules | Control bus, permissions and auditing with a choice of features. |
| Minimal | `epiphy-<version>-core-lite.jar` + selected modules | Omits the control bus and its fine-grained authorization and governance features. |

The two bases share the mod ID `epiphy` and cannot be installed together. Both bases (`core-bus` and `core-lite`) as well as the `bundle` already embed all EOM (`epiphy-object-model`) runtime and compiler classes — do not place an extra `object-model` JAR into a game instance's `mods/` folder. The standalone `epiphy-<version>-object-model.jar` is intended for external pure Java 17 projects, annotation-processing pipelines, or offline inspection tools outside Minecraft/Forge.

### Role-Based Quick Start (Verify -> Operate -> Stop & Recover)

| Role | 1. First check & minimal action | 2. Stop, undo & recover | 3. Next steps & external paths |
| --- | --- | --- | --- |
| **Players** | Press <kbd>Num Lock</kbd> to check subsystem health and toggle the privacy mask; tune client render/audio caps under Settings. | Use `/epiphy surface2d clear` or `/epiphy audio stopall` to stop active local overlays or audio. | Client audio cache: `<gameDir>/epiphy-data/client-asset-cache/` (256 MB bounded LRU). |
| **Modpack authors** | Run `/epiphy surface2d studio` to edit parameters, audition live, and copy V7 JSON or KubeJS exports. | Edit sessions are isolated per target; both normal Save and Save & Exit enforce overwrite/cross-target conflict confirmation, and clipboard import shows a field-by-field diff modal before applying. | Drafts: `epiphy-data/studio-drafts/`; local audio aliases: `epiphy-data/local-audio-aliases.json`; datapacks: `data/<ns>/epiphy_v7/*.json`. |
| **Server operators** | Run `/epiphy debug` and `/epiphy worldops status` to inspect health and jobs; grant fine-grained scopes via `/epiphy auth`. | Stop one job via `/epiphy worldops cancel <jobId>`; bulk cancel requires priming `cancel all` then running `cancel all confirm` within 60s (`cancel abort` clears pending intent); undo preserves later edits by default (`/epiphy worldops undo <jobId> [safe\|force]`). | Per-world permissions & tombstones: `epiphy-data/worlds/<slug>/`; server shared audio: `epiphy-data/shared-assets/`. |
| **Mod developers** | Review the [V7 Declarative API](#v7-declarative-api) and [Managed Mixin example](#minimal-example-a-managed-mixin); run `./gradlew check build`. | Repeated hook exceptions trip per-method circuit breakers; inspect decision trees or confirm slot resets in the Topology tab. | See the [EOM guide](docs/eom-guide-and-examples.md) and [control bus specification](docs/control-bus-architecture-proposal.md). |

> [!IMPORTANT]
> **Back up both the world and the game directory’s `epiphy-data/` before upgrading.** Permissions, revocations and world associations are stored outside the save directory. A copy of the world alone does not preserve the full environment.

## Commands and console

Commands share the `/epiphy` root. Available subcommands depend on installed modules and caller permissions. The console and Studio require `epiphy-surface2d` on the client.

| Entry point | Purpose |
| --- | --- |
| `/epiphy help` | Inspect commands and parameters. Read-only status queries execute on click; stop, clear, and bulk-cancel entries prefill the chat box for confirmation. |
| <kbd>Num Lock</kbd> or `/epiphy surface2d panel` | Inspect settings, injection topology and diagnostics. The key binding can be changed in game. |
| `/epiphy surface2d studio [targetId]` | Open the standalone editor. For example, `/epiphy surface2d studio surface2d.hud` opens the HUD editor. |
| `/epiphy worldops list` and `/epiphy worldops status` | Inspect active jobs and scheduler status (on remote multiplayer servers without a local integrated server, the client panel explicitly marks server job counts as remote-unknown; use these commands for authoritative server counts). |

<details>
<summary>Subcommands and topology inspection</summary>

Commands use `V7FlatSpecParser` for flat arguments and support Tab completion.

- **Permissions and diagnostics.** `auth` manages permission-valve grants, revocation tombstones, two-step `namegrant` confirmation tokens, and fine-grained `AUTHORIZED` scopes (runtime `AccessDecision` evaluates to a boolean `allowed`). `debug` provides `log` and `renderperf`.
- **Audiovisual effects.** `surface2d` (alias `danmaku`), `fx3d` and `audio` control 2D interfaces, 3D effects and sound respectively.
- **World operations.** `purge`, `sweep`, `replace`, `contour`, `carve` and `structure` modify the world. `cancel` stops a job. `undo` requests a rollback.

The console shows EOM injection chains and Mixins sharing a host. Drag, hide or restore nodes and open the inspector to see mod origins and method details. The inspector supports five levels of mod attribution and reads methods via ASM without loading the target class.

</details>

> [!WARNING]
> **World operations modify server blocks directly.** `WorldOpsUndoJournal` lives in server memory under per-job entry and archived-journal capacity caps (once the entry cap is reached, the journal marks itself truncated and stops appending; all journals clear on server restart or world unload). Production write kernels record `oldState -> expectedNewState` transitions (`BlockState` only, excluding full `BlockEntity` NBT; default protection skips container blocks). Rollback defaults to `SKIP_MODIFIED` conflict protection: if a block was modified by a player or external logic after the job wrote it, rollback preserves the later edit and retains the entry in the compacted journal (`PARTIAL_CONFLICT`); pass `/epiphy worldops undo <jobId> force` (or V7 `params.force=true`, `EpiphyWorldOps.undoJob(jobId, true)`) to apply `FORCE_OVERWRITE` back to the pre-job state. Cancelling an in-progress budgeted job archives recorded transitions, and unloaded chunks are compacted for retry once loaded. Back up the world before running large batch jobs.

### Studio editing and export

**Draft conflicts** · If another editor saves again before you confirm, Studio asks again. Save a copy to keep both versions. Deleting a stale entry fails and refreshes the list.

The standalone Studio editor (`EpiphyStudioScreen`) provides parameter editing (with single-line cursor/selection/undo, click-to-type numeric slider input, and responsive 320/454 compact layout with an overflow menu), a 2D canvas, schematic 3D previews, and three-source audio auditioning (registered sounds, local `file:` / aliases, and OP-gated server `shared-assets/` with interactive `falloff=custom` non-monotonic curves). Copying an export does not execute the operation in the world.

#### 8-Target Export, Re-import & Fidelity Matrix

Unsupported formats return empty content, auto-advance to the first valid format tab, and explain why inside the preview box. Clicking **Import Clipboard** opens an interactive **pre-apply field diff preview modal** (displaying the matched target, every `old -> new` field update and default-reset marker, with a live in-modal toggle between **`REPLACE` (resets unmentioned fields to defaults)** and **`MERGE` (retains unmentioned edits)** before committing changes), and rejects read-only queries (`status`, `list`, `presets`), `cancel all`, or out-of-range/unknown operations without mutating current form values.

| Target | Operations (`op`) | Exportable formats | Re-importable formats | Fidelity & schematic notes |
| --- | --- | --- | --- | --- |
| `surface2d.hud` | `push` / `patch` / `close` | `push`: V7, `define`, Flat Command, KubeJS<br>`patch` / `close`: V7, Flat Command, KubeJS | All exported formats | Preserves canvas coordinates, anchor, scale, angle, node template, track, and fade style |
| `surface2d.block` | `bind` / `unbind` | V7, KubeJS (`upsertV7Program`) | V7, KubeJS | Declarative block bindings have no flat chat command or `define` preset |
| `fx3d.world` | `push` / `patch` / `stop` | `push`: all 4 formats<br>`patch`: V7, KubeJS (`patchNear`)<br>`stop`: V7, Flat Command, KubeJS (`stopNear`) | All exported formats | Preserves shape, radius, height, speed, blend mode, and see-through flag |
| `fx3d.point_instance` | Preset definition | `define` preset, KubeJS (`upsertV7Program`) | `define` preset, KubeJS | Exports up to 64 instances; the 3D miniature viewport caps rendering at 24 and labels `24/N` simplified sampling |
| `fx3d.item` | `bind` / `unbind` | V7, KubeJS (`upsertV7Program`) | V7, KubeJS | Preserves target item, style, normalized pixel geometry (`px@16`), color, and glow |
| `audio.field` | `play` (fixed coords / relative `~ ~ ~` / global 2D), `bind`, `unbind`, `stop` | `play` fixed coords: V7, `/epiphy audio pos`, `EpiphyAudio.at` (unified dimension & coords)<br>`play` relative `~ ~ ~`: Flat Command & KubeJS (static V7 disabled with explicit reason)<br>`play` global 2D / `stop`: V7, Flat Command, KubeJS<br>`bind` / `unbind`: V7, KubeJS | All exported formats | Non-default dimensions, exact coordinates, and `curvePoints` round-trip losslessly; relative offsets (`~5`) or implicit-dimension `at <x y z>` are explicitly rejected |
| `world.ops` | `purge_fluid`, `sweep_fluid`, `replace_blocks`, `surface_contour`, `carve`, `place_structure`, `cancel`, `undo` | V7, `/epiphy worldops` Flat Command, `EpiphyWorldOps.*` KubeJS (no `define`) | V7, Flat Command, KubeJS | Preserves contour `width` / `thickness`, structure `rotation` (0/90/180/270°) & `snap`, 64-bit `Long` `jobId`, and `undo` conflict policy `forceUndo` (default `SKIP_MODIFIED` vs `force` overwrite); 3D view distinguishes schematic range, structure origin/heading, and cancel/undo task cards |
| `object_model` | `register` / `revoke` | V7, KubeJS (`upsertV7Program`) | V7, KubeJS | Preserves `target` unit ID, `targetPoint`, `scope`, `intrusiveness`, arbitration priority, and `presetRedirects` |

**Drafts, partial config saves & quarantine recovery**:
- **Drafts**: Studio isolates edit sessions per `targetId` (each owning its own parameter values, draft title, associated `loadedDraftSlug`, and unsaved `dirty` flag), persisted under `<gameDir>/epiphy-data/studio-drafts/` with safe ASCII filenames separated from Unicode/CJK display titles; both normal Save and **Save & Exit** share identical overwrite and cross-target conflict checks (switching to the conflicting target for explicit confirmation or **Save As** rather than silently force-overwriting or clearing other targets' dirty states), and recently deleted drafts can be restored in one click.
- **Partial save diagnostics**: Multi-module console saves track persistence per section; if a `.toml` write fails, unsaved draft markers stay active, distinguishing applied runtime memory mirrors from failed disk files so you can retry directly.
- **Quarantine (`FAULT_QUARANTINED`) & recovery**: When a bus handshake fault or `.corrupt.lock` triggers quarantine mode, server commands permit interactive read-only diagnostics (`help`, `debug status/checks`, `auth list/scopes/where`, `*.status`) while blocking all mutating commands, command blocks, and declared automation; Studio locks all temporary parameter edits, resets, clipboard imports, draft loads/saves/deletes, and live previews while keeping target browsing and export text inspection/copying available. Inspect logs, resolve the underlying storage issue (restore a verified `.bak` or remove `.corrupt.lock` after backing up), and restart to exit quarantine.

---

## Development and extensions

[Executors](#capability-executors) · [Loading and reloads](#entry-points--hot-reload) · [Access and validation](#capability-checks-access-and-validation) · [EOM overview](#eom-managed-object-model--mixin-governance) · [EOM integration guide](docs/eom-guide-and-examples.md)

The native mod uses Kotlin 2.2.21 and Java 17. The declarative contract is defined in `dev.epiphy.api.v7.*`. [PROTO v6](docs/archive/proto_v6_schema.json) is archived for reference. Native modules provide no legacy protocol converter. Each module maintains `assets/<modid>/lang/{en_us,zh_cn}.json`, combined by `BusTextCatalog`.

## V7 Declarative API

A V7 manifest specifies capabilities, parameters and triggers. The loader validates declarations from data packs, KubeJS scripts and mod code before dispatching operations to the corresponding module executors.

| Rule | Syntax and behavior |
| :--- | :--- |
| **Units and formats** | Distance `"30 block"` or `"12 px@64"`, duration `"20 tick"` or `"1000 ms"`, angular speed `"90 deg/s"`, color `"#E89B24"`. Compatible units convert automatically. A dimension mismatch prevents loading. |
| **Dependencies** | The loader infers dependencies from capability IDs such as `fx3d.item` and checks their major versions. There is no need to repeat them in `requires`. |
| **Visibility** | Use `locals` (`$locals.*`) for private references. Shared `define` entries require an `<owner>:` prefix. Other owners cannot overwrite them. Revoking the manifest removes its exports. |
| **Timing** | Item layers and block sound bindings apply on load. Banners and world effects register as templates and run when triggered. |
| **Presets** | A preset supplies parameters for an existing capability. A three-plane star flare is a preset of `fx3d.point_instance`. |

### Entry Points & Hot Reload

**Data packs.** Place JSON manifests in `data/<namespace>/epiphy_v7/<file>.json`. Validation and loading run when the world loads and on `/reload`.

**KubeJS.** Both bases accept manifests through `EpiphyNative.submitV7Program(...)`. For scripts that run again on `/kubejs reload`, use `EpiphyNative.upsertV7Program(...)` to update the same `programId` without registering it twice. The `core-bus` base also exposes `EpiphyControlBus.upsertV7(...)`.

**Kotlin / Java.** Create manifests with `V7Program.create(...)`, then call `loadBatch`, `upsertBatch` or `reloadAll`.

### Capability executors

If a required executor is missing, loading returns `EXECUTOR_NOT_REGISTERED`. Other operations reference preset-only capabilities.

| Capability | Executor |
| :--- | :--- |
| `object_model@1` | Registered (`epiphy-core`, active when `epiphy-object-model` is present) |
| `fx3d.item` · `fx3d.world` | Registered (`epiphy-fx3d`) |
| `fx3d.point_instance` | Preset only. Declare it in `define.presets` and consume it through `fx3d.world`. |
| `surface2d.hud` · `surface2d.block` | Registered (`epiphy-surface2d`) |
| `audio.field` | Registered (`epiphy-audio`) |
| `world.ops` | Registered (`epiphy-worldops`) |

### Example 1: Strongly-typed Kotlin / Java API

<details>
<summary>Create, load, trigger and revoke a manifest</summary>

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

</details>

### Example 2: KubeJS Script

<details>
<summary>Check capabilities and validate a manifest</summary>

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

</details>

### Capability checks, access and validation

- **Availability.** `checkCapability(...) == 'AVAILABLE'` confirms that the module and executor are present. Check `EpiphyNative.isDirectEngineAccessAllowed()` before accessing an engine directly.
- **Direct access.** On `core-bus` and the bundle, `EpiphyNative.get*` returns `null` and `require*` throws `SecurityException` by default. Use the [manifest entry points](#entry-points--hot-reload) for normal operation. Reserve `-Depiphy.devMode=true` for local debugging.
- **Validation.** `validateV7Program(...)` checks syntax and dimensions. At load time, `loadV7Programs(...)` and `upsertV7Programs(...)` also check executor registration and applicable bus permissions.

---

## EOM: Managed Object Model & Mixin Governance

**Epiphy Object Model (EOM, Epiphyllum oxypetalum [昙])** manages Mixin injection points and combines declarations from multiple modules. Modules declare injection methods with Mixin or MixinExtras. EOM tracks each managed node’s owner, conflict rules and failure policy.

[Conflict handling](#what-it-solves) · [Mechanisms](#what-you-can-do) · [Minimal example](#minimal-example-a-managed-mixin) · [Full guide and examples](docs/eom-guide-and-examples.md)

### What it solves

| Scenario | How EOM handles it |
| :--- | :--- |
| Multiple modules declare the same injection point | **Admission** depends on ownership, intrusiveness and weight. `before` / `after` constrain dispatch through `object_model@1`. Mixin still determines the actual order of Java injections. |
| An injection repeatedly throws exceptions | **Circuit breakers** count failures per node and disable the method at its threshold. Paired hooks can share a `faultGroup`. |
| A patch must be disabled at runtime | **Revocation** disables a node or module on the next method entry. The woven bytecode stays in place. |
| An injection has no effect | **Decision trees** show admission results and reasons for exclusion. Inspect them with `/epiphy debug` or `getEomDecisionTrees()`. |
| A module needs to reuse or adapt upstream configuration | **Load-time evaluation** resolves preset redirects, injection point overrides, cross-module field inheritance and relationship changes during loading or reloading. |

### What you can do

- **Compose and modify**: the default `COMPOSABLE` scope lets downstream modules add behavior at upstream injection points; upstream can seal key slots with `sealedSlots` or declare `ISOLATED` for exclusivity.
- **Intercept and replace**: `@Inject`, `@WrapMethod`, `@WrapOperation`, `@WrapWithCondition` and `@Modify*` are supported; when a node is revoked or tripped it falls back to vanilla behavior (`@WrapOperation` passes through, `@WrapWithCondition` returns `true`).
- **Choose a fault policy**: ordinary hooks swallow the exception and fall back by default; hooks touching the matrix stack or cancellation can use `RECORD_AND_RETHROW` to count and still rethrow, so broken state is not hidden.
- **Redirect upstream presets**: declare `domain:oldPreset->newPreset` and `PresetRegistry` follows it automatically; revoking restores the original.
- **Cold-path inheritance and relation rewrites**: objects can declare several parents and merge fields (looked up across injection points), add / remove / replace parents, or add typed links.
- **Non-linear topology**: on the V7 `object_model@1` dispatch path, branches can join a `mergeGroup` whose results are reduced once all of them finish.

### Minimal example: a managed Mixin

<details>
<summary>Java example · declare a managed injection point</summary>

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

</details>

Three layers, three jobs: `@V7Envelope` declares ownership and defaults, each inner `static @Mixin` picks a target class, and each `@EomNode` declares that method's slots, topology and fault policy. `.mixins.json` keeps empty class lists; inner Mixins are discovered by the plugin. Full rules, per-annotation fallbacks and known limits are in the **[EOM guide](docs/eom-guide-and-examples.md)**.

> [!NOTE]
> Known limits: the physical order between Java Mixin injection points is still decided by Mixin itself; on that path `before` / `after` are used for dependency checks, decision-tree export and `EomFastGate` runtime lookups (`getUnitOrderRank` / `resolveActiveInjectionRedirect` / thread-local shared state). Strict topological execution and `mergeGroup` reduction happen on the `object_model@1` dispatch path. Physical Mixin weaving and Stage-A slot activation are separate dimensions — rejected nodes remain woven but are bypassed immediately at method entry via their integer slot. Inheritance and relation rewrites are evaluated at load time only and never change the JVM class hierarchy.

---

## Architecture at a Glance

This diagram shows the governed base. Solid lines represent runtime requests. Dotted lines show coordination or compile-time dependencies. The minimal base omits the control bus.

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

Feature modules have no compile-time dependencies on each other or on `epiphy-bus`. The `epiphy-object-model` library builds independently. See the [control bus specification](docs/control-bus-architecture-proposal.md) for module responsibilities, connections and fault isolation.

<details>
<summary><b>Repository layout</b></summary>

```text
.
├── epiphy-api/            # Thin contract: V7 base & units, V7CanonicalExporter, GUI host SPI (panel.*), ControlBusSpi & BusTextCatalog, DirectCoreWindow, EomGovernanceBridge
├── epiphy-object-model/   # Standalone pure Java 17 EOM library (zero subproject/Kotlin deps): EOM declarations, five-tier arbitration, Kahn DAG, cross-env inspector (inspect.*), @V7Envelope processor & weaver
├── epiphy-core/           # Core infrastructure (modId: epiphy); merged with the object-model compiler it forms the core-lite base
│   ├── src/main/          #   atomic storage, data manager, async logging, config, CoreEomPanelContributors, telemetry, shaders, shared NativeBlockTrackerService, kernel claim & handshake isolation
│   └── src/compat/        #   KubeJS gateway EpiphyNative & EpiphyMath (with ScriptDataNormalizer)
├── epiphy-bus/            # Control bus; merged with core + object-model at packaging time into the core-bus base
│   ├── src/main/          #   GovernedControlBus, permission valve (boolean allow/deny + revocation tombstones + namegrant confirmation tokens), IMixinConfig foreign Mixin audit & BusMixinPanelContributor
│   └── src/compat/        #   KubeJS gateway EpiphyControlBus
├── epiphy-surface2d/      # 2D feature module (modId: epiphy_surface2d): text batching, FBO compositing, managed UI Mixins, pure-host control panel (EpiphyControlPanelScreen / SmoothVectorRenderer / ScissorStack) & world-plane interaction
├── epiphy-fx3d/           # 3D feature module (modId: epiphy_fx3d): item 3D engine, fx3d.item / fx3d.world executors, procedural meshes, world batch primitives
├── epiphy-audio/          # Spatial audio module (modId: epiphy_audio): server sound-field scheduler & cluster merging, client 3D OpenAL accessors & music ducking, audio.field@1 executor & /epiphy audio
├── epiphy-worldops/       # Server-only spatial module (modId: epiphy_worldops, zero Mixin / zero client classes / zero reflection): budgeted fluid purge, block replace, surface contour, carve, .nbt structure placement, undo rollback, world.ops@1 executor & /epiphy worldops
├── epiphy-bundle/         # Aggregate build: bundle (core-bus + surface2d + fx3d + audio + worldops), core-bus, core-lite & standalone object-model JAR
├── kubejs/                # Retained KubeJS scripts (bugfix, creative tab, pure-data recipes & examples)
└── docs/                  # Architecture spec, EOM guide, next-stage roadmap, 2D GUI takeover roadmap (planned, not yet active on vanilla screens) & historical archive/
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
   - **Configuration screen.** `EpiphyPanelHostBridge.createBestConfigScreen` opens `EpiphyControlPanelScreen` when `epiphy-surface2d` is installed and falls back to `EpiphyConfigScreen` otherwise.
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

Build from the repository root with **JDK 17**. Gradle can detect the JDK under `~/.jdks`.

```bash
./gradlew check build
```

`check` runs unit tests across the 8 independent modules and artifact gates across all 9 subprojects (including the aggregate `epiphy-bundle`).

| Gate | Main checks |
| :--- | :--- |
| `epiphy-api:test` | V7 base contracts (units, two-phase load & rollback, missing-executor rejection, quotas), max-2 official aliases, `BusTextCatalog` merging, `BinaryWire`, `SphereClusterMerger` & `WorldOpsGeometry` primitives, `object_model@1` / `world.ops@1` capability matrices |
| `epiphy-object-model:test` | Pure Java 17 zero-dependency core: five-tier sovereignty and anti-squatting arbitration, Kahn DAG & `mergeGroup` reduction, cross-target inheritance and relation rewrites, `@V7Envelope` processor checks, per-method switch and fault-policy bytecode weaving |
| `epiphy-core:test` | 5-domain engineering charter guards (case isolation, banned wording, anti-script-ism, Java 17 Mixin ecosystem, Bus arbitration & self-contained capability, anti-fragmentation, per-component locale symmetry & zero hardcoded CJK literals, GUI pure-host & real hook wiring), `.class` public ABI baseline (`PublicApiBytecodeContractTest`), ASM fatal-`Error` / C2S call-graph / reflection allowlist guards, shared block tracker regression, storage fault injection, handshake isolation, and Dedicated Server bytecode isolation |
| `epiphy-bus:test` | Permission valve, revocation tombstones, single claim, foreign Mixin audit, single active engine binding |
| `epiphy-surface2d:test` · `epiphy-fx3d:test` · `epiphy-audio:test` · `epiphy-worldops:test` | Pure native module regressions, binary codec, Dedicated Server / zero-client / zero-reflection bytecode isolation, `surface2d.*` / `fx3d.*` / `audio.field` / `world.ops` executor bindings |
| Artifact gates | No bundled Kotlin stdlib, no AP service file in runtime JARs, no JPMS split packages, no lateral coupling between peer modules, complete Mixin `refmap`, bundle internal ABI linkage guard, UTF-8 encoding, valid bundle & standalone `object-model` metadata |
| Post-edit archive & pre-commit gate (`.githooks/pre-commit`) | Explicitly wired via `./gradlew installGitHooks` running `tools/EpiphyCommitGate.java` (without silently overwriting existing hook managers): supports index-clean post-edit worktree archiving with fixed schema and structured actor identity (`record --worktree` / `verify --worktree`), and blocks `git commit` on bilingual `README` contract drift, undocumented public surface changes, broken Markdown links/anchors, unclosed code fences, unfinished placeholders, or missing/mismatched `.git/epiphy-audit/` records |

Read the [AI collaboration charter](AGENTS.md) and [engineering charter](.agent/rules/epiphy-engineering-charter.md) before contributing.

---

## Contributions and feedback

### Reporting issues

[Search existing issues](https://github.com/TIR-System/Epiphy-Components/issues) before filing a [bug report](https://github.com/TIR-System/Epiphy-Components/issues/new?template=bug_report.yml).

Include the mod filename, loader version, installation type, minimal reproduction steps, expected behavior and actual outcome. Attach complete logs and the managed console snapshot. For multiplayer issues include both client and server logs. Redact credentials and personal information before uploading.

### Submitting changes

Documentation corrections, translations and local fixes can be submitted as pull requests. For new modules, public protocol changes and major refactoring, consult the [roadmap](docs/next-stage-evolution-roadmap.md) and [GUI plans](docs/surface2d-gui-takeover-and-v7-preset-roadmap.md). Open a [feature proposal](https://github.com/TIR-System/Epiphy-Components/issues/new?template=feature_proposal.yml) describing the use case, expected behavior and compatibility implications.

[Contribution and release guide](CONTRIBUTING.md) · [PR checklist](.github/PULL_REQUEST_TEMPLATE.md) · [Handover notes](README-LLM.md)

---

## Authors & License

- **Epiphy-iLLUMs**: project founder, gameplay design, core maintainer; responsible for core feature design and implementation, project structure, modularization, debugging and refactoring direction.
- **Art Contributors**: *Dedicated attribution section; all art asset contributors are credited here (see [`CONTRIBUTING.md`](CONTRIBUTING.md) §6.2 for art contribution licensing).*
- **Gemini 4 series** (via Antigravity Agent) implemented the first working versions of components once the framework design was in place. It also contributed to WorldOps scheduling, audio admission, EOM prebinding and commit checks. See the [December 14 review](docs/audit-2026-12-14.md).
- **Claude 5.5 series** reviewed parts of the codebase, worked on the UI and proposed improvements for future iterations.
- **ChatGPT 6.3 series** (via Codex) contributed to user audits, engineering workflow design, Studio draft revision handling and renderer clock checks. See the [December 15 review](docs/audit-2026-12-15.md).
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
