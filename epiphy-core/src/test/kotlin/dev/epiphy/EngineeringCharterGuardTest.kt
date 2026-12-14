// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy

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
import java.nio.file.Paths

/**
 * 工程宪章编译期自动化门禁（对应根目录 `AGENTS.md` 与 `.agent/rules/epiphy-engineering-charter.md`）：
 * 1. 校验工程宪章文件存在，且各模块核心子系统类注释如实标注「已知边界」；
 * 2. 动态扫描下游案例脚本提取专属标识，反向拦截任何案例概念或具象器械部位词汇倒灌进核心层与通用模块；
 * 3. 扫描源码注释、文档与多模块语言包，拦截宣传修辞、绝对化断言与无测量协议支撑的裸耗时承诺；
 * 4. 校验全仓各模块的 Mixin 高危排他注解豁免、`@V7Envelope` 包裹，以及 Mixin 生态纯 Java 17 统一规范；
 * 5. 校验组件级语言包（`epiphy`、`epiphy_bus`、`epiphy_surface2d`、`epiphy_fx3d`、`epiphy_audio`）各自独立持有、双语键完全对称、经 `BusTextCatalog` 拼合零冲突，且生产源码零硬编码中文文本；
 * 6. 拦截脚本时代遗留反模式（如用 `runCatching` 包裹 `withDirectCore` 造成每帧装箱、旧版协议残留符号、功能模块绕过权限阀裸注册 `/epiphy` 子指令等）。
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

    private fun extractBalancedBraces(text: String, openBraceIdx: Int): String {
        if (openBraceIdx < 0 || openBraceIdx >= text.length || text[openBraceIdx] != '{') return ""
        var depth = 0
        var i = openBraceIdx
        while (i < text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(openBraceIdx, i + 1)
                }
            }
            i++
        }
        return text.substring(openBraceIdx)
    }

    private fun locateRepoRoot(): Path {
        val candidates = listOf(
            Paths.get("").toAbsolutePath().normalize(),
            Paths.get("..").toAbsolutePath().normalize()
        )
        return candidates.firstOrNull { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
            ?: error("Unable to locate repository root containing settings.gradle.kts from ${Paths.get("").toAbsolutePath()}")
    }

    private fun discoverIncludedModules(root: Path): List<String> {
        val settingsText = Files.readString(root.resolve("settings.gradle.kts"), StandardCharsets.UTF_8)
        val includeBlock = Regex("""include\s*\(([^)]*)\)""", RegexOption.DOT_MATCHES_ALL)
            .find(settingsText)?.groupValues?.get(1)
            ?: error("Unable to parse include(...) in settings.gradle.kts")
        return Regex(""""([a-z0-9-]+)"""").findAll(includeBlock).map { it.groupValues[1] }.toList()
    }

    private fun discoverFeatureModules(root: Path): List<String> {
        val infraModules = setOf("epiphy-api", "epiphy-object-model", "epiphy-core", "epiphy-bus", "epiphy-bundle")
        return discoverIncludedModules(root).filter { it !in infraModules }
    }

    private fun discoverProdSourceRoots(root: Path): List<Path> {
        val out = ArrayList<Path>()
        for (mod in discoverIncludedModules(root)) {
            if (mod == "epiphy-bundle") continue
            val mainDir = root.resolve("$mod/src/main")
            if (Files.isDirectory(mainDir)) out.add(mainDir)
            val compatDir = root.resolve("$mod/src/compat")
            if (Files.isDirectory(compatDir)) out.add(compatDir)
        }
        return out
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
    fun `mixin compatibility guard requires explicit justification for high-risk exclusive annotations`() {
        val root = locateRepoRoot()
        val mixinDirs = discoverIncludedModules(root)
            .filter { it != "epiphy-bundle" }
            .map { root.resolve("$it/src/main/java") }
            .filter { Files.isDirectory(it) }

        val destructiveAnnotRegex = Regex("""@(?:org\.spongepowered\.asm\.mixin\.(?:injection\.)?)?(Overwrite|Redirect)\b""")
        val violations = ArrayList<String>()

        for (mixinDir in mixinDirs) {
            assertTrue(Files.isDirectory(mixinDir), "Mixin source directory must exist: $mixinDir")
            Files.walk(mixinDir).use { stream ->
                for (file in stream) {
                    if (!Files.isRegularFile(file) || !file.fileName.toString().endsWith(".java")) continue
                    val relPath = root.relativize(file).toString().replace('\\', '/')
                    val content = Files.readString(file, StandardCharsets.UTF_8)
                    if (!Regex("""@Mixin\s*\(""").containsMatchIn(content)) continue
                    val hasExplicitJustification = content.contains("charter-approved-exclusive-mixin:")
                    val lines = content.lines()
                    for ((idx, rawLine) in lines.withIndex()) {
                        val trimmed = rawLine.trim()
                        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
                        val m = destructiveAnnotRegex.find(trimmed)
                        if (m != null && !hasExplicitJustification) {
                            violations.add(
                                "$relPath:${idx + 1} uses exclusive '@${m.groupValues[1]}' without 'charter-approved-exclusive-mixin:' justification. " +
                                    "Prefer Forge hooks or MixinExtras (@WrapOperation / @WrapWithCondition / @ModifyExpressionValue)."
                            )
                        }
                    }
                }
            }
        }

        if (violations.isNotEmpty()) {
            fail<Unit>(
                "Violation of Mixin Compatibility Charter (.agent/rules/epiphy-engineering-charter.md §5)!\n  - " +
                    violations.joinToString("\n  - ")
            )
        }

        // 动态发现 settings.gradle.kts 中所有功能模块，强制全量接入 EOM（EomMixinPluginBase + annotationProcessor + 行为注入 @V7Envelope/@EomNode）
        val featureModules = discoverFeatureModules(root)
        assertTrue(featureModules.size >= 3, "Expected >= 3 dynamically discovered feature modules, got $featureModules")
        val behaviorInjectorRegex = Regex(
            """@(?:Inject|WrapOperation|WrapWithCondition|WrapMethod|ModifyVariable|ModifyArg|ModifyArgs|ModifyConstant|ModifyReturnValue|ModifyExpressionValue|ModifyReceiver|Redirect|Overwrite)\b"""
        )
        var verifiedEomEnvelopes = 0
        var verifiedEomPlugins = 0
        for (modDirName in featureModules) {
            val modRoot = root.resolve(modDirName)
            val resDir = modRoot.resolve("src/main/resources")
            val mixinConfigs = if (Files.isDirectory(resDir)) {
                Files.list(resDir).use { s -> s.filter { it.fileName.toString().endsWith(".mixins.json") }.toList() }
            } else emptyList()
            if (mixinConfigs.isEmpty()) continue

            // 1. 凡携带 Mixin 的功能模块，其 build.gradle.kts 必须挂接 EOM 编译期注解处理器
            val gradleText = Files.readString(modRoot.resolve("build.gradle.kts"), StandardCharsets.UTF_8)
            assertTrue(
                gradleText.contains("annotationProcessor(objectModelProject)"),
                "Feature module '$modDirName' declares mixins and must wire annotationProcessor(objectModelProject) (Charter §5.2)"
            )

            // 2. Mixin 插件必须继承 EomMixinPluginBase
            for (cfg in mixinConfigs) {
                val cfgText = Files.readString(cfg, StandardCharsets.UTF_8)
                val pluginFqn = Regex(""""plugin"\s*:\s*"([^"]+)"""").find(cfgText)?.groupValues?.get(1)
                assertTrue(!pluginFqn.isNullOrBlank(), "Mixin config '${cfg.fileName}' in '$modDirName' must declare an EOM plugin")
                val pluginSrc = modRoot.resolve("src/main/java/${pluginFqn!!.replace('.', '/')}.java")
                assertTrue(Files.isRegularFile(pluginSrc), "Mixin plugin source missing: $pluginSrc")
                val pluginText = Files.readString(pluginSrc, StandardCharsets.UTF_8)
                assertTrue(
                    pluginText.contains("extends EomMixinPluginBase"),
                    "Feature module Mixin plugin '$pluginFqn' in '$modDirName' must extend EomMixinPluginBase (Charter §5.2)"
                )
                verifiedEomPlugins++
            }

            // 3. 扫描该模块全部 @Mixin 文件：行为注入类必须使用 @V7Envelope + @EomNode（纯 @Accessor/@Invoker 接口放行）
            val javaMain = modRoot.resolve("src/main/java")
            if (!Files.isDirectory(javaMain)) continue
            Files.walk(javaMain).use { stream ->
                for (file in stream) {
                    if (!Files.isRegularFile(file) || !file.fileName.toString().endsWith(".java")) continue
                    val src = Files.readString(file, StandardCharsets.UTF_8)
                    val codeLines = src.lines().filter {
                        val t = it.trim()
                        !t.startsWith("//") && !t.startsWith("*") && !t.startsWith("/*")
                    }.joinToString("\n")
                    if (Regex("""@Mixin\s*\(""").containsMatchIn(codeLines)) {
                        val relPath = root.relativize(file).toString().replace('\\', '/')
                        val isPureAccessorInterface = Regex("""\binterface\b""").containsMatchIn(codeLines) &&
                            !behaviorInjectorRegex.containsMatchIn(codeLines)
                        if (!isPureAccessorInterface) {
                            assertTrue(
                                Regex("""@V7Envelope\s*\(""").containsMatchIn(codeLines) &&
                                    Regex("""@EomNode\s*\(""").containsMatchIn(codeLines),
                                "Feature module Mixin file '$relPath' with behavioral injection must wrap static @Mixin classes inside @V7Envelope + @EomNode (Charter §5.2)"
                            )
                            verifiedEomEnvelopes++
                        }
                    }
                }
            }
        }
        assertTrue(verifiedEomPlugins >= 3, "Expected at least 3 feature EomMixinPluginBase plugins, got $verifiedEomPlugins")
        assertTrue(verifiedEomEnvelopes >= 2, "Expected at least 2 @V7Envelope Mixin files across feature modules, got $verifiedEomEnvelopes")
    }

    @Test
    fun `per-component localization bundles stay symmetric, conflict-free on BusTextCatalog, and decoupled from upstream`() {
        val root = locateRepoRoot()
        data class ModuleBundleSpec(
            val moduleDir: String,
            val ownerId: String,
            val namespace: String,
            val requiredKeyPrefix: String
        )

        val specs = listOf(
            ModuleBundleSpec("epiphy-core", "epiphy", "epiphy", "epiphy."),
            ModuleBundleSpec("epiphy-bus", "epiphy_bus", "epiphy_bus", "epiphy_bus."),
            ModuleBundleSpec("epiphy-surface2d", "epiphy_surface2d", "epiphy_surface2d", "epiphy_surface2d."),
            ModuleBundleSpec("epiphy-fx3d", "epiphy_fx3d", "epiphy_fx3d", "epiphy_fx3d."),
            ModuleBundleSpec("epiphy-audio", "epiphy_audio", "epiphy_audio", "epiphy_audio."),
            ModuleBundleSpec("epiphy-worldops", "epiphy_worldops", "epiphy_worldops", "epiphy_worldops.")
        )

        val catalog = BusTextCatalog()
        for (spec in specs) {
            val enPath = root.resolve("${spec.moduleDir}/src/main/resources/assets/${spec.namespace}/lang/en_us.json")
            val zhPath = root.resolve("${spec.moduleDir}/src/main/resources/assets/${spec.namespace}/lang/zh_cn.json")
            assertTrue(Files.isRegularFile(enPath), "Missing en_us.json for ${spec.moduleDir}: $enPath")
            assertTrue(Files.isRegularFile(zhPath), "Missing zh_cn.json for ${spec.moduleDir}: $zhPath")

            val enMap = BusTextCatalog.parseFlatLangJson(Files.readString(enPath, StandardCharsets.UTF_8))
            val zhMap = BusTextCatalog.parseFlatLangJson(Files.readString(zhPath, StandardCharsets.UTF_8))
            assertTrue(enMap.isNotEmpty(), "Empty en_us.json in ${spec.moduleDir}")
            assertTrue(zhMap.isNotEmpty(), "Empty zh_cn.json in ${spec.moduleDir}")

            for ((k, v) in enMap) {
                assertTrue(v.isNotBlank(), "Blank English translation for '$k' in ${spec.moduleDir}")
                assertTrue(
                    k.startsWith(spec.requiredKeyPrefix),
                    "Localization key '$k' in ${spec.moduleDir} violates component ownership boundary (expected prefix '${spec.requiredKeyPrefix}')"
                )
            }
            for ((k, v) in zhMap) {
                assertTrue(v.isNotBlank(), "Blank Chinese translation for '$k' in ${spec.moduleDir}")
                assertTrue(
                    k.startsWith(spec.requiredKeyPrefix),
                    "Localization key '$k' in ${spec.moduleDir} violates component ownership boundary (expected prefix '${spec.requiredKeyPrefix}')"
                )
            }

            catalog.registerDirectEntries(spec.ownerId, "en_us", enMap)
            catalog.registerDirectEntries(spec.ownerId, "zh_cn", zhMap)

            val symmetryDiffs = catalog.auditLocaleSymmetry(spec.ownerId, "zh_cn")
            assertEquals(
                emptyList<String>(),
                symmetryDiffs,
                "en_us.json and zh_cn.json key sets drifted in ${spec.moduleDir}: $symmetryDiffs"
            )
        }

        assertEquals(
            emptyList<String>(),
            catalog.conflictsSnapshot(),
            "Cross-module key collisions detected when merging into BusTextCatalog: ${catalog.conflictsSnapshot()}"
        )
    }

    @Test
    fun `production mod sources contain zero hardcoded CJK string literals`() {
        val root = locateRepoRoot()
        val prodRoots = discoverProdSourceRoots(root)

        val stringLiteralRegex = Regex(""""(?:\\.|[^"\\])*"""")
        val cjkCharRegex = Regex("""[\u4E00-\u9FFF]""")
        val violations = ArrayList<String>()

        for (pRoot in prodRoots) {
            if (!Files.isDirectory(pRoot)) continue
            Files.walk(pRoot).use { stream ->
                for (file in stream) {
                    if (!Files.isRegularFile(file)) continue
                    val fn = file.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val relPath = root.relativize(file).toString().replace('\\', '/')
                    val lines = Files.readAllLines(file, StandardCharsets.UTF_8)
                    var inBlockComment = false
                    for ((idx, rawLine) in lines.withIndex()) {
                        val trimmed = rawLine.trim()
                        if (trimmed.startsWith("/*")) inBlockComment = true
                        if (inBlockComment) {
                            if (trimmed.contains("*/")) inBlockComment = false
                            continue
                        }
                        if (trimmed.startsWith("//") || trimmed.startsWith("*")) continue

                        val codePart = rawLine.substringBefore("//")
                        for (m in stringLiteralRegex.findAll(codePart)) {
                            if (cjkCharRegex.containsMatchIn(m.value)) {
                                violations.add("$relPath:${idx + 1} hardcoded CJK literal ${m.value} -> route via BusTextCatalog / lang JSON")
                            }
                        }
                    }
                }
            }
        }

        if (violations.isNotEmpty()) {
            fail<Unit>(
                "Hardcoded single-language CJK string literals are forbidden in production Java/Kotlin code! " +
                    "Define keys in the owning component's en_us.json + zh_cn.json and query via BusTextCatalog / BusMessages:\n  - " +
                    violations.take(25).joinToString("\n  - ")
            )
        }
    }

    @Test
    fun `anti-script-ism and Java 17 Mixin ecosystem guard blocks legacy script crutches`() {
        val root = locateRepoRoot()

        // 1. 已归档与已退役文件不得残留在活跃目录
        assertFalse(
            Files.exists(root.resolve("docs/proto_v6_schema.json")),
            "Obsolete docs/proto_v6_schema.json must stay archived under docs/archive/"
        )
        assertFalse(
            Files.exists(root.resolve("kubejs/startup_scripts/通用组件/Epiphy的-Spec与通用工具.js")),
            "Retired KubeJS spec utility script must stay deleted; use native :epiphy-api / :epiphy-core primitives"
        )

        // 2. Mixin 插件底座与紧耦合分发钩子必须统一为纯 Java 17（无同名 .kt）
        val requiredJavaMixinCompanions = listOf(
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/weave/EomMixinPluginBase.java" to
                "epiphy-object-model/src/main/kotlin/dev/epiphy/objectmodel/weave/EomMixinPluginBase.kt",
            "epiphy-fx3d/src/main/java/dev/epiphy/fx3d/item/Item3DRenderHooks.java" to
                "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/item/Item3DRenderHooks.kt",
            "epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/hook/GuiInterceptionHooks.java" to
                "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/hook/GuiInterceptionHooks.kt"
        )
        for ((javaRel, ktRel) in requiredJavaMixinCompanions) {
            assertTrue(Files.isRegularFile(root.resolve(javaRel)), "Expected Java 17 Mixin ecosystem class missing: $javaRel")
            assertFalse(Files.exists(root.resolve(ktRel)), "Legacy Kotlin Mixin companion must be removed: $ktRel")
        }

        // 2.5 epiphy-object-model 全模块（含测试）必须保持纯 Java 17，严禁混入任何 .kt 文件
        val eomSrcRoot = root.resolve("epiphy-object-model/src")
        assertTrue(Files.isDirectory(eomSrcRoot), "Missing epiphy-object-model/src directory")
        Files.walk(eomSrcRoot).use { stream ->
            val leakedKt = stream
                .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kt") }
                .map { root.relativize(it).toString().replace('\\', '/') }
                .toList()
            assertEquals(
                emptyList<String>(),
                leakedKt,
                "epiphy-object-model is a standalone pure-Java prerequisite library and must not contain Kotlin files: $leakedKt"
            )
        }

        // 3. 扫描生产源码拦截脚本化写法与旧版残留符号
        val prodRoots = discoverProdSourceRoots(root)
        val forbiddenSymbols = listOf(
            "ProtoV6SchemaDocument",
            "ProtoV6EnvelopeHeader",
            "adaptV5ToV6",
            "bindCompiledItemFromJs",
            "\\uE000"
        )
        val boxedDirectCoreRegex = Regex("""runCatching\s*\{[^}]*withDirectCore""")
        val violations = ArrayList<String>()

        for (pRoot in prodRoots) {
            if (!Files.isDirectory(pRoot)) continue
            Files.walk(pRoot).use { stream ->
                for (file in stream) {
                    if (!Files.isRegularFile(file)) continue
                    val fn = file.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val relPath = root.relativize(file).toString().replace('\\', '/')
                    val content = Files.readString(file, StandardCharsets.UTF_8)
                    for (sym in forbiddenSymbols) {
                        if (content.contains(sym)) {
                            violations.add("$relPath contains retired/script-era symbol '$sym'")
                        }
                    }
                    if (boxedDirectCoreRegex.containsMatchIn(content)) {
                        violations.add("$relPath wraps withDirectCore inside runCatching{} (boxes Result<T> on hot path; use try/catch)")
                    }
                }
            }
        }

        if (violations.isNotEmpty()) {
            fail<Unit>(
                "Anti-script-ism charter guard failed:\n  - " + violations.joinToString("\n  - ")
            )
        }
    }

    @Test
    fun `kubejs scripts export only declared symbols and guard direct engine getters behind bus gate`() {
        val root = locateRepoRoot()
        val kubejsDir = root.resolve("kubejs")
        if (!Files.isDirectory(kubejsDir)) return

        val jsBuiltinGlobals = setOf(
            "undefined", "null", "true", "false", "NaN", "Infinity", "arguments", "this",
            "Object", "Array", "String", "Number", "Boolean", "Math", "Date", "JSON", "RegExp", "Error", "Map", "Set",
            "parseInt", "parseFloat", "isNaN", "isFinite",
            "console", "global", "Client", "Utils", "Java", "Platform", "Text", "Item", "Block", "Ingredient",
            "EpiphyNative", "EpiphyMath", "EpiphyControlBus", "EpiphySurface2D", "EpiphyFX3D", "EpiphyAudio", "EpiphyWorldOps",
            "StartupEvents", "ServerEvents", "ClientEvents", "PlayerEvents", "BlockEvents", "ItemEvents",
            "EntityEvents", "LevelEvents", "NetworkEvents", "ForgeEvents", "KubeJSEvents", "RenderJSEvents",
            "Component", "NBT", "JsonIO", "ClientEvents", "KubeJS", "RenderJS", "Vec3d", "AABB", "BlockPos",
            "if", "for", "while", "switch", "catch", "return", "typeof", "new", "throw", "delete", "void", "function", "try", "else"
        )
        val fnDeclRegex = Regex("""\bfunction(?:\s+([A-Za-z_$][A-Za-z0-9_$]*))?\s*\(([^)]*)\)""")
        val arrowParenRegex = Regex("""\(([^()]*)\)\s*=>""")
        val arrowSingleRegex = Regex("""\b([A-Za-z_$][A-Za-z0-9_$]*)\s*=>""")
        val catchRegex = Regex("""\bcatch\s*\(\s*([A-Za-z_$][A-Za-z0-9_$]*)\s*\)""")
        val varStmtRegex = Regex("""\b(?:var|let|const)\s+([^;\n]+)""")
        val identStartRegex = Regex("""^([A-Za-z_$][A-Za-z0-9_$]*)""")
        val propRefRegex = Regex("""(?:^|[,{]\s*)(?:['"][^'"]+['"]|[A-Za-z_$][A-Za-z0-9_$]*)\s*:\s*([A-Za-z_$][A-Za-z0-9_$]*)\s*(?=[,}])""", RegexOption.MULTILINE)
        val standaloneCallRegex = Regex("""(?<![.\w$])([A-Za-z_$][A-Za-z0-9_$]*)\s*\(""")

        fun addParamList(rawParams: String, sink: MutableSet<String>) {
            for (part in rawParams.split(',')) {
                val clean = part.substringBefore('=').trim().removePrefix("...")
                val m = identStartRegex.find(clean)
                if (m != null) sink.add(m.groupValues[1])
            }
        }

        fun splitTopLevelCommas(stmt: String): List<String> {
            val res = ArrayList<String>()
            var depth = 0
            var start = 0
            for (i in stmt.indices) {
                when (stmt[i]) {
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> if (depth > 0) depth--
                    ',' -> if (depth == 0) {
                        res.add(stmt.substring(start, i))
                        start = i + 1
                    }
                }
            }
            res.add(stmt.substring(start))
            return res
        }

        fun stripJsCommentsAndStrings(src: String): String {
            val sb = StringBuilder(src.length)
            var i = 0
            val n = src.length
            while (i < n) {
                val c = src[i]
                if (c == '/' && i + 1 < n && src[i + 1] == '/') {
                    i += 2
                    while (i < n && src[i] != '\n') i++
                } else if (c == '/' && i + 1 < n && src[i + 1] == '*') {
                    i += 2
                    while (i + 1 < n && !(src[i] == '*' && src[i + 1] == '/')) {
                        if (src[i] == '\n') sb.append('\n')
                        i++
                    }
                    i += 2
                } else if (c == '\'' || c == '"' || c == '`') {
                    val quote = c
                    sb.append("\"\"")
                    i++
                    while (i < n && src[i] != quote) {
                        if (src[i] == '\\' && i + 1 < n) {
                            i += 2
                        } else {
                            if (src[i] == '\n') sb.append('\n')
                            i++
                        }
                    }
                    i++
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }

        val violations = ArrayList<String>()
        var scannedScripts = 0

        Files.walk(kubejsDir).use { stream ->
            for (file in stream) {
                if (!Files.isRegularFile(file) || !file.fileName.toString().endsWith(".js")) continue
                scannedScripts++
                val relPath = root.relativize(file).toString().replace('\\', '/')
                val rawSrc = Files.readString(file, StandardCharsets.UTF_8)
                val cleanSrc = stripJsCommentsAndStrings(rawSrc)

                val declared = HashSet<String>(jsBuiltinGlobals)
                for (m in fnDeclRegex.findAll(cleanSrc)) {
                    val fnName = m.groupValues[1]
                    if (fnName.isNotEmpty()) declared.add(fnName)
                    addParamList(m.groupValues[2], declared)
                }
                for (m in arrowParenRegex.findAll(cleanSrc)) {
                    addParamList(m.groupValues[1], declared)
                }
                for (m in arrowSingleRegex.findAll(cleanSrc)) {
                    declared.add(m.groupValues[1])
                }
                for (m in catchRegex.findAll(cleanSrc)) {
                    declared.add(m.groupValues[1])
                }
                for (m in varStmtRegex.findAll(cleanSrc)) {
                    for (clause in splitTopLevelCommas(m.groupValues[1])) {
                        val idMatch = identStartRegex.find(clause.trim())
                        if (idMatch != null) declared.add(idMatch.groupValues[1])
                    }
                }

                for (m in propRefRegex.findAll(cleanSrc)) {
                    val refIdent = m.groupValues[1]
                    if (refIdent !in declared) {
                        violations.add("$relPath references undeclared identifier '$refIdent' in object property -> '${m.value.trim()}'")
                    }
                }
                for (m in standaloneCallRegex.findAll(cleanSrc)) {
                    val fnIdent = m.groupValues[1]
                    if (fnIdent !in declared) {
                        val before = cleanSrc.substring(0, m.range.first).trimEnd()
                        if (!before.endsWith("function") && !before.endsWith(":")) {
                            violations.add("$relPath invokes undeclared standalone function '$fnIdent(...)'")
                        }
                    }
                }

                if (cleanSrc.contains(".getAudioClient(") && !cleanSrc.contains("isDirectEngineAccessAllowed")) {
                    violations.add("$relPath calls direct engine getter .getAudioClient() without checking isDirectEngineAccessAllowed()")
                }
            }
        }

        assertTrue(scannedScripts >= 10, "Expected at least 10 KubeJS scripts scanned, got $scannedScripts")
        if (violations.isNotEmpty()) {
            fail<Unit>(
                "KubeJS script integrity / bus-gate guard failed:\n  - " + violations.joinToString("\n  - ")
            )
        }

        // 退役门禁与职责边界校验：已迁入原生底座的服务端核心脚本不得复活，而基础 bug 修复必须保留在 KubeJS 层
        assertTrue(
            !Files.exists(kubejsDir.resolve("server_scripts/通用组件/Epiphy的-服务端核心.js")),
            "Retired Epiphy的-服务端核心.js must not reappear in kubejs/server_scripts"
        )
        assertTrue(
            Files.isRegularFile(kubejsDir.resolve("server_scripts/通用组件/Epiphy的-基础bug修复.js")),
            "Epiphy的-基础bug修复.js must remain a KubeJS script feature outside the native Mod"
        )

        // Kotlin 纯度门禁：禁止在生产 .kt 源码中直接写 java.lang.Boolean.parseBoolean 等 Java 包装类解析写法
        val javaInKtRegex = Regex("""\bjava\.lang\.(?:Boolean|Integer|Long|Double|Float)\.parse""")
        val ktPurityViolations = ArrayList<String>()
        val modules = discoverIncludedModules(root).filter { it != "epiphy-bundle" }
        for (mod in modules) {
            val srcRoot = root.resolve("$mod/src")
            if (!Files.isDirectory(srcRoot)) continue
            Files.walk(srcRoot).use { s ->
                for (f in s) {
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    if (!Files.isRegularFile(f) || !rel.endsWith(".kt") || "/test/" in rel) continue
                    val txt = Files.readString(f, StandardCharsets.UTF_8)
                    if (javaInKtRegex.containsMatchIn(txt)) {
                        ktPurityViolations.add(rel)
                    }
                }
            }
        }
        assertTrue(
            ktPurityViolations.isEmpty(),
            "Do not write Java-style boxed wrapper parsers inside .kt files: $ktPurityViolations"
        )
    }

    @Test
    fun `anti-fragmentation and single-responsibility module ownership guard`() {
        val root = locateRepoRoot()
        val kubejsDir = root.resolve("kubejs")

        // 1. 已退役的音频 JS 脚本不得回流
        assertFalse(
            Files.exists(kubejsDir.resolve("server_scripts/通用组件/Epiphy的-音频组件.js")),
            "Retired Epiphy的-音频组件.js must stay deleted (migrated to :epiphy-audio)"
        )
        assertFalse(
            Files.exists(kubejsDir.resolve("client_scripts/通用组件/Epiphy的-音频播放器.js")),
            "Retired Epiphy的-音频播放器.js must stay deleted (migrated to :epiphy-audio)"
        )
        assertFalse(
            Files.exists(kubejsDir.resolve("server_scripts/通用组件/Epiphy的-方块与区块组件.js")),
            "Retired Epiphy的-方块与区块组件.js must stay deleted (migrated to :epiphy-worldops)"
        )

        // 2. epiphy-core 严禁混入音频域源码或 WorldOps 地形批处理源码
        val coreMain = root.resolve("epiphy-core/src/main")
        val foreignCoreFiles = ArrayList<String>()
        Files.walk(coreMain).use { stream ->
            for (f in stream) {
                if (!Files.isRegularFile(f)) continue
                val fn = f.fileName.toString()
                if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                if (fn.contains("Audio", ignoreCase = true) ||
                    fn.contains("SoundEngine") ||
                    fn.contains("SoundManager") ||
                    fn.contains("WorldOps", ignoreCase = true)
                ) {
                    foreignCoreFiles.add(root.relativize(f).toString().replace('\\', '/'))
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            foreignCoreFiles,
            "Anti-fragmentation violation: epiphy-core must not own audio or WorldOps classes: $foreignCoreFiles"
        )

        // 3. 功能模块严禁各自私建重复的区块段扫描循环（必须统一订阅 epiphy-core 的 NativeBlockTrackerService）
        val featureMainDirs = discoverFeatureModules(root).map { root.resolve("$it/src/main") }
        val duplicatedScannerViolations = ArrayList<String>()
        for (dir in featureMainDirs) {
            if (!Files.isDirectory(dir)) continue
            Files.walk(dir).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f)) continue
                    val fn = f.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    if (text.contains("NativeSectionScanner")) {
                        duplicatedScannerViolations.add(root.relativize(f).toString().replace('\\', '/'))
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            duplicatedScannerViolations,
            "Anti-fragmentation violation: feature modules must subscribe to NativeBlockTrackerService instead of calling NativeSectionScanner directly: $duplicatedScannerViolations"
        )

        // 4. 防止 Java-in-Kotlin 静态工具类回潮：单个生产 .kt 文件内 @JvmStatic 数量不得超过 6 个（超出应改写为纯 Java 17 静态类）
        val jvmStaticBloat = ArrayList<String>()
        val prodModules = discoverIncludedModules(root).filter { it != "epiphy-bundle" && it != "epiphy-object-model" }
        val jvmStaticRegex = Regex("""@JvmStatic\b""")
        for (mod in prodModules) {
            val mainDir = root.resolve("$mod/src/main")
            if (!Files.isDirectory(mainDir)) continue
            Files.walk(mainDir).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f) || !f.fileName.toString().endsWith(".kt")) continue
                    val count = jvmStaticRegex.findAll(Files.readString(f, StandardCharsets.UTF_8)).count()
                    if (count > 6) {
                        jvmStaticBloat.add("${root.relativize(f).toString().replace('\\', '/')} ($count @JvmStatic annotations)")
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            jvmStaticBloat,
            "Language-convergence violation: Kotlin files with >6 @JvmStatic methods should be pure Java 17 static utilities: $jvmStaticBloat"
        )

        // 5. 禁止功能模块核心调度器 (*Scheduler.kt) 接收弱类型 Map 作为业务入参（须由独立 *Parser 在入口单点转强类型）
        val dictHandoffViolations = ArrayList<String>()
        val schedulerMapParamRegex = Regex("""fun\s+[a-zA-Z0-9_]+\s*\([^)]*:\s*Map<""")
        for (mod in discoverFeatureModules(root)) {
            val mainDir = root.resolve("$mod/src/main")
            if (!Files.isDirectory(mainDir)) continue
            Files.walk(mainDir).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (!Files.isRegularFile(f) || !fn.endsWith("Scheduler.kt")) continue
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    for (m in schedulerMapParamRegex.findAll(text)) {
                        dictHandoffViolations.add("${root.relativize(f).toString().replace('\\', '/')}: ${m.value.trim()}")
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            dictHandoffViolations,
            "Charter §6.3 violation: core *Scheduler classes must not accept weakly-typed Map<...> business parameters (parse at boundary first): $dictHandoffViolations"
        )

        // 6. epiphy-core 配置类严禁残留音频等下游功能模块专属字段
        val coreConfigText = Files.readString(
            root.resolve("epiphy-core/src/main/kotlin/dev/epiphy/core/config/EpiphyConfig.kt"),
            StandardCharsets.UTF_8
        )
        assertFalse(
            coreConfigText.contains("spatialAudio", ignoreCase = true) ||
                coreConfigText.contains("vanillaMusicDucking", ignoreCase = true),
            "Module ownership violation: EpiphyConfig in epiphy-core must not retain audio-specific config fields (owned by EpiphyAudioConfig)"
        )

        // 7. 校验全 6 个带语言包模块的双语语言包无悬空死键（每个非白名单键与 .tooltip 均须有对应代码引用）
        val langBundleSpecs = listOf(
            "epiphy-core" to "epiphy",
            "epiphy-bus" to "epiphy_bus",
            "epiphy-surface2d" to "epiphy_surface2d",
            "epiphy-fx3d" to "epiphy_fx3d",
            "epiphy-audio" to "epiphy_audio",
            "epiphy-worldops" to "epiphy_worldops"
        )
        val allowedDynamicLangKeyPrefixes = listOf(
            "epiphy.panel.guide.step",
            "epiphy.panel.health.label.",
            "epiphy.config.button."
        )
        val sharedApiSources = StringBuilder()
        val sharedApiMainDir = root.resolve("epiphy-api/src/main")
        if (Files.isDirectory(sharedApiMainDir)) {
            Files.walk(sharedApiMainDir).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (Files.isRegularFile(f) && (fn.endsWith(".kt") || fn.endsWith(".java"))) {
                        sharedApiSources.append(Files.readString(f, StandardCharsets.UTF_8)).append('\n')
                    }
                }
            }
        }
        val deadKeysAll = ArrayList<String>()
        for ((modDir, modNamespace) in langBundleSpecs) {
            val enPath = root.resolve("$modDir/src/main/resources/assets/$modNamespace/lang/en_us.json")
            val enMap = BusTextCatalog.parseFlatLangJson(Files.readString(enPath, StandardCharsets.UTF_8))
            val mainSources = StringBuilder(sharedApiSources)
            Files.walk(root.resolve("$modDir/src/main")).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (Files.isRegularFile(f) && (fn.endsWith(".kt") || fn.endsWith(".java"))) {
                        mainSources.append(Files.readString(f, StandardCharsets.UTF_8)).append('\n')
                    }
                }
            }
            val srcAll = mainSources.toString()
            for (k in enMap.keys) {
                if (allowedDynamicLangKeyPrefixes.any { k.startsWith(it) }) continue
                val used = if (k.endsWith(".tooltip")) {
                    val base = k.removeSuffix(".tooltip")
                    srcAll.contains("\"$k\"") || srcAll.contains("\"$base\"")
                } else {
                    srcAll.contains("\"$k\"")
                }
                if (!used) {
                    deadKeysAll.add("$modDir:$k")
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            deadKeysAll,
            "Dead localization keys found (declared in en_us.json without production code reference): $deadKeysAll"
        )

        // 8. 全仓 *.mixins.json 必须登记在 ForeignMixinAuditor.OWN_MIXIN_CONFIGS 中，防新增模块被反向审计误报
        val auditorSrc = Files.readString(
            root.resolve("epiphy-bus/src/main/kotlin/dev/epiphy/bus/audit/ForeignMixinAuditor.kt"),
            StandardCharsets.UTF_8
        )
        val missingOwnMixinConfigs = ArrayList<String>()
        for (mod in discoverIncludedModules(root)) {
            val resDir = root.resolve("$mod/src/main/resources")
            if (!Files.isDirectory(resDir)) continue
            Files.list(resDir).use { s ->
                s.filter { it.fileName.toString().endsWith(".mixins.json") }.forEach { cfg ->
                    val name = cfg.fileName.toString()
                    if (!auditorSrc.contains("\"$name\"")) {
                        missingOwnMixinConfigs.add("$mod/$name")
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            missingOwnMixinConfigs,
            "Every module .mixins.json must be registered in ForeignMixinAuditor.OWN_MIXIN_CONFIGS: $missingOwnMixinConfigs"
        )

        // 9. 功能模块严禁在 /epiphy 子指令中绕过权限阀直接使用 CommandSourceStack.hasPermission(...)
        val rawPermCmdViolations = ArrayList<String>()
        for (mod in discoverFeatureModules(root)) {
            val mainDir = root.resolve("$mod/src/main")
            if (!Files.isDirectory(mainDir)) continue
            Files.walk(mainDir).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f)) continue
                    val fn = f.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    if (text.contains(".hasPermission(")) {
                        rawPermCmdViolations.add(root.relativize(f).toString().replace('\\', '/'))
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            rawPermCmdViolations,
            "Governance violation: feature modules must route /epiphy subcommands through ControlBusSpi / NativePermissionValve instead of raw CommandSourceStack.hasPermission(...): $rawPermCmdViolations"
        )

        // 10. 凡携带 META-INF/mods.toml 的 Forge 模组子工程均须提供有效 pack.mcmeta，防止原版资源包管理器跳过模组资源与语言包
        val missingPackMcmeta = ArrayList<String>()
        for (mod in discoverIncludedModules(root)) {
            val resDir = root.resolve("$mod/src/main/resources")
            if (Files.isRegularFile(resDir.resolve("META-INF/mods.toml"))) {
                val packMeta = resDir.resolve("pack.mcmeta")
                if (!Files.isRegularFile(packMeta) || Files.size(packMeta) < 10L) {
                    missingPackMcmeta.add("$mod/src/main/resources/pack.mcmeta")
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            missingPackMcmeta,
            "Every Forge mod subproject with META-INF/mods.toml must include pack.mcmeta: $missingPackMcmeta"
        )

        // 11. 移植与重构变更留档台账强制审查（docs/migration-ledger.md 必须存在、结构完整、无空字段）
        val ledgerPath = root.resolve("docs/migration-ledger.md")
        assertTrue(
            Files.isRegularFile(ledgerPath),
            "Charter §6.4 violation: missing mandatory migration ledger at docs/migration-ledger.md"
        )
        val ledgerLines = Files.readAllLines(ledgerPath, StandardCharsets.UTF_8)
        val validLedgerStatuses = setOf("VERIFIED", "APPROVED_REMOVED", "IN_PROGRESS")
        val ledgerViolations = ArrayList<String>()
        var ledgerEntryCount = 0
        for ((idx, rawLine) in ledgerLines.withIndex()) {
            val line = rawLine.trim()
            if (!line.startsWith("|")) continue
            if (line.startsWith("| ID ") || line.startsWith("| :---")) continue
            val cols = line.trim('|').split('|').map { it.trim() }
            if (cols.size != 7) {
                ledgerViolations.add("docs/migration-ledger.md:${idx + 1} expected 7 columns, found ${cols.size}")
                continue
            }
            ledgerEntryCount++
            if (cols.any { it.isEmpty() }) {
                ledgerViolations.add("docs/migration-ledger.md:${idx + 1} contains empty column(s)")
            }
            if (cols[2] !in setOf("REMOVED", "CHANGED", "REPLACED")) {
                ledgerViolations.add("docs/migration-ledger.md:${idx + 1} invalid change type '${cols[2]}'")
            }
            if (cols[6] !in validLedgerStatuses) {
                ledgerViolations.add("docs/migration-ledger.md:${idx + 1} invalid status '${cols[6]}' (expected one of $validLedgerStatuses)")
            }
        }
        assertTrue(ledgerEntryCount >= 1, "docs/migration-ledger.md must record at least one tracked entry")
        assertEquals(
            emptyList<String>(),
            ledgerViolations,
            "Charter §6.4 migration ledger format guard failed:\n  - " + ledgerViolations.joinToString("\n  - ")
        )

        // 12. 基座专属能力防碎片化强制审查：功能模块严禁私建 SimpleChannel、绕过 EpiphySubcommandRegistry 建根指令、或省略交互帮助元数据
        val wheelReinventionViolations = ArrayList<String>()
        val subcmdMetaViolations = ArrayList<String>()
        val saveDirLeakViolations = ArrayList<String>()
        val versionLiteralViolations = ArrayList<String>()
        val gradleProps = Files.readString(root.resolve("gradle.properties"), StandardCharsets.UTF_8)
        val ssotVersion = Regex("""(?m)^\s*mod_version\s*=\s*(\S+)""").find(gradleProps)?.groupValues?.get(1).orEmpty()

        for (mod in discoverFeatureModules(root)) {
            val mainDir = root.resolve("$mod/src/main")
            if (!Files.isDirectory(mainDir)) continue
            Files.walk(mainDir).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f)) continue
                    val fn = f.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    val text = Files.readString(f, StandardCharsets.UTF_8)

                    if (text.contains("NetworkRegistry.newSimpleChannel") || text.contains("SimpleChannel")) {
                        wheelReinventionViolations.add("$rel creates/references private SimpleChannel instead of reusing EpiphyNetwork")
                    }
                    if (text.contains("Commands.literal(\"epiphy\")")) {
                        wheelReinventionViolations.add("$rel builds private /epiphy root instead of registering via EpiphySubcommandRegistry")
                    }
                    if (text.contains("EpiphySubcommandRegistry.register(")) {
                        if (!text.contains("summary =") || !text.contains("scopes =") || !text.contains("helpItems =")) {
                            subcmdMetaViolations.add("$rel registers subcommand without complete summary/scopes/helpItems metadata")
                        }
                    }
                    if (ssotVersion.isNotEmpty() && !fn.endsWith("BuildConstants.kt") && text.contains("\"$ssotVersion\"")) {
                        versionLiteralViolations.add("$rel hardcodes mod_version '$ssotVersion' instead of referencing *BuildConstants.MOD_VERSION")
                    }
                }
            }
        }
        // 全仓生产代码（除注释外）严禁将权限或全局配置落盘到 saves/<world>/ 目录
        val savesWriteRegex = Regex("""resolve\(\s*"saves"\s*\)""")
        for (pRoot in discoverProdSourceRoots(root)) {
            if (!Files.isDirectory(pRoot)) continue
            Files.walk(pRoot).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f)) continue
                    val fn = f.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    if (rel.endsWith("/EpiphyDataManager.kt")) continue
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    if (savesWriteRegex.containsMatchIn(text)) {
                        saveDirLeakViolations.add("$rel resolves 'saves' directory directly (charter §4.2 storage isolation red line)")
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            wheelReinventionViolations,
            "Charter §1.2 anti-fragmentation guard failed (feature modules must reuse core infrastructure):\n  - " +
                wheelReinventionViolations.joinToString("\n  - ")
        )
        assertEquals(
            emptyList<String>(),
            subcmdMetaViolations,
            "Subcommand metadata guard failed (every registered subcommand must provide summary, scopes, and helpItems):\n  - " +
                subcmdMetaViolations.joinToString("\n  - ")
        )
        assertEquals(
            emptyList<String>(),
            saveDirLeakViolations,
            "Charter §4.2 storage isolation guard failed:\n  - " + saveDirLeakViolations.joinToString("\n  - ")
        )
        assertEquals(
            emptyList<String>(),
            versionLiteralViolations,
            "Charter §4.1 version SSOT guard failed:\n  - " + versionLiteralViolations.joinToString("\n  - ")
        )

        // 13. 上游强类型契约保护门禁：禁止为了迎合下游错误调用而将上游核心查询签名退化为弱类型 Object
        val serverQueriesSrc = Files.readString(
            root.resolve("epiphy-core/src/main/java/dev/epiphy/core/world/ServerWorldQueries.java"),
            StandardCharsets.UTF_8
        )
        assertFalse(
            Regex("""sendParticlesSafe\s*\([^)]*\bObject\b""").containsMatchIn(serverQueriesSrc),
            "Charter §6.1 upstream purity violation: ServerWorldQueries.sendParticlesSafe must keep strongly-typed String particleId (fix downstream callers instead of relaxing upstream)"
        )

        // 14. epiphy-api 纯契约层严禁渗透 Minecraft / Mojang / Rhino / KubeJS / GUI / GL 宿主或渲染符号
        val apiMainDir = root.resolve("epiphy-api/src/main")
        val apiLeakViolations = ArrayList<String>()
        val forbiddenApiTokens = listOf(
            "net.minecraft.",
            "com.mojang.",
            "ConsString",
            "latvian.mods.rhino",
            "GuiGraphics",
            "AbstractWidget",
            "RenderSystem",
            "GL11",
            "GLFW"
        )
        Files.walk(apiMainDir).use { stream ->
            for (f in stream) {
                if (!Files.isRegularFile(f)) continue
                val fn = f.fileName.toString()
                if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                val rel = root.relativize(f).toString().replace('\\', '/')
                var inComment = false
                for ((idx, rawLine) in Files.readAllLines(f, StandardCharsets.UTF_8).withIndex()) {
                    val trimmed = rawLine.trim()
                    if (trimmed.startsWith("/*")) inComment = true
                    val codePart = if (inComment || trimmed.startsWith("//") || trimmed.startsWith("*")) {
                        ""
                    } else {
                        rawLine.substringBefore("//")
                    }
                    if (inComment && trimmed.contains("*/")) inComment = false
                    for (tok in forbiddenApiTokens) {
                        if (codePart.contains(tok)) {
                            apiLeakViolations.add("$rel:${idx + 1} leaks host/render/script-engine token '$tok'")
                        }
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            apiLeakViolations,
            "Charter §6.1 / §7.1 upstream purity violation: epiphy-api must remain strictly host, renderer, and script-engine agnostic:\n  - " +
                apiLeakViolations.joinToString("\n  - ")
        )

        // 15. 安全红线门禁：严禁在 EpiphyBusBootstrap 将裸 GovernedControlBus 实例直接注入全局脚本桥接表
        val busBootstrapSrc = Files.readString(
            root.resolve("epiphy-bus/src/main/kotlin/dev/epiphy/bus/EpiphyBusBootstrap.kt"),
            StandardCharsets.UTF_8
        )
        assertFalse(
            Regex("""registerGlobalComponent\s*\(\s*"EpiphyControlBus"""").containsMatchIn(busBootstrapSrc),
            "Security violation: EpiphyBusBootstrap must not expose raw GovernedControlBus via registerGlobalComponent (bind KubeJsControlBusGateway in EpiphyBusKubeJSPlugin only)"
        )
    }

    @Test
    fun `panel rendering keeps labels separate from semantic dispatch`() {
        val root = locateRepoRoot()
        val screen = Files.readString(root.resolve(
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/EpiphyControlPanelScreen.kt"
        ))
        val labelPredicate = Regex("\\.(?:badgeText|primaryText|secondaryText)\\s*\\.\\s*(?:startsWith|endsWith|contains|matches)\\s*\\(")
        assertFalse(labelPredicate.containsMatchIn(screen), "Use typed panel row semantics for rendering decisions")
        val busGraph = Files.readString(root.resolve(
            "epiphy-bus/src/main/kotlin/dev/epiphy/bus/audit/BusMixinPanelContributor.kt"
        )).substringAfter("override fun buildGlobalGraphView(").substringBefore("override fun buildModFootprintView(")
        assertTrue(busGraph.isNotBlank())
        assertFalse(Regex("\\.take(?:While)?\\s*\\(").containsMatchIn(busGraph), "An overview must expose every host")
    }

    @Test
    fun `gui platform charter and IDE-ready EOM inspection guard`() {
        val root = locateRepoRoot()

        // 1. EOM 注入点检视模型必须位于纯 Java 17 epiphy-object-model/inspect 下，且零外部模块/游戏类/Kotlin 引用，保障未来游戏外/IDE 工具直接可用
        val eomInspectDir = root.resolve("epiphy-object-model/src/main/java/dev/epiphy/objectmodel/inspect")
        assertTrue(
            Files.isDirectory(eomInspectDir),
            "Charter §7.1 violation: missing standalone EOM inspection package at $eomInspectDir"
        )
        val forbiddenInspectImports = listOf(
            "dev.epiphy.api.",
            "dev.epiphy.core.",
            "dev.epiphy.bus.",
            "dev.epiphy.surface2d.",
            "dev.epiphy.fx3d.",
            "dev.epiphy.audio.",
            "dev.epiphy.worldops.",
            "net.minecraft.",
            "com.mojang.",
            "net.minecraftforge.",
            "kotlin."
        )
        val inspectViolations = ArrayList<String>()
        var inspectJavaCount = 0
        Files.walk(eomInspectDir).use { stream ->
            for (f in stream) {
                if (!Files.isRegularFile(f) || !f.fileName.toString().endsWith(".java")) continue
                inspectJavaCount++
                val rel = root.relativize(f).toString().replace('\\', '/')
                val src = Files.readString(f, StandardCharsets.UTF_8)
                for (tok in forbiddenInspectImports) {
                    if (src.contains(tok)) {
                        inspectViolations.add("$rel references external/game/Kotlin symbol '$tok'")
                    }
                }
            }
        }
        assertTrue(inspectJavaCount >= 2, "Expected at least 2 pure-Java classes in dev.epiphy.objectmodel.inspect")
        assertEquals(
            emptyList<String>(),
            inspectViolations,
            "Charter §7.1 violation: dev.epiphy.objectmodel.inspect must stay standalone pure Java 17 for IDE/external tooling:\n  - " +
                inspectViolations.joinToString("\n  - ")
        )

        // 2. Surface2D 控制面板包：集中色板令牌、终末地明黄禁令、render() 纯读取幂等、2D 动效基建复用与双语键完整性审查
        val panelKtDir = root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel")
        val panelJavaDir = root.resolve("epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/panel")
        assertTrue(Files.isDirectory(panelKtDir), "Missing Surface2D control panel package: $panelKtDir")
        assertTrue(Files.isDirectory(panelJavaDir), "Missing Surface2D Java panel utility package: $panelJavaDir")

        val bannedEndfieldYellowHex = listOf("FFFA00", "FFD800", "FFE600", "FFF200")
        val rawArgbHexRegex = Regex("""\b0x[0-9A-Fa-f]{8}\b""")
        val renderHeaderRegex = Regex("""\b(?:fun|void)\s+render[A-Za-z0-9_]*\s*\(""")
        val forbiddenRenderSideEffects = listOf(
            "EpiphyNetwork.send",
            "AtomicJsonStore.",
            "Files.write",
            "Files.createDirectories",
            "Files.list",
            "StudioDraftStorage.list",
            "StudioDraftStorage.save",
            "StudioDraftStorage.delete",
            "GsonBuilder(",
            "ManagementFactory.getRuntimeMXBean",
            "saveAndSync(",
            "commitAndSave(",
            "syncLivePreview(",
            "expireFeedbackIfElapsed("
        )
        val i18nLiteralRegex = Regex(""""((?:epiphy|epiphy_surface2d|epiphy_bus|epiphy_fx3d|epiphy_audio|epiphy_worldops)\.[a-zA-Z0-9_.-]+)"""")
        val ignoredNonI18nPanelTokens = setOf(
            "epiphy.devMode",
            "epiphy.allowForeignMixin",
            "epiphy.strictForeignMixin"
        )

        val coreEn = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-core/src/main/resources/assets/epiphy/lang/en_us.json"), StandardCharsets.UTF_8)
        )
        val coreZh = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-core/src/main/resources/assets/epiphy/lang/zh_cn.json"), StandardCharsets.UTF_8)
        )
        val s2dEn = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-surface2d/src/main/resources/assets/epiphy_surface2d/lang/en_us.json"), StandardCharsets.UTF_8)
        )
        val s2dZh = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-surface2d/src/main/resources/assets/epiphy_surface2d/lang/zh_cn.json"), StandardCharsets.UTF_8)
        )
        val busEn = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-bus/src/main/resources/assets/epiphy_bus/lang/en_us.json"), StandardCharsets.UTF_8)
        )
        val busZh = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-bus/src/main/resources/assets/epiphy_bus/lang/zh_cn.json"), StandardCharsets.UTF_8)
        )
        val fx3dEn = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-fx3d/src/main/resources/assets/epiphy_fx3d/lang/en_us.json"), StandardCharsets.UTF_8)
        )
        val fx3dZh = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-fx3d/src/main/resources/assets/epiphy_fx3d/lang/zh_cn.json"), StandardCharsets.UTF_8)
        )
        val audioEn = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-audio/src/main/resources/assets/epiphy_audio/lang/en_us.json"), StandardCharsets.UTF_8)
        )
        val audioZh = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-audio/src/main/resources/assets/epiphy_audio/lang/zh_cn.json"), StandardCharsets.UTF_8)
        )
        val worldOpsEn = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-worldops/src/main/resources/assets/epiphy_worldops/lang/en_us.json"), StandardCharsets.UTF_8)
        )
        val worldOpsZh = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-worldops/src/main/resources/assets/epiphy_worldops/lang/zh_cn.json"), StandardCharsets.UTF_8)
        )

        fun isValidBilingualKey(key: String): Boolean = when {
            key.startsWith("epiphy.") -> coreEn.containsKey(key) && coreZh.containsKey(key)
            key.startsWith("epiphy_surface2d.") -> s2dEn.containsKey(key) && s2dZh.containsKey(key)
            key.startsWith("epiphy_bus.") -> busEn.containsKey(key) && busZh.containsKey(key)
            key.startsWith("epiphy_fx3d.") -> fx3dEn.containsKey(key) && fx3dZh.containsKey(key)
            key.startsWith("epiphy_audio.") -> audioEn.containsKey(key) && audioZh.containsKey(key)
            key.startsWith("epiphy_worldops.") -> worldOpsEn.containsKey(key) && worldOpsZh.containsKey(key)
            else -> true
        }

        val panelViolations = ArrayList<String>()
        val combinedPanelCode = StringBuilder()

        for (dir in listOf(panelKtDir, panelJavaDir)) {
            Files.walk(dir).use { stream ->
                for (file in stream) {
                    if (!Files.isRegularFile(file)) continue
                    val fn = file.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val rel = root.relativize(file).toString().replace('\\', '/')
                    val rawSrc = Files.readString(file, StandardCharsets.UTF_8)
                    combinedPanelCode.append(rawSrc).append('\n')

                    val lines = rawSrc.lines()
                    var inBlockComment = false
                    val strippedLines = ArrayList<String>(lines.size)
                    for ((idx, line) in lines.withIndex()) {
                        val trimmed = line.trim()
                        if (trimmed.startsWith("/*")) inBlockComment = true
                        val codeOnly = if (inBlockComment || trimmed.startsWith("//") || trimmed.startsWith("*")) {
                            ""
                        } else {
                            line.substringBefore("//")
                        }
                        if (inBlockComment && trimmed.contains("*/")) inBlockComment = false
                        strippedLines.add(codeOnly)

                        for (yellow in bannedEndfieldYellowHex) {
                            if (codeOnly.contains(yellow, ignoreCase = true)) {
                                panelViolations.add("$rel:${idx + 1} uses banned Endfield bright-yellow palette '$yellow'")
                            }
                        }
                        if (fn != "PanelTheme.kt") {
                            for (m in rawArgbHexRegex.findAll(codeOnly)) {
                                panelViolations.add("$rel:${idx + 1} hardcodes ARGB literal '${m.value}' outside PanelTheme.kt")
                            }
                        }
                        for (m in i18nLiteralRegex.findAll(codeOnly)) {
                            val key = m.groupValues[1]
                            if (key.endsWith(".") || key.endsWith(".mixins.json") || key in ignoredNonI18nPanelTokens) continue
                            if (!isValidBilingualKey(key)) {
                                panelViolations.add("$rel:${idx + 1} references missing bilingual localization key '$key'")
                            }
                        }
                    }

                    // 扫描 render(...) 方法体，严禁在渲染帧内产生网络发包或同步磁盘写操作
                    val cleanCode = strippedLines.joinToString("\n")
                    for (hdr in renderHeaderRegex.findAll(cleanCode)) {
                        val braceOpen = cleanCode.indexOf('{', hdr.range.last)
                        if (braceOpen < 0) continue
                        var depth = 0
                        var cursor = braceOpen
                        while (cursor < cleanCode.length) {
                            when (cleanCode[cursor]) {
                                '{' -> depth++
                                '}' -> {
                                    depth--
                                    if (depth == 0) break
                                }
                            }
                            cursor++
                        }
                        val body = cleanCode.substring(braceOpen, minOf(cursor + 1, cleanCode.length))
                        for (forbidden in forbiddenRenderSideEffects) {
                            if (body.contains(forbidden)) {
                                panelViolations.add("$rel invokes side-effect '$forbidden' inside render(...)")
                            }
                        }
                    }
                }
            }
        }

        val allPanelSrc = combinedPanelCode.toString()
        val requiredInfraSymbols = listOf(
            "TrackInterpolator",
            "Surface2DPrimitiveRenderer",
            "ScissorStack",
            "RenderFaultCircuitBreaker",
            "BusOperatingMode",
            "TopologyGraphRenderer",
            "SmoothVectorRenderer",
            "ControlPanelRegistry"
        )
        for (sym in requiredInfraSymbols) {
            if (!allPanelSrc.contains(sym)) {
                panelViolations.add("Surface2D panel package must integrate required GUI host / AA / topology symbol '$sym'")
            }
        }
        // 纯基座职责隔离与零横向耦合审查：GUI 基座不得直接抓取 EOM/Mixin/Core 内部探针或硬耦合同级业务模块
        val forbiddenHostCouplings = listOf(
            "dev.epiphy.fx3d.",
            "dev.epiphy.audio.",
            "dev.epiphy.worldops.",
            "dev.epiphy.bus.",
            "dev.epiphy.objectmodel.",
            "org.spongepowered.asm.mixin.",
            "EpiphyRenderPerfReporter",
            "debugHub",
            "\"mxmod:",
            "\"mxtgt:"
        )
        for (forbiddenSym in forbiddenHostCouplings) {
            if (allPanelSrc.contains(forbiddenSym)) {
                panelViolations.add("Charter §7.1 GUI base-host boundary violation: Surface2D panel package directly couples to '$forbiddenSym' instead of consuming epiphy-api contributors")
            }
        }

        // 宪章 §7.2 单一事实源守卫：功能模块客户端引导必须使用 adaptToLegacySection + createBestConfigScreen，不再双份手写配置贡献者
        val singleSourceBootstraps = listOf(
            "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/client/EpiphyFx3DClientBootstrap.kt",
            "epiphy-audio/src/main/kotlin/dev/epiphy/audio/client/EpiphyAudioClientBootstrap.kt"
        )
        for (rel in singleSourceBootstraps) {
            val f = root.resolve(rel)
            if (Files.isRegularFile(f)) {
                val src = Files.readString(f, StandardCharsets.UTF_8)
                if (!src.contains("EpiphyPanelHostBridge.adaptToLegacySection")) {
                    panelViolations.add("$rel must bridge PanelSectionContributor via EpiphyPanelHostBridge.adaptToLegacySection (Charter §7.2 single source of truth)")
                }
                if (!src.contains("EpiphyPanelHostBridge.createBestConfigScreen")) {
                    panelViolations.add("$rel must register ConfigScreenFactory via EpiphyPanelHostBridge.createBestConfigScreen")
                }
                if (src.contains("EpiphyConfigSectionContributor")) {
                    panelViolations.add("$rel duplicates legacy EpiphyConfigSectionContributor alongside PanelSectionContributor")
                }
            }
        }

        // OpenAL 上下文生命周期守卫：epiphy-audio 必须监听 SoundEngineLoadEvent 防止切输出设备/重载资源后 OpenAL 句柄悬垂
        val audioBoot = root.resolve("epiphy-audio/src/main/kotlin/dev/epiphy/audio/client/EpiphyAudioClientBootstrap.kt")
        if (Files.isRegularFile(audioBoot)) {
            val src = Files.readString(audioBoot, StandardCharsets.UTF_8)
            if (!src.contains("SoundEngineLoadEvent")) {
                panelViolations.add("EpiphyAudioClientBootstrap.kt must listen to SoundEngineLoadEvent to invalidate stale OpenAL handles on context reload")
            }
        }

        assertEquals(
            emptyList<String>(),
            panelViolations,
            "Charter §7 GUI platform guard failed:\n  - " + panelViolations.joinToString("\n  - ")
        )

        // 3. 全 6 模块缺键同步扫查：所有生产源码中出现的 i18n 键均须双向存在
        val globalMissingI18n = ArrayList<String>()
        for (mod in discoverIncludedModules(root).filter { it != "epiphy-bundle" }) {
            val mainDir = root.resolve("$mod/src/main")
            if (!Files.isDirectory(mainDir)) continue
            Files.walk(mainDir).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (!Files.isRegularFile(f) || (!fn.endsWith(".kt") && !fn.endsWith(".java"))) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    for ((idx, line) in Files.readAllLines(f, StandardCharsets.UTF_8).withIndex()) {
                        val trimmed = line.trim()
                        if (trimmed.startsWith("//") || trimmed.startsWith("*")) continue
                        for (m in i18nLiteralRegex.findAll(line.substringBefore("//"))) {
                            val key = m.groupValues[1]
                            if (key.endsWith(".") || key.endsWith(".mixins.json") || key in ignoredNonI18nPanelTokens) continue
                            if (!isValidBilingualKey(key)) {
                                globalMissingI18n.add("$rel:${idx + 1} references missing i18n key '$key'")
                            }
                        }
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            globalMissingI18n,
            "Global missing bilingual i18n keys:\n  - " + globalMissingI18n.joinToString("\n  - ")
        )
    }

    @Test
    fun `C2S handlers, symlink sandboxes, reflection bounds and documentation stay aligned`() {
        val root = locateRepoRoot()
        val violations = ArrayList<String>()

        // 1. C2S 子通道权限治理与非阻塞扫描守卫
        val c2sRegex = Regex("""EpiphyNetwork\.registerC2SHandler\s*\(\s*([^,\s)]+)""")
        val approvedC2SSubchannels = setOf(
            "core/renderperf_req",
            "SUBCHANNEL_REQUEST",
            "SUBCHANNEL_CATALOG_REQ",
            "SUBCHANNEL_AUDITION_REQ",
            "Surface2DConstants.SUBCHANNEL_C2S_INTERACT"
        )
        for (srcRoot in discoverProdSourceRoots(root)) {
            Files.walk(srcRoot).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (!Files.isRegularFile(f) || (!fn.endsWith(".kt") && !fn.endsWith(".java"))) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    for (m in c2sRegex.findAll(text)) {
                        val chToken = m.groupValues[1].trim('"')
                        if (chToken !in approvedC2SSubchannels) {
                            violations.add("$rel registers unapproved/unclassified C2S subchannel '$chToken'")
                        }
                    }
                }
            }
        }
        val distSvcText = Files.readString(
            root.resolve("epiphy-core/src/main/kotlin/dev/epiphy/core/network/EpiphyAssetDistributionService.kt"),
            StandardCharsets.UTF_8
        )
        if (!distSvcText.contains("canPlayerRequestSharedCatalog(") || !distSvcText.contains("hasPermissions(")) {
            violations.add("EpiphyAssetDistributionService C2S catalog/audition handlers must enforce explicit server permission gating")
        }
        if (distSvcText.contains("private fun handleServerCatalogRequest(sender: ServerPlayer)") &&
            distSvcText.substringAfter("private fun handleServerCatalogRequest").substringBefore("private fun ").contains("listSharedAssets(")
        ) {
            violations.add("handleServerCatalogRequest must offload directory scanning off the server tick thread")
        }
        if (distSvcText.contains("private fun handleServerAuditionRequest(") &&
            distSvcText.substringAfter("private fun handleServerAuditionRequest").substringBefore("private fun ").contains("offerAssetToPlayer(")
        ) {
            violations.add("handleServerAuditionRequest must offload disk SHA-256 verification/offer prep off the server tick thread")
        }

        // 2. 运行期目录 Files.walk / validateDraftPath 符号链接真实路径校验守卫
        for (srcRoot in discoverProdSourceRoots(root)) {
            Files.walk(srcRoot).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (!Files.isRegularFile(f) || (!fn.endsWith(".kt") && !fn.endsWith(".java"))) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    if (text.contains("Files.walk(") && (!text.contains("toRealPath(") || !text.contains("startsWith("))) {
                        violations.add("$rel uses Files.walk(...) without enforcing toRealPath() + startsWith(...) symlink sandbox validation")
                    }
                }
            }
        }
        val draftStorageText = Files.readString(
            root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/StudioDraftStorage.kt"),
            StandardCharsets.UTF_8
        )
        if (!draftStorageText.contains("isSymbolicLink(") || !draftStorageText.contains("toRealPath(")) {
            violations.add("StudioDraftStorage must enforce symlink / toRealPath() validation inside validateDraftPath")
        }

        // 3. 文档模块列表与过时符号同步检查
        val agentsText = Files.readString(root.resolve("AGENTS.md"), StandardCharsets.UTF_8)
        val charterText = Files.readString(root.resolve(".agent/rules/epiphy-engineering-charter.md"), StandardCharsets.UTF_8)
        val busPropText = Files.readString(root.resolve("docs/control-bus-architecture-proposal.md"), StandardCharsets.UTF_8)
        val readmeText = Files.readString(root.resolve("README.md"), StandardCharsets.UTF_8)
        val readmeEnText = Files.readString(root.resolve("README_EN.md"), StandardCharsets.UTF_8)
        val roadmapText = Files.readString(root.resolve("docs/next-stage-evolution-roadmap.md"), StandardCharsets.UTF_8)

        if (!agentsText.contains("epiphy-worldops:test") || !agentsText.contains("verifyWorldOpsJar")) {
            violations.add("AGENTS.md omits epiphy-worldops:test or verifyWorldOpsJar")
        }
        if (!charterText.contains("epiphy-worldops")) {
            violations.add(".agent/rules/epiphy-engineering-charter.md omits epiphy-worldops")
        }
        if (!busPropText.contains("worldops")) {
            violations.add("docs/control-bus-architecture-proposal.md omits worldops from core zero-dependency invariant")
        }
        if (!readmeText.contains("EpiphyStudioScreen") || !readmeEnText.contains("EpiphyStudioScreen")) {
            violations.add("README.md / README_EN.md must document EpiphyStudioScreen (not stale 4-target list)")
        }
        if (roadmapText.contains("StudioParamSpec` 扩充 `Group`") || roadmapText.contains("与 `preview()`")) {
            violations.add("docs/next-stage-evolution-roadmap.md contains stale symbols (StudioParamSpec Group / preview())")
        }

        // 4. Lang printf 格式占位符禁令 + Studio 动效/模态/裁剪刷新门禁
        val printfFormatRegex = Regex("""%(?:\.\d+[fFeEgG]|[0-9]*d)""")
        val langDirs = listOf(
            "epiphy-core" to "epiphy",
            "epiphy-bus" to "epiphy_bus",
            "epiphy-surface2d" to "epiphy_surface2d",
            "epiphy-fx3d" to "epiphy_fx3d",
            "epiphy-audio" to "epiphy_audio",
            "epiphy-worldops" to "epiphy_worldops"
        )
        for ((modDir, modNs) in langDirs) {
            for (langName in listOf("en_us.json", "zh_cn.json")) {
                val p = root.resolve("$modDir/src/main/resources/assets/$modNs/lang/$langName")
                if (!Files.exists(p)) continue
                val map = BusTextCatalog.parseFlatLangJson(Files.readString(p, StandardCharsets.UTF_8))
                for ((k, v) in map) {
                    if (printfFormatRegex.containsMatchIn(v)) {
                        violations.add("$modDir/$langName key '$k' uses printf formatter forbidden in Minecraft lang strings: '$v'")
                    }
                }
            }
        }
        val studioScreenText = Files.readString(
            root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/EpiphyStudioScreen.kt"),
            StandardCharsets.UTF_8
        )
        if (!studioScreenText.contains("PanelMotionController") || !studioScreenText.contains("300.0")) {
            violations.add("EpiphyStudioScreen must bind PanelMotionController and isolate modal Z-depth above base panel")
        }
        if (studioScreenText.contains("isParamRelevantForActiveState") ||
            Regex(""""(?:curvePoints|spreadRadius|bindBlock|presetRedirects|arbitrationPriority)"""").containsMatchIn(studioScreenText)
        ) {
            violations.add("E01 boundary violation: EpiphyStudioScreen must delegate parameter visibility to StudioTargetDescriptor.isParamVisible(...) instead of hardcoding domain paramIds")
        }
        val blockPickerText = Files.readString(
            root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/BlockItemPickerModal.kt"),
            StandardCharsets.UTF_8
        )
        if (!Regex("""g\.flush\(\)\s+scissorStack\.pop\(g\)""").containsMatchIn(blockPickerText)) {
            violations.add("BlockItemPickerModal must call g.flush() before scissorStack.pop(g) to prevent RenderItem depth bleed")
        }

        assertEquals(
            emptyList<String>(),
            violations,
            "Tightened C2S, sandbox, and doc-drift guard failed:\n  - " + violations.joinToString("\n  - ")
        )
    }

    @Test
    fun `roadmap completion claims, GUI orthographic safety, and anti-stub UI guards hold`() {
        val root = locateRepoRoot()
        val violations = ArrayList<String>()

        // 1. GUI 正交视锥安全守卫：禁止在 2D GUI 面板向 Matrix4f 注入透视分母 m23/m32 导致近/远裁剪面斜切面板
        val panelDirs = listOf(
            root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel"),
            root.resolve("epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/panel")
        )
        val forbiddenPerspRegex = Regex("""\.(?:m23|m32|setPerspective|perspective)\s*\(""")
        for (dir in panelDirs) {
            if (!Files.isDirectory(dir)) continue
            Files.walk(dir).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (!Files.isRegularFile(f) || (!fn.endsWith(".kt") && !fn.endsWith(".java"))) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    for ((idx, line) in Files.readAllLines(f, StandardCharsets.UTF_8).withIndex()) {
                        val code = line.substringBefore("//")
                        if (forbiddenPerspRegex.containsMatchIn(code)) {
                            violations.add("$rel:${idx + 1} mutates perspective w-divisor inside Minecraft orthographic GUI frustum (causes diagonal near/far plane clipping)")
                        }
                    }
                }
            }
        }

        // 2. Scissor 裁剪视口与悬停一致性 + 真实 Marching Squares 等高线 + 环形扇区控制盘守卫
        val scissorSrc = Files.readString(
            root.resolve("epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/panel/ScissorStack.java"),
            StandardCharsets.UTF_8
        )
        if (!scissorSrc.contains("containsPoint(")) {
            violations.add("ScissorStack.java must expose containsPoint(px, py) so scrolled-out widgets do not trigger hidden hover animations")
        }
        val smoothVecSrc = Files.readString(
            root.resolve("epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/panel/SmoothVectorRenderer.java"),
            StandardCharsets.UTF_8
        )
        if (!smoothVecSrc.contains("sampleTopographicHeight(") || !smoothVecSrc.contains("drawAnnularSector(")) {
            violations.add("SmoothVectorRenderer.java must implement single-scalar Marching Squares contours (sampleTopographicHeight) and annular sector primitive (drawAnnularSector)")
        }
        val controlScreenSrc = Files.readString(
            root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/EpiphyControlPanelScreen.kt"),
            StandardCharsets.UTF_8
        )
        if (!controlScreenSrc.contains("drawAnnularSector(") || !controlScreenSrc.contains("PanelDropdownOverlay(")) {
            violations.add("EpiphyControlPanelScreen.kt must use drawAnnularSector for the Overview hub and PanelDropdownOverlay for multi-option Choice selection")
        }

        // 3. 防敷衍试播反馈键与实时预览同步守卫
        val previewHeaderRegex = Regex("""override\s+fun\s+triggerPreview\s*\([^)]*\)\s*:\s*PanelActionFeedback\s*\{""")
        val feedbackKeyRegex = Regex("""PanelActionFeedback\s*\([^,]+,\s*"([^"]+)"""")
        val stubFeedbackSuffixes = listOf(".title", ".sub", ".liveBtn", ".auditionBtn")
        for (srcRoot in discoverProdSourceRoots(root)) {
            Files.walk(srcRoot).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f) || !f.fileName.toString().endsWith(".kt")) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    for (hdr in previewHeaderRegex.findAll(text)) {
                        val body = extractBalancedBraces(text, hdr.range.last)
                        for (fb in feedbackKeyRegex.findAll(body)) {
                            val key = fb.groupValues[1]
                            if (stubFeedbackSuffixes.any { key.endsWith(it) }) {
                                violations.add("$rel triggerPreview(...) returns static title/button label '$key' as a stub action toast instead of a real status message key")
                            }
                        }
                    }
                }
            }
        }
        val studioVmSrc = Files.readString(
            root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/StudioViewModel.kt"),
            StandardCharsets.UTF_8
        )
        if (!studioVmSrc.contains("StudioPreviewCapability.AUDIO_AUDITION") ||
            !studioVmSrc.contains("StudioPreviewCapability.WORLD_LIVE_PREVIEW")
        ) {
            violations.add("StudioViewModel.kt must route live preview updates for both AUDIO_AUDITION and WORLD_LIVE_PREVIEW capabilities")
        }

        // 3b. E03 / LC04 真实消费者行为校验：直接驱动 ObjectModelStudioTarget 校验 V7 / KubeJS 往返与非法输入拒绝（不依赖源码正则）
        val eomReg = dev.epiphy.client.config.ObjectModelStudioTarget.exportAll(
            mapOf(
                "op" to "register",
                "target" to "studio:guard_probe",
                "targetPoint" to "minecraft.level_chunk.set_block_state",
                "scope" to "SCOPED",
                "intrusiveness" to "OBSERVE",
                "arbitrationPriority" to 120.0,
                "presetRedirects" to "surface:a->b"
            )
        )
        val eomBack = dev.epiphy.client.config.ObjectModelStudioTarget.parseImport(eomReg.kubeJsSnippet)
        if (eomBack !is dev.epiphy.api.panel.StudioImportOutcome.Accepted ||
            eomBack.values["target"] != "studio:guard_probe" ||
            eomBack.values["intrusiveness"] != "OBSERVE"
        ) {
            violations.add("ObjectModelStudioTarget failed behavioral KubeJS consumer round-trip check")
        }
        if (dev.epiphy.client.config.ObjectModelStudioTarget.parseImport("""{"on":"object_model","op":"invalid"}""")
            !is dev.epiphy.api.panel.StudioImportOutcome.Rejected
        ) {
            violations.add("ObjectModelStudioTarget must reject unknown object_model operations via StudioImportOutcome.Rejected")
        }

        // 4. 路线图文档声明与真实代码证据强制对账（阻断“未完成却宣称已完成”，基于真实编译类存在性而非中文长句字面量）
        val roadmapSrc = Files.readString(root.resolve("docs/next-stage-evolution-roadmap.md"), StandardCharsets.UTF_8)
        if (!Files.isRegularFile(root.resolve("epiphy-audio/src/main/java/dev/epiphy/audio/client/AudioDurationProbe.java"))) {
            violations.add("Missing AudioDurationProbe implementation required by Studio local audio browser")
        }

        // 未完成阶段防虚标门禁锁：若未来将 C4 / E0..E4 / GUI Takeover 标为已完成，必须具备对应核心类与安全测试代码证据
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

        assertEquals(
            emptyList<String>(),
            violations,
            "Anti-stub, orthographic safety, and roadmap-evidence reconciliation guard failed:\n  - " + violations.joinToString("\n  - ")
        )
    }

    @Test
    fun `production-to-UI reachability, session granularity, and counterexample archive guards hold`() {
        val root = locateRepoRoot()
        val violations = ArrayList<String>()

        // 1. WorldOps 生产写入器与撤销日志契约对账：禁止残留无预期后置状态的 recordBeforeWrite，且 4 个生产写入点必须全部调用 recordTransition
        val undoJournalSrc = Files.readString(
            root.resolve("epiphy-worldops/src/main/java/dev/epiphy/worldops/kernel/WorldOpsUndoJournal.java"),
            StandardCharsets.UTF_8
        )
        if (Regex("""\brecordBeforeWrite\s*\(""").containsMatchIn(undoJournalSrc)) {
            violations.add("WorldOpsUndoJournal.java still exposes legacy recordBeforeWrite(...) without expectedNewState")
        }
        if (!undoJournalSrc.contains("enum ConflictPolicy") || !undoJournalSrc.contains("SKIP_MODIFIED")) {
            violations.add("WorldOpsUndoJournal.java must define explicit ConflictPolicy with SKIP_MODIFIED default protection")
        }

        val kernelsSrc = Files.readString(
            root.resolve("epiphy-worldops/src/main/java/dev/epiphy/worldops/kernel/NativeWorldOpsKernels.java"),
            StandardCharsets.UTF_8
        )
        val transitionCalls = Regex("""\bundoJournal\.recordTransition\s*\(""").findAll(kernelsSrc).count()
        if (transitionCalls < 4) {
            violations.add("NativeWorldOpsKernels.java must call undoJournal.recordTransition(...) at all 4 production write sites (found $transitionCalls)")
        }
        if (kernelsSrc.contains("recordBeforeWrite(")) {
            violations.add("NativeWorldOpsKernels.java still calls legacy recordBeforeWrite(...)")
        }

        val worldOpsCmdSrc = Files.readString(
            root.resolve("epiphy-worldops/src/main/kotlin/dev/epiphy/worldops/server/WorldOpsCommands.kt"),
            StandardCharsets.UTF_8
        )
        if (Regex("""cleanConfirm\s*==\s*"confirm"\s*\|\|""").containsMatchIn(worldOpsCmdSrc)) {
            violations.add("WorldOpsCommands.kt contains boolean tautology `cleanConfirm == \"confirm\" || (...)` bypassing pending TTL/abort state")
        }

        // 2. Studio ViewModel <-> Screen 真实用户入口可达性守卫（不绑定内部会话类名或私有方法名，仅拦截绕过预览/覆盖确认的直写调用与未接线的模态状态）
        val studioVmSrc = Files.readString(
            root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/StudioViewModel.kt"),
            StandardCharsets.UTF_8
        )
        val studioScreenSrc = Files.readString(
            root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/EpiphyStudioScreen.kt"),
            StandardCharsets.UTF_8
        )
        if (studioScreenSrc.contains("importFromClipboardText(")) {
            violations.add("EpiphyStudioScreen.kt bypasses pre-apply diff preview by calling viewModel.importFromClipboardText(...) directly")
        }
        if (Regex("""(?:forceOverwrite|allowConfirmedOverwrite)\s*=\s*true""").containsMatchIn(studioScreenSrc)) {
            violations.add("EpiphyStudioScreen.kt contains direct overwrite-confirmation bypass (`forceOverwrite/allowConfirmedOverwrite = true`)")
        }

        // 动态核验 StudioViewModel.ModalState 中声明的所有模态类型在 EpiphyStudioScreen 中均有真实渲染与输入分支
        val modalBlock = studioVmSrc.substringAfter("sealed class ModalState {", "").substringBefore("\n    }\n")
        val modalNames = Regex("""data\s+(?:class|object)\s+(\w+)""").findAll(modalBlock)
            .map { it.groupValues[1] }
            .filter { it != "None" }
            .toList()
        if (modalNames.isEmpty()) {
            violations.add("Failed to extract StudioViewModel.ModalState subtypes")
        }
        for (modalName in modalNames) {
            val refs = Regex("""ModalState\.${Regex.escape(modalName)}\b""").findAll(studioScreenSrc).count()
            if (refs < 3) {
                violations.add("StudioViewModel.ModalState.$modalName is not fully wired across render/mouse/key handlers in EpiphyStudioScreen.kt (found $refs refs)")
            }
        }

        // 3. 反面案例归档制度与提交前门禁构件存在性校验（不锁定固定表格行数，允许按原则合并重复条目）
        val counterexamplesPath = root.resolve(".agents/skills/epiphy-engineering/references/counterexamples.md")
        val preCommitHookPath = root.resolve(".githooks/pre-commit")
        val commitGatePath = root.resolve("tools/EpiphyCommitGate.java")
        if (!Files.isRegularFile(counterexamplesPath) || Files.readString(counterexamplesPath, StandardCharsets.UTF_8).isBlank()) {
            violations.add("Missing or empty `.agents/skills/epiphy-engineering/references/counterexamples.md`")
        }
        if (!Files.isRegularFile(preCommitHookPath) || !Files.isRegularFile(commitGatePath)) {
            violations.add("Missing `.githooks/pre-commit` or `tools/EpiphyCommitGate.java` pre-commit gate files")
        } else {
            val hookBytes = Files.readAllBytes(preCommitHookPath)
            if (hookBytes.contains('\r'.code.toByte())) {
                violations.add(".githooks/pre-commit must use LF line endings so POSIX `sh` executes cleanly on all platforms")
            }
            val hookText = String(hookBytes, StandardCharsets.UTF_8)
            if (!hookText.contains("tools/EpiphyCommitGate.java")) {
                violations.add(".githooks/pre-commit must delegate to tools/EpiphyCommitGate.java")
            }
        }
        val charterText = Files.readString(root.resolve(".agent/rules/epiphy-engineering-charter.md"), StandardCharsets.UTF_8)
        if (!charterText.contains("counterexamples.md") || !charterText.contains("EpiphyCommitGate.java")) {
            violations.add("epiphy-engineering-charter.md must codify counterexample archiving and pre-commit documentation/audit gating")
        }

        assertEquals(
            emptyList<String>(),
            violations,
            "Production-to-UI reachability & governance guard failed:\n  - " + violations.joinToString("\n  - ")
        )
    }

    @Test
    fun `pre-commit gate enforces complete documentation, bilingual parity, and matching audit records via real Git hook`() {
        val root = locateRepoRoot()
        val gateSource = root.resolve("tools/EpiphyCommitGate.java")
        val hookSource = root.resolve(".githooks/pre-commit")
        val tempRepo = Files.createTempDirectory("epiphy_commit_gate_it_")

        fun runCmd(vararg cmd: String): Pair<Int, String> {
            val proc = ProcessBuilder(*cmd)
                .directory(tempRepo.toFile())
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            val exit = proc.waitFor()
            return exit to out
        }

        val javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString()

        try {
            // 初始化隔离 Git 仓库并安装真实 .githooks/pre-commit 与 tools/EpiphyCommitGate.java
            assertEquals(0, runCmd("git", "init").first)
            assertEquals(0, runCmd("git", "config", "user.name", "GateTest").first)
            assertEquals(0, runCmd("git", "config", "user.email", "gate@example.invalid").first)
            Files.createDirectories(tempRepo.resolve(".githooks"))
            Files.createDirectories(tempRepo.resolve("tools"))
            Files.createDirectories(tempRepo.resolve("docs"))
            Files.createDirectories(tempRepo.resolve("epiphy-demo/src/main/kotlin"))
            Files.createDirectories(tempRepo.resolve("epiphy-demo/src/test/kotlin"))

            Files.copy(hookSource, tempRepo.resolve(".githooks/pre-commit"))
            tempRepo.resolve(".githooks/pre-commit").toFile().setExecutable(true)
            Files.copy(gateSource, tempRepo.resolve("tools/EpiphyCommitGate.java"))

            val handoffDoc = "# Lifecycle\n\n<a id=\"engineering-handoff\"></a>\n\nContext handoff.\n"
            Files.writeString(tempRepo.resolve("docs/handoff.md"), handoffDoc, StandardCharsets.UTF_8)
            for (entry in listOf("CONTRIBUTING.md", "AGENTS.md", "README-LLM.md")) {
                Files.writeString(tempRepo.resolve(entry), "# $entry\n\nSee [`docs/handoff.md`](docs/handoff.md#engineering-handoff).\n", StandardCharsets.UTF_8)
            }
            Files.writeString(tempRepo.resolve("README.md"), "# Demo\n\n初始架构与使用说明。\n", StandardCharsets.UTF_8)
            Files.writeString(tempRepo.resolve("README_EN.md"), "# Demo\n\nInitial architecture and usage guide.\n", StandardCharsets.UTF_8)
            Files.writeString(
                tempRepo.resolve("docs/migration-ledger.md"),
                "# Ledger\n\n| ID | 来源模块 | 变更类型 | 原形态 | 新形态/替代方案 | 原因 | 审查状态 |\n| :--- | :--- | :--- | :--- | :--- | :--- | :--- |\n| MIG-001 | demo | CHANGED | old_cmd | new_cmd | initial baseline | VERIFIED |\n",
                StandardCharsets.UTF_8
            )
            Files.writeString(
                tempRepo.resolve("epiphy-demo/src/main/kotlin/DemoCommands.kt"),
                "package demo\nobject DemoCommands {\n    fun reg() { Commands.literal(\"legacy_action\") }\n}\n",
                StandardCharsets.UTF_8
            )
            Files.writeString(
                tempRepo.resolve("epiphy-demo/src/test/kotlin/DemoTest.kt"),
                "package demo\nclass DemoTest\n",
                StandardCharsets.UTF_8
            )

            // 先提交初始基线，再挂载 .githooks
            assertEquals(0, runCmd("git", "add", ".").first)
            assertEquals(0, runCmd("git", "commit", "-m", "chore: initial baseline").first)
            assertEquals(0, runCmd("git", "config", "--local", "core.hooksPath", ".githooks").first)

            // 负例 1：缺少 .git/epiphy-audit 记录直接执行 git commit -> 必须被真实 pre-commit 钩子拦截
            Files.writeString(
                tempRepo.resolve("epiphy-demo/src/test/kotlin/DemoTest.kt"),
                "package demo\nclass DemoTest { fun ok() {} }\n",
                StandardCharsets.UTF_8
            )
            assertEquals(0, runCmd("git", "add", "epiphy-demo/src/test/kotlin/DemoTest.kt").first)
            val (noAuditExit, noAuditOut) = runCmd("git", "commit", "-m", "test: missing audit")
            assertTrue(noAuditExit != 0, "git commit without pre-commit audit record must fail, output:\n$noAuditOut")
            assertTrue(noAuditOut.contains("epiphy-audit"), "Expected audit block diagnostic, got:\n$noAuditOut")

            // 正例对照 (Control)：仅修改单语 README.md 修正错别字（无公开表面变化、无单边正式文档导航漂移）-> 允许签发凭证，不误报 Bilingual README drift
            assertEquals(0, runCmd("git", "checkout", "HEAD", "--", "epiphy-demo/src/test/kotlin/DemoTest.kt").first)
            Files.writeString(tempRepo.resolve("README.md"), "# Demo\n\n初始架构与使用说明（修正一处中文错别字）。\n", StandardCharsets.UTF_8)
            assertEquals(0, runCmd("git", "add", "README.md").first)
            val (typoRecExit, typoRecOut) = runCmd(
                javaBin, "-Dfile.encoding=UTF-8", "tools/EpiphyCommitGate.java", "record",
                "--repo", tempRepo.toString(),
                "--ai", "JUnit / GateIntegrationFixture",
                "--role", "Verify single-language typo fix contract",
                "--changes", "修正中文错别字",
                "--removed", "无删除",
                "--unfinished", "无未完项",
                "--doc-impact", "仅修正中文表述",
                "--verification", "scan passed"
            )
            assertEquals(0, typoRecExit, "Typo fix in single README without contract drift must be allowed:\n$typoRecOut")

            // 负例 2：单边在 README.md 新增正式文档导航入口而 README_EN.md 未同步 -> 必须被拦截
            Files.writeString(tempRepo.resolve("README.md"), "# Demo\n\n详见[迁移台账](docs/migration-ledger.md)。\n", StandardCharsets.UTF_8)
            assertEquals(0, runCmd("git", "add", "README.md").first)
            val (driftExit, driftOut) = runCmd(javaBin, "-Dfile.encoding=UTF-8", "tools/EpiphyCommitGate.java", "verify", "--repo", tempRepo.toString())
            assertTrue(driftExit != 0 && driftOut.contains("Bilingual README drift"), "Expected bilingual navigation drift rejection, got:\n$driftOut")
            assertEquals(0, runCmd("git", "checkout", "HEAD", "--", "README.md").first)
            Files.writeString(
                tempRepo.resolve("epiphy-demo/src/test/kotlin/DemoTest.kt"),
                "package demo\nclass DemoTest { fun ok() {} }\n",
                StandardCharsets.UTF_8
            )
            assertEquals(0, runCmd("git", "add", "epiphy-demo/src/test/kotlin/DemoTest.kt").first)

            // 负例 3：新增公开指令字面量与 Studio 参数，但未更新任何文档 -> 必须被拦截
            Files.writeString(
                tempRepo.resolve("epiphy-demo/src/main/kotlin/DemoCommands.kt"),
                "package demo\nobject DemoCommands {\n    fun reg() {\n        Commands.literal(\"legacy_action\")\n        Commands.literal(\"force\")\n        StudioParamSpec.Toggle(\"forceUndo\", \"lbl\", false)\n    }\n}\n",
                StandardCharsets.UTF_8
            )
            assertEquals(0, runCmd("git", "add", "epiphy-demo/src/main/kotlin/DemoCommands.kt").first)
            val (undocExit, undocOut) = runCmd(javaBin, "-Dfile.encoding=UTF-8", "tools/EpiphyCommitGate.java", "verify", "--repo", tempRepo.toString())
            assertTrue(
                undocExit != 0 && undocOut.contains("Public surface changed without complete documentation update"),
                "Expected undocumented public surface rejection, got:\n$undocOut"
            )

            // 负例 4：补了双语文档，但文档内含有失效相对链接与 TODO 占位词 -> 必须被拦截
            Files.writeString(
                tempRepo.resolve("README.md"),
                "# Demo\n\n新增 `force` 与 `forceUndo` 参数，详见[缺失文档](docs/non_existent.md)。TODO 以后再写。\n",
                StandardCharsets.UTF_8
            )
            Files.writeString(
                tempRepo.resolve("README_EN.md"),
                "# Demo\n\nAdded `force` and `forceUndo` options; see [guide](docs/migration-ledger.md).\n",
                StandardCharsets.UTF_8
            )
            assertEquals(0, runCmd("git", "add", "README.md", "README_EN.md").first)
            val (badDocExit, badDocOut) = runCmd(javaBin, "-Dfile.encoding=UTF-8", "tools/EpiphyCommitGate.java", "verify", "--repo", tempRepo.toString())
            assertTrue(
                badDocExit != 0 &&
                    badDocOut.contains("broken relative documentation link") &&
                    badDocOut.contains("unfinished documentation placeholder"),
                "Expected broken link and placeholder rejection, got:\n$badDocOut"
            )

            // 正例 1：补齐完整双语文档（链接有效、无占位词、无未闭合围栏），签发预提交审计记录后真实 git commit 放行
            Files.writeString(
                tempRepo.resolve("README.md"),
                "# Demo\n\n新增 `force` 子命令与 `forceUndo` Studio 参数，详见[迁移台账](docs/migration-ledger.md)。\n\n```kotlin\nval forceUndo = true\n```\n",
                StandardCharsets.UTF_8
            )
            Files.writeString(
                tempRepo.resolve("README_EN.md"),
                "# Demo\n\nAdded `force` subcommand and `forceUndo` Studio option; see [ledger](docs/migration-ledger.md).\n\n```kotlin\nval forceUndo = true\n```\n",
                StandardCharsets.UTF_8
            )
            assertEquals(0, runCmd("git", "add", "README.md", "README_EN.md").first)
            val (recExit, recOut) = runCmd(
                javaBin, "-Dfile.encoding=UTF-8", "tools/EpiphyCommitGate.java", "record",
                "--repo", tempRepo.toString(),
                "--ai", "JUnit / GateIntegrationFixture",
                "--role", "Verify full pre-commit audit and hook pipeline",
                "--test-contract", "preserved", "--reason", "DemoTest fixture adds a helper only, no assertion changes",
                "--changes", "新增 force 指令与 forceUndo 参数并同步中英文档",
                "--removed", "无删除项",
                "--unfinished", "无未完成占位项",
                "--doc-impact", "已同步更新 README.md 与 README_EN.md 参数说明",
                "--verification", "./gradlew :epiphy-demo:test EngineeringCharterGuardTest passed"
            )
            assertEquals(0, recExit, "Expected record to succeed on complete docs, output:\n$recOut")

            val (okCommitExit, okCommitOut) = runCmd("git", "commit", "-m", "feat (demo) 新增 force 参数 | Add force option")
            assertEquals(0, okCommitExit, "Expected compliant git commit to pass pre-commit hook, output:\n$okCommitOut")

            // 负例 5：删除既有公开指令 legacy_action 但未登记 docs/migration-ledger.md -> 必须被拦截
            Files.writeString(
                tempRepo.resolve("epiphy-demo/src/main/kotlin/DemoCommands.kt"),
                "package demo\nobject DemoCommands {\n    fun reg() {\n        Commands.literal(\"force\")\n        StudioParamSpec.Toggle(\"forceUndo\", \"lbl\", false)\n    }\n}\n",
                StandardCharsets.UTF_8
            )
            Files.writeString(
                tempRepo.resolve("README.md"),
                "# Demo\n\n移除旧 `legacy_action`，保留 `force` 与 `forceUndo`。\n",
                StandardCharsets.UTF_8
            )
            Files.writeString(
                tempRepo.resolve("README_EN.md"),
                "# Demo\n\nRemoved `legacy_action`; kept `force` and `forceUndo`.\n",
                StandardCharsets.UTF_8
            )
            assertEquals(0, runCmd("git", "add", "epiphy-demo/src/main/kotlin/DemoCommands.kt", "README.md", "README_EN.md").first)
            val (noLedgerExit, noLedgerOut) = runCmd(javaBin, "-Dfile.encoding=UTF-8", "tools/EpiphyCommitGate.java", "verify", "--repo", tempRepo.toString())
            assertTrue(
                noLedgerExit != 0 && noLedgerOut.contains("migration-ledger.md"),
                "Expected missing migration-ledger entry rejection when removing public command, got:\n$noLedgerOut"
            )
        } finally {
            tempRepo.toFile().deleteRecursively()
        }
    }
}
