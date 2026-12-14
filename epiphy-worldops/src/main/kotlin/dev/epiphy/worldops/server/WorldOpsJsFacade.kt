// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops.server

import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.world.WorldOpsGeometry
import dev.epiphy.core.bridge.ScriptDataNormalizer
import dev.epiphy.core.world.ServerWorldQueries
import dev.epiphy.worldops.BlockReplaceRequest
import dev.epiphy.worldops.FluidPurgeRequest
import dev.epiphy.worldops.StructurePlaceRequest
import dev.epiphy.worldops.SurfaceContourRequest
import dev.epiphy.worldops.WeightedBlockEntry
import dev.epiphy.worldops.v7.WorldOpsV7Executor
import net.minecraft.server.level.ServerLevel
import kotlin.math.floor

/**
 * 面向下游脚本与跨模组调用的纯数据 `EpiphyWorldOps` 原生门面（严格零 JS 可执行闭包）。
 *
 * 工作机制：
 * - 所有输入字典在边界经 [ScriptDataNormalizer.materializeStringMap] 一次性物化，并支持通过原生 `PresetRegistry.domain("world_ops")` 解析预设与覆写键合并；
 * - 所有方法返回不可变纯数据结果（`jobId` 整数、统计表或状态布尔值），作业完成通知统一经总线 `world_ops.job_done` 纯数据协同通道广播，不再持有脚本回调。
 *
 * 已知边界：
 * - 所有写地形方法均受 `WorldOpsConfig` 的开关、半径与并发作业硬上限约束；超限或目标维度无效时返回 `-1L`。
 */
object WorldOpsJsFacade {

    private val presetDomain: PresetRegistry<Map<String, Any?>> = PresetRegistry.domain("world_ops")

    fun getStats(): Map<String, Any> = WorldOpsScheduler.collectStats()

    fun hasActiveWorldOps(): Boolean = WorldOpsScheduler.hasActiveJobs()

    fun listActiveJobs(): List<Map<String, Any>> = WorldOpsScheduler.listActiveJobs().map {
        linkedMapOf(
            "jobId" to it.jobId,
            "kind" to it.kind,
            "owner" to it.owner,
            "dim" to it.dimensionKey,
            "done" to it.doneUnits,
            "total" to it.totalUnits,
            "tag" to it.tag
        )
    }

    fun registerPreset(name: String, rawSpec: Map<*, *>?): Boolean {
        if (name.isBlank() || rawSpec == null) return false
        val mat = ScriptDataNormalizer.materializeStringMap(rawSpec)
        presetDomain.register(name.trim(), mat)
        return true
    }

    fun listPresets(): List<String> = presetDomain.listIds()

    fun removePreset(name: String): Boolean = presetDomain.unregister(name)

    @JvmOverloads
    fun findLoadedSurfaceY(
        levelOrDim: Any?,
        x: Int,
        z: Int,
        refY: Int,
        searchUp: Int = 96,
        searchDown: Int = 32
    ): Int? {
        val level = resolveLevel(levelOrDim) ?: return null
        return ServerWorldQueries.findLoadedSurfaceY(level, x, z, refY, searchUp, searchDown)
    }

    @JvmOverloads
    fun startSphereFluidPurge(
        levelOrDim: Any?,
        dim: String?,
        cx: Double,
        cy: Double,
        cz: Double,
        radius: Double,
        rawOpts: Map<*, *>? = null
    ): Long {
        val level = resolveLevel(levelOrDim ?: dim) ?: return -1L
        val opts = resolveOpts(rawOpts)
        val dimKey = ServerWorldQueries.dimensionIdOf(level) ?: "minecraft:overworld"
        val shape = WorldOpsGeometry.VolumeShape.parse(
            WorldOpsV7Executor.text(opts["shape"]),
            if (WorldOpsV7Executor.asBool(opts["cylinder2D"] ?: opts["useCylinder2D"], true)) {
                WorldOpsGeometry.VolumeShape.UPPER_CYLINDER_LOWER_HEMISPHERE
            } else {
                WorldOpsGeometry.VolumeShape.SPHERE
            }
        )
        val excluded = WorldOpsV7Executor.parseStringSet(opts["excludedFluids"] ?: opts["excludedFluidBlocks"]).toMutableSet()
        if (WorldOpsV7Executor.asBool(opts["excludeLava"] ?: opts["waterOnly"], false)) {
            excluded.add("minecraft:lava")
        }
        return WorldOpsScheduler.startFluidPurge(
            level,
            FluidPurgeRequest(
                owner = WorldOpsV7Executor.text(opts["owner"]) ?: "kubejs",
                dimensionKey = dimKey,
                centerX = cx,
                centerY = cy,
                centerZ = cz,
                radius = radius,
                padding = WorldOpsV7Executor.asDouble(opts["padding"]) ?: 16.0,
                shape = shape,
                cylinderFloorY = WorldOpsV7Executor.asInt(opts["cylinderFloorY"]),
                fullHeightCylinder = WorldOpsV7Executor.asBool(opts["fullHeightCylinder"], false),
                rimOnlySweep = WorldOpsV7Executor.asBool(opts["isRimOnlySweep"] ?: opts["rimOnly"], false),
                excludedFluidBlocks = excluded,
                loops = WorldOpsV7Executor.asInt(opts["loops"]) ?: 6,
                sweepIntervalTicks = WorldOpsV7Executor.asInt(opts["sweepIntervalTicks"] ?: opts["sweepInterval"]) ?: 15,
                unloadedTtlTicks = WorldOpsV7Executor.asInt(opts["unloadedTtl"]) ?: 600,
                syncInitRadius = WorldOpsV7Executor.asDouble(opts["syncInitRadius"]) ?: 96.0,
                syncMaxMs = WorldOpsV7Executor.asLong(opts["syncMaxMs"]) ?: 25L,
                recordUndo = WorldOpsV7Executor.asBool(opts["undo"] ?: opts["recordUndo"], false),
                tag = WorldOpsV7Executor.text(opts["tag"]) ?: ""
            )
        )
    }

    @JvmOverloads
    fun triggerIncrementalFluidSweep(
        levelOrDim: Any?,
        dim: String?,
        cx: Double,
        cy: Double,
        cz: Double,
        radius: Double,
        rawOpts: Map<*, *>? = null
    ): Long {
        val opts = LinkedHashMap(resolveOpts(rawOpts))
        opts["isRimOnlySweep"] = true
        return startSphereFluidPurge(levelOrDim, dim, cx, cy, cz, radius, opts)
    }

    @JvmOverloads
    fun startRingBlockJob(
        levelOrDim: Any?,
        dim: String?,
        cx: Double,
        cy: Double,
        cz: Double,
        radius: Double,
        rawOpts: Map<*, *>? = null
    ): Long {
        val level = resolveLevel(levelOrDim ?: dim) ?: return -1L
        val opts = resolveOpts(rawOpts)
        val dimKey = ServerWorldQueries.dimensionIdOf(level) ?: "minecraft:overworld"
        val palette = WorldOpsV7Executor.parsePalette(opts["palette"] ?: opts["block"] ?: opts["blockId"])
        if (palette.isEmpty()) return -1L
        return WorldOpsScheduler.startSurfaceContour(
            level,
            SurfaceContourRequest(
                owner = WorldOpsV7Executor.text(opts["owner"]) ?: "kubejs",
                dimensionKey = dimKey,
                centerX = floor(cx).toInt(),
                centerY = floor(cy).toInt(),
                centerZ = floor(cz).toInt(),
                radius = radius,
                width = WorldOpsV7Executor.asInt(opts["width"]) ?: 2,
                thickness = WorldOpsV7Executor.asInt(opts["thickness"]) ?: 3,
                surfaceOffset = WorldOpsV7Executor.asInt(opts["surfaceOffset"]) ?: 1,
                searchUp = WorldOpsV7Executor.asInt(opts["searchUp"]) ?: 96,
                searchDown = WorldOpsV7Executor.asInt(opts["searchDown"]) ?: 16,
                filledDisc = WorldOpsV7Executor.asBool(opts["filled"] ?: opts["disc"], false),
                targetPalette = palette,
                seed = WorldOpsV7Executor.asLong(opts["seed"]) ?: 0L,
                protectBaseline = WorldOpsV7Executor.asBool(opts["protectBaseline"], true),
                protectBlockEntities = WorldOpsV7Executor.asBool(opts["protectBlockEntities"], true),
                extraProtectedBlocks = WorldOpsV7Executor.parseStringSet(opts["protectedBlocks"]),
                leaseProtectionTicks = WorldOpsV7Executor.asInt(opts["leaseTicks"]) ?: 1200,
                recordUndo = WorldOpsV7Executor.asBool(opts["undo"] ?: opts["recordUndo"], false),
                tag = WorldOpsV7Executor.text(opts["tag"]) ?: ""
            )
        )
    }

    @JvmOverloads
    fun startReplaceBlocks(
        levelOrDim: Any?,
        cx: Double,
        cy: Double,
        cz: Double,
        radius: Double,
        rawOpts: Map<*, *>? = null
    ): Long {
        val level = resolveLevel(levelOrDim) ?: return -1L
        val opts = resolveOpts(rawOpts)
        val palette = WorldOpsV7Executor.parsePalette(opts["palette"] ?: opts["block"] ?: opts["blockId"])
        if (palette.isEmpty()) return -1L
        return WorldOpsScheduler.startBlockReplace(
            level,
            BlockReplaceRequest(
                owner = WorldOpsV7Executor.text(opts["owner"]) ?: "kubejs",
                dimensionKey = ServerWorldQueries.dimensionIdOf(level) ?: "minecraft:overworld",
                centerX = cx,
                centerY = cy,
                centerZ = cz,
                radius = radius,
                innerRadius = WorldOpsV7Executor.asDouble(opts["innerRadius"]) ?: 0.0,
                halfHeight = WorldOpsV7Executor.asDouble(opts["halfHeight"] ?: opts["height"]) ?: radius,
                shape = WorldOpsGeometry.VolumeShape.parse(WorldOpsV7Executor.text(opts["shape"]), WorldOpsGeometry.VolumeShape.SPHERE),
                matchSourceBlocks = WorldOpsV7Executor.parseStringSet(opts["matchBlocks"] ?: opts["from"]),
                excludeSourceBlocks = WorldOpsV7Executor.parseStringSet(opts["excludeBlocks"]),
                skipAirSource = WorldOpsV7Executor.asBool(opts["skipAir"], true),
                targetPalette = palette,
                seed = WorldOpsV7Executor.asLong(opts["seed"]) ?: 0L,
                protectBaseline = WorldOpsV7Executor.asBool(opts["protectBaseline"], true),
                protectBlockEntities = WorldOpsV7Executor.asBool(opts["protectBlockEntities"], true),
                extraProtectedBlocks = WorldOpsV7Executor.parseStringSet(opts["protectedBlocks"]),
                recordUndo = WorldOpsV7Executor.asBool(opts["undo"] ?: opts["recordUndo"], false),
                tag = WorldOpsV7Executor.text(opts["tag"]) ?: ""
            )
        )
    }

    @JvmOverloads
    fun startCarve(
        levelOrDim: Any?,
        cx: Double,
        cy: Double,
        cz: Double,
        radius: Double,
        rawOpts: Map<*, *>? = null
    ): Long {
        val level = resolveLevel(levelOrDim) ?: return -1L
        val opts = resolveOpts(rawOpts)
        val depth = WorldOpsV7Executor.asDouble(opts["depth"]) ?: (radius * 0.65)
        val fill = WorldOpsV7Executor.parsePalette(opts["fill"] ?: opts["blockId"]).ifEmpty {
            listOf(WeightedBlockEntry("minecraft:air", 1))
        }
        return WorldOpsScheduler.startBlockReplace(
            level,
            BlockReplaceRequest(
                owner = WorldOpsV7Executor.text(opts["owner"]) ?: "kubejs",
                dimensionKey = ServerWorldQueries.dimensionIdOf(level) ?: "minecraft:overworld",
                centerX = cx,
                centerY = cy,
                centerZ = cz,
                radius = radius,
                halfHeight = depth,
                shape = WorldOpsGeometry.VolumeShape.CRATER,
                skipAirSource = true,
                targetPalette = fill,
                seed = WorldOpsV7Executor.asLong(opts["seed"]) ?: 0L,
                protectBaseline = WorldOpsV7Executor.asBool(opts["protectBaseline"], true),
                protectBlockEntities = WorldOpsV7Executor.asBool(opts["protectBlockEntities"], true),
                extraProtectedBlocks = WorldOpsV7Executor.parseStringSet(opts["protectedBlocks"]),
                recordUndo = WorldOpsV7Executor.asBool(opts["undo"] ?: opts["recordUndo"], false),
                tag = WorldOpsV7Executor.text(opts["tag"]) ?: ""
            ),
            kindLabel = "carve"
        )
    }

    @JvmOverloads
    fun startPlaceStructure(
        levelOrDim: Any?,
        templateId: String,
        x: Int,
        y: Int,
        z: Int,
        rawOpts: Map<*, *>? = null
    ): Long {
        val level = resolveLevel(levelOrDim) ?: return -1L
        val opts = resolveOpts(rawOpts)
        val res = WorldOpsScheduler.startStructurePlacement(
            level,
            StructurePlaceRequest(
                owner = WorldOpsV7Executor.text(opts["owner"]) ?: "kubejs",
                dimensionKey = ServerWorldQueries.dimensionIdOf(level) ?: "minecraft:overworld",
                originX = x,
                originY = y,
                originZ = z,
                templateId = templateId,
                rotation = WorldOpsV7Executor.parseRotation(WorldOpsV7Executor.text(opts["rotation"])),
                mirror = WorldOpsV7Executor.parseMirror(WorldOpsV7Executor.text(opts["mirror"])),
                ignoreAir = WorldOpsV7Executor.asBool(opts["ignoreAir"], true),
                centerHorizontally = WorldOpsV7Executor.asBool(opts["center"], true),
                snapToSurface = WorldOpsV7Executor.asBool(opts["snapToSurface"], true),
                surfaceOffsetY = WorldOpsV7Executor.asInt(opts["offsetY"]) ?: 0,
                loadBlockEntityNbt = WorldOpsV7Executor.asBool(opts["loadNbt"], false),
                protectBaseline = WorldOpsV7Executor.asBool(opts["protectBaseline"], true),
                protectBlockEntities = WorldOpsV7Executor.asBool(opts["protectBlockEntities"], true),
                extraProtectedBlocks = WorldOpsV7Executor.parseStringSet(opts["protectedBlocks"]),
                recordUndo = WorldOpsV7Executor.asBool(opts["undo"] ?: opts["recordUndo"], false),
                tag = WorldOpsV7Executor.text(opts["tag"]) ?: ""
            )
        )
        return res?.first ?: -1L
    }

    fun cancelJob(jobId: Long): Int = WorldOpsScheduler.cancelJob(jobId)

    fun cancelByOwner(owner: String): Int = WorldOpsScheduler.cancelByOwner(owner)

    @JvmOverloads
    fun undoJob(jobId: Long, force: Boolean = false): Long {
        val policy = if (force) {
            dev.epiphy.worldops.kernel.WorldOpsUndoJournal.ConflictPolicy.FORCE_OVERWRITE
        } else {
            dev.epiphy.worldops.kernel.WorldOpsUndoJournal.ConflictPolicy.SKIP_MODIFIED
        }
        return WorldOpsScheduler.startUndoRollback("kubejs", jobId, policy)?.first ?: -1L
    }

    private fun resolveLevel(levelOrDim: Any?): ServerLevel? =
        ServerWorldQueries.resolveServerLevel(null, levelOrDim)

    private fun resolveOpts(rawOpts: Map<*, *>?): Map<String, Any?> {
        if (rawOpts == null || rawOpts.isEmpty()) return emptyMap()
        val mat = ScriptDataNormalizer.materializeStringMap(rawOpts)
        val presetName = WorldOpsV7Executor.text(mat["preset"])
        if (presetName != null) {
            val base = presetDomain.resolve(presetName)
            if (base != null) {
                val merged = LinkedHashMap<String, Any?>(base.size + mat.size)
                merged.putAll(base)
                merged.putAll(mat)
                return merged
            }
        }
        return mat
    }
}
