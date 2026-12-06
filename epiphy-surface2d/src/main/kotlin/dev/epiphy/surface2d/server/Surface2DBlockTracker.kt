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
import kotlin.math.roundToInt

/**
 * 原生 `surface2d.block` 静态绑定调度器（[NativeBlockTrackerService] 的薄业务订阅者）。
 *
 * 工作机制：
 * 1. 本模块不再自行维护私有的区块扫描队列或重复坐标池，而是统一订阅 `epiphy-core` 的全服唯一 [NativeBlockTrackerService]；
 * 2. 通过 [bindBlock] 注册目标方块 ID 与纯数据发射参数（半径、周期 tick、同组球簇合并策略 `merge | overlap`、固定文本或纯数据文本池 `textPool`）；
 * 3. 方块移除时由核心追踪服务回调触发 `clearOnBreak` 淡出；周期 tick 时直接查询共享坐标池并复用 `:epiphy-api` 的 [SphereClusterMerger] 合并发送。
 *
 * 已知边界：
 * - 方块发现与实时变更检测边界完全继承自 `epiphy-core` 的 [NativeBlockTrackerService]；
 * - 若同一 `blockId` 同时被 `surface2d` 与 `audio` 绑定，底层的区块段扫描与坐标存储全服只执行一份。
 */
object Surface2DBlockTracker {
    private const val SUBSCRIBER_ID: String = "epiphy_surface2d"
    private val TICK_UNIT_CTX = V7UnitContext(durationUnit = V7UnitContext.DurationUnit.TICK)
    private val BINDING_META_KEYS = setOf("radius", "interval", "intervalTicks", "conflictMode", "clearOnBreak", "textPool")

    data class BlockSurfaceBinding(
        val programId: String,
        val owner: String,
        val blockId: String,
        val namespace: String,
        val group: String,
        val radius: Double,
        val intervalTicks: Int,
        val mergeClusters: Boolean,
        val clearOnBreak: Boolean,
        val textPool: List<String>,
        val baseEnvelopeParams: Map<String, Any?>,
        val prebuiltStaticEnvelope: Surface2DFrameEnvelope?
    )

    private val bindingsByBlockId = ConcurrentHashMap<String, BlockSurfaceBinding>()
    private val boundBlocksByProgram = ConcurrentHashMap<String, MutableSet<String>>()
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
                override fun onBlockRemoved(level: ServerLevel?, pos: NativeBlockTrackerService.TrackedBlockPos) {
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
            mergeClusters = mergeClusters,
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
        if (removed) {
            NativeBlockTrackerService.unbindBlock(SUBSCRIBER_ID, norm)
        }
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
        return count
    }

    fun boundBlockIds(): Set<String> = bindingsByBlockId.keys.toSortedSet()

    fun trackedInstanceCount(): Int =
        bindingsByBlockId.keys.sumOf { NativeBlockTrackerService.trackedCountForBlock(it) }

    fun clearRuntimeWorldState() {
        serverTickCounter = 0L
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

            val emitters = ArrayList<Pair<ServerLevel, BlockPos>>(tracked.size)
            for (tk in tracked) {
                val level = LevelLookup.resolveServerLevel(server, tk.dimensionKey) ?: continue
                if (!NativeBlockTrackerService.validateBlockAt(level, tk)) continue
                emitters.add(level to BlockPos.of(tk.posLong))
            }
            if (emitters.isEmpty()) continue

            if (binding.mergeClusters) {
                val byLevel = emitters.groupBy({ it.first }, { it.second })
                for ((level, positions) in byLevel) {
                    val spheres = positions.mapIndexed { idx, bp ->
                        SphereClusterMerger.SphereNode(
                            bp,
                            bp.x + 0.5,
                            bp.y + 0.5,
                            bp.z + 0.5,
                            binding.radius,
                            idx.toLong()
                        )
                    }
                    val clusters = SphereClusterMerger.mergeClusters(spheres)
                    for (cluster in clusters) {
                        val members = cluster.members()
                        var cx = 0.0
                        var cy = 0.0
                        var cz = 0.0
                        for (bp in members) {
                            cx += bp.x + 0.5
                            cy += bp.y + 0.5
                            cz += bp.z + 0.5
                        }
                        cx /= members.size
                        cy /= members.size
                        cz /= members.size
                        val recipients = level.players().filter { pl ->
                            !pl.isRemoved && members.any { bp ->
                                val dx = pl.x - (bp.x + 0.5)
                                val dy = pl.y - (bp.y + 0.5)
                                val dz = pl.z - (bp.z + 0.5)
                                dx * dx + dy * dy + dz * dz <= binding.radius * binding.radius
                            }
                        }
                        if (recipients.isNotEmpty()) {
                            val env = buildEmissionEnvelope(binding, onlineNames, level, cx, cy, cz)
                            Surface2DServerDispatcher.sendToPlayers(recipients, env)
                        }
                    }
                }
            } else {
                for ((level, bp) in emitters) {
                    val bx = bp.x + 0.5
                    val by = bp.y + 0.5
                    val bz = bp.z + 0.5
                    val env = buildEmissionEnvelope(binding, onlineNames, level, bx, by, bz)
                    Surface2DServerDispatcher.sendNear(
                        level = level,
                        x = bx,
                        y = by,
                        z = bz,
                        radius = binding.radius,
                        envelope = env
                    )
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
        if (baseEnv.surface != dev.epiphy.surface2d.common.SurfaceCarrier.WORLD_PLANE) {
            return baseEnv
        }
        val hasExplicitWorldCoords = binding.baseEnvelopeParams.containsKey("worldX") ||
            binding.baseEnvelopeParams.containsKey("worldY") ||
            binding.baseEnvelopeParams.containsKey("worldZ") ||
            binding.baseEnvelopeParams.containsKey("pos")
        val offsetY = (binding.baseEnvelopeParams["offsetY"] as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: 1.15
        val dimKey = baseEnv.worldDimension.ifEmpty { level.dimension().location().toString() }
        val resolvedSlot = baseEnv.slotId.ifEmpty {
            "blk:${binding.blockId}@${worldX.roundToInt()}_${worldY.roundToInt()}_${worldZ.roundToInt()}"
        }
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
