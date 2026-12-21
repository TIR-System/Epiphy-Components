// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops.v7

import dev.epiphy.api.v7.V7CapabilityExecutor
import dev.epiphy.api.v7.V7ResolvedStep
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.api.world.WorldOpsGeometry
import dev.epiphy.core.world.ServerWorldQueries
import dev.epiphy.worldops.BlockReplaceRequest
import dev.epiphy.worldops.FluidPurgeRequest
import dev.epiphy.worldops.StructurePlaceRequest
import dev.epiphy.worldops.SurfaceContourRequest
import dev.epiphy.worldops.WeightedBlockEntry
import dev.epiphy.worldops.server.WorldOpsScheduler
import net.minecraft.world.level.block.Mirror
import net.minecraft.world.level.block.Rotation
import java.util.Locale
import kotlin.math.floor

/**
 * V7 `world.ops@1` 纯服务端空间改造能力执行器（归属 `:epiphy-worldops`）。
 *
 * 工作机制：
 * - 支持全部运行期触发操作：`purge_fluid`、`sweep_fluid`、`replace_blocks`、`surface_contour`、`carve`、`place_structure`、`cancel`、`undo`；
 * - 统一在运行期上下文解析目标维度与中心坐标，按强类型请求模型提交给 [WorldOpsScheduler]，不接收任何脚本闭包；
 * - 在程序撤销（[onProgramRevoked]）时自动中止该程序归属的活跃批处理作业。
 *
 * 已知边界：
 * - `world.ops@1` 属于运行期操作，不在静态加载阶段立即修改地形；缺少有效服务端维度或坐标时安全返回而不抛异常。
 */
object WorldOpsV7Executor : V7CapabilityExecutor {

    override fun applyStatic(step: V7ResolvedStep) {
        // world.ops@1 全部为 RUNTIME_DISPATCH 阶段操作
    }

    override fun triggerRuntime(step: V7ResolvedStep, runtimeContext: Map<String, Any?>) {
        val merged = LinkedHashMap<String, Any?>(step.params.size + runtimeContext.size)
        merged.putAll(step.params)
        for ((k, v) in runtimeContext) {
            if (v != null) merged[k] = v
        }
        val op = step.op.trim().lowercase(Locale.ROOT)
        val owner = step.programId.ifBlank { step.owner }

        when (op) {
            "cancel" -> {
                val jobId = asLong(merged["jobId"])
                if (jobId != null && jobId > 0L) {
                    WorldOpsScheduler.cancelJob(jobId)
                } else {
                    WorldOpsScheduler.cancelByOwner(text(merged["owner"]) ?: owner)
                }
                return
            }
            "undo" -> {
                val jobId = asLong(merged["jobId"]) ?: return
                val force = asBool(merged["force"] ?: merged["forceOverwrite"], false)
                val policy = if (force) {
                    dev.epiphy.worldops.kernel.WorldOpsUndoJournal.ConflictPolicy.FORCE_OVERWRITE
                } else {
                    dev.epiphy.worldops.kernel.WorldOpsUndoJournal.ConflictPolicy.SKIP_MODIFIED
                }
                WorldOpsScheduler.startUndoRollback(owner, jobId, policy)
                return
            }
        }

        val level = ServerWorldQueries.resolveServerLevel(null, merged["level"] ?: merged["dim"] ?: merged["dimension"])
            ?: return
        val dimKey = ServerWorldQueries.dimensionIdOf(level) ?: "minecraft:overworld"
        val cx = asDouble(merged["x"] ?: merged["cx"]) ?: return
        val cy = asDouble(merged["y"] ?: merged["cy"]) ?: 64.0
        val cz = asDouble(merged["z"] ?: merged["cz"]) ?: return
        val tag = text(merged["tag"]) ?: step.programId
        val recordUndo = asBool(merged["undo"] ?: merged["recordUndo"], false)

        when (op) {
            "purge_fluid", "sweep_fluid" -> {
                val radius = asDouble(merged["radius"]) ?: return
                val shape = WorldOpsGeometry.VolumeShape.parse(
                    text(merged["shape"]),
                    if (asBool(merged["cylinder2D"] ?: merged["useCylinder2D"], true)) {
                        WorldOpsGeometry.VolumeShape.UPPER_CYLINDER_LOWER_HEMISPHERE
                    } else {
                        WorldOpsGeometry.VolumeShape.SPHERE
                    }
                )
                val excluded = parseStringSet(merged["excludedFluids"] ?: merged["excludedFluidBlocks"]).toMutableSet()
                if (asBool(merged["excludeLava"] ?: merged["waterOnly"], false)) {
                    excluded.add("minecraft:lava")
                }
                WorldOpsScheduler.startFluidPurge(
                    level,
                    FluidPurgeRequest(
                        owner = owner,
                        dimensionKey = dimKey,
                        centerX = cx,
                        centerY = cy,
                        centerZ = cz,
                        radius = radius,
                        padding = asDouble(merged["padding"]) ?: 16.0,
                        shape = shape,
                        cylinderFloorY = asInt(merged["cylinderFloorY"]),
                        fullHeightCylinder = asBool(merged["fullHeightCylinder"], false),
                        rimOnlySweep = op == "sweep_fluid" || asBool(merged["isRimOnlySweep"] ?: merged["rimOnly"], false),
                        excludedFluidBlocks = excluded,
                        loops = asInt(merged["loops"]) ?: 6,
                        sweepIntervalTicks = asInt(merged["sweepInterval"] ?: merged["sweepIntervalTicks"]) ?: 15,
                        unloadedTtlTicks = asInt(merged["unloadedTtl"]) ?: 600,
                        syncInitRadius = asDouble(merged["syncInitRadius"]) ?: 96.0,
                        syncMaxMs = asLong(merged["syncMaxMs"]) ?: 25L,
                        recordUndo = recordUndo,
                        tag = tag
                    )
                )
            }
            "replace_blocks" -> {
                val radius = asDouble(merged["radius"]) ?: return
                val palette = parsePalette(merged["palette"] ?: merged["block"] ?: merged["blockId"])
                if (palette.isEmpty()) return
                WorldOpsScheduler.startBlockReplace(
                    level,
                    BlockReplaceRequest(
                        owner = owner,
                        dimensionKey = dimKey,
                        centerX = cx,
                        centerY = cy,
                        centerZ = cz,
                        radius = radius,
                        innerRadius = asDouble(merged["innerRadius"]) ?: 0.0,
                        halfHeight = asDouble(merged["halfHeight"] ?: merged["height"]) ?: radius,
                        shape = WorldOpsGeometry.VolumeShape.parse(text(merged["shape"]), WorldOpsGeometry.VolumeShape.SPHERE),
                        matchSourceBlocks = parseStringSet(merged["matchBlocks"] ?: merged["from"]),
                        excludeSourceBlocks = parseStringSet(merged["excludeBlocks"]),
                        skipAirSource = asBool(merged["skipAir"], true),
                        targetPalette = palette,
                        seed = asLong(merged["seed"]) ?: 0L,
                        protectBaseline = asBool(merged["protectBaseline"], true),
                        protectBlockEntities = asBool(merged["protectBlockEntities"], true),
                        extraProtectedBlocks = parseStringSet(merged["protectedBlocks"]),
                        recordUndo = recordUndo,
                        tag = tag
                    )
                )
            }
            "carve" -> {
                val radius = asDouble(merged["radius"]) ?: return
                val depth = asDouble(merged["depth"]) ?: (radius * 0.65)
                val fillPalette = parsePalette(merged["fill"] ?: merged["blockId"]).ifEmpty {
                    listOf(WeightedBlockEntry("minecraft:air", 1))
                }
                WorldOpsScheduler.startBlockReplace(
                    level,
                    BlockReplaceRequest(
                        owner = owner,
                        dimensionKey = dimKey,
                        centerX = cx,
                        centerY = cy,
                        centerZ = cz,
                        radius = radius,
                        halfHeight = depth,
                        shape = WorldOpsGeometry.VolumeShape.CRATER,
                        skipAirSource = true,
                        targetPalette = fillPalette,
                        seed = asLong(merged["seed"]) ?: 0L,
                        protectBaseline = asBool(merged["protectBaseline"], true),
                        protectBlockEntities = asBool(merged["protectBlockEntities"], true),
                        extraProtectedBlocks = parseStringSet(merged["protectedBlocks"]),
                        recordUndo = recordUndo,
                        tag = tag
                    ),
                    kindLabel = "carve"
                )
            }
            "surface_contour" -> {
                val radius = asDouble(merged["radius"]) ?: return
                val palette = parsePalette(merged["palette"] ?: merged["block"] ?: merged["blockId"])
                if (palette.isEmpty()) return
                WorldOpsScheduler.startSurfaceContour(
                    level,
                    SurfaceContourRequest(
                        owner = owner,
                        dimensionKey = dimKey,
                        centerX = floor(cx).toInt(),
                        centerY = floor(cy).toInt(),
                        centerZ = floor(cz).toInt(),
                        radius = radius,
                        width = asInt(merged["width"]) ?: 2,
                        thickness = asInt(merged["thickness"]) ?: 3,
                        surfaceOffset = asInt(merged["surfaceOffset"]) ?: 1,
                        searchUp = asInt(merged["searchUp"]) ?: 96,
                        searchDown = asInt(merged["searchDown"]) ?: 16,
                        filledDisc = asBool(merged["filled"] ?: merged["disc"], false),
                        targetPalette = palette,
                        seed = asLong(merged["seed"]) ?: 0L,
                        protectBaseline = asBool(merged["protectBaseline"], true),
                        protectBlockEntities = asBool(merged["protectBlockEntities"], true),
                        extraProtectedBlocks = parseStringSet(merged["protectedBlocks"]),
                        leaseProtectionTicks = asInt(merged["leaseTicks"]) ?: 1200,
                        recordUndo = recordUndo,
                        tag = tag
                    )
                )
            }
            "place_structure" -> {
                val tpl = text(merged["structure"] ?: merged["template"]) ?: return
                val rot = parseRotation(text(merged["rotation"]))
                val mir = parseMirror(text(merged["mirror"]))
                WorldOpsScheduler.startStructurePlacement(
                    level,
                    StructurePlaceRequest(
                        owner = owner,
                        dimensionKey = dimKey,
                        originX = floor(cx).toInt(),
                        originY = floor(cy).toInt(),
                        originZ = floor(cz).toInt(),
                        templateId = tpl,
                        rotation = rot,
                        mirror = mir,
                        ignoreAir = asBool(merged["ignoreAir"], true),
                        centerHorizontally = asBool(merged["center"], true),
                        snapToSurface = asBool(merged["snapToSurface"], true),
                        surfaceOffsetY = asInt(merged["offsetY"]) ?: 0,
                        loadBlockEntityNbt = asBool(merged["loadNbt"], false),
                        protectBaseline = asBool(merged["protectBaseline"], true),
                        protectBlockEntities = asBool(merged["protectBlockEntities"], true),
                        extraProtectedBlocks = parseStringSet(merged["protectedBlocks"]),
                        recordUndo = recordUndo,
                        tag = tag
                    )
                )
            }
        }
    }

    override fun onProgramRevoked(programId: String) {
        WorldOpsScheduler.cancelByOwner(programId)
    }

    internal fun text(v: Any?): String? = when (v) {
        is V7TypedValue.Text -> v.value.trim().takeIf { it.isNotEmpty() }
        else -> v?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }

    internal fun asDouble(v: Any?): Double? = when (v) {
        is Number -> v.toDouble().takeIf { it.isFinite() }
        is V7TypedValue.WorldLength -> v.blocks.takeIf { it.isFinite() }
        is V7TypedValue.Duration -> v.toTicks().takeIf { it.isFinite() }
        is V7TypedValue.Scalar -> v.value.takeIf { it.isFinite() }
        is V7TypedValue.Angle -> v.toDegrees().takeIf { it.isFinite() }
        is V7TypedValue.ItemLength -> v.normalizedUnits.takeIf { it.isFinite() }
        is V7TypedValue.AngularRate -> v.toDegPerSec().takeIf { it.isFinite() }
        is String -> v.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    internal fun asInt(v: Any?): Int? = asDouble(v)?.toInt()

    internal fun asLong(v: Any?): Long? = asDouble(v)?.toLong()

    internal fun asBool(v: Any?, default: Boolean): Boolean = when (v) {
        is Boolean -> v
        is V7TypedValue.Flag -> v.value
        is Number -> v.toInt() != 0
        is V7TypedValue.Scalar -> v.value.toInt() != 0
        is V7TypedValue.Text -> when (v.value.trim().lowercase(Locale.ROOT)) {
            "true", "1", "on", "yes" -> true
            "false", "0", "off", "no" -> false
            else -> default
        }
        is String -> when (v.trim().lowercase(Locale.ROOT)) {
            "true", "1", "on", "yes" -> true
            "false", "0", "off", "no" -> false
            else -> default
        }
        else -> default
    }

    internal fun parseStringSet(raw: Any?): Set<String> = when (raw) {
        is String -> raw.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        is Iterable<*> -> raw.mapNotNull { text(it) }.toSet()
        else -> emptySet()
    }

    internal fun parsePalette(raw: Any?): List<WeightedBlockEntry> = when (raw) {
        is String -> raw.split(',').mapNotNull { token ->
            val clean = token.trim()
            if (clean.isEmpty()) return@mapNotNull null
            val star = clean.indexOf('*')
            if (star > 0) {
                val w = clean.substring(0, star).trim().toIntOrNull()?.coerceAtLeast(1) ?: 1
                val id = clean.substring(star + 1).trim()
                if (id.isNotEmpty()) WeightedBlockEntry(id, w) else null
            } else {
                WeightedBlockEntry(clean, 1)
            }
        }
        is Iterable<*> -> raw.mapNotNull { item ->
            when (item) {
                is String -> WeightedBlockEntry(item.trim(), 1).takeIf { it.blockId.isNotEmpty() }
                is Map<*, *> -> {
                    val id = text(item["block"] ?: item["blockId"] ?: item["id"]) ?: return@mapNotNull null
                    val w = asInt(item["weight"])?.coerceAtLeast(1) ?: 1
                    WeightedBlockEntry(id, w)
                }
                else -> null
            }
        }
        else -> emptyList()
    }

    internal fun parseRotation(raw: String?): Rotation = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "90", "cw90", "clockwise_90" -> Rotation.CLOCKWISE_90
        "180", "cw180", "clockwise_180" -> Rotation.CLOCKWISE_180
        "270", "ccw90", "counterclockwise_90" -> Rotation.COUNTERCLOCKWISE_90
        else -> Rotation.NONE
    }

    internal fun parseMirror(raw: String?): Mirror = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "left_right", "lr" -> Mirror.LEFT_RIGHT
        "front_back", "fb" -> Mirror.FRONT_BACK
        else -> Mirror.NONE
    }
}
