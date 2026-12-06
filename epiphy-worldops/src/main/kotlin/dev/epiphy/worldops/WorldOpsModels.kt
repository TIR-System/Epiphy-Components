// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops

import dev.epiphy.api.world.WorldOpsGeometry
import net.minecraft.world.level.block.Mirror
import net.minecraft.world.level.block.Rotation

/**
 * `epiphy-worldops` 强类型空间改造作业请求与租约模型（零字符串热路径，禁止携带 JS 可执行闭包）。
 *
 * 已知边界：
 * - 所有请求模型均为不可变纯数据值对象；半径与配额在提交给调度器时统一按 `WorldOpsConfig` 硬上限钳制。
 */
data class WeightedBlockEntry(
    val blockId: String,
    val weight: Int = 1
)

data class FluidPurgeRequest(
    val owner: String,
    val dimensionKey: String,
    val centerX: Double,
    val centerY: Double,
    val centerZ: Double,
    val radius: Double,
    val padding: Double = 16.0,
    val shape: WorldOpsGeometry.VolumeShape = WorldOpsGeometry.VolumeShape.UPPER_CYLINDER_LOWER_HEMISPHERE,
    val cylinderFloorY: Int? = null,
    val fullHeightCylinder: Boolean = false,
    val rimOnlySweep: Boolean = false,
    val excludedFluidBlocks: Set<String> = emptySet(),
    val loops: Int = 6,
    val sweepIntervalTicks: Int = 15,
    val unloadedTtlTicks: Int = 600,
    val syncInitRadius: Double = 96.0,
    val syncMaxMs: Long = 25L,
    val recordUndo: Boolean = false,
    val tag: String = ""
)

data class BlockReplaceRequest(
    val owner: String,
    val dimensionKey: String,
    val centerX: Double,
    val centerY: Double,
    val centerZ: Double,
    val radius: Double,
    val innerRadius: Double = 0.0,
    val halfHeight: Double = radius,
    val shape: WorldOpsGeometry.VolumeShape = WorldOpsGeometry.VolumeShape.SPHERE,
    val matchSourceBlocks: Set<String> = emptySet(),
    val excludeSourceBlocks: Set<String> = emptySet(),
    val skipAirSource: Boolean = true,
    val targetPalette: List<WeightedBlockEntry>,
    val seed: Long = 0L,
    val protectBaseline: Boolean = true,
    val protectBlockEntities: Boolean = true,
    val extraProtectedBlocks: Set<String> = emptySet(),
    val recordUndo: Boolean = false,
    val tag: String = ""
)

data class SurfaceContourRequest(
    val owner: String,
    val dimensionKey: String,
    val centerX: Int,
    val centerY: Int,
    val centerZ: Int,
    val radius: Double,
    val width: Int = 2,
    val thickness: Int = 3,
    val surfaceOffset: Int = 1,
    val searchUp: Int = 96,
    val searchDown: Int = 16,
    val filledDisc: Boolean = false,
    val targetPalette: List<WeightedBlockEntry>,
    val seed: Long = 0L,
    val protectBaseline: Boolean = true,
    val protectBlockEntities: Boolean = true,
    val extraProtectedBlocks: Set<String> = emptySet(),
    val leaseProtectionTicks: Int = 1200,
    val recordUndo: Boolean = false,
    val tag: String = ""
)

data class StructurePlaceRequest(
    val owner: String,
    val dimensionKey: String,
    val originX: Int,
    val originY: Int,
    val originZ: Int,
    val templateId: String,
    val rotation: Rotation = Rotation.NONE,
    val mirror: Mirror = Mirror.NONE,
    val ignoreAir: Boolean = true,
    val centerHorizontally: Boolean = true,
    val snapToSurface: Boolean = true,
    val surfaceOffsetY: Int = 0,
    val loadBlockEntityNbt: Boolean = false,
    val protectBaseline: Boolean = true,
    val protectBlockEntities: Boolean = true,
    val extraProtectedBlocks: Set<String> = emptySet(),
    val recordUndo: Boolean = false,
    val tag: String = ""
)

data class WorldOpsJobSummary(
    val jobId: Long,
    val kind: String,
    val owner: String,
    val dimensionKey: String,
    val doneUnits: Int,
    val totalUnits: Int,
    val tag: String
)
