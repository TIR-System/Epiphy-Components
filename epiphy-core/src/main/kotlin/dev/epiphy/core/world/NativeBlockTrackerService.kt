// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.world
import dev.epiphy.core.util.runCatchingNonFatal

import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.debug.EpiphyDebugProvider
import dev.epiphy.core.debug.HealthCheckItem
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.event.level.ChunkEvent
import net.minecraftforge.event.level.LevelEvent
import net.minecraftforge.event.server.ServerStartedEvent
import net.minecraftforge.event.server.ServerStoppedEvent
import net.minecraftforge.eventbus.api.IEventBus
import net.minecraftforge.registries.ForgeRegistries
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 全服唯一的原生方块追踪与渐进式区块段扫描中心（`epiphy-core` 公共基础设施）。
 *
 * 工作机制：
 * 1. 所有功能模块（`epiphy-surface2d`、`epiphy-audio`）与下游脚本均通过 [subscribe] / [bindBlock] 共享同一份物理坐标池与扫描队列，
 *    同一目标方块只扫描一次、只维护一份坐标集合，杜绝多模块各自重复扫描区块段；
 * 2. 实时变更由 [LevelChunkBlockChangeMixin] -> [BlockChangeHook] 统一捕获（覆盖玩家、活塞、爆炸、火焰与第三方机器）；
 *    存量存档方块由 `LevelEvent.Load`（读取 [NativeBlockTrackerSavedData]）与 `ChunkEvent.Load` 有界渐进扫描（[NativeSectionScanner]）联合补全；
 * 3. 当某 `blockId` 的订阅者全部注销时，自动将其移出 [BlockChangeHook] 关注集，热路径立即恢复空集短路。
 *
 * 已知边界：
 * - 待扫区块队列容量上界为 [MAX_PENDING_CHUNK_QUEUE]（每服务端 tick 最多扫描 [MAX_CHUNK_SCANS_PER_TICK] 个区块），
 *   高速飞图超出队列容量的远端区块将在下次重加载或主动调用 [rescanAroundPlayers] 时补扫；
 * - 坐标持久化保存在各维度原版 `SavedData`（`saves/<world>/data/epiphy_tracked_blocks.dat`），随存档同步回滚。
 */
object NativeBlockTrackerService {
    const val MAX_PENDING_CHUNK_QUEUE: Int = 2048
    const val MAX_CHUNK_SCANS_PER_TICK: Int = 8

    data class TrackedBlockPos(
        val dimensionKey: String,
        val posLong: Long,
        val blockId: String
    ) {
        val x: Int get() = BlockPos.getX(posLong)
        val y: Int get() = BlockPos.getY(posLong)
        val z: Int get() = BlockPos.getZ(posLong)
    }

    interface SubscriberCallbacks {
        fun onBlockFound(level: ServerLevel?, pos: TrackedBlockPos) {}
        fun onBlockRemoved(level: ServerLevel?, pos: TrackedBlockPos) {}
    }

    private data class SubscriberEntry(
        val subscriberId: String,
        val blockIds: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val callbacks: SubscriberCallbacks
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

    private val subscribers = ConcurrentHashMap<String, SubscriberEntry>()
    private val subscribersByBlockId = ConcurrentHashMap<String, MutableSet<String>>()
    private val trackedByBlockId = ConcurrentHashMap<String, MutableSet<TrackedBlockPos>>()
    private val trackedByChunk = ConcurrentHashMap<ChunkBucketKey, MutableSet<TrackedBlockPos>>()
    private val pendingChunks = ConcurrentLinkedDeque<PendingChunkRef>()
    private val pendingChunkCount = AtomicInteger(0)
    private val pendingChunkDedup = ConcurrentHashMap.newKeySet<PendingChunkRef>()
    private val resolvedBlockCache = ConcurrentHashMap<String, Block>()

    private val totalHookEvents = AtomicLong(0L)
    private val totalChunksScanned = AtomicLong(0L)
    private val totalPositionsFound = AtomicLong(0L)

    @Volatile
    private var serverRef: MinecraftServer? = null

    @Volatile
    private var hookInstalled: Boolean = false

    @Volatile
    private var compiledScanTargets: NativeSectionScanner.CompiledTargetSet? = null

    fun registerEvents(forgeBus: IEventBus) {
        installHookOnce()
        forgeBus.addListener(::onServerStarted)
        forgeBus.addListener(::onServerStopped)
        forgeBus.addListener(::onLevelLoad)
        forgeBus.addListener(::onChunkLoad)
        forgeBus.addListener(::onChunkUnload)
        forgeBus.addListener(::onPlayerLoggedIn)
        forgeBus.addListener(::onPlayerChangedDimension)
        forgeBus.addListener(::onServerTick)
        registerDebugProvider()
    }

    private fun installHookOnce() {
        if (hookInstalled) return
        hookInstalled = true
        BlockChangeHook.setListener { level, pos, oldBlockId, newBlockId ->
            totalHookEvents.incrementAndGet()
            val dimKey = level.dimension().location().toString()
            val posLong = pos.asLong()
            if (oldBlockId != null) {
                removeTrackedInternal(level, TrackedBlockPos(dimKey, posLong, oldBlockId), persist = true)
            }
            if (newBlockId != null) {
                addTrackedInternal(level, TrackedBlockPos(dimKey, posLong, newBlockId), persist = true)
            }
        }
    }

    fun subscribe(subscriberId: String, callbacks: SubscriberCallbacks) {
        installHookOnce()
        val clean = subscriberId.trim()
        require(clean.isNotEmpty()) { "subscriberId must not be blank" }
        subscribers[clean] = SubscriberEntry(clean, ConcurrentHashMap.newKeySet(), callbacks)
    }

    fun unsubscribe(subscriberId: String) {
        val clean = subscriberId.trim()
        val entry = subscribers.remove(clean) ?: return
        var anyBlockRemoved = false
        for (bid in entry.blockIds.toList()) {
            val set = subscribersByBlockId[bid]
            if (set != null) {
                set.remove(clean)
                if (set.isEmpty()) {
                    subscribersByBlockId.remove(bid, set)
                    purgeTrackedPositionsForBlock(bid)
                    anyBlockRemoved = true
                }
            }
        }
        if (anyBlockRemoved) {
            rebuildWatchedBlocksMap()
        }
    }

    fun bindBlock(subscriberId: String, rawBlockId: String): String? {
        installHookOnce()
        val cleanSub = subscriberId.trim()
        val entry = subscribers[cleanSub] ?: return null
        val normBlockId = normalizeBlockId(rawBlockId) ?: return null

        val wasNewGlobally = !subscribersByBlockId.containsKey(normBlockId)
        entry.blockIds.add(normBlockId)
        subscribersByBlockId.computeIfAbsent(normBlockId) { ConcurrentHashMap.newKeySet() }.add(cleanSub)

        if (wasNewGlobally) {
            rebuildWatchedBlocksMap()
            serverRef?.let { srv ->
                hydrateBlockFromSavedData(srv, normBlockId)
                enqueueLoadedChunksAroundAllPlayers(srv, chunkRadius = 4)
            }
        } else {
            // 若首次绑定发生在注册表冻结之前，按需补刷 watchedBlocks 映射
            if (!resolvedBlockCache.containsKey(normBlockId)) {
                rebuildWatchedBlocksMap()
            }
            // 将池中已有记录立即通知新订阅者
            val existing = trackedByBlockId[normBlockId]
            if (existing != null && existing.isNotEmpty()) {
                val srv = serverRef
                for (pos in existing) {
                    val lv = srv?.let { LevelLookup.resolveServerLevel(it, pos.dimensionKey) }
                    runCatchingNonFatal { entry.callbacks.onBlockFound(lv, pos) }
                }
            }
        }
        return normBlockId
    }

    fun unbindBlock(subscriberId: String, rawBlockId: String): Boolean {
        val cleanSub = subscriberId.trim()
        val entry = subscribers[cleanSub] ?: return false
        val normBlockId = normalizeBlockId(rawBlockId) ?: rawBlockId.trim()
        val removed = entry.blockIds.remove(normBlockId)
        if (!removed) return false

        val set = subscribersByBlockId[normBlockId]
        if (set != null) {
            set.remove(cleanSub)
            if (set.isEmpty()) {
                subscribersByBlockId.remove(normBlockId, set)
                purgeTrackedPositionsForBlock(normBlockId)
                rebuildWatchedBlocksMap()
            }
        }
        return true
    }

    fun snapshotPositions(rawBlockId: String): List<TrackedBlockPos> {
        val norm = normalizeBlockId(rawBlockId) ?: rawBlockId.trim()
        val set = trackedByBlockId[norm] ?: return emptyList()
        return ArrayList(set)
    }

    fun snapshotPositionsByDimension(rawBlockId: String, dimensionKey: String): List<TrackedBlockPos> {
        val norm = normalizeBlockId(rawBlockId) ?: rawBlockId.trim()
        val set = trackedByBlockId[norm] ?: return emptyList()
        return set.filter { it.dimensionKey == dimensionKey }
    }

    fun isBlockWatched(rawBlockId: String): Boolean {
        val norm = normalizeBlockId(rawBlockId) ?: rawBlockId.trim()
        return subscribersByBlockId.containsKey(norm)
    }

    fun watchedBlockIds(): Set<String> = subscribersByBlockId.keys.toSortedSet()

    fun trackedCountForBlock(rawBlockId: String): Int {
        val norm = normalizeBlockId(rawBlockId) ?: rawBlockId.trim()
        return trackedByBlockId[norm]?.size ?: 0
    }

    fun totalTrackedCount(): Int = trackedByBlockId.values.sumOf { it.size }

    fun validateBlockAt(level: ServerLevel, pos: TrackedBlockPos): Boolean {
        val bp = BlockPos.of(pos.posLong)
        if (!LevelLookup.isChunkLoadedNow(level, bp.x shr 4, bp.z shr 4)) return true
        val stateBlock = level.getBlockState(bp).block
        val expected = resolvedBlockCache[pos.blockId] ?: resolveBlockOrNull(pos.blockId)?.also {
            resolvedBlockCache[pos.blockId] = it
        }
        val matches = if (expected != null) {
            stateBlock === expected
        } else {
            ForgeRegistries.BLOCKS.getKey(stateBlock)?.toString() == pos.blockId
        }
        if (!matches) {
            removeTrackedInternal(level, pos, persist = true)
        }
        return matches
    }

    fun rescanAroundPlayers(server: MinecraftServer, chunkRadius: Int = 5): Int {
        if (subscribersByBlockId.isEmpty()) return 0
        return enqueueLoadedChunksAroundAllPlayers(server, chunkRadius)
    }

    fun clearRuntimeWorldState() {
        trackedByBlockId.clear()
        trackedByChunk.clear()
        pendingChunks.clear()
        pendingChunkDedup.clear()
        pendingChunkCount.set(0)
        serverRef = null
    }

    private fun purgeTrackedPositionsForBlock(blockId: String) {
        val removed = trackedByBlockId.remove(blockId) ?: return
        for (pos in removed) {
            val bKey = ChunkBucketKey(pos.dimensionKey, ChunkPos.asLong(pos.x shr 4, pos.z shr 4))
            trackedByChunk[bKey]?.let { bucket ->
                bucket.remove(pos)
                if (bucket.isEmpty()) trackedByChunk.remove(bKey, bucket)
            }
        }
    }

    fun resetAllForTest() {
        clearRuntimeWorldState()
        subscribers.clear()
        subscribersByBlockId.clear()
        resolvedBlockCache.clear()
        compiledScanTargets = null
        BlockChangeHook.clear()
    }

    /**
     * 供单元测试在无头环境模拟发现/移除方块并验证多订阅者共享通知。
     */
    internal fun recordPositionForTest(dimKey: String, x: Int, y: Int, z: Int, blockId: String): Boolean {
        val norm = normalizeBlockId(blockId) ?: return false
        return addTrackedInternal(null, TrackedBlockPos(dimKey, BlockPos.asLong(x, y, z), norm), persist = false)
    }

    internal fun removePositionForTest(dimKey: String, x: Int, y: Int, z: Int, blockId: String): Boolean {
        val norm = normalizeBlockId(blockId) ?: return false
        return removeTrackedInternal(null, TrackedBlockPos(dimKey, BlockPos.asLong(x, y, z), norm), persist = false)
    }

    fun collectStats(): Map<String, Any> = linkedMapOf(
        "subscribers" to subscribers.size,
        "watchedBlockIds" to subscribersByBlockId.size,
        "trackedPositions" to totalTrackedCount(),
        "pendingChunks" to pendingChunkCount.get(),
        "totalHookEvents" to totalHookEvents.get(),
        "totalChunksScanned" to totalChunksScanned.get(),
        "totalPositionsFound" to totalPositionsFound.get()
    )

    private fun normalizeBlockId(raw: String): String? {
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        val parsed = ResourceLocation.tryParse(if (':' in clean) clean else "minecraft:$clean")
        return parsed?.toString()
    }

    private fun resolveBlockOrNull(blockId: String): Block? {
        return try {
            val rl = ResourceLocation.tryParse(blockId) ?: return null
            if (!ForgeRegistries.BLOCKS.containsKey(rl)) return null
            val blk = ForgeRegistries.BLOCKS.getValue(rl) ?: return null
            if (blk === Blocks.AIR && blockId != "minecraft:air") null else blk
        } catch (_: Exception) {
            null
        } catch (_: ExceptionInInitializerError) {
            // 无头单测环境未执行 Minecraft Bootstrap 时 ForgeRegistries 静态初始化不可用
            null
        } catch (_: NoClassDefFoundError) {
            null
        }
    }

    private fun rebuildWatchedBlocksMap() {
        val map = IdentityHashMap<Block, String>(subscribersByBlockId.size * 2)
        for (bid in subscribersByBlockId.keys) {
            val blk = resolvedBlockCache[bid] ?: resolveBlockOrNull(bid)?.also { resolvedBlockCache[bid] = it }
            if (blk != null) {
                map[blk] = bid
            }
        }
        compiledScanTargets = if (map.isEmpty()) null else NativeSectionScanner.compileTargets(map)
        BlockChangeHook.updateWatchedBlocks(map)
    }

    private fun addTrackedInternal(level: ServerLevel?, pos: TrackedBlockPos, persist: Boolean): Boolean {
        if (!subscribersByBlockId.containsKey(pos.blockId)) return false
        val set = trackedByBlockId.computeIfAbsent(pos.blockId) { ConcurrentHashMap.newKeySet() }
        if (!set.add(pos)) return false

        val cLong = ChunkPos.asLong(pos.x shr 4, pos.z shr 4)
        trackedByChunk.computeIfAbsent(ChunkBucketKey(pos.dimensionKey, cLong)) { ConcurrentHashMap.newKeySet() }.add(pos)
        totalPositionsFound.incrementAndGet()

        if (persist && level != null) {
            runCatchingNonFatal { NativeBlockTrackerSavedData.getOrCreate(level).addPosition(pos.blockId, pos.posLong) }
        }

        val subIds = subscribersByBlockId[pos.blockId]
        if (subIds != null) {
            for (sid in subIds) {
                val entry = subscribers[sid] ?: continue
                runCatchingNonFatal { entry.callbacks.onBlockFound(level, pos) }
            }
        }
        return true
    }

    private fun removeTrackedInternal(level: ServerLevel?, pos: TrackedBlockPos, persist: Boolean): Boolean {
        val set = trackedByBlockId[pos.blockId] ?: return false
        if (!set.remove(pos)) return false

        val cLong = ChunkPos.asLong(pos.x shr 4, pos.z shr 4)
        val bKey = ChunkBucketKey(pos.dimensionKey, cLong)
        trackedByChunk[bKey]?.let { bucket ->
            bucket.remove(pos)
            if (bucket.isEmpty()) trackedByChunk.remove(bKey, bucket)
        }

        if (persist && level != null) {
            runCatchingNonFatal { NativeBlockTrackerSavedData.getOrCreate(level).removePosition(pos.blockId, pos.posLong) }
        }

        val subIds = subscribersByBlockId[pos.blockId]
        if (subIds != null) {
            for (sid in subIds) {
                val entry = subscribers[sid] ?: continue
                runCatchingNonFatal { entry.callbacks.onBlockRemoved(level, pos) }
            }
        }
        return true
    }

    private fun hydrateLevelFromSavedData(level: ServerLevel) {
        if (subscribersByBlockId.isEmpty()) return
        val dimKey = level.dimension().location().toString()
        val data = runCatchingNonFatal { NativeBlockTrackerSavedData.getOrCreate(level) }.getOrNull() ?: return
        for ((bid, positions) in data.snapshotAll()) {
            if (!subscribersByBlockId.containsKey(bid)) continue
            for (posLong in positions) {
                addTrackedInternal(level, TrackedBlockPos(dimKey, posLong, bid), persist = false)
            }
        }
    }

    private fun hydrateBlockFromSavedData(server: MinecraftServer, blockId: String) {
        for (level in server.allLevels) {
            val dimKey = level.dimension().location().toString()
            val data = runCatchingNonFatal { NativeBlockTrackerSavedData.getOrCreate(level) }.getOrNull() ?: continue
            val positions = data.snapshotAll()[blockId] ?: continue
            for (posLong in positions) {
                addTrackedInternal(level, TrackedBlockPos(dimKey, posLong, blockId), persist = false)
            }
        }
    }

    private fun enqueueChunk(dimKey: String, chunkX: Int, chunkZ: Int): Boolean {
        if (pendingChunkCount.get() >= MAX_PENDING_CHUNK_QUEUE) return false
        val ref = PendingChunkRef(dimKey, chunkX, chunkZ)
        if (pendingChunkDedup.add(ref)) {
            pendingChunks.addLast(ref)
            pendingChunkCount.incrementAndGet()
            return true
        }
        return false
    }

    private fun enqueueLoadedChunksAroundPlayer(player: ServerPlayer, chunkRadius: Int = 5): Int {
        if (subscribersByBlockId.isEmpty()) return 0
        val level = player.serverLevel()
        val dimKey = level.dimension().location().toString()
        val cx0 = player.chunkPosition().x
        val cz0 = player.chunkPosition().z
        var count = 0
        for (dx in -chunkRadius..chunkRadius) {
            for (dz in -chunkRadius..chunkRadius) {
                val cx = cx0 + dx
                val cz = cz0 + dz
                if (LevelLookup.isChunkLoadedNow(level, cx, cz) && enqueueChunk(dimKey, cx, cz)) {
                    count++
                }
            }
        }
        return count
    }

    private fun enqueueLoadedChunksAroundAllPlayers(server: MinecraftServer, chunkRadius: Int): Int {
        var total = 0
        for (player in server.playerList.players) {
            total += enqueueLoadedChunksAroundPlayer(player, chunkRadius)
        }
        return total
    }

    private fun onServerStarted(event: ServerStartedEvent) {
        serverRef = event.server
        rebuildWatchedBlocksMap()
        for (level in event.server.allLevels) {
            hydrateLevelFromSavedData(level)
        }
    }

    private fun onServerStopped(@Suppress("UNUSED_PARAMETER") event: ServerStoppedEvent) {
        clearRuntimeWorldState()
    }

    private fun onLevelLoad(event: LevelEvent.Load) {
        val level = event.level as? ServerLevel ?: return
        serverRef = level.server
        rebuildWatchedBlocksMap()
        hydrateLevelFromSavedData(level)
    }

    private fun onChunkLoad(event: ChunkEvent.Load) {
        if (subscribersByBlockId.isEmpty()) return
        val level = event.level as? ServerLevel ?: return
        val cPos = event.chunk.pos
        enqueueChunk(level.dimension().location().toString(), cPos.x, cPos.z)
    }

    private fun onChunkUnload(event: ChunkEvent.Unload) {
        val level = event.level as? ServerLevel ?: return
        val dimKey = level.dimension().location().toString()
        val bKey = ChunkBucketKey(dimKey, event.chunk.pos.toLong())
        val bucket = trackedByChunk.remove(bKey) ?: return
        for (pos in bucket) {
            if (trackedByBlockId[pos.blockId]?.remove(pos) == true) {
                val subIds = subscribersByBlockId[pos.blockId]
                if (subIds != null) {
                    for (sid in subIds) {
                        val entry = subscribers[sid] ?: continue
                        runCatchingNonFatal { entry.callbacks.onBlockRemoved(level, pos) }
                    }
                }
            }
        }
    }

    private fun onPlayerLoggedIn(event: PlayerEvent.PlayerLoggedInEvent) {
        val sp = event.entity as? ServerPlayer ?: return
        enqueueLoadedChunksAroundPlayer(sp)
    }

    private fun onPlayerChangedDimension(event: PlayerEvent.PlayerChangedDimensionEvent) {
        val sp = event.entity as? ServerPlayer ?: return
        enqueueLoadedChunksAroundPlayer(sp)
    }

    private fun onServerTick(event: TickEvent.ServerTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val server = event.server ?: return
        serverRef = server

        if (subscribersByBlockId.isEmpty()) {
            if (pendingChunkCount.get() > 0) {
                pendingChunks.clear()
                pendingChunkDedup.clear()
                pendingChunkCount.set(0)
            }
            return
        }
        if (pendingChunkCount.get() <= 0) return

        val activeIds = subscribersByBlockId.keys.toSet()
        val compiledTargets = compiledScanTargets
        if (compiledTargets == null || compiledTargets.isEmpty()) {
            rebuildWatchedBlocksMap()
        }
        val effectiveTargets = compiledScanTargets ?: return
        if (effectiveTargets.isEmpty()) return
        var scanned = 0
        while (scanned < MAX_CHUNK_SCANS_PER_TICK) {
            val ref = pendingChunks.pollFirst() ?: break
            pendingChunkCount.updateAndGet { c -> if (c > 0) c - 1 else 0 }
            pendingChunkDedup.remove(ref)
            val level = LevelLookup.resolveServerLevel(server, ref.dimensionKey) ?: continue
            val chunk: LevelChunk = level.chunkSource.getChunkNow(ref.chunkX, ref.chunkZ) ?: continue
            val sections = chunk.sections
            val minSectionY = chunk.minSection
            val scannedInChunk = HashSet<TrackedBlockPos>()
            for (i in sections.indices) {
                val sec = sections[i] ?: continue
                val hits = NativeSectionScanner.scanSection(sec, ref.chunkX, minSectionY + i, ref.chunkZ, effectiveTargets)
                for (h in hits) {
                    val tp = TrackedBlockPos(ref.dimensionKey, BlockPos.asLong(h.x(), h.y(), h.z()), h.blockId())
                    scannedInChunk.add(tp)
                    addTrackedInternal(level, tp, persist = true)
                }
            }
            // 与本区块既有追踪/SavedData 记录对账，剔除已不存在的幽灵方块坐标
            val bKey = ChunkBucketKey(ref.dimensionKey, ChunkPos.asLong(ref.chunkX, ref.chunkZ))
            val existingBucket = trackedByChunk[bKey]
            if (existingBucket != null) {
                for (oldPos in existingBucket.toList()) {
                    if (oldPos.blockId in activeIds && oldPos !in scannedInChunk) {
                        removeTrackedInternal(level, oldPos, persist = true)
                    }
                }
            }
            totalChunksScanned.incrementAndGet()
            scanned++
        }
    }

    private fun registerDebugProvider() {
        EpiphyRuntime.ensureInitialized()
        EpiphyRuntime.debugHub.register(object : EpiphyDebugProvider {
            override val id: String = "block_tracker"
            override val label: String = "Native Block Tracker"
            override val order: Int = 20

            override fun summary(): String {
                val s = collectStats()
                return "subs=${s["subscribers"]} | blocks=${s["watchedBlockIds"]} | tracked=${s["trackedPositions"]} | pendingChunks=${s["pendingChunks"]} | hookEvents=${s["totalHookEvents"]}"
            }

            override fun detailLines(): List<String> = collectStats().entries.map { "${it.key}: ${it.value}" }

            override fun metrics(): Map<String, Any?> = collectStats()

            override fun runHealthChecks(): List<HealthCheckItem> {
                val pending = pendingChunkCount.get()
                return listOf(
                    HealthCheckItem(
                        providerId = id,
                        checkName = "scan_queue_headroom",
                        ok = pending < (MAX_PENDING_CHUNK_QUEUE * 85) / 100,
                        detail = "pending=$pending/$MAX_PENDING_CHUNK_QUEUE"
                    )
                )
            }
        })
    }
}
