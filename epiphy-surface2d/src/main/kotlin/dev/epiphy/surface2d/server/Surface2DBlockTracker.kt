// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.server

import dev.epiphy.core.world.NativeSectionScanner
import dev.epiphy.surface2d.common.Surface2DEnvelopeParser
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.level.BlockEvent
import net.minecraftforge.event.level.ChunkEvent
import net.minecraftforge.event.server.ServerStoppedEvent
import net.minecraftforge.eventbus.api.IEventBus
import net.minecraftforge.registries.ForgeRegistries
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ThreadLocalRandom
import kotlin.math.roundToInt

/**
 * 原生 `surface2d.block` 静态绑定与区块段渐进扫描调度器（接替已退役旧脚本中的方块绑定平面广播逻辑）。
 *
 * 工作机制：
 * 1. 通过 [bindBlock] 注册目标方块 ID 与纯数据发射参数（半径、周期 tick、同组球簇合并策略 `merge | overlap`、固定文本或纯数据文本池 `textPool`）；
 * 2. 在区块加载（`ChunkEvent.Load`）时将区块压入有界待扫队列，每服务端 tick 限额扫描最多 [MAX_CHUNK_SCANS_PER_TICK] 个区块，调用核心 [NativeSectionScanner] 提取匹配坐标；
 * 3. 监听方块放置与破坏事件实时更新坐标集合，并在周期发射前复核世界内该坐标真实 `BlockState` 是否仍匹配目标方块（被爆炸、活塞或指令移除时自动摘除）。
 *
 * 已知边界：
 * - 待扫区块队列容量上界为 [MAX_PENDING_CHUNK_QUEUE]，极端高速飞图超出队列容量的远端区块将在下次重新加载或靠近放置时纳入；
 * - 若机器模组在不触发 `BlockEvent.EntityPlaceEvent` 的情况下静默凭空生成目标方块，需等待该区块下一次重加载扫描感知（破坏与替换则在下次发射复核时即时感知）。
 */
object Surface2DBlockTracker {
    private const val MAX_PENDING_CHUNK_QUEUE: Int = 2048
    private const val MAX_CHUNK_SCANS_PER_TICK: Int = 8

    data class BlockSurfaceBinding(
        val programId: String,
        val owner: String,
        val blockId: String,
        val targetBlock: Block?,
        val namespace: String,
        val group: String,
        val radius: Double,
        val intervalTicks: Int,
        val mergeClusters: Boolean,
        val clearOnBreak: Boolean,
        val textPool: List<String>,
        val baseEnvelopeParams: Map<String, Any?>
    )

    private data class PendingChunkRef(
        val dimensionKey: String,
        val chunkX: Int,
        val chunkZ: Int
    )

    private data class ChunkBucketKey(
        val dimensionKey: String,
        val chunkLong: Long
    )

    private data class TrackedPosKey(
        val dimensionKey: String,
        val posLong: Long,
        val blockId: String
    )

    private val bindingsByBlockId = ConcurrentHashMap<String, BlockSurfaceBinding>()
    private val boundBlocksByProgram = ConcurrentHashMap<String, MutableSet<String>>()
    private val trackedPositions = ConcurrentHashMap.newKeySet<TrackedPosKey>()
    private val trackedByChunk = ConcurrentHashMap<ChunkBucketKey, MutableSet<TrackedPosKey>>()
    private val pendingChunks = ConcurrentLinkedDeque<PendingChunkRef>()
    private val pendingChunkDedup = ConcurrentHashMap.newKeySet<PendingChunkRef>()

    private var serverTickCounter: Long = 0L

    fun registerEvents(forgeBus: IEventBus) {
        forgeBus.addListener(::onChunkLoad)
        forgeBus.addListener(::onChunkUnload)
        forgeBus.addListener(::onBlockPlaced)
        forgeBus.addListener(::onBlockBroken)
        forgeBus.addListener(::onServerTick)
        forgeBus.addListener(::onServerStopped)
    }

    private fun addTrackedPosition(tk: TrackedPosKey) {
        if (trackedPositions.add(tk)) {
            val cLong = ChunkPos.asLong(BlockPos.getX(tk.posLong) shr 4, BlockPos.getZ(tk.posLong) shr 4)
            trackedByChunk.computeIfAbsent(ChunkBucketKey(tk.dimensionKey, cLong)) { ConcurrentHashMap.newKeySet() }.add(tk)
        }
    }

    private fun removeTrackedPosition(tk: TrackedPosKey): Boolean {
        val removed = trackedPositions.remove(tk)
        if (removed) {
            val cLong = ChunkPos.asLong(BlockPos.getX(tk.posLong) shr 4, BlockPos.getZ(tk.posLong) shr 4)
            val bKey = ChunkBucketKey(tk.dimensionKey, cLong)
            trackedByChunk[bKey]?.let { set ->
                set.remove(tk)
                if (set.isEmpty()) trackedByChunk.remove(bKey, set)
            }
        }
        return removed
    }

    private fun removeTrackedByBlockId(blockId: String) {
        val iter = trackedPositions.iterator()
        while (iter.hasNext()) {
            val tk = iter.next()
            if (tk.blockId == blockId) {
                removeTrackedPosition(tk)
            }
        }
    }

    fun bindBlock(
        programId: String,
        owner: String,
        rawBlockId: String,
        namespace: String,
        defaultGroup: String,
        params: Map<String, Any?>
    ): Boolean {
        val rl = ResourceLocation.tryParse(rawBlockId.trim()) ?: return false
        val normBlockId = rl.toString()

        val radius = numDouble(params["radius"], 24.0).coerceIn(1.0, 192.0)
        val intervalTicks = parseIntervalTicks(params["interval"] ?: params["intervalTicks"], 100).coerceIn(5, 24_000)
        val conflictMode = params["conflictMode"]?.toString()?.trim()?.lowercase(Locale.ROOT) ?: "merge"
        val mergeClusters = conflictMode != "overlap"
        val clearOnBreak = (params["clearOnBreak"] as? Boolean) ?: true
        val group = params["group"]?.toString()?.trim()?.ifEmpty { defaultGroup } ?: defaultGroup
        val effNamespace = params["namespace"]?.toString()?.trim()?.ifEmpty { namespace } ?: namespace

        val textPool = (params["textPool"] as? Iterable<*>)
            ?.mapNotNull { it?.toString()?.takeIf { s -> s.isNotEmpty() } }
            ?.take(128)
            ?: emptyList()

        val cleanParams = LinkedHashMap<String, Any?>()
        for ((k, v) in params) {
            if (k !in setOf("radius", "interval", "intervalTicks", "conflictMode", "clearOnBreak", "textPool")) {
                cleanParams[k] = v
            }
        }
        cleanParams.putIfAbsent("namespace", effNamespace)
        cleanParams.putIfAbsent("group", group)

        val resolvedBlock = runCatching { ForgeRegistries.BLOCKS.getValue(rl) }.getOrNull()
        val binding = BlockSurfaceBinding(
            programId = programId,
            owner = owner,
            blockId = normBlockId,
            targetBlock = resolvedBlock,
            namespace = effNamespace,
            group = group,
            radius = radius,
            intervalTicks = intervalTicks,
            mergeClusters = mergeClusters,
            clearOnBreak = clearOnBreak,
            textPool = textPool,
            baseEnvelopeParams = cleanParams
        )
        bindingsByBlockId[normBlockId] = binding
        boundBlocksByProgram.computeIfAbsent(programId) { ConcurrentHashMap.newKeySet() }.add(normBlockId)
        return true
    }

    fun unbindBlock(rawBlockId: String): Boolean {
        val norm = ResourceLocation.tryParse(rawBlockId.trim())?.toString() ?: rawBlockId.trim()
        val removed = bindingsByBlockId.remove(norm) != null
        if (removed) {
            removeTrackedByBlockId(norm)
        }
        return removed
    }

    fun revokeProgram(programId: String): Int {
        val blocks = boundBlocksByProgram.remove(programId) ?: return 0
        var count = 0
        for (bid in blocks) {
            if (bindingsByBlockId[bid]?.programId == programId) {
                bindingsByBlockId.remove(bid)
                removeTrackedByBlockId(bid)
                count++
            }
        }
        return count
    }

    fun boundBlockIds(): Set<String> = bindingsByBlockId.keys.toSortedSet()

    fun trackedInstanceCount(): Int = trackedPositions.size

    fun clearRuntimeWorldState() {
        trackedPositions.clear()
        trackedByChunk.clear()
        pendingChunks.clear()
        pendingChunkDedup.clear()
        serverTickCounter = 0L
    }

    private fun onChunkLoad(event: ChunkEvent.Load) {
        if (bindingsByBlockId.isEmpty()) return
        val level = event.level as? ServerLevel ?: return
        val chunk = event.chunk as? LevelChunk ?: return
        if (pendingChunks.size >= MAX_PENDING_CHUNK_QUEUE) return
        val ref = PendingChunkRef(level.dimension().location().toString(), chunk.pos.x, chunk.pos.z)
        if (pendingChunkDedup.add(ref)) {
            pendingChunks.addLast(ref)
        }
    }

    private fun onChunkUnload(event: ChunkEvent.Unload) {
        val level = event.level as? ServerLevel ?: return
        val chunk = event.chunk as? LevelChunk ?: return
        val dimKey = level.dimension().location().toString()
        val bKey = ChunkBucketKey(dimKey, chunk.pos.toLong())
        val removedSet = trackedByChunk.remove(bKey) ?: return
        for (tk in removedSet) {
            trackedPositions.remove(tk)
        }
    }

    private fun onBlockPlaced(event: BlockEvent.EntityPlaceEvent) {
        if (bindingsByBlockId.isEmpty()) return
        val level = event.level as? ServerLevel ?: return
        val blockId = ForgeRegistries.BLOCKS.getKey(event.placedBlock.block)?.toString() ?: return
        if (!bindingsByBlockId.containsKey(blockId)) return
        addTrackedPosition(
            TrackedPosKey(
                dimensionKey = level.dimension().location().toString(),
                posLong = event.pos.asLong(),
                blockId = blockId
            )
        )
    }

    private fun onBlockBroken(event: BlockEvent.BreakEvent) {
        if (bindingsByBlockId.isEmpty()) return
        val level = event.level as? ServerLevel ?: return
        val blockId = ForgeRegistries.BLOCKS.getKey(event.state.block)?.toString() ?: return
        val binding = bindingsByBlockId[blockId] ?: return
        val dimKey = level.dimension().location().toString()
        val removed = removeTrackedPosition(TrackedPosKey(dimKey, event.pos.asLong(), blockId))
        if (removed && binding.clearOnBreak) {
            Surface2DServerDispatcher.deactivateNear(
                level = level,
                x = event.pos.x + 0.5,
                y = event.pos.y + 0.5,
                z = event.pos.z + 0.5,
                radius = binding.radius + 8.0,
                namespace = binding.namespace,
                group = binding.group
            )
        }
    }

    private fun onServerTick(event: TickEvent.ServerTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val server = event.server ?: return
        serverTickCounter++

        if (bindingsByBlockId.isEmpty()) {
            pendingChunks.clear()
            pendingChunkDedup.clear()
            return
        }

        drainPendingChunkScans(server)
        emitScheduledBlockSurfaces(server)
    }

    private fun drainPendingChunkScans(server: MinecraftServer) {
        if (pendingChunks.isEmpty()) return
        val activeIds = bindingsByBlockId.keys.toSet()
        if (activeIds.isEmpty()) return

        val levelsByDim = server.allLevels.associateBy { it.dimension().location().toString() }
        var scanned = 0
        while (scanned < MAX_CHUNK_SCANS_PER_TICK) {
            val ref = pendingChunks.pollFirst() ?: break
            pendingChunkDedup.remove(ref)
            val level = levelsByDim[ref.dimensionKey] ?: continue
            if (!level.hasChunk(ref.chunkX, ref.chunkZ)) continue
            val chunk = level.getChunk(ref.chunkX, ref.chunkZ)
            val sections = chunk.sections
            val minSectionY = chunk.minSection
            for (i in sections.indices) {
                val sec = sections[i] ?: continue
                val hits = NativeSectionScanner.scanSection(sec, ref.chunkX, minSectionY + i, ref.chunkZ, activeIds)
                for (h in hits) {
                    addTrackedPosition(
                        TrackedPosKey(
                            dimensionKey = ref.dimensionKey,
                            posLong = BlockPos.asLong(h.x(), h.y(), h.z()),
                            blockId = h.blockId()
                        )
                    )
                }
            }
            scanned++
        }
    }

    private fun emitScheduledBlockSurfaces(server: MinecraftServer) {
        if (trackedPositions.isEmpty()) return
        val dueBindings = bindingsByBlockId.values.filter { serverTickCounter % it.intervalTicks.toLong() == 0L }
        if (dueBindings.isEmpty()) return
        val dueByBlockId = dueBindings.associateBy { it.blockId }
        val levelsByDim = server.allLevels.associateBy { it.dimension().location().toString() }

        val staleKeys = ArrayList<TrackedPosKey>()
        val validEmittersByBinding = HashMap<String, MutableList<Pair<ServerLevel, BlockPos>>>()

        for (tk in trackedPositions) {
            val binding = dueByBlockId[tk.blockId] ?: continue
            val level = levelsByDim[tk.dimensionKey] ?: continue
            val pos = BlockPos.of(tk.posLong)
            if (!level.isLoaded(pos)) continue
            val stateBlock = level.getBlockState(pos).block
            val matches = if (binding.targetBlock != null) {
                stateBlock === binding.targetBlock
            } else {
                ForgeRegistries.BLOCKS.getKey(stateBlock)?.toString() == tk.blockId
            }
            if (!matches) {
                staleKeys.add(tk)
                continue
            }
            validEmittersByBinding.computeIfAbsent(binding.blockId) { ArrayList() }.add(level to pos)
        }

        for (stale in staleKeys) {
            removeTrackedPosition(stale)
        }

        val onlineNames = server.playerList.players.mapNotNull { it.gameProfile.name?.takeIf { n -> n.isNotBlank() } }

        for ((blockId, emitters) in validEmittersByBinding) {
            val binding = dueByBlockId[blockId] ?: continue
            if (binding.mergeClusters) {
                // 按维度对球形影响域取并集，避免相邻多块同种方块向同一玩家刷出重复弹幕
                val byLevel = emitters.groupBy({ it.first }, { it.second })
                for ((level, positions) in byLevel) {
                    val recipients = level.players().filter { pl ->
                        !pl.isRemoved && positions.any { bp ->
                            val dx = pl.x - (bp.x + 0.5)
                            val dy = pl.y - (bp.y + 0.5)
                            val dz = pl.z - (bp.z + 0.5)
                            dx * dx + dy * dy + dz * dz <= binding.radius * binding.radius
                        }
                    }
                    if (recipients.isNotEmpty()) {
                        val env = buildEmissionEnvelope(binding, onlineNames)
                        Surface2DServerDispatcher.sendToPlayers(recipients, env)
                    }
                }
            } else {
                for ((level, bp) in emitters) {
                    val env = buildEmissionEnvelope(binding, onlineNames)
                    Surface2DServerDispatcher.sendNear(
                        level = level,
                        x = bp.x + 0.5,
                        y = bp.y + 0.5,
                        z = bp.z + 0.5,
                        radius = binding.radius,
                        envelope = env
                    )
                }
            }
        }
    }

    private fun buildEmissionEnvelope(binding: BlockSurfaceBinding, onlinePlayerNames: List<String>): dev.epiphy.surface2d.common.Surface2DFrameEnvelope {
        val map = LinkedHashMap<String, Any?>(binding.baseEnvelopeParams)
        if (binding.textPool.isNotEmpty()) {
            var chosen = binding.textPool[ThreadLocalRandom.current().nextInt(binding.textPool.size)]
            if (chosen.contains("{random_player}")) {
                val pName = if (onlinePlayerNames.isNotEmpty()) {
                    onlinePlayerNames[ThreadLocalRandom.current().nextInt(onlinePlayerNames.size)]
                } else {
                    "Someone"
                }
                chosen = chosen.replace("{random_player}", pName)
            }
            map["title"] = chosen
        }
        return Surface2DEnvelopeParser.parsePureEnvelope(map)
    }

    private fun onServerStopped(event: ServerStoppedEvent) {
        clearRuntimeWorldState()
    }

    private fun parseIntervalTicks(raw: Any?, fallback: Int): Int {
        if (raw == null) return fallback
        if (raw is dev.epiphy.api.v7.V7TypedValue.Duration) {
            return (raw.millis / 50.0).roundToInt()
        }
        if (raw is Number) {
            val d = raw.toDouble()
            return if (d.isFinite()) d.roundToInt() else fallback
        }
        val s = raw.toString().trim().lowercase(Locale.ROOT)
        return when {
            s.endsWith("ms") -> ((s.removeSuffix("ms").trim().toDoubleOrNull() ?: (fallback * 50.0)) / 50.0).roundToInt()
            s.endsWith("tick") || s.endsWith("ticks") -> s.removeSuffix("ticks").removeSuffix("tick").trim().toDoubleOrNull()?.roundToInt() ?: fallback
            s.endsWith("s") -> ((s.removeSuffix("s").trim().toDoubleOrNull() ?: (fallback / 20.0)) * 20.0).roundToInt()
            else -> s.toDoubleOrNull()?.roundToInt() ?: fallback
        }
    }

    private fun numDouble(raw: Any?, fallback: Double): Double {
        if (raw is dev.epiphy.api.v7.V7TypedValue.WorldLength) return raw.blocks
        if (raw is Number) {
            val d = raw.toDouble()
            return if (d.isFinite()) d else fallback
        }
        if (raw is String) {
            val s = raw.trim().lowercase(Locale.ROOT).removeSuffix("blocks").removeSuffix("block").removeSuffix("m").trim()
            s.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return it }
        }
        return fallback
    }
}
