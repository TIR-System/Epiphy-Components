// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops.panel

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelChoiceOption
import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelDomainStatus
import dev.epiphy.api.panel.PanelMetricTone
import dev.epiphy.api.panel.PanelSectionContributor
import dev.epiphy.api.panel.StudioExportBundle
import dev.epiphy.api.panel.StudioImportOutcome
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.panel.StudioPreviewCapability
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.v7.V7CanonicalExporter
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.worldops.EpiphyWorldOpsMod
import dev.epiphy.worldops.config.WorldOpsConfig
import dev.epiphy.worldops.server.WorldOpsCommands
import dev.epiphy.worldops.server.WorldOpsScheduler
import net.minecraft.resources.ResourceLocation
import net.minecraftforge.server.ServerLifecycleHooks
import java.util.Locale
import kotlin.math.roundToLong

/**
 * `epiphy_worldops` 控制台面板配置区与 Studio 创作台能力描述注册器（从 `@Mod` 入口剥离）。
 *
 * 工作机制与已知边界：
 * - [WorldOpsPanelContributor] 的 `worldops.cancel_all` 动作通过 [ServerLifecycleHooks.getCurrentServer] 将
 *   [WorldOpsScheduler.cancelAll] 投递回服务端主线程执行，并在面板统计中区分本地内置服务端与无本地服务端环境（避免把客户端进程空计数器误显为远程服务端统计）；
 * - [WorldOpsStudioTarget] 覆盖全部 8 种 `world.ops@1` 操作，保留轮廓宽厚、结构旋转与贴地吸附以及完整 `Long` 范围作业 ID，
 *   对未知操作或只读查询命令显式拒绝回填而不静默退化为清除流体。
 */
internal object WorldOpsPanelContributions {

    private val SUPPORTED_OPS = setOf(
        "purge_fluid",
        "sweep_fluid",
        "replace_blocks",
        "surface_contour",
        "carve",
        "place_structure",
        "cancel",
        "undo"
    )

    private val READ_ONLY_QUERY_VERBS = setOf("status", "list", "help")
    private val VALID_ROTATIONS = setOf("0", "90", "180", "270")

    fun registerAll() {
        ControlPanelRegistry.registerModuleShortLabelKey(EpiphyWorldOpsMod.ID, "epiphy_worldops.panel.moduleShort")
        ControlPanelRegistry.registerStudioTarget(WorldOpsStudioTarget)
        ControlPanelRegistry.registerDomainStatus(
            PanelDomainStatus(
                domainId = "worldops.scheduler",
                moduleId = EpiphyWorldOpsMod.ID,
                sortOrder = 50,
                titleKey = "epiphy_worldops.panel.domain.worldops",
                statusSupplier = {
                    val localServer = ServerLifecycleHooks.getCurrentServer()
                    if (localServer == null) {
                        PanelActionFeedback(
                            ok = true,
                            messageKey = "epiphy_worldops.panel.domain.stateRemoteOrIdle"
                        )
                    } else {
                        val enabled = WorldOpsConfig.enabled
                        PanelActionFeedback(
                            ok = enabled,
                            messageKey = if (enabled) "epiphy_worldops.panel.domain.stateReady" else "epiphy_worldops.panel.domain.statePaused"
                        )
                    }
                }
            )
        )
        ControlPanelRegistry.registerSection(WorldOpsPanelContributor)
    }

    internal object WorldOpsPanelContributor : PanelSectionContributor {
        override val sectionId: String = "worldops"
        override val moduleId: String = EpiphyWorldOpsMod.ID
        override val indexBadge: String = "WOP-01"
        override val sortOrder: Int = 500
        override val titleKey: String = "epiphy_worldops.config.category"
        override val subtitleKey: String = "epiphy_worldops.panel.card.sub"

        private var draftEnabled: Boolean = true
        private var draftTickBudgetMs: Double = 8.0
        private var draftMaxColsPerTick: Double = 160.0
        private var draftMaxActiveJobs: Double = 24.0
        private var draftMaxRadius: Double = 384.0

        override fun loadDrafts() {
            draftEnabled = WorldOpsConfig.enabled
            draftTickBudgetMs = WorldOpsConfig.tickBudgetMs
            draftMaxColsPerTick = WorldOpsConfig.maxColsPerTick.toDouble()
            draftMaxActiveJobs = WorldOpsConfig.maxActiveJobs.toDouble()
            draftMaxRadius = WorldOpsConfig.maxRadius.toDouble()
        }

        override fun resetDraftsToDefault() {
            draftEnabled = true
            draftTickBudgetMs = 8.0
            draftMaxColsPerTick = 160.0
            draftMaxActiveJobs = 24.0
            draftMaxRadius = 384.0
        }

        internal fun formatLocalOrRemoteStat(localValueSupplier: () -> String, hasLocalServer: Boolean = ServerLifecycleHooks.getCurrentServer() != null): String {
            return if (hasLocalServer) {
                localValueSupplier()
            } else {
                BusMessages.systemText("epiphy_worldops.panel.stat.remoteUnknown")
            }
        }

        override fun buildControls(): List<PanelControlItem> = listOf(
            PanelControlItem.StatBadge(
                id = "worldops.active_jobs",
                labelKey = "epiphy_worldops.panel.stat.jobs",
                tooltipKey = "epiphy_worldops.panel.stat.jobs.tooltip",
                tone = PanelMetricTone.ACCENT_CYAN,
                valueSupplier = { formatLocalOrRemoteStat({ "${WorldOpsScheduler.activeJobCount()}/${WorldOpsConfig.maxActiveJobs}" }) }
            ),
            PanelControlItem.StatBadge(
                id = "worldops.undo_journals",
                labelKey = "epiphy_worldops.panel.stat.undo",
                tooltipKey = "epiphy_worldops.panel.stat.undo.tooltip",
                tone = PanelMetricTone.HEALTHY_MINT,
                valueSupplier = { formatLocalOrRemoteStat({ "${WorldOpsScheduler.undoJournalCount()}/${WorldOpsConfig.maxUndoJournals}" }) }
            ),
            PanelControlItem.Toggle(
                id = "worldops.enabled",
                labelKey = "epiphy_worldops.config.enabled",
                defaultValue = true,
                getter = { draftEnabled },
                setter = { draftEnabled = it }
            ),
            PanelControlItem.RangeNumber(
                id = "worldops.tick_budget_ms",
                labelKey = "epiphy_worldops.config.tickBudgetMs",
                min = 0.5,
                max = 40.0,
                step = 0.5,
                defaultValue = 8.0,
                unitSuffix = "ms",
                decimals = 1,
                getter = { draftTickBudgetMs },
                setter = { draftTickBudgetMs = it }
            ),
            PanelControlItem.RangeNumber(
                id = "worldops.max_cols_per_tick",
                labelKey = "epiphy_worldops.config.maxColsPerTick",
                min = 8.0,
                max = 2048.0,
                step = 16.0,
                defaultValue = 160.0,
                unitSuffix = "col",
                decimals = 0,
                getter = { draftMaxColsPerTick },
                setter = { draftMaxColsPerTick = it }
            ),
            PanelControlItem.RangeNumber(
                id = "worldops.max_active_jobs",
                labelKey = "epiphy_worldops.config.maxActiveJobs",
                min = 1.0,
                max = 128.0,
                step = 1.0,
                defaultValue = 24.0,
                unitSuffix = "",
                decimals = 0,
                getter = { draftMaxActiveJobs },
                setter = { draftMaxActiveJobs = it }
            ),
            PanelControlItem.RangeNumber(
                id = "worldops.max_radius",
                labelKey = "epiphy_worldops.config.maxRadius",
                min = 8.0,
                max = 512.0,
                step = 8.0,
                defaultValue = 384.0,
                unitSuffix = "b",
                decimals = 0,
                getter = { draftMaxRadius },
                setter = { draftMaxRadius = it }
            ),
            PanelControlItem.ActionTrigger(
                id = "worldops.cancel_all",
                labelKey = "epiphy_worldops.panel.action.cancelAll",
                buttonLabelKey = "epiphy_worldops.panel.action.cancelAllBtn",
                dangerous = true,
                confirmPromptSupplier = {
                    val server = ServerLifecycleHooks.getCurrentServer()
                    if (server == null) {
                        PanelActionFeedback(false, "epiphy_worldops.panel.action.cancelNoServer")
                    } else {
                        PanelActionFeedback(
                            true,
                            "epiphy_worldops.panel.action.cancelAllConfirm",
                            listOf(WorldOpsScheduler.activeJobCount())
                        )
                    }
                },
                onInvoke = {
                    val server = ServerLifecycleHooks.getCurrentServer()
                    if (server == null) {
                        PanelActionFeedback(
                            ok = false,
                            messageKey = "epiphy_worldops.panel.action.cancelNoServer"
                        )
                    } else {
                        val activeBefore = WorldOpsScheduler.activeJobCount()
                        if (activeBefore <= 0) {
                            PanelActionFeedback(true, "epiphy_worldops.panel.action.cancelAllEmpty")
                        } else if (server.isSameThread) {
                            val cancelled = WorldOpsScheduler.cancelAll()
                            PanelActionFeedback(true, "epiphy_worldops.panel.action.cancelAllDone", listOf(cancelled))
                        } else {
                            server.execute { WorldOpsScheduler.cancelAll() }
                            PanelActionFeedback(
                                ok = true,
                                messageKey = "epiphy_worldops.panel.action.cancelAllQueued",
                                args = listOf(activeBefore)
                            )
                        }
                    }
                }
            )
        )

        override fun commitAndSave() {
            val budget = draftTickBudgetMs.coerceIn(0.5, 40.0)
            val cols = draftMaxColsPerTick.toInt().coerceIn(8, 2048)
            val jobs = draftMaxActiveJobs.toInt().coerceIn(1, 128)
            val radius = draftMaxRadius.toInt().coerceIn(8, 512)
            WorldOpsConfig.enabled = draftEnabled
            WorldOpsConfig.tickBudgetMs = budget
            WorldOpsConfig.maxColsPerTick = cols
            WorldOpsConfig.maxActiveJobs = jobs
            WorldOpsConfig.maxRadius = radius
            if (WorldOpsConfig.COMMON_SPEC.isLoaded) {
                WorldOpsConfig.COMMON.enabled.set(draftEnabled)
                WorldOpsConfig.COMMON.tickBudgetMs.set(budget)
                WorldOpsConfig.COMMON.maxColsPerTick.set(cols)
                WorldOpsConfig.COMMON.maxActiveJobs.set(jobs)
                WorldOpsConfig.COMMON.maxRadius.set(radius)
            }
            WorldOpsConfig.saveAndSync()
            EpiphyConfig.notifySyncListeners()
        }
    }

    internal object WorldOpsStudioTarget : StudioTargetDescriptor {
        override val targetId: String = "world.ops"
        override val moduleId: String = EpiphyWorldOpsMod.ID
        override val sortOrder: Int = 280
        override val titleKey: String = "epiphy_worldops.studio.title"
        override val subtitleKey: String = "epiphy_worldops.studio.sub"
        override val v7OnTarget: String = V7Capability.WORLD_OPS.id
        override val previewCapabilities: Set<StudioPreviewCapability> = setOf(StudioPreviewCapability.MINI_3D_VIEWPORT)

        private val params = listOf(
            StudioParamSpec.Choice(
                paramId = "op",
                labelKey = "epiphy_worldops.studio.param.op",
                options = listOf(
                    PanelChoiceOption("purge_fluid", "epiphy_worldops.studio.op.purgeFluid"),
                    PanelChoiceOption("sweep_fluid", "epiphy_worldops.studio.op.sweepFluid"),
                    PanelChoiceOption("replace_blocks", "epiphy_worldops.studio.op.replaceBlocks"),
                    PanelChoiceOption("surface_contour", "epiphy_worldops.studio.op.surfaceContour"),
                    PanelChoiceOption("carve", "epiphy_worldops.studio.op.carve"),
                    PanelChoiceOption("place_structure", "epiphy_worldops.studio.op.placeStructure"),
                    PanelChoiceOption("cancel", "epiphy_worldops.studio.op.cancel"),
                    PanelChoiceOption("undo", "epiphy_worldops.studio.op.undo")
                ),
                defaultOptionId = "purge_fluid"
            ),
            StudioParamSpec.Range("radius", "epiphy_worldops.studio.param.radius", 2.0, 64.0, 1.0, " block", 16.0),
            StudioParamSpec.Range("padding", "epiphy_worldops.studio.param.padding", 0.0, 32.0, 1.0, " block", 8.0),
            StudioParamSpec.Range("depth", "epiphy_worldops.studio.param.depth", 1.0, 32.0, 1.0, " block", 8.0),
            StudioParamSpec.Range("width", "epiphy_worldops.studio.param.width", 1.0, 32.0, 1.0, " block", 2.0),
            StudioParamSpec.Range("thickness", "epiphy_worldops.studio.param.thickness", 1.0, 32.0, 1.0, " block", 3.0),
            StudioParamSpec.BlockRef("block", "epiphy_worldops.studio.param.block", "minecraft:stone"),
            StudioParamSpec.Text("template", "epiphy_worldops.studio.param.template", "minecraft:igloo/top", 128),
            StudioParamSpec.Choice(
                paramId = "rotation",
                labelKey = "epiphy_worldops.studio.param.rotation",
                options = listOf(
                    PanelChoiceOption("0", "epiphy_worldops.studio.rotation.0"),
                    PanelChoiceOption("90", "epiphy_worldops.studio.rotation.90"),
                    PanelChoiceOption("180", "epiphy_worldops.studio.rotation.180"),
                    PanelChoiceOption("270", "epiphy_worldops.studio.rotation.270")
                ),
                defaultOptionId = "0"
            ),
            StudioParamSpec.Toggle("snap", "epiphy_worldops.studio.param.snap", true),
            StudioParamSpec.Text("jobId", "epiphy_worldops.studio.param.jobId", "1", 20),
            StudioParamSpec.Toggle("forceUndo", "epiphy_worldops.studio.param.forceUndo", false),
            StudioParamSpec.Toggle("undo", "epiphy_worldops.studio.param.undo", true)
        )

        override fun buildParams(): List<StudioParamSpec> = params

        override fun isParamVisible(spec: StudioParamSpec, values: Map<String, Any>): Boolean {
            val id = spec.paramId
            val op = (values["op"] as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return when (op) {
                "cancel" -> id == "op" || id == "jobId"
                "undo" -> id in setOf("op", "jobId", "forceUndo")
                "place_structure" -> id in setOf("op", "template", "rotation", "snap", "undo")
                "carve" -> id in setOf("op", "radius", "depth", "undo")
                "purge_fluid", "sweep_fluid" -> id in setOf("op", "radius", "padding", "undo")
                "replace_blocks" -> id in setOf("op", "radius", "block", "undo")
                "surface_contour" -> id in setOf("op", "radius", "width", "thickness", "block", "undo")
                else -> id !in setOf("jobId", "forceUndo")
            }
        }

        override fun unsupportedExportReason(formatId: String, values: Map<String, Any>): Pair<String, List<Any>>? {
            if (formatId == "define") {
                return "epiphy_worldops.studio.export.noDefineReason" to emptyList()
            }
            return null
        }

        private fun sanitizeResourceId(raw: String?, fallback: String): String {
            val clean = raw.orEmpty().trim().lowercase(Locale.ROOT)
            if (clean.isEmpty()) return fallback
            val rl = ResourceLocation.tryParse(clean) ?: return fallback
            return if (rl.namespace.isNotEmpty() && rl.path.isNotEmpty()) rl.toString() else fallback
        }

        private fun parsePositiveJobId(raw: Any?): Long? {
            return when (raw) {
                is Long -> raw.takeIf { it > 0L }
                is Int -> raw.toLong().takeIf { it > 0L }
                is Number -> {
                    val d = raw.toDouble()
                    if (!d.isFinite() || d < 1.0 || d > Long.MAX_VALUE.toDouble()) null
                    else d.roundToLong().takeIf { it > 0L }
                }
                is String -> raw.trim().toLongOrNull()?.takeIf { it > 0L }
                else -> null
            }
        }

        override fun exportAll(values: Map<String, Any>): StudioExportBundle {
            val rawOp = ((values["op"] as? String) ?: "purge_fluid").trim().lowercase(Locale.ROOT)
            val op = if (rawOp in SUPPORTED_OPS) rawOp else "purge_fluid"
            val radius = ((values["radius"] as? Number)?.toDouble() ?: 16.0).coerceIn(2.0, 64.0)
            val padding = ((values["padding"] as? Number)?.toDouble() ?: 8.0).coerceIn(0.0, 32.0)
            val depth = ((values["depth"] as? Number)?.toDouble() ?: 8.0).coerceIn(1.0, 32.0)
            val width = ((values["width"] as? Number)?.toDouble() ?: 2.0).coerceIn(1.0, 32.0)
            val thickness = ((values["thickness"] as? Number)?.toDouble() ?: 3.0).coerceIn(1.0, 32.0)
            val block = sanitizeResourceId(values["block"] as? String, "minecraft:stone")
            val template = sanitizeResourceId(values["template"] as? String, "minecraft:igloo/top")
            val rotRaw = (values["rotation"]?.toString() ?: "0").trim()
            val rotation = if (rotRaw in VALID_ROTATIONS) rotRaw else "0"
            val snap = (values["snap"] as? Boolean) ?: true
            val jobId = parsePositiveJobId(values["jobId"]) ?: 1L
            val forceUndo = (values["forceUndo"] as? Boolean) ?: false
            val undo = (values["undo"] as? Boolean) ?: true
            val rStr = String.format(Locale.ROOT, "%.0f", radius)
            val pStr = String.format(Locale.ROOT, "%.0f", padding)
            val dStr = String.format(Locale.ROOT, "%.0f", depth)
            val wStr = String.format(Locale.ROOT, "%.0f", width)
            val tStr = String.format(Locale.ROOT, "%.0f", thickness)
            val qBlock = JsonPrimitive(block).toString()
            val qTpl = JsonPrimitive(template).toString()
            val qRot = JsonPrimitive(rotation).toString()

            return when (op) {
                "sweep_fluid" -> {
                    val v7 = V7CanonicalExporter.exportStepJson(
                        v7OnTarget, "sweep_fluid",
                        mapOf(
                            "radius" to V7TypedValue.WorldLength(radius),
                            "padding" to V7TypedValue.WorldLength(padding),
                            "undo" to V7TypedValue.Flag(undo)
                        )
                    )
                    val flat = "/epiphy worldops sweep r=$rStr padding=$pStr undo=$undo"
                    val kjs = """EpiphyWorldOps.triggerIncrementalFluidSweep(level, null, pos.x, pos.y, pos.z, $rStr, { padding: $pStr, undo: $undo });"""
                    StudioExportBundle(v7, flat, kjs)
                }
                "replace_blocks" -> {
                    val v7 = V7CanonicalExporter.exportStepJson(
                        v7OnTarget, "replace_blocks",
                        mapOf(
                            "radius" to V7TypedValue.WorldLength(radius),
                            "block" to V7TypedValue.Text(block),
                            "undo" to V7TypedValue.Flag(undo)
                        )
                    )
                    val flat = "/epiphy worldops replace r=$rStr block=$block undo=$undo"
                    val kjs = """EpiphyWorldOps.startReplaceBlocks(level, pos.x, pos.y, pos.z, $rStr, { block: $qBlock, undo: $undo });"""
                    StudioExportBundle(v7, flat, kjs)
                }
                "surface_contour" -> {
                    val v7 = V7CanonicalExporter.exportStepJson(
                        v7OnTarget, "surface_contour",
                        mapOf(
                            "radius" to V7TypedValue.WorldLength(radius),
                            "width" to V7TypedValue.WorldLength(width),
                            "thickness" to V7TypedValue.WorldLength(thickness),
                            "block" to V7TypedValue.Text(block),
                            "undo" to V7TypedValue.Flag(undo)
                        )
                    )
                    val flat = "/epiphy worldops contour r=$rStr width=$wStr thickness=$tStr block=$block undo=$undo"
                    val kjs = """EpiphyWorldOps.startRingBlockJob(level, null, pos.x, pos.y, pos.z, $rStr, { width: $wStr, thickness: $tStr, block: $qBlock, undo: $undo });"""
                    StudioExportBundle(v7, flat, kjs)
                }
                "carve" -> {
                    val v7 = V7CanonicalExporter.exportStepJson(
                        v7OnTarget, "carve",
                        mapOf(
                            "radius" to V7TypedValue.WorldLength(radius),
                            "depth" to V7TypedValue.WorldLength(depth),
                            "undo" to V7TypedValue.Flag(undo)
                        )
                    )
                    val flat = "/epiphy worldops carve r=$rStr depth=$dStr undo=$undo"
                    val kjs = """EpiphyWorldOps.startCarve(level, pos.x, pos.y, pos.z, $rStr, { depth: $dStr, undo: $undo });"""
                    StudioExportBundle(v7, flat, kjs)
                }
                "place_structure" -> {
                    val v7 = V7CanonicalExporter.exportStepJson(
                        v7OnTarget, "place_structure",
                        mapOf(
                            "structure" to V7TypedValue.Text(template),
                            "rotation" to V7TypedValue.Text(rotation),
                            "snapToSurface" to V7TypedValue.Flag(snap),
                            "undo" to V7TypedValue.Flag(undo)
                        )
                    )
                    val flat = "/epiphy worldops structure $qTpl rotation=$rotation snap=$snap undo=$undo"
                    val kjs = """EpiphyWorldOps.startPlaceStructure(level, $qTpl, pos.x, pos.y, pos.z, { rotation: $qRot, snapToSurface: $snap, undo: $undo });"""
                    StudioExportBundle(v7, flat, kjs)
                }
                "cancel" -> {
                    val v7 = V7CanonicalExporter.exportStepJson(
                        v7OnTarget, "cancel",
                        mapOf("jobId" to V7TypedValue.Text(jobId.toString()))
                    )
                    val flat = "/epiphy worldops cancel $jobId"
                    val kjs = """EpiphyWorldOps.cancelJob($jobId);"""
                    StudioExportBundle(v7, flat, kjs)
                }
                "undo" -> {
                    val v7Params = linkedMapOf<String, V7TypedValue>(
                        "jobId" to V7TypedValue.Text(jobId.toString())
                    )
                    if (forceUndo) {
                        v7Params["force"] = V7TypedValue.Flag(true)
                    }
                    val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "undo", v7Params)
                    val flat = if (forceUndo) "/epiphy worldops undo $jobId force" else "/epiphy worldops undo $jobId"
                    val kjs = if (forceUndo) """EpiphyWorldOps.undoJob($jobId, true);""" else """EpiphyWorldOps.undoJob($jobId);"""
                    StudioExportBundle(v7, flat, kjs)
                }
                else -> {
                    val v7 = V7CanonicalExporter.exportStepJson(
                        v7OnTarget, "purge_fluid",
                        mapOf(
                            "radius" to V7TypedValue.WorldLength(radius),
                            "padding" to V7TypedValue.WorldLength(padding),
                            "undo" to V7TypedValue.Flag(undo)
                        )
                    )
                    val flat = "/epiphy worldops purge r=$rStr padding=$pStr undo=$undo"
                    val kjs = """EpiphyWorldOps.startSphereFluidPurge(level, null, pos.x, pos.y, pos.z, $rStr, { padding: $pStr, undo: $undo });"""
                    StudioExportBundle(v7, flat, kjs)
                }
            }
        }

        private fun unwrapJsonCandidate(trimmed: String): JsonObject? {
            if (trimmed.startsWith("{")) {
                return runCatching { JsonParser.parseString(trimmed).asJsonObject }.getOrNull()
            }
            val match = Regex("""^Epiphy(?:Native|ControlBus)\.(?:upsertV7Program|submitV7Program|loadV7Program|upsertV7|submitV7)\(\s*(\{[\s\S]*\})\s*\)\s*;?$""")
                .matchEntire(trimmed)
            if (match != null) {
                return runCatching { JsonParser.parseString(match.groupValues[1]).asJsonObject }.getOrNull()
            }
            return null
        }

        private fun parseBoundedDouble(raw: String, min: Double, max: Double): Double? {
            val num = raw.trim().split(' ').firstOrNull()?.toDoubleOrNull() ?: return null
            if (!num.isFinite() || num < min || num > max) return null
            return num
        }

        private fun parseStrictResourceId(raw: String): String? {
            val clean = raw.trim().lowercase(Locale.ROOT)
            if (clean.isEmpty()) return null
            val rl = ResourceLocation.tryParse(clean) ?: return null
            return if (rl.namespace.isNotEmpty() && rl.path.isNotEmpty()) rl.toString() else null
        }

        override fun parseImport(rawText: String): StudioImportOutcome {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return StudioImportOutcome.Unmatched
            val out = LinkedHashMap<String, Any>()

            val rootJson = unwrapJsonCandidate(trimmed)
            if (rootJson != null) {
                val stepObj = when {
                    rootJson.get("on")?.takeIf { it.isJsonPrimitive }?.asString?.trim() == v7OnTarget -> rootJson
                    rootJson.get("run")?.takeIf { it.isJsonArray && it.asJsonArray.size() > 0 } != null -> {
                        val first = rootJson.getAsJsonArray("run")[0]?.takeIf { it.isJsonObject }?.asJsonObject
                        if (first?.get("on")?.takeIf { it.isJsonPrimitive }?.asString?.trim() == v7OnTarget) first else null
                    }
                    else -> null
                } ?: return StudioImportOutcome.Unmatched

                val rawOp = stepObj.get("op")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (rawOp !in SUPPORTED_OPS) {
                    return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.unknownOp", listOf(rawOp.ifEmpty { "<missing>" }))
                }
                out["op"] = rawOp
                val p = stepObj.get("params")?.takeIf { it.isJsonObject }?.asJsonObject
                if (p != null) {
                    fun readRangeField(field: String, min: Double, max: Double): Boolean {
                        val el = p.get(field) ?: return true
                        val prim = el.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return false
                        val parsed = if (prim.isNumber) {
                            prim.asDouble.takeIf { it.isFinite() && it in min..max }
                        } else {
                            parseBoundedDouble(prim.asString, min, max)
                        } ?: return false
                        out[field] = parsed
                        return true
                    }
                    if (!readRangeField("radius", 2.0, 64.0)) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("radius", "2..64"))
                    if (!readRangeField("padding", 0.0, 32.0)) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("padding", "0..32"))
                    if (!readRangeField("depth", 1.0, 32.0)) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("depth", "1..32"))
                    if (!readRangeField("width", 1.0, 32.0)) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("width", "1..32"))
                    if (!readRangeField("thickness", 1.0, 32.0)) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("thickness", "1..32"))

                    if (p.has("jobId")) {
                        val prim = p.get("jobId")?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
                        val jid = when {
                            prim == null -> null
                            prim.isString -> prim.asString.trim().toLongOrNull()?.takeIf { it > 0L }
                            prim.isNumber -> {
                                val bd = runCatching { prim.asBigDecimal }.getOrNull()
                                val exactLong = runCatching { bd?.longValueExact() }.getOrNull()
                                exactLong?.takeIf { it > 0L }
                            }
                            else -> null
                        } ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidJobId")
                        out["jobId"] = jid.toString()
                    }
                    if (p.has("block")) {
                        val rawBlk = p.get("block")?.takeIf { it.isJsonPrimitive }?.asString ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidBlock")
                        val blk = parseStrictResourceId(rawBlk) ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidBlock")
                        out["block"] = blk
                    }
                    val tplEl = p.get("structure") ?: p.get("template")
                    if (tplEl != null) {
                        val rawTpl = tplEl.takeIf { it.isJsonPrimitive }?.asString ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidTemplate")
                        val tpl = parseStrictResourceId(rawTpl) ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidTemplate")
                        out["template"] = tpl
                    }
                    if (p.has("rotation")) {
                        val rot = p.get("rotation")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                        if (rot !in VALID_ROTATIONS) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidRotation", listOf(rot))
                        out["rotation"] = rot
                    }
                    val snapEl = p.get("snapToSurface") ?: p.get("snap")
                    if (snapEl != null) {
                        val b = runCatching { snapEl.asJsonPrimitive.asBoolean }.getOrNull()
                            ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidParam", listOf("snapToSurface"))
                        out["snap"] = b
                    }
                    val forceEl = p.get("force") ?: p.get("forceOverwrite")
                    if (forceEl != null) {
                        val b = runCatching { forceEl.asJsonPrimitive.asBoolean }.getOrNull()
                            ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidParam", listOf("force"))
                        out["forceUndo"] = b
                    } else if (rawOp == "undo") {
                        out["forceUndo"] = false
                    }
                    if (p.has("undo")) {
                        val b = runCatching { p.get("undo").asJsonPrimitive.asBoolean }.getOrNull()
                            ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidParam", listOf("undo"))
                        out["undo"] = b
                    }
                }
                return StudioImportOutcome.Accepted(out)
            }

            val cmdMatch = Regex("""^/?epiphy\s+worldops(?:\s+(.*))?$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
            if (cmdMatch != null) {
                val after = cmdMatch.groupValues[1].trim()
                if (after.isEmpty()) {
                    return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.unknownOp", listOf("<empty>"))
                }
                val verb = after.substringBefore(' ').lowercase(Locale.ROOT)
                if (verb in READ_ONLY_QUERY_VERBS) {
                    return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.queryNotEditable", listOf(verb))
                }
                val mappedOp = when (verb) {
                    "purge" -> "purge_fluid"
                    "sweep" -> "sweep_fluid"
                    "replace" -> "replace_blocks"
                    "contour" -> "surface_contour"
                    "carve" -> "carve"
                    "structure" -> "place_structure"
                    "cancel" -> "cancel"
                    "undo" -> "undo"
                    else -> return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.unknownOp", listOf(verb))
                }
                out["op"] = mappedOp
                var tail = after.removePrefix(after.substringBefore(' ')).trimStart()
                if (verb == "structure") {
                    val (rawTpl, rest) = extractLeadingQuotedOrWord(tail)
                    val validTpl = parseStrictResourceId(rawTpl)
                        ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidTemplate")
                    out["template"] = validTpl
                    tail = rest
                } else if (verb == "cancel" || verb == "undo") {
                    val tokens = tail.split(Regex("""\s+""")).filter { it.isNotEmpty() }
                    val token = tokens.firstOrNull().orEmpty()
                    val jid = token.toLongOrNull()?.takeIf { it > 0L }
                        ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidJobId")
                    out["jobId"] = jid.toString()
                    if (verb == "cancel") {
                        if (tokens.size > 1) {
                            return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidParam", listOf(tokens[1]))
                        }
                    } else if (tokens.size > 1) {
                        val extraTok = tokens[1].lowercase(Locale.ROOT)
                        when {
                            tokens.size > 2 -> return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidParam", listOf(tokens[2]))
                            extraTok == "force" || extraTok == "force=true" -> out["forceUndo"] = true
                            extraTok == "safe" || extraTok == "force=false" -> out["forceUndo"] = false
                            else -> return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidParam", listOf(tokens[1]))
                        }
                    } else {
                        out["forceUndo"] = false
                    }
                    return StudioImportOutcome.Accepted(out)
                }
                val parsed = V7FlatSpecParser.parse(tail, WorldOpsCommands.SPEC_SCHEMA)
                if (parsed.unknownKeys().isNotEmpty() || parsed.freeText().isNotBlank()) {
                    return StudioImportOutcome.Rejected(
                        "epiphy_worldops.studio.import.invalidParam",
                        listOf(parsed.unknownKeys().firstOrNull() ?: parsed.freeText().trim())
                    )
                }
                fun checkCmdRange(key: String, min: Double, max: Double): Boolean {
                    if (!parsed.has(key)) return true
                    val v = parsed.getDouble(key, Double.NaN)
                    if (!v.isFinite() || v < min || v > max) return false
                    out[key] = v
                    return true
                }
                if (!checkCmdRange("radius", 2.0, 64.0)) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("radius", "2..64"))
                if (!checkCmdRange("padding", 0.0, 32.0)) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("padding", "0..32"))
                if (!checkCmdRange("depth", 1.0, 32.0)) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("depth", "1..32"))
                if (!checkCmdRange("width", 1.0, 32.0)) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("width", "1..32"))
                if (!checkCmdRange("thickness", 1.0, 32.0)) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("thickness", "1..32"))
                if (parsed.has("block")) {
                    val blk = parseStrictResourceId(parsed.getString("block", ""))
                        ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidBlock")
                    out["block"] = blk
                }
                if (parsed.has("rotation")) {
                    val rot = parsed.getString("rotation", "").trim()
                    if (rot !in VALID_ROTATIONS) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidRotation", listOf(rot))
                    out["rotation"] = rot
                }
                if (parsed.has("snap")) out["snap"] = parsed.getBoolean("snap", true)
                if (parsed.has("undo")) out["undo"] = parsed.getBoolean("undo", true)
                return StudioImportOutcome.Accepted(out)
            }

            if (trimmed.startsWith("EpiphyWorldOps.")) {
                val callMatch = Regex("""^EpiphyWorldOps\.([A-Za-z0-9_]+)\(([\s\S]*)\)\s*;?$""").matchEntire(trimmed)
                    ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidParam", listOf("KubeJS"))
                val fn = callMatch.groupValues[1]
                val argsRaw = callMatch.groupValues[2].trim()
                val args = splitTopLevelJsArgs(argsRaw)
                when (fn) {
                    "cancelJob", "undoJob" -> {
                        out["op"] = if (fn == "cancelJob") "cancel" else "undo"
                        val jid = args.firstOrNull()?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                            ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidJobId")
                        out["jobId"] = jid.toString()
                        if (fn == "undoJob") {
                            if (args.size > 2) {
                                return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidParam", listOf("force"))
                            }
                            if (args.size == 2) {
                                val rawForce = args[1].trim().lowercase(Locale.ROOT)
                                when (rawForce) {
                                    "true" -> out["forceUndo"] = true
                                    "false" -> out["forceUndo"] = false
                                    else -> return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidParam", listOf("force"))
                                }
                            } else {
                                out["forceUndo"] = false
                            }
                        } else if (args.size > 1) {
                            return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidParam", listOf("cancelJob"))
                        }
                        return StudioImportOutcome.Accepted(out)
                    }
                    "startSphereFluidPurge", "triggerIncrementalFluidSweep" -> {
                        out["op"] = if (fn == "startSphereFluidPurge") "purge_fluid" else "sweep_fluid"
                        val r = args.getOrNull(5)?.toDoubleOrNull()?.takeIf { it in 2.0..64.0 }
                            ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("radius", "2..64"))
                        out["radius"] = r
                        val optsObj = args.getOrNull(6)?.let(::parseJsLiteralObjectOrNull)
                        if (optsObj != null) {
                            optsObj.get("padding")?.asDouble?.let { p ->
                                if (p !in 0.0..32.0) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("padding", "0..32"))
                                out["padding"] = p
                            }
                            optsObj.get("undo")?.asBoolean?.let { out["undo"] = it }
                        }
                        return StudioImportOutcome.Accepted(out)
                    }
                    "startReplaceBlocks" -> {
                        out["op"] = "replace_blocks"
                        val r = args.getOrNull(4)?.toDoubleOrNull()?.takeIf { it in 2.0..64.0 }
                            ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("radius", "2..64"))
                        out["radius"] = r
                        val optsObj = args.getOrNull(5)?.let(::parseJsLiteralObjectOrNull)
                        if (optsObj != null) {
                            optsObj.get("block")?.asString?.let { b ->
                                out["block"] = parseStrictResourceId(b) ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidBlock")
                            }
                            optsObj.get("undo")?.asBoolean?.let { out["undo"] = it }
                        }
                        return StudioImportOutcome.Accepted(out)
                    }
                    "startRingBlockJob" -> {
                        out["op"] = "surface_contour"
                        val r = args.getOrNull(5)?.toDoubleOrNull()?.takeIf { it in 2.0..64.0 }
                            ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("radius", "2..64"))
                        out["radius"] = r
                        val optsObj = args.getOrNull(6)?.let(::parseJsLiteralObjectOrNull)
                        if (optsObj != null) {
                            optsObj.get("width")?.asDouble?.let { w ->
                                if (w !in 1.0..32.0) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("width", "1..32"))
                                out["width"] = w
                            }
                            optsObj.get("thickness")?.asDouble?.let { t ->
                                if (t !in 1.0..32.0) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("thickness", "1..32"))
                                out["thickness"] = t
                            }
                            optsObj.get("block")?.asString?.let { b ->
                                out["block"] = parseStrictResourceId(b) ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidBlock")
                            }
                            optsObj.get("undo")?.asBoolean?.let { out["undo"] = it }
                        }
                        return StudioImportOutcome.Accepted(out)
                    }
                    "startCarve" -> {
                        out["op"] = "carve"
                        val r = args.getOrNull(4)?.toDoubleOrNull()?.takeIf { it in 2.0..64.0 }
                            ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("radius", "2..64"))
                        out["radius"] = r
                        val optsObj = args.getOrNull(5)?.let(::parseJsLiteralObjectOrNull)
                        if (optsObj != null) {
                            optsObj.get("depth")?.asDouble?.let { d ->
                                if (d !in 1.0..32.0) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.outOfRange", listOf("depth", "1..32"))
                                out["depth"] = d
                            }
                            optsObj.get("undo")?.asBoolean?.let { out["undo"] = it }
                        }
                        return StudioImportOutcome.Accepted(out)
                    }
                    "startPlaceStructure" -> {
                        out["op"] = "place_structure"
                        val rawTpl = args.getOrNull(1)?.trim()?.removeSurrounding("\"") ?: ""
                        out["template"] = parseStrictResourceId(rawTpl)
                            ?: return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidTemplate")
                        val optsObj = args.getOrNull(5)?.let(::parseJsLiteralObjectOrNull)
                        if (optsObj != null) {
                            optsObj.get("rotation")?.asString?.let { rot ->
                                if (rot !in VALID_ROTATIONS) return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.invalidRotation", listOf(rot))
                                out["rotation"] = rot
                            }
                            optsObj.get("snapToSurface")?.asBoolean?.let { out["snap"] = it }
                            optsObj.get("undo")?.asBoolean?.let { out["undo"] = it }
                        }
                        return StudioImportOutcome.Accepted(out)
                    }
                    else -> return StudioImportOutcome.Rejected("epiphy_worldops.studio.import.unknownOp", listOf(fn))
                }
            }

            return StudioImportOutcome.Unmatched
        }

        override fun importFromText(rawText: String): Map<String, Any>? =
            (parseImport(rawText) as? StudioImportOutcome.Accepted)?.values

        private fun extractLeadingQuotedOrWord(input: String): Pair<String, String> {
            val s = input.trimStart()
            if (s.isEmpty()) return "" to ""
            if (s.startsWith("\"")) {
                var i = 1
                val sb = StringBuilder()
                while (i < s.length) {
                    val c = s[i]
                    if (c == '\\' && i + 1 < s.length) {
                        sb.append(s[i + 1])
                        i += 2
                        continue
                    }
                    if (c == '"') {
                        return sb.toString() to s.substring(i + 1).trimStart()
                    }
                    sb.append(c)
                    i++
                }
                return sb.toString() to ""
            }
            val sp = s.indexOf(' ')
            return if (sp < 0) s to "" else s.substring(0, sp) to s.substring(sp + 1).trimStart()
        }

        private fun splitTopLevelJsArgs(argBody: String): List<String> {
            if (argBody.isBlank()) return emptyList()
            val out = ArrayList<String>()
            val cur = StringBuilder()
            var brace = 0
            var paren = 0
            var inQuote = false
            var escaped = false
            for (ch in argBody) {
                if (escaped) {
                    cur.append(ch)
                    escaped = false
                    continue
                }
                if (inQuote) {
                    cur.append(ch)
                    if (ch == '\\') escaped = true else if (ch == '"') inQuote = false
                    continue
                }
                when (ch) {
                    '"' -> {
                        inQuote = true
                        cur.append(ch)
                    }
                    '{' -> {
                        brace++
                        cur.append(ch)
                    }
                    '}' -> {
                        brace--
                        cur.append(ch)
                    }
                    '(' -> {
                        paren++
                        cur.append(ch)
                    }
                    ')' -> {
                        paren--
                        cur.append(ch)
                    }
                    ',' -> if (brace == 0 && paren == 0) {
                        out.add(cur.toString().trim())
                        cur.setLength(0)
                    } else {
                        cur.append(ch)
                    }
                    else -> cur.append(ch)
                }
            }
            out.add(cur.toString().trim())
            return out
        }

        private fun parseJsLiteralObjectOrNull(raw: String): JsonObject? = runCatching {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            JsonParser.parseString(trimmed).asJsonObject
        }.getOrNull()
    }
}
