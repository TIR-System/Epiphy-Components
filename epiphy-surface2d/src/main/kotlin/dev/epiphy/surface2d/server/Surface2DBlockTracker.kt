// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.server

import dev.epiphy.api.math.SphereClusterMerger
import dev.epiphy.api.v7.PureDataGuard
import dev.epiphy.api.v7.V7UnitContext
import dev.epiphy.core.world.LevelLookup
import dev.epiphy.core.world.NativeBlockTrackerService
import dev.epiphy.surface2d.common.Surface2DEnvelopeParser
import dev.epiphy.surface2d.common.Surface2DFrameEnvelope
import net.minecraft.core.BlockPos
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.server.ServerStoppedEvent
import net.minecraftforge.eventbus.api.IEventBus
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * 原生 `surface2d.block` 静态绑定调度器（[NativeBlockTrackerService] 的薄业务订阅者）。
 *
 * 工作机制：
 * 1. 本模块不再自行维护私有的区块扫描队列或重复坐标池，而是统一订阅 `epiphy-core` 的全服唯一 [NativeBlockTrackerService]；
 * 2. 通过 [bindBlock] 注册目标方块 ID 与纯数据发射参数（半径、周期 tick、5 态冲突仲裁策略 `merge | overlap | nearest | latest | stagger`、固定文本或纯数据文本池 `textPool`）；
 * 3. 方块移除时由核心追踪服务回调触发 `clearOnBreak` 淡出；周期 tick 时直接查询共享坐标池并复用 `:epiphy-api` 的 [SphereClusterMerger] 或冲突仲裁规则合并发送。
 *
 * 已知边界：
 * - 方块发现与实时变更检测边界完全继承自 `epiphy-core` 的 [NativeBlockTrackerService]；
 * - 若同一 `blockId` 同时被 `surface2d` 与 `audio` 绑定，底层的区块段扫描与坐标存储全服只执行一份。
 */
object Surface2DBlockTracker {
    private const val SUBSCRIBER_ID: String = "epiphy_surface2d"
    private val TICK_UNIT_CTX = V7UnitContext(durationUnit = V7UnitContext.DurationUnit.TICK)
    private val BINDING_META_KEYS = setOf("radius", "interval", "intervalTicks", "conflictMode", "clearOnBreak", "textPool")

    enum class BlockConflictMode(val wireName: String) {
        MERGE("merge"),
        OVERLAP("overlap"),
        NEAREST("nearest"),
        LATEST("latest"),
        STAGGER("stagger");

        companion object {
            fun fromWire(raw: String?): BlockConflictMode = when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "overlap" -> OVERLAP
                "nearest" -> NEAREST
                "latest" -> LATEST
                "stagger" -> STAGGER
                else -> MERGE
            }
        }
    }

    data class BlockPosKey(
        val dimensionKey: String,
        val posLong: Long
    )

    data class EmitterCandidate(
        val x: Double,
        val y: Double,
        val z: Double,
        val orderSeq: Long,
        val key: BlockPosKey
    )

    data class PlayerSpatialPoint(
        val id: String,
        val x: Double,
        val y: Double,
        val z: Double
    )

    data class ResolvedBlockEmission(
        val emitX: Double,
        val emitY: Double,
        val emitZ: Double,
        val recipientIds: List<String>
    )

    data class BlockSurfaceBinding(
        val programId: String,
        val owner: String,
        val blockId: String,
        val namespace: String,
        val group: String,
        val radius: Double,
        val intervalTicks: Int,
        val conflictMode: BlockConflictMode,
        val clearOnBreak: Boolean,
        val textPool: List<String>,
        val baseEnvelopeParams: Map<String, Any?>,
        val prebuiltStaticEnvelope: Surface2DFrameEnvelope?
    ) {
        val mergeClusters: Boolean
            get() = conflictMode == BlockConflictMode.MERGE
    }

    private val bindingsByBlockId = ConcurrentHashMap<String, BlockSurfaceBinding>()
    private val boundBlocksByProgram = ConcurrentHashMap<String, MutableSet<String>>()
    private val activationSeqByPos = ConcurrentHashMap<BlockPosKey, Long>()
    private val activationSeqCounter = AtomicLong(0L)
    private var serverTickCounter: Long = 0L

    @Volatile
    private var subscribedToCore: Boolean = false

    fun registerEvents(forgeBus: IEventBus) {
        ensureSubscribedToCore()
        forgeBus.addListener(::onServerTick)
        forgeBus.addListener(::onServerStopped)
    }

    private fun ensureSubscribedToCore() {
        if (subscribedToCore) return
        subscribedToCore = true
        NativeBlockTrackerService.subscribe(
            SUBSCRIBER_ID,
            object : NativeBlockTrackerService.SubscriberCallbacks {
                override fun onBlockFound(level: ServerLevel?, pos: NativeBlockTrackerService.TrackedBlockPos) {
                    activationSeqByPos[BlockPosKey(pos.dimensionKey, pos.posLong)] =
                        activationSeqCounter.incrementAndGet()
                }

                override fun onBlockRemoved(level: ServerLevel?, pos: NativeBlockTrackerService.TrackedBlockPos) {
                    activationSeqByPos.remove(BlockPosKey(pos.dimensionKey, pos.posLong))
                    val binding = bindingsByBlockId[pos.blockId] ?: return
                    if (level != null && binding.clearOnBreak) {
                        val dimKey = level.dimension().location().toString()
                        val remainingNearby = NativeBlockTrackerService.snapshotPositionsByDimension(pos.blockId, dimKey).any { other ->
                            val dx = (other.x - pos.x).toDouble()
                            val dy = (other.y - pos.y).toDouble()
                            val dz = (other.z - pos.z).toDouble()
                            dx * dx + dy * dy + dz * dz <= binding.radius * binding.radius
                        }
                        if (!remainingNearby) {
                            Surface2DServerDispatcher.deactivateNear(
                                level = level,
                                x = pos.x + 0.5,
                                y = pos.y + 0.5,
                                z = pos.z + 0.5,
                                radius = binding.radius + 8.0,
                                namespace = binding.namespace,
                                group = binding.group
                            )
                        }
                    }
                }
            }
        )
    }

    fun bindBlock(
        programId: String,
        owner: String,
        rawBlockId: String,
        namespace: String,
        defaultGroup: String,
        params: Map<String, Any?>
    ): Boolean {
        ensureSubscribedToCore()
        val rl = LevelLookup.parseResourceLocationCached(rawBlockId) ?: return false
        val normBlockId = rl.toString()

        val radius = PureDataGuard.readWorldBlocks(params["radius"], 24f).toDouble().coerceIn(1.0, 192.0)
        val intervalMs = PureDataGuard.readDurationMillis(params["interval"] ?: params["intervalTicks"], TICK_UNIT_CTX, 5000.0)
        val intervalTicks = (intervalMs / 50.0).roundToInt().coerceIn(5, 24_000)
        val conflictMode = BlockConflictMode.fromWire(params["conflictMode"]?.toString())
        val clearOnBreak = (params["clearOnBreak"] as? Boolean) ?: true
        val group = params["group"]?.toString()?.trim()?.ifEmpty { defaultGroup } ?: defaultGroup
        val effNamespace = params["namespace"]?.toString()?.trim()?.ifEmpty { namespace } ?: namespace

        val textPool = (params["textPool"] as? Iterable<*>)
            ?.mapNotNull { it?.toString()?.takeIf { s -> s.isNotEmpty() } }
            ?.take(128)
            ?: emptyList()

        val cleanParams = LinkedHashMap<String, Any?>()
        for ((k, v) in params) {
            if (k !in BINDING_META_KEYS) {
                cleanParams[k] = v
            }
        }
        cleanParams.putIfAbsent("namespace", effNamespace)
        cleanParams.putIfAbsent("group", group)

        val prebuiltStatic = if (textPool.isEmpty()) {
            Surface2DEnvelopeParser.parsePureEnvelope(cleanParams)
        } else {
            null
        }

        val binding = BlockSurfaceBinding(
            programId = programId,
            owner = owner,
            blockId = normBlockId,
            namespace = effNamespace,
            group = group,
            radius = radius,
            intervalTicks = intervalTicks,
            conflictMode = conflictMode,
            clearOnBreak = clearOnBreak,
            textPool = textPool,
            baseEnvelopeParams = cleanParams,
            prebuiltStaticEnvelope = prebuiltStatic
        )
        bindingsByBlockId[normBlockId] = binding
        boundBlocksByProgram.computeIfAbsent(programId) { ConcurrentHashMap.newKeySet() }.add(normBlockId)
        NativeBlockTrackerService.bindBlock(SUBSCRIBER_ID, normBlockId)
        return true
    }

    fun unbindBlock(rawBlockId: String): Boolean {
        val norm = LevelLookup.parseResourceLocationCached(rawBlockId)?.toString() ?: rawBlockId.trim()
        val removed = bindingsByBlockId.remove(norm) != null
        val programIter = boundBlocksByProgram.entries.iterator()
        while (programIter.hasNext()) {
            val entry = programIter.next()
            entry.value.remove(norm)
            if (entry.value.isEmpty()) {
                programIter.remove()
            }
        }
        if (removed) {
            NativeBlockTrackerService.unbindBlock(SUBSCRIBER_ID, norm)
        }
        pruneUnusedActivationSeqs()
        return removed
    }

    fun revokeProgram(programId: String): Int {
        val blocks = boundBlocksByProgram.remove(programId) ?: return 0
        var count = 0
        for (bid in blocks) {
            if (bindingsByBlockId[bid]?.programId == programId) {
                bindingsByBlockId.remove(bid)
                NativeBlockTrackerService.unbindBlock(SUBSCRIBER_ID, bid)
                count++
            }
        }
        pruneUnusedActivationSeqs()
        return count
    }

    private fun pruneUnusedActivationSeqs() {
        if (bindingsByBlockId.isEmpty()) {
            activationSeqByPos.clear()
            activationSeqCounter.set(0L)
            return
        }
        val activeKeys = HashSet<BlockPosKey>()
        for (bid in bindingsByBlockId.keys) {
            for (tk in NativeBlockTrackerService.snapshotPositions(bid)) {
                activeKeys.add(BlockPosKey(tk.dimensionKey, tk.posLong))
            }
        }
        activationSeqByPos.keys.removeIf { it !in activeKeys }
    }

    fun boundBlockIds(): Set<String> = bindingsByBlockId.keys.toSortedSet()

    fun trackedInstanceCount(): Int =
        bindingsByBlockId.keys.sumOf { NativeBlockTrackerService.trackedCountForBlock(it) }

    fun clearRuntimeWorldState() {
        serverTickCounter = 0L
        activationSeqByPos.clear()
        activationSeqCounter.set(0L)
    }

    /**
     * 按 [BlockConflictMode] 对同一维度下的方块发射源与玩家做纯数学冲突仲裁；
     * 独立抽取为纯函数，便于直接进行 5 种模式的分发与集群合并单元测试。
     */
    internal fun resolveEmissionsForDimension(
        mode: BlockConflictMode,
        emitters: List<EmitterCandidate>,
        players: List<PlayerSpatialPoint>,
        radius: Double,
        cycleIndex: Long
    ): List<ResolvedBlockEmission> {
        if (emitters.isEmpty() || players.isEmpty()) return emptyList()
        val radiusSq = radius * radius

        return when (mode) {
            BlockConflictMode.MERGE -> {
                val spheres = emitters.mapIndexed { idx, em ->
                    SphereClusterMerger.SphereNode(em, em.x, em.y, em.z, radius, idx.toLong())
                }
                val clusters = SphereClusterMerger.mergeClusters(spheres)
                val out = ArrayList<ResolvedBlockEmission>(clusters.size)
                for (cluster in clusters) {
                    val members = cluster.members()
                    var cx = 0.0
                    var cy = 0.0
                    var cz = 0.0
                    for (m in members) {
                        cx += m.x
                        cy += m.y
                        cz += m.z
                    }
                    cx /= members.size
                    cy /= members.size
                    cz /= members.size
                    val recipients = players.mapNotNull { pl ->
                        val hit = members.any { m -> distSq(pl, m) <= radiusSq }
                        if (hit) pl.id else null
                    }
                    if (recipients.isNotEmpty()) {
                        out.add(ResolvedBlockEmission(cx, cy, cz, recipients))
                    }
                }
                out
            }

            BlockConflictMode.OVERLAP -> {
                val out = ArrayList<ResolvedBlockEmission>(emitters.size)
                for (em in emitters) {
                    val recipients = players.mapNotNull { pl ->
                        if (distSq(pl, em) <= radiusSq) pl.id else null
                    }
                    if (recipients.isNotEmpty()) {
                        out.add(ResolvedBlockEmission(em.x, em.y, em.z, recipients))
                    }
                }
                out
            }

            BlockConflictMode.NEAREST -> dispatchSingleChoicePerPlayer(emitters, players, radiusSq) { pl, inRange ->
                inRange.minWith(compareBy<EmitterCandidate> { distSq(pl, it) }.thenBy { it.key.posLong })
            }

            BlockConflictMode.LATEST -> dispatchSingleChoicePerPlayer(emitters, players, radiusSq) { _, inRange ->
                inRange.maxWith(compareBy<EmitterCandidate> { it.orderSeq }.thenBy { it.key.posLong })
            }

            BlockConflictMode.STAGGER -> {
                val orderedAll = emitters.sortedWith(compareBy<EmitterCandidate> { it.orderSeq }.thenBy { it.key.posLong })
                val startIdx = (((cycleIndex % orderedAll.size) + orderedAll.size) % orderedAll.size).toInt()
                dispatchSingleChoicePerPlayer(emitters, players, radiusSq) { _, inRange ->
                    val inRangeSet = inRange.toHashSet()
                    var chosen = inRange.first()
                    for (offset in orderedAll.indices) {
                        val cand = orderedAll[(startIdx + offset) % orderedAll.size]
                        if (cand in inRangeSet) {
                            chosen = cand
                            break
                        }
                    }
                    chosen
                }
            }
        }
    }

    private inline fun dispatchSingleChoicePerPlayer(
        emitters: List<EmitterCandidate>,
        players: List<PlayerSpatialPoint>,
        radiusSq: Double,
        choose: (PlayerSpatialPoint, List<EmitterCandidate>) -> EmitterCandidate
    ): List<ResolvedBlockEmission> {
        val grouped = LinkedHashMap<EmitterCandidate, MutableList<String>>()
        for (pl in players) {
            val inRange = emitters.filter { distSq(pl, it) <= radiusSq }
            if (inRange.isEmpty()) continue
            val chosen = choose(pl, inRange)
            grouped.computeIfAbsent(chosen) { ArrayList() }.add(pl.id)
        }
        return grouped.entries.map { (em, ids) ->
            ResolvedBlockEmission(em.x, em.y, em.z, ids)
        }
    }

    private fun distSq(pl: PlayerSpatialPoint, em: EmitterCandidate): Double {
        val dx = pl.x - em.x
        val dy = pl.y - em.y
        val dz = pl.z - em.z
        return dx * dx + dy * dy + dz * dz
    }

    private fun onServerTick(event: TickEvent.ServerTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val server = event.server ?: return
        serverTickCounter++
        if (bindingsByBlockId.isEmpty()) return
        emitScheduledBlockSurfaces(server)
    }

    private fun emitScheduledBlockSurfaces(server: MinecraftServer) {
        val dueBindings = bindingsByBlockId.values.filter { serverTickCounter % it.intervalTicks.toLong() == 0L }
        if (dueBindings.isEmpty()) return

        val onlineNames = server.playerList.players.mapNotNull { it.gameProfile.name?.takeIf { n -> n.isNotBlank() } }

        for (binding in dueBindings) {
            val tracked = NativeBlockTrackerService.snapshotPositions(binding.blockId)
            if (tracked.isEmpty()) continue

            val emittersByLevel = LinkedHashMap<ServerLevel, MutableList<EmitterCandidate>>()
            for (tk in tracked) {
                val level = LevelLookup.resolveServerLevel(server, tk.dimensionKey) ?: continue
                if (!NativeBlockTrackerService.validateBlockAt(level, tk)) continue
                val bp = BlockPos.of(tk.posLong)
                val posKey = BlockPosKey(tk.dimensionKey, tk.posLong)
                val orderSeq = activationSeqByPos.computeIfAbsent(posKey) { activationSeqCounter.incrementAndGet() }
                emittersByLevel.computeIfAbsent(level) { ArrayList() }.add(
                    EmitterCandidate(bp.x + 0.5, bp.y + 0.5, bp.z + 0.5, orderSeq, posKey)
                )
            }
            if (emittersByLevel.isEmpty()) continue

            val cycleIndex = maxOf(0L, (serverTickCounter / binding.intervalTicks.toLong()) - 1L)
            for ((level, candidates) in emittersByLevel) {
                val activePlayers = level.players().filter { !it.isRemoved }
                if (activePlayers.isEmpty()) continue
                val playerById = LinkedHashMap<String, net.minecraft.server.level.ServerPlayer>(activePlayers.size)
                val playerPoints = ArrayList<PlayerSpatialPoint>(activePlayers.size)
                for (pl in activePlayers) {
                    val pid = pl.stringUUID
                    playerById[pid] = pl
                    playerPoints.add(PlayerSpatialPoint(pid, pl.x, pl.y, pl.z))
                }
                val emissions = resolveEmissionsForDimension(
                    mode = binding.conflictMode,
                    emitters = candidates,
                    players = playerPoints,
                    radius = binding.radius,
                    cycleIndex = cycleIndex
                )
                for (em in emissions) {
                    val recipients = em.recipientIds.mapNotNull { playerById[it] }
                    if (recipients.isNotEmpty()) {
                        val env = buildEmissionEnvelope(binding, onlineNames, level, em.emitX, em.emitY, em.emitZ)
                        Surface2DServerDispatcher.sendToPlayers(recipients, env)
                    }
                }
            }
        }
    }

    private fun buildEmissionEnvelope(
        binding: BlockSurfaceBinding,
        onlinePlayerNames: List<String>,
        level: ServerLevel,
        worldX: Double,
        worldY: Double,
        worldZ: Double
    ): Surface2DFrameEnvelope {
        val baseEnv = if (binding.prebuiltStaticEnvelope != null) {
            binding.prebuiltStaticEnvelope
        } else {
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
            Surface2DEnvelopeParser.parsePureEnvelope(map)
        }
        val resolvedSlot = baseEnv.slotId.ifEmpty {
            "blk:${binding.blockId}@${worldX.roundToInt()}_${worldY.roundToInt()}_${worldZ.roundToInt()}"
        }
        if (baseEnv.surface != dev.epiphy.surface2d.common.SurfaceCarrier.WORLD_PLANE) {
            return if (binding.conflictMode == BlockConflictMode.OVERLAP && baseEnv.slotId.isEmpty()) {
                baseEnv.copy(slotId = resolvedSlot, key = baseEnv.key.ifEmpty { resolvedSlot })
            } else {
                baseEnv
            }
        }
        val hasExplicitWorldCoords = binding.baseEnvelopeParams.containsKey("worldX") ||
            binding.baseEnvelopeParams.containsKey("worldY") ||
            binding.baseEnvelopeParams.containsKey("worldZ") ||
            binding.baseEnvelopeParams.containsKey("pos")
        val offsetY = (binding.baseEnvelopeParams["offsetY"] as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: 1.15
        val dimKey = baseEnv.worldDimension.ifEmpty { level.dimension().location().toString() }
        return if (hasExplicitWorldCoords) {
            baseEnv.copy(worldDimension = dimKey, slotId = resolvedSlot, key = baseEnv.key.ifEmpty { resolvedSlot })
        } else {
            baseEnv.copy(
                worldDimension = dimKey,
                worldX = worldX,
                worldY = worldY + offsetY,
                worldZ = worldZ,
                slotId = resolvedSlot,
                key = baseEnv.key.ifEmpty { resolvedSlot }
            )
        }
    }

    private fun onServerStopped(@Suppress("UNUSED_PARAMETER") event: ServerStoppedEvent) {
        clearRuntimeWorldState()
    }
}
