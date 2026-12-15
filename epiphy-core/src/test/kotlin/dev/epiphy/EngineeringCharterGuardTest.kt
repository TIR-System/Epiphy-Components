// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy

import dev.epiphy.GuardTestSupport.discoverFeatureModules
import dev.epiphy.GuardTestSupport.discoverIncludedModules
import dev.epiphy.GuardTestSupport.discoverProdSourceRoots
import dev.epiphy.GuardTestSupport.extractBalancedBraces
import dev.epiphy.GuardTestSupport.locateRepoRoot
import dev.epiphy.api.i18n.BusTextCatalog
import dev.epiphy.api.v7.V7Capability
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * 工程宪章核心文档、已知边界注释、案例反向隔离、中性语气、版本 SSOT 与路线图证据对账门禁。
 * （其余领域门禁已按职责拆分为 LocalizationAndScriptGuardTest、ModuleOwnershipAndBusGuardTest、
 * GuiPlatformAndStudioGuardTest 与 SecurityAndCommitGateGuardTest。）
 */
class EngineeringCharterGuardTest {

    @Test
    fun `preset-only V7 capabilities stay distinct from registered executors in both READMEs`() {
        val root = locateRepoRoot()
        val executorHeadings = mapOf(
            "README.md" to "### 能力执行器一览",
            "README_EN.md" to "### Capability executors"
        )
        for ((name, heading) in executorHeadings) {
            val section = Files.readString(root.resolve(name))
                .substringAfter(heading, "")
                .substringBefore("\n### ")
            val table = section.lines().filter { it.startsWith("|") }
            for (capability in V7Capability.entries.filter { it.presetOnly }) {
                val documented = table.singleOrNull { it.startsWith("| `${capability.id}` |") }
                    ?: error("$name must give preset-only ${capability.id} its own capability row under '$heading'")
                assertTrue(documented.contains("`define.presets`"), "$name must identify the preset declaration entry")
            }
        }
    }

    @Test
    fun `Studio milestone completion requires capability registration and consumer acceptance`() {
        val root = locateRepoRoot()
        val roadmap = Files.readString(root.resolve("docs/next-stage-evolution-roadmap.md"))
        val stage = roadmap.substringAfter("#### C. ", "")
            .substringBefore("### 2.5")
        val status = Regex("""(?m)^\*\*验收状态\*\* `(IN_PROGRESS|VERIFIED)`(?:[ \t（(].*)?$""")
            .find(stage)?.groupValues?.get(1)
            ?: error("Studio milestone must declare an acceptance status")
        val checks = Regex("""(?m)^- \[([ x])] (模块能力|音频资产|导出消费者|模块与权限)：""")
            .findAll(stage).map { it.groupValues[2] to it.groupValues[1] }.toList()
        assertEquals(
            listOf("模块能力", "音频资产", "导出消费者", "模块与权限"),
            checks.map { it.first },
            "Studio milestone must retain all four acceptance scenarios"
        )
        val resemblesCompletion = Regex("""(?m)^#{3,4} .*S3\.5.*(?:已完成|全量落地)""").containsMatchIn(roadmap)
        if (status != "VERIFIED") {
            assertFalse(resemblesCompletion, "S3.5 heading claims completion before consumer acceptance")
            return
        }

        assertTrue(checks.all { it.second == "x" }, "Every Studio acceptance scenario must pass before closing S3.5-C")
        val objHeader = Regex("""object\s+(\w+)\s*:\s*StudioTargetDescriptor\s*\{""")
        val targetIdProp = Regex("""override\s+val\s+targetId\s*(?::\s*String)?\s*=\s*"([^"]+)"""")
        val registration = Regex("""ControlPanelRegistry\.registerStudioTarget\(\s*(\w+)\s*\)""")
        val sourcesByModule = discoverIncludedModules(root)
            .filter { it != "epiphy-bundle" }
            .associateWith { mod ->
                val dirs = listOf(root.resolve("$mod/src/main"), root.resolve("$mod/src/compat")).filter { Files.isDirectory(it) }
                dirs.flatMap { directory ->
                    Files.walk(directory).use { files ->
                        files.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }
                            .map { Files.readString(it) }.toList()
                    }
                }
            }
        val sources = sourcesByModule.values.flatten()
        val registeredNames = sources.flatMap { registration.findAll(it).map { match -> match.groupValues[1] }.toList() }.toSet()
        val registered = LinkedHashSet<String>()
        for (src in sources) {
            for (hdr in objHeader.findAll(src)) {
                val objName = hdr.groupValues[1]
                if (objName !in registeredNames) continue
                val blockSlice = extractBalancedBraces(src, hdr.range.last)
                val idMatch = targetIdProp.find(blockSlice)
                if (idMatch != null) {
                    registered.add(idMatch.groupValues[1])
                }
            }
        }
        val expected = V7Capability.entries.filter { it != V7Capability.BUS_SIGNAL && it != V7Capability.BUS_COORD }
            .map { it.id }.toSet()
        assertEquals(emptySet<String>(), expected - registered, "Missing Studio capability descriptors")

        val panelVmText = Files.readString(
            root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/ControlPanelViewModel.kt"),
            StandardCharsets.UTF_8
        )
        assertFalse(
            panelVmText.contains("studioValuesByTarget") || panelVmText.contains("exportActiveStudioBundle"),
            "Dead legacy embedded Studio state machine remains in ControlPanelViewModel.kt after Stage C3"
        )

        val allProdKotlin = sources.joinToString("\n")
        assertTrue(
            allProdKotlin.contains("StudioParamSpec.PresetRef("),
            "StudioParamSpec.PresetRef contract is unused by all StudioTargetDescriptors"
        )

        val descriptorOwnerModules = sourcesByModule.filterValues { list ->
            list.any { registration.containsMatchIn(it) }
        }.keys
        for (mod in descriptorOwnerModules) {
            val testDir = root.resolve("$mod/src/test")
            val testText = if (Files.isDirectory(testDir)) {
                Files.walk(testDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) && (it.toString().endsWith(".kt") || it.toString().endsWith(".java")) }
                        .map { Files.readString(it, StandardCharsets.UTF_8) }
                        .toList()
                        .joinToString("\n")
                }
            } else ""
            assertTrue(
                testText.contains("V7ProgramParser") || testText.contains("V7ProgramRuntime"),
                "Module '$mod' registers StudioTargetDescriptor(s) but lacks real V7ProgramParser/V7ProgramRuntime consumer verification tests"
            )
        }
    }

    @Test
    fun `charter files exist and core subsystem classes document known boundaries`() {
        val root = locateRepoRoot()
        val requiredDocs = listOf(
            root.resolve("AGENTS.md"),
            root.resolve(".agent/rules/epiphy-engineering-charter.md"),
            root.resolve("README-LLM.md"),
            root.resolve("docs/archive/kubejs-issue-history.md"),
            root.resolve("docs/archive/proto_v6_schema.json")
        )
        for (doc in requiredDocs) {
            assertTrue(Files.isRegularFile(doc) && Files.size(doc) > 100L, "Required charter/archive file missing or empty: $doc")
        }

        val coreClassesRequiringBoundaries = listOf(
            "epiphy-api/src/main/kotlin/dev/epiphy/api/EpiphyVersions.kt",
            "epiphy-api/src/main/java/dev/epiphy/api/i18n/BusTextCatalog.java",
            "epiphy-api/src/main/java/dev/epiphy/api/io/BinaryWire.java",
            "epiphy-api/src/main/java/dev/epiphy/api/math/DeterministicHash.java",
            "epiphy-api/src/main/java/dev/epiphy/api/math/SphereClusterMerger.java",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/math/FloatPair.kt",
            "epiphy-api/src/main/java/dev/epiphy/api/math/PlaneRayProjector.java",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/bridge/AcceleratorDomain.kt",
            "epiphy-api/src/main/java/dev/epiphy/api/cache/BoundedCache.java",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/module/EpiphyModuleDescriptor.kt",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/preset/PresetRegistry.kt",
            "epiphy-api/src/main/java/dev/epiphy/api/spec/EpiphyProtocolSpec.java",
            "epiphy-api/src/main/java/dev/epiphy/api/track/TrackInterpolator.java",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/track/SceneStateModels.kt",
            "epiphy-api/src/main/java/dev/epiphy/api/v7/PureDataGuard.java",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/v7/V7Capability.kt",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/v7/V7Units.kt",
            "epiphy-api/src/main/java/dev/epiphy/api/v7/V7Values.java",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/v7/V7ProgramModel.kt",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/v7/V7ProgramBuilder.kt",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/v7/V7ProgramRuntime.kt",
            "epiphy-api/src/main/java/dev/epiphy/api/v7/V7FlatSpecParser.java",
            "epiphy-api/src/main/java/dev/epiphy/api/world/WorldOpsGeometry.java",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/perf/PerfSubsystemProvider.kt",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/bus/CapabilityGovernance.kt",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/bus/DirectCoreWindow.kt",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/bus/ControlBusSpi.kt",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/api/V7Envelope.java",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/api/EomNode.java",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/api/EomUnitSpec.java",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/api/CompiledDispatchPlan.java",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/api/EomEngineSpi.java",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/EomV7Codec.java",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/EomPlanCompiler.java",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/DefaultEomEngine.java",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/runtime/EomFastGate.java",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/ap/EomMixinAnnotationProcessor.java",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/weave/EomMixinBytecodeWeaver.java",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/weave/EomMixinPluginBase.java",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/inspect/EomInspectionSnapshot.java",
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/inspect/EomInspectionJsonExporter.java",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/panel/ControlPanelContracts.kt",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/panel/ControlPanelRegistry.kt",
            "epiphy-api/src/main/kotlin/dev/epiphy/api/v7/V7CanonicalExporter.kt",
            "epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/panel/ScissorStack.java",
            "epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/panel/SmoothVectorRenderer.java",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/PanelTheme.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/PanelMotionController.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/TopologyGraphRenderer.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/ControlPanelViewModel.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/EpiphyControlPanelScreen.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/OverviewRuntimeSampler.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/EpiphySurface2DClientBootstrap.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/EpiphyStudioScreen.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/StudioViewModel.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/StudioPreviewCanvas.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/StudioDraftStorage.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/StudioCanvasProjection.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/ColorPickerWidget.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/BlockItemPickerModal.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/AudioBrowserModal.kt",
            "epiphy-audio/src/main/kotlin/dev/epiphy/audio/client/LocalAudioAliasStore.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/EpiphyMod.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/core/EpiphyRuntime.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/core/bridge/EpiphyBridgeRegistry.kt",
            "epiphy-core/src/main/java/dev/epiphy/core/bridge/ScriptDataNormalizer.java",
            "epiphy-core/src/main/kotlin/dev/epiphy/core/command/EpiphySubcommandRegistry.kt",
            "epiphy-core/src/main/java/dev/epiphy/core/i18n/BusMessages.java",
            "epiphy-core/src/main/java/dev/epiphy/core/world/LevelLookup.java",
            "epiphy-core/src/main/java/dev/epiphy/core/world/NativeSectionScanner.java",
            "epiphy-core/src/main/java/dev/epiphy/core/world/BlockChangeHook.java",
            "epiphy-core/src/main/java/dev/epiphy/core/world/NativeBlockTrackerSavedData.java",
            "epiphy-core/src/main/kotlin/dev/epiphy/core/world/NativeBlockTrackerService.kt",
            "epiphy-core/src/main/java/dev/epiphy/core/world/ServerWorldQueries.java",
            "epiphy-core/src/main/java/dev/epiphy/core/player/PlayerItemLookup.java",
            "epiphy-core/src/compat/java/dev/epiphy/compat/curios/CuriosCompatBridge.java",
            "epiphy-core/src/main/java/dev/epiphy/core/kernel/EomOptionalIntegration.java",
            "epiphy-core/src/main/kotlin/dev/epiphy/core/kernel/CoreKernelBridge.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/core/storage/AtomicJsonStore.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/core/storage/RawJsonFileStore.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/core/storage/EpiphyDataManager.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/core/log/EpiphyLogEngine.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/core/debug/EpiphyDebugHub.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/core/config/EpiphyConfig.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/core/network/EpiphyNetwork.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/core/network/EpiphyAssetDistributionService.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/client/config/CoreEomPanelContributors.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/client/config/EpiphyConfigScreen.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/client/config/EpiphyPanelHostBridge.kt",
            "epiphy-core/src/main/kotlin/dev/epiphy/client/debug/EpiphyRenderPerfReporter.kt",
            "epiphy-core/src/main/java/dev/epiphy/client/util/PoseStackWatermark.java",
            "epiphy-core/src/main/java/dev/epiphy/client/util/RenderFaultCircuitBreaker.java",
            "epiphy-core/src/main/java/dev/epiphy/client/shader/EpiphyCoreShaders.java",
            "epiphy-audio/src/main/kotlin/dev/epiphy/audio/EpiphyAudioMod.kt",
            "epiphy-audio/src/main/kotlin/dev/epiphy/audio/config/EpiphyAudioConfig.kt",
            "epiphy-audio/src/main/java/dev/epiphy/audio/common/AudioAttenuationMath.java",
            "epiphy-audio/src/main/kotlin/dev/epiphy/audio/common/AudioFieldModels.kt",
            "epiphy-audio/src/main/kotlin/dev/epiphy/audio/common/AudioSpecParser.kt",
            "epiphy-audio/src/main/java/dev/epiphy/audio/common/AudioBinaryCodec.java",
            "epiphy-audio/src/main/java/dev/epiphy/audio/client/NativeAudioClientAccess.java",
            "epiphy-audio/src/main/java/dev/epiphy/audio/client/AudioClientPlayerEngine.java",
            "epiphy-audio/src/main/java/dev/epiphy/audio/client/ExternalAudioDecoder.java",
            "epiphy-audio/src/main/java/dev/epiphy/audio/client/ExternalOpenAlPlayer.java",
            "epiphy-audio/src/main/kotlin/dev/epiphy/audio/client/EpiphyAudioClientBootstrap.kt",
            "epiphy-audio/src/main/kotlin/dev/epiphy/audio/server/AudioServerScheduler.kt",
            "epiphy-audio/src/main/kotlin/dev/epiphy/audio/server/AudioCommands.kt",
            "epiphy-audio/src/main/kotlin/dev/epiphy/audio/server/AudioJsFacade.kt",
            "epiphy-audio/src/main/kotlin/dev/epiphy/audio/v7/AudioV7Executor.kt",
            "epiphy-worldops/src/main/kotlin/dev/epiphy/worldops/EpiphyWorldOpsMod.kt",
            "epiphy-worldops/src/main/kotlin/dev/epiphy/worldops/config/WorldOpsConfig.kt",
            "epiphy-worldops/src/main/kotlin/dev/epiphy/worldops/WorldOpsModels.kt",
            "epiphy-worldops/src/main/java/dev/epiphy/worldops/kernel/WorldOpsProtectionPolicy.java",
            "epiphy-worldops/src/main/java/dev/epiphy/worldops/kernel/WorldOpsUndoJournal.java",
            "epiphy-worldops/src/main/java/dev/epiphy/worldops/kernel/NativeWorldOpsKernels.java",
            "epiphy-worldops/src/main/kotlin/dev/epiphy/worldops/server/WorldOpsScheduler.kt",
            "epiphy-worldops/src/main/kotlin/dev/epiphy/worldops/server/WorldOpsCommands.kt",
            "epiphy-worldops/src/main/kotlin/dev/epiphy/worldops/server/WorldOpsJsFacade.kt",
            "epiphy-worldops/src/main/kotlin/dev/epiphy/worldops/v7/WorldOpsV7Executor.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/EpiphySurface2DMod.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/config/Surface2DConfig.kt",
            "epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/fbo/FboCachePool.java",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/fbo/SurfaceFboCompositor.kt",
            "epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/hook/GuiInterceptionHooks.java",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/world/WorldPlaneInteraction.kt",
            "epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/NativeSurface2DAccelerator.java",
            "epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/text/NativeTextBatchEngine.java",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/common/Surface2DSceneModel.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/common/Surface2DBinaryCodec.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/server/Surface2DServerDispatcher.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/server/Surface2DBlockTracker.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/server/Surface2DCommands.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/scene/RichTextLayoutCompiler.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/scene/Surface2DPrimitiveRenderer.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/scene/Surface2DClientEngine.kt",
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/v7/Surface2DV7Executors.kt",
            "epiphy-surface2d/src/compat/kotlin/dev/epiphy/surface2d/compat/modernui/ModernUiGlyphCaptureBackend.kt",
            "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/EpiphyFx3DMod.kt",
            "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/config/Fx3DConfig.kt",
            "epiphy-fx3d/src/main/java/dev/epiphy/fx3d/client/material/Fx3DRenderTypePool.java",
            "epiphy-fx3d/src/main/java/dev/epiphy/fx3d/item/Item3DRenderHooks.java",
            "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/item/NativeItem3DBridge.kt",
            "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/item/NativeItem3DEngine.kt",
            "epiphy-fx3d/src/main/java/dev/epiphy/fx3d/item/ProceduralItemMeshBuilder.java",
            "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/item/Fx3DItemV7Executor.kt",
            "epiphy-fx3d/src/main/java/dev/epiphy/fx3d/world/NativeWorld3DBatchRenderer.java",
            "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/common/Fx3DWorldSceneModel.kt",
            "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/common/Fx3DWorldBinaryCodec.kt",
            "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/server/Fx3DWorldServerDispatcher.kt",
            "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/server/Fx3DCommands.kt",
            "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/client/world/Fx3DWorldClientEngine.kt",
            "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/v7/Fx3DWorldV7Executor.kt",
            "epiphy-bus/src/main/kotlin/dev/epiphy/bus/GovernedControlBus.kt",
            "epiphy-bus/src/main/kotlin/dev/epiphy/bus/EpiphyBusBootstrap.kt",
            "epiphy-bus/src/main/kotlin/dev/epiphy/bus/audit/ForeignMixinAuditor.kt",
            "epiphy-bus/src/main/kotlin/dev/epiphy/bus/audit/BusMixinPanelContributor.kt",
            "epiphy-bus/src/main/kotlin/dev/epiphy/bus/valve/PermissionValveStore.kt",
            "epiphy-bus/src/main/kotlin/dev/epiphy/bus/valve/NativePermissionValve.kt",
            "epiphy-bus/src/compat/kotlin/dev/epiphy/bus/compat/kubejs/EpiphyBusKubeJSPlugin.kt"
        )

        val missingBoundaryDocs = ArrayList<String>()
        for (rel in coreClassesRequiringBoundaries) {
            val file = root.resolve(rel)
            assertTrue(Files.isRegularFile(file), "Expected core/module file does not exist: $file")
            val text = Files.readString(file, StandardCharsets.UTF_8)
            if (!text.contains("已知边界") && !text.contains("Limitations")) {
                missingBoundaryDocs.add(rel)
            }
        }

        if (missingBoundaryDocs.isNotEmpty()) {
            fail<Unit>(
                "Core & module subsystem classes must candidly document their known boundaries ('已知边界' or 'Limitations'), " +
                    "missing in:\n  - " + missingBoundaryDocs.joinToString("\n  - ")
            )
        }
    }

    @Test
    fun `dynamic reverse case-isolation guard blocks downstream case concepts in generic layers`() {
        val root = locateRepoRoot()

        val allowedGenericIds = setOf(
            "epiphy:main",
            "epiphy:screen_danmaku",
            "epiphy:spatial_fx",
            "epiphy:audio",
            "epiphy:render_debug",
            "epiphy:ui_masked_fill",
            "epiphy:stuff"
        )
        val genericDomainNames = setOf(
            "surface", "surface2d", "audio", "block", "world", "world_ops",
            "item3d", "item3d_part", "fx3d", "progress_bar",
            "white_pixel", "glow_ribbon", "star_flare",
            "end_portal", "end_gateway",
            "screen_danmaku", "spatial_fx", "render_debug", "ui_masked_fill"
        )

        val exactSubstringTokens = LinkedHashSet<String>()
        val wordBoundaryTokens = LinkedHashSet<String>()
        val kubejsDir = root.resolve("kubejs")
        val idPattern = Regex("""\bepiphy:([a-z0-9_]+)(?![/a-z0-9_])""")
        val twoArgRegPattern = Regex("""\bregisterPreset\s*\(\s*['"][^'"]+['"]\s*,\s*['"]([^'"]+)['"]""")
        val oneArgRegPattern = Regex("""\bregister(?:Preset|Part|Shader|Widget)\s*\(\s*['"]([^'"]+)['"]""")

        if (Files.isDirectory(kubejsDir)) {
            Files.walk(kubejsDir).use { stream ->
                for (p in stream) {
                    if (!Files.isRegularFile(p) || !p.fileName.toString().endsWith(".js")) continue
                    val normPath = p.toString().replace('\\', '/')
                    if (!normPath.contains("小玩意与案例") && !normPath.contains("拆解台")) continue
                    val src = Files.readString(p, StandardCharsets.UTF_8)
                    for (m in idPattern.findAll(src)) {
                        val fullId = m.value
                        val localName = m.groupValues[1]
                        if (fullId !in allowedGenericIds && !localName.startsWith("textures") && localName !in genericDomainNames) {
                            wordBoundaryTokens.add(fullId)
                            if (localName.contains('_') && localName.length >= 5) {
                                wordBoundaryTokens.add(localName)
                            }
                        }
                    }
                    for (m in twoArgRegPattern.findAll(src)) {
                        val presetId = m.groupValues[1].trim()
                        if (presetId.length >= 4 && presetId !in genericDomainNames) {
                            wordBoundaryTokens.add(presetId)
                        }
                    }
                    for (m in oneArgRegPattern.findAll(src)) {
                        val arg1 = m.groupValues[1].trim()
                        if (arg1.length >= 4 && arg1 !in genericDomainNames) {
                            wordBoundaryTokens.add(arg1)
                        }
                    }
                }
            }
        }

        val staticCaseAndWeaponParts = listOf(
            "imperius" + "_test",
            "epiphy" + "_cosmos",
            "rnfmabj",
            "混沌" + "殉爆",
            "剑" + "身",
            "剑" + "刃",
            "剑" + "格",
            "刀" + "刃",
            "护" + "手"
        )
        exactSubstringTokens.addAll(staticCaseAndWeaponParts)
        val compiledWordPatterns = wordBoundaryTokens.map { tok -> tok to Regex("""\b${Regex.escape(tok)}\b""", RegexOption.IGNORE_CASE) }

        val genericRoots = discoverProdSourceRoots(root).toMutableList()
        if (Files.isDirectory(kubejsDir)) {
            Files.walk(kubejsDir, 3).use { stream ->
                stream.filter { Files.isDirectory(it) && it.fileName.toString() == "通用组件" }
                    .forEach { genericRoots.add(it) }
            }
        }

        val violations = ArrayList<String>()
        for (gRoot in genericRoots) {
            if (!Files.isDirectory(gRoot)) continue
            Files.walk(gRoot).use { stream ->
                for (file in stream) {
                    if (!Files.isRegularFile(file)) continue
                    val fn = file.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java") && !fn.endsWith(".js")) continue
                    val lines = Files.readAllLines(file, StandardCharsets.UTF_8)
                    val relPath = root.relativize(file).toString().replace('\\', '/')
                    for ((idx, line) in lines.withIndex()) {
                        for (tok in exactSubstringTokens) {
                            if (line.contains(tok, ignoreCase = true)) {
                                violations.add("$relPath:${idx + 1} references case-specific token '$tok' -> ${line.trim()}")
                            }
                        }
                        for ((tok, regex) in compiledWordPatterns) {
                            if (regex.containsMatchIn(line)) {
                                violations.add("$relPath:${idx + 1} references case-specific identifier '$tok' -> ${line.trim()}")
                            }
                        }
                    }
                }
            }
        }

        if (violations.isNotEmpty()) {
            fail<Unit>(
                "Violation of 'Mechanism -> General Capability -> Downstream Case' charter!\n" +
                    "Generic engine/component files must not reference downstream cases or specific weapon parts:\n  - " +
                    violations.take(20).joinToString("\n  - ")
            )
        }
    }

    @Test
    fun `declarative neutral tone guard blocks promotional hype and unmeasured latency claims`() {
        val root = locateRepoRoot()

        val bannedPhrases = listOf(
            "铁" + "桶",
            "无懈" + "可击",
            "黑科" + "技",
            "连根" + "拔除",
            "极" + "速",
            "极" + "致",
            "丝" + "滑",
            "永" + "不",
            "零损" + "耗",
            "零开" + "销",
            "零全局" + "污染",
            "绝对" + "恢复",
            "绝对" + "安全",
            "绝对" + "确定性",
            "彻底" + "根治",
            "彻底" + "消除",
            "彻底" + "告别",
            "彻底" + "淘汰",
            "100%" + " 安全",
            "100%" + " 兼容",
            "100%" + " 零",
            "100%" + " 移除",
            "100%" + " 原版",
            "100%" + " 纯",
            "bullet" + "proof",
            "flaw" + "less",
            "blazingly" + " fast",
            "zero-" + "overhead",
            "zero-" + "pollution"
        )
        // 单独用负向回顾正则拦截“完美”，避免误伤宪章的“默认不完美原则 / 并不完美”
        val bannedPerfectionRegex = Regex("""(?<!不)完""" + """美""")

        val unmeasuredLatencyClaimRegex = Regex("""(?:<=?|<)\s*\d+(?:\.\d+)?\s*(?:ns|us|µs|ms)\b""", RegexOption.IGNORE_CASE)
        val nonPromotionalThresholdHintRegex = Regex(
            """(?:阈值|下限|上限|截断|间隔|预算|防抖|断档|采样|分桶|帧耗时|步长|插值|淡入|淡出|冷却|节流|timeout|threshold|budget|clamp|interval|truncat|debounce|gap|bucket|window|tick|tps|mspt|frame|cooldown|throttle)""",
            RegexOption.IGNORE_CASE
        )

        val violations = ArrayList<String>()

        val codeRoots = discoverProdSourceRoots(root).toMutableList()
        val kubejsDir = root.resolve("kubejs")
        if (Files.isDirectory(kubejsDir)) {
            Files.walk(kubejsDir, 3).use { stream ->
                stream.filter { Files.isDirectory(it) && it.fileName.toString() == "通用组件" }
                    .forEach { codeRoots.add(it) }
            }
        }
        for (cRoot in codeRoots) {
            if (!Files.isDirectory(cRoot)) continue
            Files.walk(cRoot).use { stream ->
                for (file in stream) {
                    if (!Files.isRegularFile(file)) continue
                    val fn = file.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java") && !fn.endsWith(".js")) continue
                    val relPath = root.relativize(file).toString().replace('\\', '/')
                    val lines = Files.readAllLines(file, StandardCharsets.UTF_8)
                    var inBlockComment = false
                    for ((idx, rawLine) in lines.withIndex()) {
                        val trimmed = rawLine.trim()
                        if (trimmed.startsWith("/*")) inBlockComment = true
                        val isComment = inBlockComment || trimmed.startsWith("//") || trimmed.startsWith("*") || rawLine.contains("//")
                        if (isComment) {
                            for (phrase in bannedPhrases) {
                                if (rawLine.contains(phrase, ignoreCase = true)) {
                                    violations.add("$relPath:${idx + 1} [persuasive/absolute phrase '$phrase']: $trimmed")
                                }
                            }
                            if (bannedPerfectionRegex.containsMatchIn(rawLine)) {
                                violations.add("$relPath:${idx + 1} [persuasive phrase '完美']: $trimmed")
                            }
                            val m = unmeasuredLatencyClaimRegex.find(rawLine)
                            if (m != null && !nonPromotionalThresholdHintRegex.containsMatchIn(rawLine)) {
                                violations.add("$relPath:${idx + 1} [unmeasured latency claim '${m.value}']: $trimmed")
                            }
                        }
                        if (inBlockComment && trimmed.contains("*/")) inBlockComment = false
                    }
                }
            }
        }

        val primaryDocs = listOf(
            root.resolve("AGENTS.md"),
            root.resolve(".agent/rules/epiphy-engineering-charter.md"),
            root.resolve("README.md"),
            root.resolve("README_EN.md"),
            root.resolve("README-LLM.md"),
            root.resolve("CONTRIBUTING.md"),
            root.resolve("docs/control-bus-architecture-proposal.md"),
            root.resolve("docs/next-stage-evolution-roadmap.md"),
            root.resolve("docs/surface2d-gui-takeover-and-v7-preset-roadmap.md"),
            root.resolve("docs/eom-guide-and-examples.md"),
            root.resolve("docs/audio-assets.md"),
            root.resolve("docs/migration-ledger.md"),
            root.resolve("docs/kube-mods-rhino-es5-es6-compatibility.md"),
            root.resolve("epiphy-core/src/main/resources/META-INF/mods.toml"),
            root.resolve("epiphy-surface2d/src/main/resources/META-INF/mods.toml"),
            root.resolve("epiphy-fx3d/src/main/resources/META-INF/mods.toml"),
            root.resolve("epiphy-audio/src/main/resources/META-INF/mods.toml"),
            root.resolve("epiphy-worldops/src/main/resources/META-INF/mods.toml"),
            root.resolve("epiphy-core/src/main/resources/assets/epiphy/lang/zh_cn.json"),
            root.resolve("epiphy-core/src/main/resources/assets/epiphy/lang/en_us.json"),
            root.resolve("epiphy-bus/src/main/resources/assets/epiphy_bus/lang/zh_cn.json"),
            root.resolve("epiphy-bus/src/main/resources/assets/epiphy_bus/lang/en_us.json"),
            root.resolve("epiphy-surface2d/src/main/resources/assets/epiphy_surface2d/lang/zh_cn.json"),
            root.resolve("epiphy-surface2d/src/main/resources/assets/epiphy_surface2d/lang/en_us.json"),
            root.resolve("epiphy-fx3d/src/main/resources/assets/epiphy_fx3d/lang/zh_cn.json"),
            root.resolve("epiphy-fx3d/src/main/resources/assets/epiphy_fx3d/lang/en_us.json"),
            root.resolve("epiphy-audio/src/main/resources/assets/epiphy_audio/lang/zh_cn.json"),
            root.resolve("epiphy-audio/src/main/resources/assets/epiphy_audio/lang/en_us.json"),
            root.resolve("epiphy-worldops/src/main/resources/assets/epiphy_worldops/lang/zh_cn.json"),
            root.resolve("epiphy-worldops/src/main/resources/assets/epiphy_worldops/lang/en_us.json")
        )
        for (doc in primaryDocs) {
            if (!Files.isRegularFile(doc)) continue
            val relPath = root.relativize(doc).toString().replace('\\', '/')
            val lines = Files.readAllLines(doc, StandardCharsets.UTF_8)
            var inBannedExampleBlock = false
            for ((idx, rawLine) in lines.withIndex()) {
                if (rawLine.contains("<!-- charter-banned-examples-start -->")) {
                    inBannedExampleBlock = true
                    continue
                }
                if (rawLine.contains("<!-- charter-banned-examples-end -->")) {
                    inBannedExampleBlock = false
                    continue
                }
                if (inBannedExampleBlock) continue
                if (rawLine.contains("禁止“") || rawLine.contains("禁止\"") || rawLine.contains("禁用词")) continue

                for (phrase in bannedPhrases) {
                    if (rawLine.contains(phrase, ignoreCase = true)) {
                        violations.add("$relPath:${idx + 1} [persuasive/absolute phrase '$phrase']: ${rawLine.trim()}")
                    }
                }
                if (bannedPerfectionRegex.containsMatchIn(rawLine)) {
                    violations.add("$relPath:${idx + 1} [persuasive phrase '完美']: ${rawLine.trim()}")
                }
                val m = unmeasuredLatencyClaimRegex.find(rawLine)
                if (m != null && !nonPromotionalThresholdHintRegex.containsMatchIn(rawLine)) {
                    violations.add("$relPath:${idx + 1} [unmeasured latency claim '${m.value}']: ${rawLine.trim()}")
                }
            }
        }

        if (violations.isNotEmpty()) {
            fail<Unit>(
                "Violation of Declarative & Neutral Engineering Documentation Charter!\n" +
                    "Replace promotional/absolute claims or unmeasured latency numbers with factual mechanisms and known boundaries:\n  - " +
                    violations.take(25).joinToString("\n  - ")
            )
        }
    }

    @Test
    fun `version single source of truth matches between gradle properties and EpiphyMod VERSION`() {
        val root = locateRepoRoot()
        val props = java.util.Properties()
        Files.newBufferedReader(root.resolve("gradle.properties"), StandardCharsets.UTF_8).use { props.load(it) }
        val expectedModVersion = props.getProperty("mod_version")?.trim()
        assertTrue(!expectedModVersion.isNullOrEmpty(), "mod_version must be defined in gradle.properties")
        assertTrue(
            expectedModVersion == EpiphyMod.VERSION,
            "Version drift detected: gradle.properties mod_version='$expectedModVersion' vs EpiphyMod.VERSION='${EpiphyMod.VERSION}'"
        )
    }


    @Test
    fun `roadmap completion claims stay backed by real implementation evidence`() {
        val root = locateRepoRoot()
        val violations = ArrayList<String>()
        val roadmapSrc = Files.readString(root.resolve("docs/next-stage-evolution-roadmap.md"), StandardCharsets.UTF_8)
        if (!Files.isRegularFile(root.resolve("epiphy-audio/src/main/java/dev/epiphy/audio/client/AudioDurationProbe.java"))) {
            violations.add("Missing AudioDurationProbe implementation required by Studio local audio browser")
        }

        fun isStageMarkedDone(stageId: String): Boolean =
            Regex("""\|\s*\*\*${Regex.escape(stageId)}\*\*\s*\|[^\n]*\|\s*`(?:COMPLETED|VERIFIED)`\s*\|""").containsMatchIn(roadmapSrc)

        if (isStageMarkedDone("C4")) {
            val hasGovC2S = Files.walk(root.resolve("epiphy-bus/src")).use { s ->
                s.filter { Files.isRegularFile(it) }.anyMatch { Files.readString(it, StandardCharsets.UTF_8).contains("denyOwner") }
            }
            if (!hasGovC2S) {
                violations.add("Stage C4 is marked COMPLETED in roadmap without governance C2S / non-OP security tests")
            }
        }
        val eomRequiredClasses = mapOf(
            "E0" to "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/ir/EomBehaviorIR.java",
            "E1" to "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/ap/MixinLoweringEmitter.java",
            "E2" to "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/weave/AsmBehaviorWeaver.java"
        )
        for ((stageId, reqClassRel) in eomRequiredClasses) {
            if (isStageMarkedDone(stageId) && !Files.isRegularFile(root.resolve(reqClassRel))) {
                violations.add("Stage $stageId is marked COMPLETED in roadmap, but required implementation '$reqClassRel' does not exist")
            }
        }
        val guiTakeoverDoc = Files.readString(
            root.resolve("docs/surface2d-gui-takeover-and-v7-preset-roadmap.md"),
            StandardCharsets.UTF_8
        )
        if (!guiTakeoverDoc.contains("PROPOSAL") &&
            !Files.isRegularFile(root.resolve("epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/takeover/CompiledScreenPlan.java"))
        ) {
            violations.add("surface2d-gui-takeover-and-v7-preset-roadmap.md left PROPOSAL state without CompiledScreenPlan implementation")
        }
        assertEquals(emptyList<String>(), violations, "Roadmap evidence reconciliation failed:\n  - " + violations.joinToString("\n  - "))
    }
}