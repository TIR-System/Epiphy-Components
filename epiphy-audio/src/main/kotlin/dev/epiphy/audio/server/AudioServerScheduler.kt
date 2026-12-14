// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.server

import dev.epiphy.api.math.SphereClusterMerger
import dev.epiphy.api.v7.PureDataGuard
import dev.epiphy.api.v7.V7UnitContext
import dev.epiphy.audio.common.AudioAction
import dev.epiphy.audio.common.AudioAnchor
import dev.epiphy.audio.common.AudioAnchorKind
import dev.epiphy.audio.common.AudioBinaryCodec
import dev.epiphy.audio.common.AudioCategory
import dev.epiphy.audio.common.AudioConstants
import dev.epiphy.audio.common.AudioFalloff
import dev.epiphy.audio.common.AudioWireFrame
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.debug.EpiphyDebugProvider
import dev.epiphy.core.debug.HealthCheckItem
import dev.epiphy.core.network.EpiphyNetwork
import dev.epiphy.core.world.LevelLookup
import dev.epiphy.core.world.NativeBlockTrackerService
import net.minecraft.core.BlockPos
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.event.server.ServerStartedEvent
import net.minecraftforge.event.server.ServerStoppedEvent
import net.minecraftforge.eventbus.api.IEventBus
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * `epiphy-audio` 服务端空间声场调度器与方块/实体声源管理中心。
 *
 * 工作机制：
 * 1. 维护服务端活跃声场句柄表（单向淘汰配额保护：玩家层不能淘汰系统层句柄），每 [SYNC_INTERVAL_TICKS] tick 计算受众进出（带 [RANGE_HYSTERESIS] 格迟滞防边界抖动）；
 * 2. 方块自动声源绑定（[bindBlock]）直接订阅 `epiphy-core` 的全服唯一 [NativeBlockTrackerService]，不自建重复区块扫描队列；
 *    相邻同种绑定方块经 `:epiphy-api` 的 [SphereClusterMerger] 合并为声场簇，避免多块叠加爆音；
 * 3. 所有 S2C 音频控制报文经 `epiphy:main` 子通道 `audio/s2c_frame` 紧凑二进制下发。
 *
 * 已知边界：
 * - 服务端句柄上限为 [AudioConstants.MAX_HANDLES_SERVER]（玩家层子上限 [AudioConstants.MAX_PLAYER_HANDLES_SERVER]）；
 * - 实体锚点若因区块卸载暂时离开已加载集合，将在 [ANCHOR_GRACE_TICKS] 后自动回收；服务器停止时清空全部运行期句柄。
 */
object AudioServerScheduler {
    private const val SUBSCRIBER_ID: String = "epiphy_audio"
    private const val SYNC_INTERVAL_TICKS: Int = 5
    private const val RANGE_HYSTERESIS: Double = 2.0
    private const val ANCHOR_GRACE_TICKS: Long = 100L
    private const val DEFAULT_ONE_SHOT_TICKS: Long = 20L * 60L * 3L
    private val TICK_UNIT_CTX = V7UnitContext(durationUnit = V7UnitContext.DurationUnit.TICK)

    enum class AudienceMode { NEAR, PLAYERS, DIMENSION, ALL }

    data class AudioPlayRequest(
        val soundId: String,
        val key: String = "",
        val tag: String = "",
        val group: String = "",
        val ownerProgramId: String = "",
        val category: AudioCategory = AudioCategory.RECORDS,
        val falloff: AudioFalloff = AudioFalloff.LINEAR,
        val anchor: AudioAnchor = AudioAnchor.Global2D,
        val audience: AudienceMode = AudienceMode.NEAR,
        val targetPlayerUuids: Set<UUID> = emptySet(),
        val excludedPlayerUuids: MutableSet<UUID> = ConcurrentHashMap.newKeySet(),
        val volume: Float = 1.0f,
        val pitch: Float = 1.0f,
        val range: Float = AudioConstants.DEFAULT_RANGE,
        val loop: Boolean = false,
        val durationTicks: Long = 0L,
        val fadeInMs: Int = 0,
        val fadeOutMs: Int = 600,
        val duckVanillaMusic: Boolean = false,
        val priority: Int = 2,
        val isPlayerTier: Boolean = false,
        val customCurveSpec: String = ""
    )

    data class AudioHandle(
        val id: Int,
        val request: AudioPlayRequest,
        val createdTick: Long,
        var expiresAtTick: Long,
        var x: Double,
        var y: Double,
        var z: Double,
        var dimension: String,
        var volume: Float,
        var pitch: Float,
        var range: Float,
        var missingEntitySinceTick: Long = -1L,
        val activeListeners: MutableSet<UUID> = ConcurrentHashMap.newKeySet(),
        val deliveredOneShotListeners: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    )

    data class BlockAudioBinding(
        val blockId: String,
        val ownerProgramId: String,
        val soundId: String,
        val group: String,
        val category: AudioCategory,
        val falloff: AudioFalloff,
        val volume: Float,
        val pitch: Float,
        val range: Float,
        val loop: Boolean,
        val fadeInMs: Int,
        val fadeOutMs: Int,
        val duckVanillaMusic: Boolean,
        val priority: Int,
        val mergeClusters: Boolean,
        val customCurveSpec: String = ""
    )

    private val sessionId = System.nanoTime()
    private val nextHandleId = AtomicInteger(1)
    private val handleLock = Any()
    private val handles = ConcurrentHashMap<Int, AudioHandle>()
    private val keyIndex = ConcurrentHashMap<String, Int>()
    private val blockBindings = ConcurrentHashMap<String, BlockAudioBinding>()
    private val activeBlockClusterHandles = ConcurrentHashMap<String, MutableList<Int>>()

    val framesSent = AtomicLong(0L)
    val bytesSent = AtomicLong(0L)

    @Volatile
    private var serverRef: MinecraftServer? = null

    @Volatile
    private var tickCounter: Long = 0L

    @Volatile
    private var subscribedToBlockTracker: Boolean = false

    fun registerEvents(forgeBus: IEventBus) {
        ensureBlockTrackerSubscribed()
        forgeBus.addListener(::onServerStarted)
        forgeBus.addListener(::onServerStopped)
        forgeBus.addListener(::onServerTick)
        forgeBus.addListener(::onPlayerLoggedIn)
        forgeBus.addListener(::onPlayerLoggedOut)
        registerDebugProvider()
    }

    private fun ensureBlockTrackerSubscribed() {
        if (subscribedToBlockTracker) return
        subscribedToBlockTracker = true
        NativeBlockTrackerService.subscribe(
            SUBSCRIBER_ID,
            object : NativeBlockTrackerService.SubscriberCallbacks {
                override fun onBlockFound(level: ServerLevel?, pos: NativeBlockTrackerService.TrackedBlockPos) {
                    rebuildBlockAudioClustersFor(pos.blockId)
                }

                override fun onBlockRemoved(level: ServerLevel?, pos: NativeBlockTrackerService.TrackedBlockPos) {
                    rebuildBlockAudioClustersFor(pos.blockId)
                }
            }
        )
    }

    fun play(rawReq: AudioPlayRequest): Int {
        val cleanSound = rawReq.soundId.trim()
        if (cleanSound.isEmpty()) return -1

        val req = rawReq.copy(
            soundId = cleanSound,
            key = rawReq.key.trim(),
            tag = rawReq.tag.trim(),
            group = rawReq.group.trim(),
            ownerProgramId = rawReq.ownerProgramId.trim(),
            customCurveSpec = rawReq.customCurveSpec.trim()
        )
        val cleanKey = req.key
        val replacedHandles = ArrayList<AudioHandle>(2)
        val handle: AudioHandle = synchronized(handleLock) {
            val existingSameKey = if (cleanKey.isNotEmpty()) keyIndex[cleanKey]?.let { handles[it] } else null
            if (!planAndCommitCapacityLocked(req.isPlayerTier, req.priority, existingSameKey, replacedHandles)) {
                return -1
            }

            val id = nextHandleId.getAndIncrement()
            val (dim, ax, ay, az) = when (val anc = req.anchor) {
                is AudioAnchor.Global2D -> Quad("", 0.0, 0.0, 0.0)
                is AudioAnchor.FixedPos -> Quad(anc.dimension, anc.x, anc.y, anc.z)
                is AudioAnchor.EntityFollow -> Quad(anc.dimension, 0.0, 0.0, 0.0)
            }
            val ttlTicks = when {
                req.durationTicks > 0L -> req.durationTicks
                req.loop -> Long.MAX_VALUE / 4L
                else -> DEFAULT_ONE_SHOT_TICKS
            }
            val expiresAt = if (ttlTicks >= Long.MAX_VALUE / 4L) Long.MAX_VALUE else tickCounter + ttlTicks
            val created = AudioHandle(
                id = id,
                request = req,
                createdTick = tickCounter,
                expiresAtTick = expiresAt,
                x = ax,
                y = ay,
                z = az,
                dimension = dim,
                volume = req.volume.coerceIn(0f, 2f),
                pitch = req.pitch.coerceIn(0.5f, 2f),
                range = req.range.coerceIn(AudioConstants.MIN_RANGE, AudioConstants.MAX_RANGE)
            )
            handles[id] = created
            if (cleanKey.isNotEmpty()) {
                keyIndex[cleanKey] = id
            }
            created
        }

        for (evicted in replacedHandles) {
            val fade = if (evicted.request.key == cleanKey && cleanKey.isNotEmpty()) 0 else 200
            notifyStopToListeners(evicted, fade)
        }

        serverRef?.let { srv -> syncHandleAudience(srv, handle) }
        return handle.id
    }

    fun update(handleId: Int, volume: Float? = null, pitch: Float? = null, range: Float? = null, x: Double? = null, y: Double? = null, z: Double? = null): Boolean {
        val h = handles[handleId] ?: return false
        if (volume != null && volume.isFinite()) h.volume = volume.coerceIn(0f, 2f)
        if (pitch != null && pitch.isFinite()) h.pitch = pitch.coerceIn(0.5f, 2f)
        if (range != null && range.isFinite()) h.range = range.coerceIn(AudioConstants.MIN_RANGE, AudioConstants.MAX_RANGE)
        if (x != null && x.isFinite()) h.x = x
        if (y != null && y.isFinite()) h.y = y
        if (z != null && z.isFinite()) h.z = z

        val srv = serverRef ?: return true
        val frame = AudioWireFrame(
            action = AudioAction.UPDATE,
            sessionId = sessionId,
            handleId = h.id,
            x = h.x,
            y = h.y,
            z = h.z,
            volume = h.volume,
            pitch = h.pitch,
            range = h.range
        )
        val bytes = AudioBinaryCodec.encode(frame)
        for (uuid in h.activeListeners) {
            val sp = srv.playerList.getPlayer(uuid) ?: continue
            sendBytesToPlayer(sp, bytes)
        }
        return true
    }

    private fun removeHandleLocked(handleId: Int): AudioHandle? {
        val h = handles.remove(handleId) ?: return null
        if (h.request.key.isNotEmpty()) {
            keyIndex.remove(h.request.key, handleId)
        }
        return h
    }

    fun stopById(handleId: Int, fadeOutMs: Int = 600): Boolean {
        val h = synchronized(handleLock) { removeHandleLocked(handleId) } ?: return false
        notifyStopToListeners(h, fadeOutMs)
        return true
    }

    fun stopByKey(key: String, fadeOutMs: Int = 600): Boolean {
        val id = keyIndex[key.trim()] ?: return false
        return stopById(id, fadeOutMs)
    }

    fun stopByTag(tag: String, fadeOutMs: Int = 600): Int {
        val clean = tag.trim()
        if (clean.isEmpty()) return 0
        var count = 0
        for (h in handles.values.toList()) {
            if (h.request.tag == clean && stopById(h.id, fadeOutMs)) count++
        }
        return count
    }

    fun stopByGroup(group: String, fadeOutMs: Int = 600): Int {
        val clean = group.trim()
        if (clean.isEmpty()) return 0
        var count = 0
        for (h in handles.values.toList()) {
            if (h.request.group == clean && stopById(h.id, fadeOutMs)) count++
        }
        return count
    }

    fun stopHandlesByOwnerProgram(programId: String, fadeOutMs: Int = 300): Int {
        val clean = programId.trim()
        if (clean.isEmpty()) return 0
        var count = 0
        for (h in handles.values.toList()) {
            if (h.request.ownerProgramId == clean && stopById(h.id, fadeOutMs)) count++
        }
        return count
    }

    fun stopByOwnerProgram(programId: String, fadeOutMs: Int = 300): Int {
        val clean = programId.trim()
        if (clean.isEmpty()) return 0
        var count = stopHandlesByOwnerProgram(clean, fadeOutMs)
        for ((bid, binding) in blockBindings.entries.toList()) {
            if (binding.ownerProgramId == clean) {
                unbindBlock(bid)
                count++
            }
        }
        return count
    }

    fun findHandle(idOrKey: String): AudioHandle? {
        val clean = idOrKey.trim()
        if (clean.isEmpty()) return null
        val asInt = clean.toIntOrNull()
        if (asInt != null) return handles[asInt]
        val mapped = keyIndex[clean] ?: return null
        return handles[mapped]
    }

    fun stopByIdOrKey(idOrKey: String, fadeOutMs: Int = 600): Boolean {
        val h = findHandle(idOrKey) ?: return false
        return stopById(h.id, fadeOutMs)
    }

    fun stopBySoundId(soundId: String, targetPlayerUuids: Set<UUID>? = null, fadeOutMs: Int = 600): Int {
        val clean = soundId.trim()
        if (clean.isEmpty()) return 0
        var count = 0
        for (h in handles.values.toList()) {
            if (!h.request.soundId.equals(clean, ignoreCase = true)) continue
            if (targetPlayerUuids == null || targetPlayerUuids.isEmpty()) {
                if (stopById(h.id, fadeOutMs)) count++
            } else {
                var hit = false
                for (u in targetPlayerUuids) {
                    if (h.activeListeners.remove(u)) {
                        h.request.excludedPlayerUuids.add(u)
                        hit = true
                        val sp = serverRef?.playerList?.getPlayer(u)
                        if (sp != null) {
                            sendBytesToPlayer(
                                sp,
                                AudioBinaryCodec.encode(
                                    AudioWireFrame(
                                        action = AudioAction.STOP,
                                        sessionId = sessionId,
                                        handleId = h.id,
                                        fadeOutMs = fadeOutMs
                                    )
                                )
                            )
                        }
                    }
                }
                if (hit) count++
            }
        }
        return count
    }

    fun stopForPlayers(targetPlayerUuids: Set<UUID>, soundIdFilter: String? = null, fadeOutMs: Int = 600): Int {
        if (targetPlayerUuids.isEmpty()) return 0
        val filter = soundIdFilter?.trim().orEmpty()
        var count = 0
        for (h in handles.values.toList()) {
            if (filter.isNotEmpty() && !h.request.soundId.equals(filter, ignoreCase = true)) continue
            var hit = false
            for (u in targetPlayerUuids) {
                if (h.activeListeners.remove(u)) {
                    h.request.excludedPlayerUuids.add(u)
                    hit = true
                    val sp = serverRef?.playerList?.getPlayer(u)
                    if (sp != null) {
                        sendBytesToPlayer(
                            sp,
                            AudioBinaryCodec.encode(
                                AudioWireFrame(
                                    action = AudioAction.STOP,
                                    sessionId = sessionId,
                                    handleId = h.id,
                                    fadeOutMs = fadeOutMs
                                )
                            )
                        )
                    }
                }
            }
            if (hit) count++
        }
        return count
    }

    fun snapshotHandles(): List<AudioHandle> = handles.values.toList()

    fun stopAll(fadeOutMs: Int = 600, maxPriority: Int = 10): Int {
        var count = 0
        for (h in handles.values.toList()) {
            if (h.request.priority <= maxPriority && stopById(h.id, fadeOutMs)) count++
        }
        return count
    }

    fun bindBlock(binding: BlockAudioBinding): Boolean {
        val cleanSound = binding.soundId.trim()
        if (cleanSound.isEmpty()) return false
        ensureBlockTrackerSubscribed()
        val normBlockId = NativeBlockTrackerService.bindBlock(SUBSCRIBER_ID, binding.blockId) ?: return false
        val normalizedBinding = binding.copy(
            blockId = normBlockId,
            ownerProgramId = binding.ownerProgramId.trim(),
            soundId = cleanSound,
            group = binding.group.trim(),
            customCurveSpec = binding.customCurveSpec.trim()
        )
        blockBindings[normBlockId] = normalizedBinding
        rebuildBlockAudioClustersFor(normBlockId)
        return true
    }

    fun unbindBlock(rawBlockId: String): Boolean {
        val norm = LevelLookup.parseResourceLocationCached(rawBlockId)?.toString() ?: rawBlockId.trim()
        val removed = blockBindings.remove(norm) != null
        NativeBlockTrackerService.unbindBlock(SUBSCRIBER_ID, norm)
        activeBlockClusterHandles.remove(norm)?.forEach { stopById(it, fadeOutMs = 400) }
        return removed
    }

    private fun rebuildBlockAudioClustersFor(blockId: String) {
        val binding = blockBindings[blockId] ?: return
        val existingIds = activeBlockClusterHandles[blockId]?.toList().orEmpty()
        val positions = NativeBlockTrackerService.snapshotPositions(blockId)
        if (positions.isEmpty()) {
            activeBlockClusterHandles.remove(blockId)?.forEach { stopById(it, fadeOutMs = 200) }
            return
        }

        // 计算目标声场簇中心点与包含簇跨度的有效半径 (dim, cx, cy, cz, effRange)
        val desiredClusters = ArrayList<ClusterTarget>()
        val byDim = positions.groupBy { it.dimensionKey }
        for ((dim, list) in byDim) {
            if (binding.mergeClusters && list.size > 1) {
                val spheres = list.mapIndexed { idx, tp ->
                    SphereClusterMerger.SphereNode(tp, tp.x + 0.5, tp.y + 0.5, tp.z + 0.5, binding.range.toDouble(), idx.toLong())
                }
                val clusters = SphereClusterMerger.mergeClusters(spheres)
                for (cluster in clusters) {
                    val members = cluster.members()
                    var cx = 0.0
                    var cy = 0.0
                    var cz = 0.0
                    for (m in members) {
                        cx += m.x + 0.5
                        cy += m.y + 0.5
                        cz += m.z + 0.5
                    }
                    cx /= members.size
                    cy /= members.size
                    cz /= members.size
                    var maxSpreadSq = 0.0
                    for (m in members) {
                        val dx = (m.x + 0.5) - cx
                        val dy = (m.y + 0.5) - cy
                        val dz = (m.z + 0.5) - cz
                        val dSq = dx * dx + dy * dy + dz * dz
                        if (dSq > maxSpreadSq) maxSpreadSq = dSq
                    }
                    val effRange = (binding.range + kotlin.math.sqrt(maxSpreadSq).toFloat())
                        .coerceIn(AudioConstants.MIN_RANGE, AudioConstants.MAX_RANGE)
                    desiredClusters.add(ClusterTarget(dim, cx, cy, cz, effRange))
                }
            } else {
                for (tp in list) {
                    desiredClusters.add(ClusterTarget(dim, tp.x + 0.5, tp.y + 0.5, tp.z + 0.5, binding.range))
                }
            }
        }

        // 局部差量更新：复用位置与半径未变的既有簇句柄，避免跨维度或远端加载方块打断正在播放的循环声场
        val keptIds = ArrayList<Int>(desiredClusters.size)
        val reusable = LinkedHashMap<Int, AudioHandle>()
        for (eid in existingIds) {
            val h = handles[eid]
            if (h != null && h.request.soundId == binding.soundId && h.request.loop == binding.loop) {
                reusable[eid] = h
            }
        }
        val toCreate = ArrayList<ClusterTarget>()
        for (target in desiredClusters) {
            val matchEntry = reusable.entries.firstOrNull { (_, h) ->
                h.dimension == target.dim &&
                    kotlin.math.abs(h.x - target.x) < 0.01 &&
                    kotlin.math.abs(h.y - target.y) < 0.01 &&
                    kotlin.math.abs(h.z - target.z) < 0.01 &&
                    kotlin.math.abs(h.range - target.range) < 0.05f
            }
            if (matchEntry != null) {
                keptIds.add(matchEntry.key)
                reusable.remove(matchEntry.key)
            } else {
                toCreate.add(target)
            }
        }
        // 仅停掉已消失或发生质心偏移的旧簇
        for (staleId in reusable.keys) {
            stopById(staleId, fadeOutMs = 200)
        }
        for (q in toCreate) {
            val id = play(
                AudioPlayRequest(
                    soundId = binding.soundId,
                    group = binding.group,
                    ownerProgramId = binding.ownerProgramId,
                    category = binding.category,
                    falloff = binding.falloff,
                    anchor = AudioAnchor.FixedPos(q.dim, q.x, q.y, q.z),
                    audience = AudienceMode.NEAR,
                    volume = binding.volume,
                    pitch = binding.pitch,
                    range = q.range,
                    loop = binding.loop,
                    fadeInMs = binding.fadeInMs,
                    fadeOutMs = binding.fadeOutMs,
                    duckVanillaMusic = binding.duckVanillaMusic,
                    priority = binding.priority,
                    customCurveSpec = binding.customCurveSpec
                )
            )
            if (id > 0) keptIds.add(id)
        }
        if (keptIds.isNotEmpty()) {
            activeBlockClusterHandles[blockId] = keptIds
        } else {
            activeBlockClusterHandles.remove(blockId)
        }
    }

    internal fun ensureCapacityFor(incomingPlayerTier: Boolean, incomingPriority: Int): Boolean {
        val evicted = ArrayList<AudioHandle>(2)
        val ok = synchronized(handleLock) {
            planAndCommitCapacityLocked(incomingPlayerTier, incomingPriority, null, evicted)
        }
        for (h in evicted) {
            notifyStopToListeners(h, fadeOutMs = 200)
        }
        return ok
    }

    /**
     * 两阶段原子容量预判与提交：在确认玩家层与总句柄层均能腾出目标槽位之前绝不摘除同键旧句柄或其他在播句柄，
     * 防止跨池升级或低优先级替换被拒（返回 -1）时丢失原本正常播放的同键句柄。
     */
    private fun planAndCommitCapacityLocked(
        incomingPlayerTier: Boolean,
        incomingPriority: Int,
        replacingSameKey: AudioHandle?,
        evictedOut: MutableList<AudioHandle>
    ): Boolean {
        val excludedIds = HashSet<Int>(4)
        if (replacingSameKey != null) {
            excludedIds.add(replacingSameKey.id)
        }
        var effPlayerCount = handles.values.count { it.request.isPlayerTier && it.id !in excludedIds }
        var effTotalCount = handles.size - excludedIds.size
        val plannedVictimIds = ArrayList<Int>(2)

        if (incomingPlayerTier) {
            while (effPlayerCount >= AudioConstants.MAX_PLAYER_HANDLES_SERVER) {
                val victim = selectEvictionVictimLocked(
                    onlyPlayerTier = true,
                    maxPriority = incomingPriority,
                    excludedIds = excludedIds
                ) ?: return false
                excludedIds.add(victim.id)
                plannedVictimIds.add(victim.id)
                effPlayerCount--
                effTotalCount--
            }
        }
        while (effTotalCount >= AudioConstants.MAX_HANDLES_SERVER) {
            val victim = selectEvictionVictimLocked(
                onlyPlayerTier = incomingPlayerTier,
                maxPriority = if (incomingPlayerTier) incomingPriority else 10,
                excludedIds = excludedIds
            ) ?: return false
            excludedIds.add(victim.id)
            plannedVictimIds.add(victim.id)
            effTotalCount--
        }

        if (replacingSameKey != null) {
            removeHandleLocked(replacingSameKey.id)?.let { evictedOut.add(it) }
        }
        for (vid in plannedVictimIds) {
            removeHandleLocked(vid)?.let { evictedOut.add(it) }
        }
        return true
    }

    private fun selectEvictionVictimLocked(
        onlyPlayerTier: Boolean,
        maxPriority: Int,
        excludedIds: Set<Int>
    ): AudioHandle? {
        var victim: AudioHandle? = null
        var minScore = Long.MAX_VALUE
        for (h in handles.values) {
            if (h.id in excludedIds) continue
            if (onlyPlayerTier && !h.request.isPlayerTier) continue
            if (h.request.priority > maxPriority) continue
            val tierWeight = if (h.request.isPlayerTier) 0L else 1_000_000_000L
            val score = tierWeight + h.request.priority.toLong() * 1_000_000L + (h.createdTick % 1_000_000L)
            if (victim == null || score < minScore) {
                minScore = score
                victim = h
            }
        }
        return victim
    }

    private fun syncHandleAudience(server: MinecraftServer, h: AudioHandle) {
        if (tickCounter >= h.expiresAtTick) {
            stopById(h.id, fadeOutMs = h.request.fadeOutMs)
            return
        }

        // 更新实体锚点位置
        val anchor = h.request.anchor
        if (anchor is AudioAnchor.EntityFollow) {
            val ent = findEntityByUuid(server, anchor.entityUuid)
            if (ent != null && !ent.isRemoved) {
                h.x = ent.x
                h.y = ent.y + ent.bbHeight * 0.5
                h.z = ent.z
                h.dimension = ent.level().dimension().location().toString()
                h.missingEntitySinceTick = -1L
            } else {
                if (h.missingEntitySinceTick < 0L) {
                    h.missingEntitySinceTick = tickCounter
                } else if (tickCounter - h.missingEntitySinceTick >= ANCHOR_GRACE_TICKS) {
                    stopById(h.id, fadeOutMs = h.request.fadeOutMs)
                    return
                }
            }
        }

        val players = server.playerList.players
        val enterRangeSq = h.range.toDouble() * h.range.toDouble()
        val leaveRange = h.range.toDouble() + RANGE_HYSTERESIS
        val leaveRangeSq = leaveRange * leaveRange

        val desired = HashSet<UUID>()
        for (sp in players) {
            if (sp.isRemoved) continue
            val uid = sp.uuid
            if (uid in h.request.excludedPlayerUuids) continue
            val alreadyListening = uid in h.activeListeners

            val eligible = when (h.request.audience) {
                AudienceMode.ALL -> true
                AudienceMode.PLAYERS -> uid in h.request.targetPlayerUuids
                AudienceMode.DIMENSION -> h.dimension.isEmpty() || sp.serverLevel().dimension().location().toString() == h.dimension
                AudienceMode.NEAR -> {
                    val sameDim = h.dimension.isEmpty() || sp.serverLevel().dimension().location().toString() == h.dimension
                    if (!sameDim) {
                        false
                    } else if (anchor is AudioAnchor.Global2D) {
                        true
                    } else {
                        val dx = sp.x - h.x
                        val dy = sp.eyeY - h.y
                        val dz = sp.z - h.z
                        val dSq = dx * dx + dy * dy + dz * dz
                        dSq <= (if (alreadyListening) leaveRangeSq else enterRangeSq)
                    }
                }
            }
            if (eligible) {
                desired.add(uid)
            }
        }

        // 离开者下发 STOP
        val stopBytes by lazy {
            AudioBinaryCodec.encode(
                AudioWireFrame(
                    action = AudioAction.STOP,
                    sessionId = sessionId,
                    handleId = h.id,
                    fadeOutMs = h.request.fadeOutMs
                )
            )
        }
        val leaveIter = h.activeListeners.iterator()
        while (leaveIter.hasNext()) {
            val uid = leaveIter.next()
            if (uid !in desired) {
                leaveIter.remove()
                server.playerList.getPlayer(uid)?.let { sendBytesToPlayer(it, stopBytes) }
            }
        }

        // 新进入者下发 START
        val startBytes by lazy {
            val (ak, eid) = when (anchor) {
                is AudioAnchor.Global2D -> AudioAnchorKind.NONE to -1
                is AudioAnchor.FixedPos -> AudioAnchorKind.POS to -1
                is AudioAnchor.EntityFollow -> AudioAnchorKind.ENTITY to anchor.entityNumericId
            }
            AudioBinaryCodec.encode(
                AudioWireFrame(
                    action = AudioAction.START,
                    sessionId = sessionId,
                    handleId = h.id,
                    soundId = h.request.soundId,
                    category = h.request.category,
                    falloff = h.request.falloff,
                    anchorKind = ak,
                    dimension = h.dimension,
                    x = h.x,
                    y = h.y,
                    z = h.z,
                    followEntityId = eid,
                    volume = h.volume,
                    pitch = h.pitch,
                    range = h.range,
                    loop = h.request.loop,
                    fadeInMs = h.request.fadeInMs,
                    fadeOutMs = h.request.fadeOutMs,
                    duckVanillaMusic = h.request.duckVanillaMusic,
                    priority = h.request.priority,
                    isPlayerTier = h.request.isPlayerTier,
                    customCurveSpec = h.request.customCurveSpec
                )
            )
        }
        for (uid in desired) {
            if (!h.request.loop && h.request.durationTicks <= 0L && uid in h.deliveredOneShotListeners) {
                continue
            }
            if (h.activeListeners.add(uid)) {
                if (!h.request.loop && h.request.durationTicks <= 0L) {
                    h.deliveredOneShotListeners.add(uid)
                }
                server.playerList.getPlayer(uid)?.let { sp ->
                    if (h.request.soundId.startsWith("server:", ignoreCase = true)) {
                        dev.epiphy.core.network.EpiphyAssetDistributionService.offerAssetToPlayer(
                            sp,
                            h.request.soundId.substring(7)
                        )
                    }
                    sendBytesToPlayer(sp, startBytes)
                }
            }
        }
    }

    private fun notifyStopToListeners(h: AudioHandle, fadeOutMs: Int) {
        val srv = serverRef ?: return
        if (h.activeListeners.isEmpty()) return
        val bytes = AudioBinaryCodec.encode(
            AudioWireFrame(
                action = AudioAction.STOP,
                sessionId = sessionId,
                handleId = h.id,
                fadeOutMs = fadeOutMs.coerceIn(0, 60_000)
            )
        )
        for (uid in h.activeListeners) {
            srv.playerList.getPlayer(uid)?.let { sendBytesToPlayer(it, bytes) }
        }
        h.activeListeners.clear()
    }

    private fun sendBytesToPlayer(player: ServerPlayer, bytes: ByteArray) {
        if (EpiphyNetwork.sendToPlayer(player, AudioConstants.SUBCHANNEL_S2C_FRAME, bytes)) {
            framesSent.incrementAndGet()
            bytesSent.addAndGet(bytes.size.toLong())
        }
    }

    private fun findEntityByUuid(server: MinecraftServer, uuidStr: String): Entity? {
        val uuid = runCatching { UUID.fromString(uuidStr) }.getOrNull() ?: return null
        for (lv in server.allLevels) {
            val e = lv.getEntity(uuid)
            if (e != null) return e
        }
        return null
    }

    private fun onServerStarted(event: ServerStartedEvent) {
        serverRef = event.server
        tickCounter = 0L
        for (bid in blockBindings.keys) {
            rebuildBlockAudioClustersFor(bid)
        }
    }

    private fun onServerStopped(@Suppress("UNUSED_PARAMETER") event: ServerStoppedEvent) {
        clearAllRuntimeState()
    }

    private fun onServerTick(event: TickEvent.ServerTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val srv = event.server ?: return
        serverRef = srv
        tickCounter++
        if (handles.isEmpty()) return
        if (tickCounter % SYNC_INTERVAL_TICKS != 0L) return

        for (h in handles.values.toList()) {
            syncHandleAudience(srv, h)
        }
    }

    private fun onPlayerLoggedIn(event: PlayerEvent.PlayerLoggedInEvent) {
        val sp = event.entity as? ServerPlayer ?: return
        val resetBytes = AudioBinaryCodec.encode(AudioWireFrame(action = AudioAction.RESET, sessionId = sessionId))
        sendBytesToPlayer(sp, resetBytes)
        val srv = sp.server
        for (h in handles.values.toList()) {
            syncHandleAudience(srv, h)
        }
    }

    private fun onPlayerLoggedOut(event: PlayerEvent.PlayerLoggedOutEvent) {
        val sp = event.entity as? ServerPlayer ?: return
        val uid = sp.uuid
        for (h in handles.values) {
            h.activeListeners.remove(uid)
            h.request.excludedPlayerUuids.remove(uid)
            h.deliveredOneShotListeners.remove(uid)
        }
    }

    fun clearAllRuntimeState() {
        synchronized(handleLock) {
            handles.clear()
            keyIndex.clear()
            activeBlockClusterHandles.clear()
        }
        serverRef = null
        tickCounter = 0L
    }

    fun activeHandleCount(): Int = handles.size

    fun activeBlockBindingCount(): Int = blockBindings.size

    fun snapshotHandleSummaries(): List<String> = handles.values.map { h ->
        "#${h.id} ${h.request.soundId} (pri=${h.request.priority}, listeners=${h.activeListeners.size}, loop=${h.request.loop})"
    }

    fun collectStats(): Map<String, Any> = linkedMapOf(
        "activeHandles" to handles.size,
        "blockBindings" to blockBindings.size,
        "framesSent" to framesSent.get(),
        "bytesSent" to bytesSent.get()
    )

    private fun registerDebugProvider() {
        EpiphyRuntime.ensureInitialized()
        EpiphyRuntime.debugHub.register(object : EpiphyDebugProvider {
            override val id: String = "audio"
            override val label: String = "Epiphy Audio"
            override val order: Int = 40

            override fun summary(): String {
                val s = collectStats()
                return "handles=${s["activeHandles"]}/${AudioConstants.MAX_HANDLES_SERVER} | blockBindings=${s["blockBindings"]} | frames=${s["framesSent"]}"
            }

            override fun detailLines(): List<String> = collectStats().entries.map { "${it.key}: ${it.value}" }

            override fun metrics(): Map<String, Any?> = collectStats()

            override fun runHealthChecks(): List<HealthCheckItem> = listOf(
                HealthCheckItem(
                    providerId = id,
                    checkName = "audio_handle_headroom",
                    ok = handles.size < (AudioConstants.MAX_HANDLES_SERVER * 85) / 100,
                    detail = "handles=${handles.size}/${AudioConstants.MAX_HANDLES_SERVER}"
                )
            )
        })
    }

    private data class Quad(val a: String, val b: Double, val c: Double, val d: Double)
    private data class ClusterTarget(val dim: String, val x: Double, val y: Double, val z: Double, val range: Float)
}
