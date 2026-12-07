// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops.panel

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
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.panel.StudioPreviewCapability
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.v7.V7CanonicalExporter
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.core.config.EpiphyConfig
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
 *   [WorldOpsScheduler.cancelAll] 投递回服务端主线程异步执行，禁止在客户端 UI 渲染线程直接修改服务端调度器状态；
 * - [WorldOpsStudioTarget] 覆盖全部 8 种 `world.ops@1` 操作，导出内容与 [WorldOpsJsFacade]、[WorldOpsCommands]、
 *   [WorldOpsV7Executor] 真实方法签名及参数契约严格对齐。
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
                    val enabled = WorldOpsConfig.enabled
                    PanelActionFeedback(
                        ok = enabled,
                        messageKey = if (enabled) "epiphy_worldops.panel.domain.stateReady" else "epiphy_worldops.panel.domain.statePaused"
                    )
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

        override fun buildControls(): List<PanelControlItem> = listOf(
            PanelControlItem.StatBadge(
                id = "worldops.active_jobs",
                labelKey = "epiphy_worldops.panel.stat.jobs",
                tooltipKey = "epiphy_worldops.panel.stat.jobs.tooltip",
                tone = PanelMetricTone.ACCENT_CYAN,
                valueSupplier = { "${WorldOpsScheduler.activeJobCount()}/${WorldOpsConfig.maxActiveJobs}" }
            ),
            PanelControlItem.StatBadge(
                id = "worldops.undo_journals",
                labelKey = "epiphy_worldops.panel.stat.undo",
                tooltipKey = "epiphy_worldops.panel.stat.undo.tooltip",
                tone = PanelMetricTone.HEALTHY_MINT,
                valueSupplier = { "${WorldOpsScheduler.undoJournalCount()}/${WorldOpsConfig.maxUndoJournals}" }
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
                onInvoke = {
                    val server = ServerLifecycleHooks.getCurrentServer()
                    if (server == null) {
                        PanelActionFeedback(
                            ok = false,
                            messageKey = "epiphy_worldops.panel.action.cancelNoServer"
                        )
                    } else {
                        val activeBefore = WorldOpsScheduler.activeJobCount()
                        server.execute { WorldOpsScheduler.cancelAll() }
                        PanelActionFeedback(
                            ok = true,
                            messageKey = "epiphy_worldops.panel.action.cancelAllQueued",
                            args = listOf(activeBefore)
                        )
                    }
                }
            )
        )

        override fun commitAndSave() {
            val budget = draftTickBudgetMs.coerceIn(0.5, 40.0)
            val cols = draftMaxColsPerTick.toInt().coerceIn(8, 2048)
            val jobs = draftMaxActiveJobs.toInt().coerceIn(1, 128)
            val radius = draftMaxRadius.toInt().coerceIn(8, 512)
            if (WorldOpsConfig.COMMON_SPEC.isLoaded) {
                WorldOpsConfig.COMMON.enabled.set(draftEnabled)
                WorldOpsConfig.COMMON.tickBudgetMs.set(budget)
                WorldOpsConfig.COMMON.maxColsPerTick.set(cols)
                WorldOpsConfig.COMMON.maxActiveJobs.set(jobs)
                WorldOpsConfig.COMMON.maxRadius.set(radius)
                WorldOpsConfig.saveAndSync()
            } else {
                WorldOpsConfig.enabled = draftEnabled
                WorldOpsConfig.tickBudgetMs = budget
                WorldOpsConfig.maxColsPerTick = cols
                WorldOpsConfig.maxActiveJobs = jobs
                WorldOpsConfig.maxRadius = radius
            }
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
            StudioParamSpec.BlockRef("block", "epiphy_worldops.studio.param.block", "minecraft:stone"),
            StudioParamSpec.Text("template", "epiphy_worldops.studio.param.template", "minecraft:igloo/top", 128),
            StudioParamSpec.Range("jobId", "epiphy_worldops.studio.param.jobId", 1.0, 10000.0, 1.0, "", 1.0),
            StudioParamSpec.Toggle("undo", "epiphy_worldops.studio.param.undo", true)
        )

        override fun buildParams(): List<StudioParamSpec> = params

        private fun sanitizeResourceId(raw: String?, fallback: String): String {
            val clean = raw.orEmpty().trim().lowercase(Locale.ROOT)
            return ResourceLocation.tryParse(clean)?.toString() ?: fallback
        }

        override fun exportAll(values: Map<String, Any>): StudioExportBundle {
            val rawOp = ((values["op"] as? String) ?: "purge_fluid").trim().lowercase(Locale.ROOT)
            val op = if (rawOp in SUPPORTED_OPS) rawOp else "purge_fluid"
            val radius = ((values["radius"] as? Number)?.toDouble() ?: 16.0).coerceIn(2.0, 64.0)
            val padding = ((values["padding"] as? Number)?.toDouble() ?: 8.0).coerceIn(0.0, 32.0)
            val depth = ((values["depth"] as? Number)?.toDouble() ?: 8.0).coerceIn(1.0, 32.0)
            val block = sanitizeResourceId(values["block"] as? String, "minecraft:stone")
            val template = sanitizeResourceId(values["template"] as? String, "minecraft:igloo/top")
            val jobId = ((values["jobId"] as? Number)?.toDouble() ?: 1.0).roundToLong().coerceIn(1L, 10_000L)
            val undo = (values["undo"] as? Boolean) ?: true
            val rStr = String.format(Locale.ROOT, "%.0f", radius)
            val pStr = String.format(Locale.ROOT, "%.0f", padding)
            val dStr = String.format(Locale.ROOT, "%.0f", depth)
            val qBlock = JsonPrimitive(block).toString()
            val qTpl = JsonPrimitive(template).toString()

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
                            "width" to V7TypedValue.WorldLength(2.0),
                            "thickness" to V7TypedValue.WorldLength(3.0),
                            "block" to V7TypedValue.Text(block),
                            "undo" to V7TypedValue.Flag(undo)
                        )
                    )
                    val flat = "/epiphy worldops contour r=$rStr width=2 thickness=3 block=$block undo=$undo"
                    val kjs = """EpiphyWorldOps.startRingBlockJob(level, null, pos.x, pos.y, pos.z, $rStr, { width: 2, thickness: 3, block: $qBlock, undo: $undo });"""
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
                            "undo" to V7TypedValue.Flag(undo)
                        )
                    )
                    val flat = "/epiphy worldops structure $qTpl undo=$undo"
                    val kjs = """EpiphyWorldOps.startPlaceStructure(level, $qTpl, pos.x, pos.y, pos.z, { undo: $undo });"""
                    StudioExportBundle(v7, flat, kjs)
                }
                "cancel" -> {
                    val v7 = V7CanonicalExporter.exportStepJson(
                        v7OnTarget, "cancel",
                        mapOf("jobId" to V7TypedValue.Scalar(jobId.toDouble()))
                    )
                    val flat = "/epiphy worldops cancel $jobId"
                    val kjs = """EpiphyWorldOps.cancelJob($jobId);"""
                    StudioExportBundle(v7, flat, kjs)
                }
                "undo" -> {
                    val v7 = V7CanonicalExporter.exportStepJson(
                        v7OnTarget, "undo",
                        mapOf("jobId" to V7TypedValue.Scalar(jobId.toDouble()))
                    )
                    val flat = "/epiphy worldops undo $jobId"
                    val kjs = """EpiphyWorldOps.undoJob($jobId);"""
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

        override fun importFromText(rawText: String): Map<String, Any>? {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return null
            val out = LinkedHashMap<String, Any>()
            val obj = runCatching {
                if (trimmed.startsWith("{")) JsonParser.parseString(trimmed).asJsonObject else null
            }.getOrNull()
            if (obj != null) {
                val onEl = obj.get("on")
                if (onEl == null || !onEl.isJsonPrimitive || onEl.asString.trim() != v7OnTarget) return null
                val rawOp = obj.get("op")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT) ?: "purge_fluid"
                out["op"] = if (rawOp in SUPPORTED_OPS) rawOp else "purge_fluid"
                val p = obj.get("params")?.takeIf { it.isJsonObject }?.asJsonObject
                if (p != null) {
                    p.get("radius")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.split(' ')?.firstOrNull()?.toDoubleOrNull()?.let {
                        out["radius"] = it.coerceIn(2.0, 64.0)
                    }
                    p.get("padding")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.split(' ')?.firstOrNull()?.toDoubleOrNull()?.let {
                        out["padding"] = it.coerceIn(0.0, 32.0)
                    }
                    p.get("depth")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.split(' ')?.firstOrNull()?.toDoubleOrNull()?.let {
                        out["depth"] = it.coerceIn(1.0, 32.0)
                    }
                    p.get("jobId")?.takeIf { it.isJsonPrimitive }?.let { el ->
                        runCatching { el.asDouble }.getOrNull()?.let { out["jobId"] = it.coerceIn(1.0, 10000.0) }
                    }
                    p.get("block")?.takeIf { it.isJsonPrimitive }?.asString?.let {
                        out["block"] = sanitizeResourceId(it, "minecraft:stone")
                    }
                    (p.get("structure") ?: p.get("template"))?.takeIf { it.isJsonPrimitive }?.asString?.let {
                        out["template"] = sanitizeResourceId(it, "minecraft:igloo/top")
                    }
                    p.get("undo")?.takeIf { it.isJsonPrimitive }?.let { el ->
                        runCatching { el.asBoolean }.getOrNull()?.let { out["undo"] = it }
                    }
                }
                return out
            }

            if (trimmed.startsWith("/epiphy", ignoreCase = true) && trimmed.contains("worldops", ignoreCase = true)) {
                val after = trimmed.replace(Regex("""^/epiphy\s+worldops\s+""", RegexOption.IGNORE_CASE), "")
                val verb = after.substringBefore(' ').lowercase(Locale.ROOT)
                val mappedOp = when (verb) {
                    "sweep" -> "sweep_fluid"
                    "replace" -> "replace_blocks"
                    "contour" -> "surface_contour"
                    "carve" -> "carve"
                    "structure" -> "place_structure"
                    "cancel" -> "cancel"
                    "undo" -> "undo"
                    else -> "purge_fluid"
                }
                out["op"] = mappedOp
                var tail = after.removePrefix(after.substringBefore(' ')).trimStart()
                if (verb == "structure") {
                    val tpl = tail.substringBefore(' ').trim('"')
                    if (tpl.isNotEmpty()) out["template"] = sanitizeResourceId(tpl, "minecraft:igloo/top")
                    tail = tail.substringAfter(' ', "").trimStart()
                } else if (verb == "cancel" || verb == "undo") {
                    val jid = tail.substringBefore(' ').toDoubleOrNull()
                    if (jid != null) out["jobId"] = jid.coerceIn(1.0, 10000.0)
                    return out
                }
                val parsed = V7FlatSpecParser.parse(tail, WorldOpsCommands.SPEC_SCHEMA)
                if (parsed.has("radius")) out["radius"] = parsed.getDouble("radius", 16.0).coerceIn(2.0, 64.0)
                if (parsed.has("padding")) out["padding"] = parsed.getDouble("padding", 8.0).coerceIn(0.0, 32.0)
                if (parsed.has("depth")) out["depth"] = parsed.getDouble("depth", 8.0).coerceIn(1.0, 32.0)
                if (parsed.has("block")) out["block"] = sanitizeResourceId(parsed.getString("block", "minecraft:stone"), "minecraft:stone")
                if (parsed.has("undo")) out["undo"] = parsed.getBoolean("undo", true)
                return out
            }
            return null
        }
    }
}
