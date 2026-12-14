// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops.server

import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.world.WorldOpsGeometry
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.debug.EpiphyDebugProvider
import dev.epiphy.core.debug.HealthCheckItem
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.core.world.LevelLookup
import dev.epiphy.worldops.BlockReplaceRequest
import dev.epiphy.worldops.FluidPurgeRequest
import dev.epiphy.worldops.StructurePlaceRequest
import dev.epiphy.worldops.SurfaceContourRequest
import dev.epiphy.worldops.WeightedBlockEntry
import dev.epiphy.worldops.WorldOpsJobSummary
import dev.epiphy.worldops.config.WorldOpsConfig
import dev.epiphy.worldops.kernel.NativeWorldOpsKernels
import dev.epiphy.worldops.kernel.WorldOpsProtectionPolicy
import dev.epiphy.worldops.kernel.WorldOpsUndoJournal
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.BlockState
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.server.ServerStartedEvent
import net.minecraftforge.event.server.ServerStoppingEvent
import net.minecraftforge.eventbus.api.IEventBus
import java.util.IdentityHashMap
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * `epiphy-worldops` 统一帧预算服务端空间改造调度器。
 *
 * 工作机制：
 * - 单一 `TickEvent.ServerTickEvent` 入口受 [WorldOpsConfig.tickBudgetMs] 与 [WorldOpsConfig.maxColsPerTick] 硬预算门控；
 * - 统一管理流体剥离、体积替换/开坑、贴地轮廓、分帧结构放置与分帧撤销回滚五类作业，强制执行并发作业数与半径硬上限；
 * - 维护通用区块列写入保护租约表（`ProtectedColumnLease`），防止并发作业互相破坏（如贴地轮廓浇筑的方块被流体复扫误删）；
 * - 作业完成时通过 `ControlBusHolder` 协同通道发布纯数据 `world_ops.job_done` 事件，绝不持有或调用外部 JS 闭包。
 *
 * 已知边界：
 * - 所有世界方块修改严格在服务端主线程执行；未加载区块列仅在内存挂起至 TTL 到期或服务器关闭时释放；
 * - 撤销日志存储在内存中并受 [WorldOpsConfig.maxUndoJournals] 与 [WorldOpsConfig.maxUndoEntriesPerJob] 双向配额限制。
 */
object WorldOpsScheduler {

    const val COORD_CHANNEL_JOB_DONE: String = "world_ops.job_done"

    private data class ColumnLeaseKey(val dimensionKey: String, val chunkLong: Long)

    private class ColumnLeaseEntry(
        val protectedBlocks: IdentityHashMap<Block, Boolean>,
        var expireTick: Long
    )

    private enum class UndoJournalLifecycle {
        AVAILABLE,
        ROLLING_BACK
    }

    private class ManagedUndoJournal(
        val journal: WorldOpsUndoJournal,
        var state: UndoJournalLifecycle = UndoJournalLifecycle.AVAILABLE,
        var activeRollbackJobId: Long = -1L
    )

    private class SpatialJobLedger(
        var scanned: Int = 0,
        var modified: Int = 0,
        var skippedNoMatch: Int = 0,
        var skippedProtected: Int = 0,
        var deferredUnloaded: Int = 0,
        var writeFailed: Int = 0
    )

    private sealed class ActiveJob(
        val jobId: Long,
        val kind: String,
        val owner: String,
        val dimensionKey: String,
        val tag: String,
        val undoJournal: WorldOpsUndoJournal?
    ) {
        @Volatile
        var terminalSettled: Boolean = false
        val ledger: SpatialJobLedger = SpatialJobLedger()

        abstract fun doneUnits(): Int
        abstract fun totalUnits(): Int
    }

    private class FluidPurgeJob(
        jobId: Long,
        owner: String,
        dim: String,
        tag: String,
        undoJournal: WorldOpsUndoJournal?,
        val cx: Double,
        val cy: Double,
        val cz: Double,
        val radius: Double,
        val rimShellRSq: Double,
        val minWorldY: Int,
        val maxWorldY: Int,
        val shape: WorldOpsGeometry.VolumeShape,
        val cylFloorY: Int,
        val excludedBlocks: IdentityHashMap<Block, Boolean>,
        var columns: MutableList<WorldOpsGeometry.ChunkColumnCandidate>,
        val rimColumns: List<WorldOpsGeometry.ChunkColumnCandidate>,
        val hotColumns: MutableList<WorldOpsGeometry.ChunkColumnCandidate>,
        val unloadedColumns: MutableList<WorldOpsGeometry.ChunkColumnCandidate>,
        val unloadedKeys: MutableSet<Long>,
        var index: Int,
        var loopsLeft: Int,
        val sweepCooldown: Int,
        var nextSweepTick: Long,
        var expireTick: Long
    ) : ActiveJob(jobId, "fluid_purge", owner, dim, tag, undoJournal) {
        override fun doneUnits(): Int = index
        override fun totalUnits(): Int = columns.size
    }

    private class BlockReplaceJob(
        jobId: Long,
        kind: String,
        owner: String,
        dim: String,
        tag: String,
        undoJournal: WorldOpsUndoJournal?,
        val cx: Double,
        val cy: Double,
        val cz: Double,
        val radius: Double,
        val innerRadius: Double,
        val halfHeight: Double,
        val minWorldY: Int,
        val maxWorldY: Int,
        val shape: WorldOpsGeometry.VolumeShape,
        val matchSourceBlocks: IdentityHashMap<Block, Boolean>,
        val excludeSourceBlocks: IdentityHashMap<Block, Boolean>,
        val skipAirSource: Boolean,
        val targetPalette: NativeWorldOpsKernels.CompiledWeightedPalette,
        val seed: Long,
        val protection: WorldOpsProtectionPolicy,
        val columns: List<WorldOpsGeometry.ChunkColumnCandidate>,
        var index: Int = 0,
        var inColumnOffset: Int = 0
    ) : ActiveJob(jobId, kind, owner, dim, tag, undoJournal) {
        override fun doneUnits(): Int = index
        override fun totalUnits(): Int = columns.size
    }

    private class SurfaceContourJob(
        jobId: Long,
        owner: String,
        dim: String,
        tag: String,
        undoJournal: WorldOpsUndoJournal?,
        val refY: Int,
        val searchUp: Int,
        val searchDown: Int,
        val thickness: Int,
        val surfaceOffset: Int,
        val targetPalette: NativeWorldOpsKernels.CompiledWeightedPalette,
        val placedBlocksForLease: IdentityHashMap<Block, Boolean>,
        val leaseTicks: Int,
        val seed: Long,
        val protection: WorldOpsProtectionPolicy,
        val packedCoords: IntArray, // [x0, z0, x1, z1, ...]
        var cursorPair: Int = 0
    ) : ActiveJob(jobId, "surface_contour", owner, dim, tag, undoJournal) {
        override fun doneUnits(): Int = cursorPair
        override fun totalUnits(): Int = packedCoords.size / 2
    }

    private class StructurePlaceJob(
        jobId: Long,
        owner: String,
        dim: String,
        tag: String,
        undoJournal: WorldOpsUndoJournal?,
        val templateId: String,
        val batch: NativeWorldOpsKernels.PreparedStructureBatch,
        val loadBlockEntityNbt: Boolean,
        val protection: WorldOpsProtectionPolicy,
        var cursor: Int = 0
    ) : ActiveJob(jobId, "place_structure", owner, dim, tag, undoJournal) {
        override fun doneUnits(): Int = cursor
        override fun totalUnits(): Int = batch.count
    }

    private class UndoRollbackJob(
        jobId: Long,
        owner: String,
        dim: String,
        tag: String,
        val targetJournalJobId: Long,
        val sourceJournal: WorldOpsUndoJournal,
        var cursor: Int,
        val conflictPolicy: WorldOpsUndoJournal.ConflictPolicy = WorldOpsUndoJournal.ConflictPolicy.SKIP_MODIFIED,
        val initialEntries: Int = sourceJournal.size(),
        var restoredCount: Int = 0,
        var alreadyMatchingCount: Int = 0,
        var deferredUnloadedCount: Int = 0,
        var writeFailedCount: Int = 0,
        var postWriteConflicts: Int = 0,
        var skippedConflictCount: Int = 0
    ) : ActiveJob(jobId, "undo_rollback", owner, dim, tag, null) {
        override fun doneUnits(): Int = (initialEntries - cursor).coerceAtLeast(0)
        override fun totalUnits(): Int = initialEntries
    }

    private class SyntheticBudgetedJob(
        jobId: Long,
        kind: String,
        owner: String,
        dim: String,
        tag: String,
        undoJournal: WorldOpsUndoJournal?,
        val totalSteps: Int,
        var expireAfterTicks: Long = Long.MAX_VALUE,
        val stepFn: (stepIndex: Int, journal: WorldOpsUndoJournal?) -> Boolean
    ) : ActiveJob(jobId, kind, owner, dim, tag, undoJournal) {
        var currentStep: Int = 0
        var deferredCount: Int = 0
        override fun doneUnits(): Int = currentStep
        override fun totalUnits(): Int = totalSteps
    }

    private val lock = Any()
    private val nextJobId = AtomicLong(1L)
    private val activeJobs = ArrayList<ActiveJob>()
    private val columnLeases = ConcurrentHashMap<ColumnLeaseKey, ColumnLeaseEntry>()
    private val undoJournals = LinkedHashMap<Long, ManagedUndoJournal>(16, 0.75f, false)
    private val scratchPos = BlockPos.MutableBlockPos()

    @Volatile private var serverRef: MinecraftServer? = null
    @Volatile private var tickCounter: Long = 0L
    @Volatile private var lastTickMs: Double = 0.0
    @Volatile private var maxTickMs: Double = 0.0
    @Volatile private var totalCompletedJobs: Long = 0L

    fun registerEvents(forgeBus: IEventBus) {
        forgeBus.addListener(::onServerStarted)
        forgeBus.addListener(::onServerStopping)
        forgeBus.addListener(::onServerTick)
        registerDebugProvider()
    }

    private fun onServerStarted(event: ServerStartedEvent) {
        serverRef = event.server
    }

    private fun onServerStopping(@Suppress("UNUSED_PARAMETER") event: ServerStoppingEvent) {
        clearAllRuntimeState()
    }

    fun clearAllRuntimeState() {
        synchronized(lock) {
            activeJobs.clear()
            columnLeases.clear()
            undoJournals.clear()
        }
        serverRef = null
    }

    fun compileWeightedPalette(entries: List<WeightedBlockEntry>): NativeWorldOpsKernels.CompiledWeightedPalette? {
        if (entries.isEmpty()) return null
        val states = ArrayList<BlockState>(entries.size)
        val weights = IntArray(entries.size)
        var n = 0
        for (e in entries) {
            val blk = WorldOpsProtectionPolicy.resolveBlockOrNull(e.blockId) ?: continue
            states.add(blk.defaultBlockState())
            weights[n++] = max(1, e.weight)
        }
        if (n == 0) return null
        return NativeWorldOpsKernels.CompiledWeightedPalette(states.toTypedArray(), weights.copyOf(n))
    }

    fun startFluidPurge(level: ServerLevel, req: FluidPurgeRequest): Long {
        if (!WorldOpsConfig.enabled || !req.radius.isFinite() || req.radius <= 0.0) return -1L
        val maxR = WorldOpsConfig.maxRadius.toDouble()
        val safeRadius = req.radius.coerceIn(1.0, maxR)
        val safePadding = req.padding.coerceIn(0.0, 48.0)
        val totalR = min(WorldOpsGeometry.MAX_ENUMERATE_RADIUS, safeRadius + safePadding)
        val normDim = LevelLookup.normalizeDimensionId(req.dimensionKey) ?: level.dimension().location().toString()
        val excluded = WorldOpsProtectionPolicy.resolveBlocksMap(req.excludedFluidBlocks)
        val safeLoops = req.loops.coerceIn(1, 24)
        val safeCooldown = req.sweepIntervalTicks.coerceIn(0, 200)
        val safeTtl = req.unloadedTtlTicks.coerceIn(20, 6000)

        synchronized(lock) {
            // 合并同坐标已有流体作业（兼容 triggerIncrementalFluidSweep 行为）
            val existing = activeJobs.filterIsInstance<FluidPurgeJob>().firstOrNull {
                it.dimensionKey == normDim &&
                    floor(it.cx) == floor(req.centerX) &&
                    floor(it.cy) == floor(req.centerY) &&
                    floor(it.cz) == floor(req.centerZ)
            }
            if (existing != null) {
                existing.loopsLeft = max(existing.loopsLeft, if (req.rimOnlySweep) 2 else safeLoops)
                existing.expireTick = max(existing.expireTick, tickCounter + safeTtl)
                existing.nextSweepTick = tickCounter
                if (excluded.isNotEmpty()) {
                    existing.excludedBlocks.putAll(excluded)
                }
                if (existing.index >= existing.columns.size && existing.rimColumns.isNotEmpty()) {
                    existing.columns = ArrayList(existing.rimColumns)
                    existing.hotColumns.clear()
                    existing.index = 0
                }
                return existing.jobId
            }

            if (activeJobs.size >= WorldOpsConfig.maxActiveJobs) return -1L
        }

        val minBuildY = level.minBuildHeight
        val maxBuildY = level.maxBuildHeight - 1
        val cylFloorY = req.cylinderFloorY ?: min(floor(req.centerY).toInt(), 16)
        val y0 = if (req.fullHeightCylinder) minBuildY else max(minBuildY, floor(req.centerY - totalR).toInt())
        val y1 = if (req.shape == WorldOpsGeometry.VolumeShape.UPPER_CYLINDER_LOWER_HEMISPHERE ||
            req.shape == WorldOpsGeometry.VolumeShape.CYLINDER
        ) maxBuildY else min(maxBuildY, floor(req.centerY + totalR).toInt())
        val rimShellRSq = if (totalR > 2.0) (totalR - 1.5) * (totalR - 1.5) else (totalR * totalR)

        val jobId = nextJobId.getAndIncrement()
        val journal = if (req.recordUndo && WorldOpsConfig.maxUndoJournals > 0) {
            WorldOpsUndoJournal(jobId, normDim, req.owner, WorldOpsConfig.maxUndoEntriesPerJob)
        } else null

        val allCols = WorldOpsGeometry.enumerateChunkColumns(
            req.centerX,
            req.centerZ,
            totalR,
            max(0.0, safeRadius - 40.0),
            req.rimOnlySweep
        )

        // 小半径直接单帧完成，不入跨帧队列
        if (totalR <= WorldOpsConfig.smallSphereDirectRadius.toDouble()) {
            var skippedDirect = 0
            for (col in allCols) {
                val mergedExcluded = mergeExcludedWithLease(normDim, col.chunkX, col.chunkZ, excluded)
                val st = NativeWorldOpsKernels.purgeChunkColumnFluids(
                    level, col.chunkX, col.chunkZ, req.centerX, req.centerY, req.centerZ,
                    totalR, rimShellRSq, y0, y1, req.shape, cylFloorY, mergedExcluded, journal, scratchPos
                )
                if (st == NativeWorldOpsKernels.STATUS_UNLOADED) skippedDirect++
            }
            if (journal != null && journal.size() > 0) storeUndoJournal(journal)
            totalCompletedJobs++
            val term = if (skippedDirect > 0) "PARTIAL_UNLOADED" else "COMPLETED"
            emitJobDoneSignal(jobId, "fluid_purge", req.owner, normDim, req.tag, allCols.size, skippedDirect, term)
            return jobId
        }

        val syncR = if (req.rimOnlySweep) 0.0 else req.syncInitRadius.coerceIn(0.0, totalR)
        val syncRSq = syncR * syncR
        val syncMaxNs = req.syncMaxMs.coerceIn(0L, 40L) * 1_000_000L
        val syncStartNs = System.nanoTime()

        val queuedCols = ArrayList<WorldOpsGeometry.ChunkColumnCandidate>(allCols.size)
        val rimCols = ArrayList<WorldOpsGeometry.ChunkColumnCandidate>()
        for (col in allCols) {
            if (syncR > 0.0 && col.centerDistSq <= syncRSq && (System.nanoTime() - syncStartNs) < syncMaxNs) {
                val mergedExcluded = mergeExcludedWithLease(normDim, col.chunkX, col.chunkZ, excluded)
                val st = NativeWorldOpsKernels.purgeChunkColumnFluids(
                    level, col.chunkX, col.chunkZ, req.centerX, req.centerY, req.centerZ,
                    totalR, rimShellRSq, y0, y1, req.shape, cylFloorY, mergedExcluded, journal, scratchPos
                )
                if (st == NativeWorldOpsKernels.STATUS_NO_MATCH && !col.isRim) continue
            }
            queuedCols.add(col)
            if (col.isRim) rimCols.add(col)
        }

        val job = FluidPurgeJob(
            jobId = jobId,
            owner = req.owner,
            dim = normDim,
            tag = req.tag,
            undoJournal = journal,
            cx = req.centerX,
            cy = req.centerY,
            cz = req.centerZ,
            radius = totalR,
            rimShellRSq = rimShellRSq,
            minWorldY = y0,
            maxWorldY = y1,
            shape = req.shape,
            cylFloorY = cylFloorY,
            excludedBlocks = excluded,
            columns = queuedCols,
            rimColumns = rimCols,
            hotColumns = ArrayList(),
            unloadedColumns = ArrayList(),
            unloadedKeys = HashSet(),
            index = 0,
            loopsLeft = if (req.rimOnlySweep) 0 else max(0, safeLoops - 1),
            sweepCooldown = safeCooldown,
            nextSweepTick = 0L,
            expireTick = tickCounter + safeTtl
        )
        synchronized(lock) {
            if (activeJobs.size >= WorldOpsConfig.maxActiveJobs) {
                if (journal != null && journal.size() > 0) {
                    storeUndoJournal(journal)
                }
                return -1L
            }
            activeJobs.add(job)
        }
        return jobId
    }

    fun startBlockReplace(level: ServerLevel, req: BlockReplaceRequest, kindLabel: String = "replace_blocks"): Long {
        if (!WorldOpsConfig.enabled || !req.radius.isFinite() || req.radius <= 0.0) return -1L
        val palette = compileWeightedPalette(req.targetPalette) ?: return -1L
        val safeRadius = req.radius.coerceIn(1.0, WorldOpsConfig.maxRadius.toDouble())
        val safeHalfH = req.halfHeight.coerceIn(1.0, WorldOpsConfig.maxRadius.toDouble())
        val normDim = LevelLookup.normalizeDimensionId(req.dimensionKey) ?: level.dimension().location().toString()
        val cols = WorldOpsGeometry.enumerateChunkColumns(req.centerX, req.centerZ, safeRadius, safeRadius, false)
        if (cols.isEmpty()) return -1L

        val jobId = nextJobId.getAndIncrement()
        val journal = if (req.recordUndo && WorldOpsConfig.maxUndoJournals > 0) {
            WorldOpsUndoJournal(jobId, normDim, req.owner, WorldOpsConfig.maxUndoEntriesPerJob)
        } else null
        val minY = max(level.minBuildHeight, floor(req.centerY - safeHalfH).toInt())
        val maxY = min(level.maxBuildHeight - 1, floor(req.centerY + safeHalfH).toInt())
        val protection = WorldOpsProtectionPolicy.of(req.extraProtectedBlocks, req.protectBaseline, req.protectBlockEntities)

        val job = BlockReplaceJob(
            jobId = jobId,
            kind = kindLabel,
            owner = req.owner,
            dim = normDim,
            tag = req.tag,
            undoJournal = journal,
            cx = req.centerX,
            cy = req.centerY,
            cz = req.centerZ,
            radius = safeRadius,
            innerRadius = req.innerRadius.coerceIn(0.0, safeRadius),
            halfHeight = safeHalfH,
            minWorldY = minY,
            maxWorldY = maxY,
            shape = req.shape,
            matchSourceBlocks = WorldOpsProtectionPolicy.resolveBlocksMap(req.matchSourceBlocks),
            excludeSourceBlocks = WorldOpsProtectionPolicy.resolveBlocksMap(req.excludeSourceBlocks),
            skipAirSource = req.skipAirSource,
            targetPalette = palette,
            seed = if (req.seed != 0L) req.seed else jobId * 0x9E3779B97F4A7C15uL.toLong(),
            protection = protection,
            columns = cols
        )
        synchronized(lock) {
            if (activeJobs.size >= WorldOpsConfig.maxActiveJobs) return -1L
            activeJobs.add(job)
        }
        return jobId
    }

    fun startSurfaceContour(level: ServerLevel, req: SurfaceContourRequest): Long {
        if (!WorldOpsConfig.enabled || !req.radius.isFinite() || req.radius <= 0.0) return -1L
        val palette = compileWeightedPalette(req.targetPalette) ?: return -1L
        val safeRadius = req.radius.coerceIn(1.0, WorldOpsConfig.maxRadius.toDouble())
        val normDim = LevelLookup.normalizeDimensionId(req.dimensionKey) ?: level.dimension().location().toString()
        val coords = if (req.filledDisc) {
            WorldOpsGeometry.sampleDiscColumns(req.centerX, req.centerZ, safeRadius)
        } else {
            WorldOpsGeometry.sampleRingColumns(req.centerX, req.centerZ, safeRadius, req.width)
        }
        if (coords.isEmpty()) return -1L

        val leaseBlocks = WorldOpsProtectionPolicy.resolveBlocksMap(req.targetPalette.map { it.blockId })
        val leaseTicks = req.leaseProtectionTicks.coerceIn(0, 12_000)

        val jobId = nextJobId.getAndIncrement()
        val journal = if (req.recordUndo && WorldOpsConfig.maxUndoJournals > 0) {
            WorldOpsUndoJournal(jobId, normDim, req.owner, WorldOpsConfig.maxUndoEntriesPerJob)
        } else null
        val protection = WorldOpsProtectionPolicy.of(req.extraProtectedBlocks, req.protectBaseline, req.protectBlockEntities)

        val job = SurfaceContourJob(
            jobId = jobId,
            owner = req.owner,
            dim = normDim,
            tag = req.tag,
            undoJournal = journal,
            refY = req.centerY,
            searchUp = req.searchUp.coerceIn(0, 256),
            searchDown = req.searchDown.coerceIn(0, 256),
            thickness = req.thickness.coerceIn(1, 32),
            surfaceOffset = req.surfaceOffset.coerceIn(-16, 16),
            targetPalette = palette,
            placedBlocksForLease = leaseBlocks,
            leaseTicks = leaseTicks,
            seed = if (req.seed != 0L) req.seed else jobId * 0xBF58476D1CE4E5B9uL.toLong(),
            protection = protection,
            packedCoords = coords
        )
        synchronized(lock) {
            if (activeJobs.size >= WorldOpsConfig.maxActiveJobs) return -1L
            activeJobs.add(job)
        }
        return jobId
    }

    fun startStructurePlacement(level: ServerLevel, req: StructurePlaceRequest): Pair<Long, Int>? {
        if (!WorldOpsConfig.enabled) return null
        val rl = ResourceLocation.tryParse(req.templateId.trim()) ?: return null
        val batch = NativeWorldOpsKernels.extractStructurePlacements(
            level,
            rl,
            req.originX,
            req.originY,
            req.originZ,
            req.rotation,
            req.mirror,
            req.ignoreAir,
            req.centerHorizontally,
            req.snapToSurface,
            req.surfaceOffsetY
        ) ?: return null

        val normDim = LevelLookup.normalizeDimensionId(req.dimensionKey) ?: level.dimension().location().toString()
        val jobId = nextJobId.getAndIncrement()
        val journal = if (req.recordUndo && WorldOpsConfig.maxUndoJournals > 0) {
            WorldOpsUndoJournal(jobId, normDim, req.owner, WorldOpsConfig.maxUndoEntriesPerJob)
        } else null
        val protection = WorldOpsProtectionPolicy.of(req.extraProtectedBlocks, req.protectBaseline, req.protectBlockEntities)

        val job = StructurePlaceJob(
            jobId = jobId,
            owner = req.owner,
            dim = normDim,
            tag = req.tag,
            undoJournal = journal,
            templateId = rl.toString(),
            batch = batch,
            loadBlockEntityNbt = req.loadBlockEntityNbt,
            protection = protection
        )
        synchronized(lock) {
            if (activeJobs.size >= WorldOpsConfig.maxActiveJobs) return null
            activeJobs.add(job)
        }
        return jobId to batch.count
    }

    @JvmOverloads
    fun startUndoRollback(
        owner: String,
        targetJournalJobId: Long,
        conflictPolicy: WorldOpsUndoJournal.ConflictPolicy = WorldOpsUndoJournal.ConflictPolicy.SKIP_MODIFIED
    ): Pair<Long, Int>? {
        if (!WorldOpsConfig.enabled) return null
        synchronized(lock) {
            val managed = undoJournals[targetJournalJobId] ?: return null
            if (managed.state != UndoJournalLifecycle.AVAILABLE) return null
            val journal = managed.journal
            val currentSize = journal.size()
            if (currentSize <= 0) {
                undoJournals.remove(targetJournalJobId)
                return null
            }
            if (activeJobs.size >= WorldOpsConfig.maxActiveJobs) return null
            val jobId = nextJobId.getAndIncrement()
            val job = UndoRollbackJob(
                jobId = jobId,
                owner = owner,
                dim = journal.dimensionKey,
                tag = "undo:$targetJournalJobId",
                targetJournalJobId = targetJournalJobId,
                sourceJournal = journal,
                cursor = currentSize,
                conflictPolicy = conflictPolicy,
                initialEntries = currentSize
            )
            managed.state = UndoJournalLifecycle.ROLLING_BACK
            managed.activeRollbackJobId = jobId
            activeJobs.add(job)
            return jobId to currentSize
        }
    }

    fun cancelJob(jobId: Long): Int {
        val cancelled = ArrayList<ActiveJob>(1)
        synchronized(lock) {
            val it = activeJobs.iterator()
            while (it.hasNext()) {
                val job = it.next()
                if (job.jobId == jobId) {
                    it.remove()
                    if (!job.terminalSettled) {
                        job.terminalSettled = true
                        cancelled.add(job)
                    }
                }
            }
        }
        for (job in cancelled) {
            settleJobTermination(job, "CANCELLED", computeSkippedUnloaded(job), countAsCompleted = false)
        }
        return cancelled.size
    }

    fun cancelByOwner(owner: String): Int {
        val norm = owner.trim().lowercase()
        val cancelled = ArrayList<ActiveJob>()
        synchronized(lock) {
            val it = activeJobs.iterator()
            while (it.hasNext()) {
                val job = it.next()
                if (job.owner.equals(norm, ignoreCase = true)) {
                    it.remove()
                    if (!job.terminalSettled) {
                        job.terminalSettled = true
                        cancelled.add(job)
                    }
                }
            }
        }
        for (job in cancelled) {
            settleJobTermination(job, "CANCELLED", computeSkippedUnloaded(job), countAsCompleted = false)
        }
        return cancelled.size
    }

    fun cancelAll(): Int {
        val cancelled = ArrayList<ActiveJob>()
        synchronized(lock) {
            for (job in activeJobs) {
                if (!job.terminalSettled) {
                    job.terminalSettled = true
                    cancelled.add(job)
                }
            }
            activeJobs.clear()
        }
        for (job in cancelled) {
            settleJobTermination(job, "CANCELLED", computeSkippedUnloaded(job), countAsCompleted = false)
        }
        return cancelled.size
    }

    fun getUndoJournalSummary(jobId: Long): Triple<Int, Boolean, String>? = synchronized(lock) {
        val j = undoJournals[jobId]?.journal ?: return@synchronized null
        Triple(j.size(), j.isTruncated, j.dimensionKey)
    }

    internal fun getUndoJournalForTest(jobId: Long): WorldOpsUndoJournal? = synchronized(lock) {
        undoJournals[jobId]?.journal
    }

    internal fun enqueueSyntheticJobForTest(
        owner: String,
        kind: String = "fluid_purge",
        dimensionKey: String = "minecraft:overworld",
        tag: String = "test",
        recordUndo: Boolean = true,
        totalSteps: Int = 4,
        ttlTicks: Long = 100L,
        stepFn: (stepIndex: Int, journal: WorldOpsUndoJournal?) -> Boolean
    ): Long {
        val jobId = nextJobId.getAndIncrement()
        val journal = if (recordUndo && WorldOpsConfig.maxUndoJournals > 0) {
            WorldOpsUndoJournal(jobId, dimensionKey, owner, WorldOpsConfig.maxUndoEntriesPerJob)
        } else null
        val job = SyntheticBudgetedJob(
            jobId = jobId,
            kind = kind,
            owner = owner,
            dim = dimensionKey,
            tag = tag,
            undoJournal = journal,
            totalSteps = totalSteps,
            expireAfterTicks = tickCounter + ttlTicks,
            stepFn = stepFn
        )
        synchronized(lock) {
            activeJobs.add(job)
        }
        return jobId
    }

    internal fun stepSyntheticJobsForTest(maxStepsThisTick: Int = 1) {
        val nowTick = ++tickCounter
        val snapshot = synchronized(lock) { activeJobs.filterIsInstance<SyntheticBudgetedJob>() }
        if (snapshot.isEmpty()) return
        val completed = ArrayList<Pair<ActiveJob, String>>()
        var remainingBudget = max(1, maxStepsThisTick)
        for (job in snapshot) {
            while (remainingBudget > 0 && job.currentStep < job.totalSteps) {
                remainingBudget--
                val ready = job.stepFn(job.currentStep, job.undoJournal)
                if (ready) {
                    job.currentStep++
                    job.deferredCount = 0
                } else {
                    job.deferredCount = job.totalSteps - job.currentStep
                    break
                }
            }
            if (job.currentStep >= job.totalSteps) {
                completed.add(job to "COMPLETED")
            } else if (nowTick > job.expireAfterTicks) {
                job.deferredCount = job.totalSteps - job.currentStep
                completed.add(job to "COMPLETED_EXPIRED_UNLOADED")
            }
            if (remainingBudget <= 0) break
        }
        if (completed.isNotEmpty()) {
            settleCompletedBatch(completed)
        }
    }

    fun listActiveJobs(): List<WorldOpsJobSummary> = synchronized(lock) {
        activeJobs.map {
            WorldOpsJobSummary(it.jobId, it.kind, it.owner, it.dimensionKey, it.doneUnits(), it.totalUnits(), it.tag)
        }
    }

    fun hasActiveJobs(): Boolean = synchronized(lock) { activeJobs.isNotEmpty() }

    fun activeJobCount(): Int = synchronized(lock) { activeJobs.size }

    fun undoJournalCount(): Int = synchronized(lock) { undoJournals.size }

    fun collectStats(): Map<String, Any> = synchronized(lock) {
        linkedMapOf(
            "enabled" to WorldOpsConfig.enabled,
            "activeJobs" to activeJobs.size,
            "maxActiveJobs" to WorldOpsConfig.maxActiveJobs,
            "undoJournals" to undoJournals.size,
            "activeLeases" to columnLeases.size,
            "lastTickMs" to lastTickMs,
            "maxTickMs" to maxTickMs,
            "totalCompletedJobs" to totalCompletedJobs
        )
    }

    fun registerColumnLease(
        dim: String,
        chunkX: Int,
        chunkZ: Int,
        protectedBlocks: IdentityHashMap<Block, Boolean>,
        ttlTicks: Int
    ) {
        if (ttlTicks <= 0 || protectedBlocks.isEmpty()) return
        val key = ColumnLeaseKey(dim, ChunkPos.asLong(chunkX, chunkZ))
        val expire = tickCounter + ttlTicks
        columnLeases.compute(key) { _, existing ->
            if (existing == null || existing.expireTick < tickCounter) {
                val copy = IdentityHashMap<Block, Boolean>(protectedBlocks.size * 2)
                copy.putAll(protectedBlocks)
                ColumnLeaseEntry(copy, expire)
            } else {
                existing.protectedBlocks.putAll(protectedBlocks)
                existing.expireTick = max(existing.expireTick, expire)
                existing
            }
        }
    }

    private fun mergeExcludedWithLease(
        dim: String,
        chunkX: Int,
        chunkZ: Int,
        base: IdentityHashMap<Block, Boolean>
    ): IdentityHashMap<Block, Boolean> {
        val lease = columnLeases[ColumnLeaseKey(dim, ChunkPos.asLong(chunkX, chunkZ))]
        if (lease == null || lease.expireTick < tickCounter || lease.protectedBlocks.isEmpty()) {
            return base
        }
        val merged = IdentityHashMap<Block, Boolean>((base.size + lease.protectedBlocks.size) * 2)
        merged.putAll(base)
        merged.putAll(lease.protectedBlocks)
        return merged
    }

    private fun activeLeaseBlocks(dim: String, chunkX: Int, chunkZ: Int): IdentityHashMap<Block, Boolean>? {
        val lease = columnLeases[ColumnLeaseKey(dim, ChunkPos.asLong(chunkX, chunkZ))]
        return if (lease != null && lease.expireTick >= tickCounter) lease.protectedBlocks else null
    }

    private fun storeUndoJournal(journal: WorldOpsUndoJournal) {
        val cap = WorldOpsConfig.maxUndoJournals
        if (cap <= 0 || journal.size() <= 0) return
        synchronized(lock) {
            val existing = undoJournals[journal.jobId]
            if (existing != null && existing.state == UndoJournalLifecycle.ROLLING_BACK) {
                return
            }
            undoJournals[journal.jobId] = ManagedUndoJournal(journal, UndoJournalLifecycle.AVAILABLE, -1L)
            evictExcessAvailableJournalsLocked(cap)
        }
    }

    private fun evictExcessAvailableJournalsLocked(cap: Int) {
        if (cap <= 0) {
            val it = undoJournals.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.state == UndoJournalLifecycle.AVAILABLE) {
                    it.remove()
                }
            }
            return
        }
        var availableCount = undoJournals.values.count { it.state == UndoJournalLifecycle.AVAILABLE }
        while (availableCount > cap) {
            val evictKey = undoJournals.entries
                .firstOrNull { it.value.state == UndoJournalLifecycle.AVAILABLE }
                ?.key ?: break
            undoJournals.remove(evictKey)
            availableCount--
        }
    }

    private fun resolveForwardTerminalState(job: ActiveJob, hasExpiredUnloadedQueue: Boolean = false): String = when {
        hasExpiredUnloadedQueue -> "COMPLETED_EXPIRED_UNLOADED"
        job.ledger.deferredUnloaded > 0 -> "PARTIAL_UNLOADED"
        job.ledger.writeFailed > 0 -> "PARTIAL_WRITE_FAILED"
        else -> "COMPLETED"
    }

    private fun onServerTick(event: TickEvent.ServerTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val server = event.server ?: return
        serverRef = server
        val nowTick = ++tickCounter

        if ((nowTick and 63L) == 0L && columnLeases.isNotEmpty()) {
            columnLeases.entries.removeIf { it.value.expireTick < nowTick }
        }
        if (!WorldOpsConfig.enabled) return
        val snapshot = synchronized(lock) { if (activeJobs.isEmpty()) return else ArrayList(activeJobs) }

        val t0 = System.nanoTime()
        val budgetNs = (WorldOpsConfig.tickBudgetMs * 1_000_000.0).toLong().coerceAtLeast(500_000L)
        val deadlineNs = t0 + budgetNs
        val maxCols = WorldOpsConfig.maxColsPerTick
        val maxBlockScans = max(64, max(WorldOpsConfig.structureBlocksPerTick, WorldOpsConfig.ringBlocksPerTick))
        var colsProcessed = 0
        var blockScansUsed = 0
        var madeTickProgress = false
        val completed = ArrayList<Pair<ActiveJob, String>>()

        for (job in snapshot) {
            if (madeTickProgress && (System.nanoTime() >= deadlineNs || colsProcessed >= maxCols || blockScansUsed >= maxBlockScans)) {
                break
            }
            if (job is SyntheticBudgetedJob) {
                continue
            }
            val level = LevelLookup.resolveServerLevel(server, job.dimensionKey)
            if (level == null) {
                completed.add(job to "DIMENSION_UNAVAILABLE")
                continue
            }

            when (job) {
                is FluidPurgeJob -> {
                    val beforeCols = colsProcessed
                    val result = stepFluidPurgeJob(level, job, deadlineNs, maxCols, colsProcessed)
                    colsProcessed = result.first
                    if (colsProcessed > beforeCols) {
                        madeTickProgress = true
                    }
                    job.ledger.deferredUnloaded = job.unloadedColumns.size
                    if (result.second) {
                        completed.add(job to resolveForwardTerminalState(job, hasExpiredUnloadedQueue = job.unloadedColumns.isNotEmpty()))
                    }
                }
                is BlockReplaceJob -> {
                    while (job.index < job.columns.size && colsProcessed < maxCols && blockScansUsed < maxBlockScans) {
                        if (madeTickProgress && System.nanoTime() >= deadlineNs) break
                        val col = job.columns[job.index]
                        val remainingBlockQuota = max(1, maxBlockScans - blockScansUsed)
                        val step = NativeWorldOpsKernels.replaceChunkColumnSlice(
                            level, col.chunkX, col.chunkZ, job.cx, job.cy, job.cz,
                            job.radius, job.innerRadius, job.halfHeight, job.minWorldY, job.maxWorldY,
                            job.shape, job.matchSourceBlocks, job.excludeSourceBlocks, job.skipAirSource,
                            job.targetPalette, job.seed, job.protection,
                            activeLeaseBlocks(job.dimensionKey, col.chunkX, col.chunkZ),
                            job.inColumnOffset, remainingBlockQuota, deadlineNs,
                            job.undoJournal, scratchPos
                        )
                        madeTickProgress = true
                        val consumedScans = max(1, step.scanned())
                        blockScansUsed += consumedScans
                        job.ledger.scanned += step.scanned()
                        job.ledger.modified += step.modified()
                        job.ledger.skippedNoMatch += step.skippedNoMatch()
                        job.ledger.skippedProtected += step.skippedProtectedOrOutOfBounds()
                        job.ledger.deferredUnloaded += step.deferredUnloaded()
                        job.ledger.writeFailed += step.writeFailed()
                        if (step.nextCursor() < 0) {
                            job.inColumnOffset = 0
                            job.index++
                            colsProcessed++
                        } else {
                            job.inColumnOffset = step.nextCursor()
                            break
                        }
                    }
                    if (job.index >= job.columns.size) {
                        completed.add(job to resolveForwardTerminalState(job))
                    }
                }
                is SurfaceContourJob -> {
                    var budget = WorldOpsConfig.ringBlocksPerTick
                    val totalPairs = job.packedCoords.size / 2
                    while (budget > 0 && job.cursorPair < totalPairs && colsProcessed < maxCols && blockScansUsed < maxBlockScans) {
                        if (madeTickProgress && System.nanoTime() >= deadlineNs) break
                        val idx = job.cursorPair * 2
                        val px = job.packedCoords[idx]
                        val pz = job.packedCoords[idx + 1]
                        job.cursorPair++
                        budget--
                        colsProcessed++
                        blockScansUsed += max(1, job.thickness)
                        madeTickProgress = true
                        job.ledger.scanned++
                        val st = NativeWorldOpsKernels.placeSurfaceContourColumn(
                            level, px, pz, job.refY, job.searchUp, job.searchDown,
                            job.thickness, job.surfaceOffset, job.targetPalette, job.seed,
                            job.protection, job.undoJournal, scratchPos
                        )
                        when (st) {
                            NativeWorldOpsKernels.STATUS_UNLOADED -> job.ledger.deferredUnloaded++
                            NativeWorldOpsKernels.STATUS_MODIFIED -> {
                                job.ledger.modified++
                                if (job.leaseTicks > 0 && job.placedBlocksForLease.isNotEmpty()) {
                                    registerColumnLease(job.dimensionKey, px shr 4, pz shr 4, job.placedBlocksForLease, job.leaseTicks)
                                }
                            }
                            else -> job.ledger.skippedNoMatch++
                        }
                    }
                    if (job.cursorPair >= totalPairs) {
                        completed.add(job to resolveForwardTerminalState(job))
                    }
                }
                is StructurePlaceJob -> {
                    val remainingQuota = max(1, min(WorldOpsConfig.structureBlocksPerTick, maxBlockScans - blockScansUsed))
                    val step = NativeWorldOpsKernels.applyStructureBatchDetailed(
                        level, job.batch, job.cursor, remainingQuota,
                        deadlineNs, job.loadBlockEntityNbt, job.protection, job.undoJournal, scratchPos
                    )
                    val delta = max(0, step.nextCursor() - job.cursor)
                    job.cursor = step.nextCursor()
                    job.ledger.scanned += step.scanned()
                    job.ledger.modified += step.modified()
                    job.ledger.skippedNoMatch += step.skippedNoMatch()
                    job.ledger.skippedProtected += step.skippedProtectedOrOutOfBounds()
                    job.ledger.deferredUnloaded += step.deferredUnloaded()
                    job.ledger.writeFailed += step.writeFailed()
                    if (delta > 0 || step.scanned() > 0) {
                        madeTickProgress = true
                    }
                    blockScansUsed += max(1, step.scanned())
                    colsProcessed += max(1, step.scanned() / 16)
                    if (job.cursor >= job.batch.count) {
                        completed.add(job to resolveForwardTerminalState(job))
                    }
                }
                is UndoRollbackJob -> {
                    val before = job.cursor
                    val remainingQuota = max(1, min(WorldOpsConfig.structureBlocksPerTick, maxBlockScans - blockScansUsed))
                    val stats = job.sourceJournal.rollbackBatchDetailed(
                        level, job.cursor, remainingQuota, deadlineNs, scratchPos, job.conflictPolicy
                    )
                    val scannedDelta = max(0, before - stats.nextCursor)
                    job.cursor = stats.nextCursor
                    job.restoredCount += stats.restored
                    job.alreadyMatchingCount += stats.alreadyMatching
                    job.deferredUnloadedCount += stats.deferredUnloaded
                    job.writeFailedCount += stats.writeFailed
                    job.postWriteConflicts += stats.postWriteConflicts
                    job.skippedConflictCount += stats.skippedConflicts
                    if (scannedDelta > 0) {
                        madeTickProgress = true
                    }
                    blockScansUsed += max(1, scannedDelta)
                    colsProcessed += max(1, scannedDelta / 16)
                    if (job.cursor <= 0) {
                        val term = when {
                            job.skippedConflictCount > 0 -> "PARTIAL_CONFLICT"
                            job.deferredUnloadedCount > 0 || job.writeFailedCount > 0 || job.sourceJournal.isTruncated -> "PARTIAL"
                            else -> "COMPLETED"
                        }
                        completed.add(job to term)
                    }
                }
                is SyntheticBudgetedJob -> {}
            }
        }

        if (completed.isNotEmpty()) {
            settleCompletedBatch(completed)
        }

        val dtMs = (System.nanoTime() - t0) / 1_000_000.0
        lastTickMs = dtMs
        if (dtMs > maxTickMs) maxTickMs = dtMs
    }

    private fun stepFluidPurgeJob(
        level: ServerLevel,
        job: FluidPurgeJob,
        deadlineNs: Long,
        maxCols: Int,
        startProcessed: Int
    ): Pair<Int, Boolean> {
        var processed = startProcessed
        while (job.index < job.columns.size && processed < maxCols) {
            if (processed > 0 && System.nanoTime() >= deadlineNs) {
                return processed to false
            }
            val col = job.columns[job.index++]
            processed++
            val mergedExcluded = mergeExcludedWithLease(job.dimensionKey, col.chunkX, col.chunkZ, job.excludedBlocks)
            val st = NativeWorldOpsKernels.purgeChunkColumnFluids(
                level, col.chunkX, col.chunkZ, job.cx, job.cy, job.cz,
                job.radius, job.rimShellRSq, job.minWorldY, job.maxWorldY,
                job.shape, job.cylFloorY, mergedExcluded, job.undoJournal, scratchPos
            )
            if (st == NativeWorldOpsKernels.STATUS_UNLOADED) {
                val packed = ChunkPos.asLong(col.chunkX, col.chunkZ)
                if (job.unloadedKeys.add(packed)) {
                    job.unloadedColumns.add(col)
                }
            } else if (st == NativeWorldOpsKernels.STATUS_MODIFIED || col.isRim) {
                job.hotColumns.add(col)
            }
        }

        if (job.unloadedColumns.isNotEmpty() && tickCounter <= job.expireTick && (tickCounter % 10L) == 0L) {
            val remaining = ArrayList<WorldOpsGeometry.ChunkColumnCandidate>()
            val nextKeys = HashSet<Long>()
            for (uCol in job.unloadedColumns) {
                val packed = ChunkPos.asLong(uCol.chunkX, uCol.chunkZ)
                if (processed > 0 && (System.nanoTime() >= deadlineNs || processed >= maxCols)) {
                    if (nextKeys.add(packed)) remaining.add(uCol)
                    continue
                }
                if (!LevelLookup.isChunkLoadedNow(level, uCol.chunkX, uCol.chunkZ)) {
                    if (nextKeys.add(packed)) remaining.add(uCol)
                    continue
                }
                processed++
                val mergedExcluded = mergeExcludedWithLease(job.dimensionKey, uCol.chunkX, uCol.chunkZ, job.excludedBlocks)
                val uSt = NativeWorldOpsKernels.purgeChunkColumnFluids(
                    level, uCol.chunkX, uCol.chunkZ, job.cx, job.cy, job.cz,
                    job.radius, job.rimShellRSq, job.minWorldY, job.maxWorldY,
                    job.shape, job.cylFloorY, mergedExcluded, job.undoJournal, scratchPos
                )
                if (uSt == NativeWorldOpsKernels.STATUS_MODIFIED) {
                    job.hotColumns.add(uCol)
                    job.loopsLeft = max(job.loopsLeft, 1)
                }
            }
            job.unloadedColumns.clear()
            job.unloadedColumns.addAll(remaining)
            job.unloadedKeys.clear()
            job.unloadedKeys.addAll(nextKeys)
        }

        if (job.index < job.columns.size) {
            return processed to false
        }

        if (job.loopsLeft > 0 && (job.hotColumns.isNotEmpty() || job.rimColumns.isNotEmpty())) {
            if (job.sweepCooldown > 0 && tickCounter < job.nextSweepTick) {
                return processed to false
            }
            job.loopsLeft--
            job.columns = if (job.hotColumns.isNotEmpty()) ArrayList(job.hotColumns) else ArrayList(job.rimColumns)
            job.hotColumns.clear()
            job.index = 0
            job.nextSweepTick = tickCounter + max(1, job.sweepCooldown)
            return processed to false
        }

        if (job.unloadedColumns.isNotEmpty() && tickCounter <= job.expireTick) {
            return processed to false
        }
        return processed to true
    }

    private fun computeSkippedUnloaded(job: ActiveJob): Int = when (job) {
        is FluidPurgeJob -> job.unloadedColumns.size
        is UndoRollbackJob -> job.deferredUnloadedCount
        is SyntheticBudgetedJob -> job.deferredCount
        else -> job.ledger.deferredUnloaded
    }

    private fun settleCompletedBatch(completed: List<Pair<ActiveJob, String>>) {
        val newlySettled = ArrayList<Pair<ActiveJob, String>>(completed.size)
        synchronized(lock) {
            for (pair in completed) {
                val done = pair.first
                val removed = activeJobs.remove(done)
                if (removed && !done.terminalSettled) {
                    done.terminalSettled = true
                    newlySettled.add(pair)
                }
            }
        }
        for ((done, termState) in newlySettled) {
            settleJobTermination(done, termState, computeSkippedUnloaded(done), countAsCompleted = true)
        }
    }

    private fun settleJobTermination(
        job: ActiveJob,
        terminalState: String,
        skippedUnloaded: Int,
        countAsCompleted: Boolean
    ) {
        // P1-01: 先归档非空写前撤销日志（未写入方块的任务 size == 0 不产生空记录），再发出终态事件
        job.undoJournal?.let { journal ->
            if (journal.size() > 0) {
                storeUndoJournal(journal)
            }
        }
        val extraSummary: TerminalSignalExtra = if (job is UndoRollbackJob) {
            val remainingPending = synchronized(lock) {
                val rem = job.sourceJournal.compactPendingEntries()
                val managed = undoJournals[job.targetJournalJobId]
                if (rem <= 0) {
                    if (managed != null && (managed.activeRollbackJobId == job.jobId || managed.journal === job.sourceJournal)) {
                        undoJournals.remove(job.targetJournalJobId)
                    }
                } else if (managed != null && managed.activeRollbackJobId == job.jobId) {
                    managed.state = UndoJournalLifecycle.AVAILABLE
                    managed.activeRollbackJobId = -1L
                    // 刷新刚刚中断或部分保留（如等待管理员确认 force 回滚）的热日志顺序，避免释放瞬间被当作最老空闲项立即驱逐
                    undoJournals.remove(job.targetJournalJobId)
                    undoJournals[job.targetJournalJobId] = managed
                }
                evictExcessAvailableJournalsLocked(WorldOpsConfig.maxUndoJournals)
                rem
            }
            TerminalSignalExtra.RollbackSummary(
                targetJournalJobId = job.targetJournalJobId,
                restoredBlocks = job.restoredCount,
                alreadyMatchingBlocks = job.alreadyMatchingCount,
                deferredUnloadedBlocks = job.deferredUnloadedCount,
                writeFailedBlocks = job.writeFailedCount,
                postWriteConflicts = job.postWriteConflicts,
                skippedConflicts = job.skippedConflictCount,
                conflictPolicy = job.conflictPolicy.name,
                remainingPendingBlocks = remainingPending,
                journalTruncated = job.sourceJournal.isTruncated
            )
        } else if (job.undoJournal != null) {
            TerminalSignalExtra.RecordedJournal(
                recordedUndoBlocks = job.undoJournal.size(),
                journalTruncated = job.undoJournal.isTruncated
            )
        } else {
            TerminalSignalExtra.None
        }
        if (countAsCompleted) {
            totalCompletedJobs++
        }
        emitJobDoneSignal(
            job.jobId,
            job.kind,
            job.owner,
            job.dimensionKey,
            job.tag,
            job.doneUnits(),
            skippedUnloaded,
            terminalState,
            extraSummary
        )
    }

    private sealed interface TerminalSignalExtra {
        data object None : TerminalSignalExtra
        data class RecordedJournal(
            val recordedUndoBlocks: Int,
            val journalTruncated: Boolean
        ) : TerminalSignalExtra
        data class RollbackSummary(
            val targetJournalJobId: Long,
            val restoredBlocks: Int,
            val alreadyMatchingBlocks: Int,
            val deferredUnloadedBlocks: Int,
            val writeFailedBlocks: Int,
            val postWriteConflicts: Int,
            val skippedConflicts: Int,
            val conflictPolicy: String,
            val remainingPendingBlocks: Int,
            val journalTruncated: Boolean
        ) : TerminalSignalExtra
    }

    private fun emitJobDoneSignal(
        jobId: Long,
        kind: String,
        owner: String,
        dim: String,
        tag: String,
        processedUnits: Int,
        skippedUnloaded: Int,
        terminalState: String = "COMPLETED",
        extra: TerminalSignalExtra = TerminalSignalExtra.None
    ) {
        val bus = ControlBusHolder.currentOrNull() ?: return
        val payload = linkedMapOf<String, Any?>(
            "jobId" to jobId,
            "kind" to kind,
            "owner" to owner,
            "dim" to dim,
            "tag" to tag,
            "processedUnits" to processedUnits,
            "skippedUnloaded" to skippedUnloaded,
            "terminalState" to terminalState
        )
        when (extra) {
            TerminalSignalExtra.None -> {}
            is TerminalSignalExtra.RecordedJournal -> {
                payload["recordedUndoBlocks"] = extra.recordedUndoBlocks
                payload["journalTruncated"] = extra.journalTruncated
            }
            is TerminalSignalExtra.RollbackSummary -> {
                payload["targetJournalJobId"] = extra.targetJournalJobId
                payload["restoredBlocks"] = extra.restoredBlocks
                payload["alreadyMatchingBlocks"] = extra.alreadyMatchingBlocks
                payload["deferredUnloadedBlocks"] = extra.deferredUnloadedBlocks
                payload["writeFailedBlocks"] = extra.writeFailedBlocks
                payload["postWriteConflicts"] = extra.postWriteConflicts
                payload["skippedConflicts"] = extra.skippedConflicts
                payload["conflictPolicy"] = extra.conflictPolicy
                payload["remainingPendingBlocks"] = extra.remainingPendingBlocks
                payload["journalTruncated"] = extra.journalTruncated
            }
        }
        runCatching { bus.coordinationBroker.publish("epiphy_worldops", COORD_CHANNEL_JOB_DONE, payload) }
    }

    private fun registerDebugProvider() {
        EpiphyRuntime.ensureInitialized()
        EpiphyRuntime.debugHub.register(object : EpiphyDebugProvider {
            override val id: String = "worldops"
            override val label: String
                get() = BusMessages.systemText("epiphy_worldops.debug.label")
            override val order: Int = 21

            override fun summary(): String {
                val s = collectStats()
                return "jobs=${s["activeJobs"]}/${s["maxActiveJobs"]} | undo=${s["undoJournals"]} | leases=${s["activeLeases"]} | lastTick=${"%.2f".format(lastTickMs)}ms"
            }

            override fun detailLines(): List<String> = collectStats().entries.map { "${it.key}: ${it.value}" }

            override fun metrics(): Map<String, Any?> = collectStats()

            override fun runHealthChecks(): List<HealthCheckItem> {
                val active = synchronized(lock) { activeJobs.size }
                val cap = WorldOpsConfig.maxActiveJobs
                return listOf(
                    HealthCheckItem(
                        providerId = id,
                        checkName = BusMessages.systemText("epiphy_worldops.debug.check.jobs_bounded"),
                        ok = active < cap,
                        detail = "activeJobs=$active/$cap"
                    )
                )
            }
        })
    }
}
