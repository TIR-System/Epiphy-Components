// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.server

import dev.epiphy.core.network.EpiphyNetwork
import dev.epiphy.fx3d.common.Fx3DWorldAction
import dev.epiphy.fx3d.common.Fx3DWorldBinaryCodec
import dev.epiphy.fx3d.common.Fx3DWorldConstants
import dev.epiphy.fx3d.common.Fx3DWorldEnvelope
import dev.epiphy.fx3d.common.Fx3DWorldEnvelopeParser
import dev.epiphy.fx3d.common.Fx3DWorldLifeMode
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.event.server.ServerStoppedEvent
import net.minecraftforge.eventbus.api.IEventBus
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * `epiphy-fx3d` 服务端空间特效分发器与常驻世界特效同步中心（接替已退役脚本 `Epiphy的-空间特效组件.js`）。
 *
 * 工作机制：
 * 1. 将纯数据 [Fx3DWorldEnvelope] 编码为紧凑二进制帧，经 `epiphy:main` 子通道 `fx3d/s2c_world` 投递给指定玩家、空间球形半径内玩家或同维度玩家；
 * 2. 对 `lifeMode = PERSISTENT / ACTIVE` 且声明了槽位标识与世界坐标的特效维护服务端运行期镜像，在玩家登录或跨维度进入视距范围时自动同步补发；
 * 3. 在 `CLEAR / DEACTIVATE / revokeOwner` 时同步摘除对应镜像条目。
 *
 * 已知边界：
 * - 本类严格位于双端安全的 `server` 包路径，零客户端渲染类引用；
 * - 服务端常驻特效镜像属于运行期会话状态（容量上界 [MAX_TRACKED_PERSISTENT_EFFECTS]），服务器重启后由静态清单或业务数据源重新建立。
 */
object Fx3DWorldServerDispatcher {
    private const val MAX_TRACKED_PERSISTENT_EFFECTS: Int = 256

    private val activePersistentEffects = ConcurrentHashMap<String, Fx3DWorldEnvelope>()

    val framesDispatched = AtomicLong(0L)
    val bytesDispatched = AtomicLong(0L)

    fun registerEvents(forgeBus: IEventBus) {
        forgeBus.addListener(::onPlayerLoggedIn)
        forgeBus.addListener(::onPlayerChangedDimension)
        forgeBus.addListener(::onServerStopped)
    }

    fun sendToPlayer(player: ServerPlayer, envelope: Fx3DWorldEnvelope): Boolean {
        trackPersistentMutation(envelope, player.serverLevel())
        val bytes = Fx3DWorldBinaryCodec.encodeFrame(envelope)
        if (bytes.size > EpiphyNetwork.MAX_S2C_FRAME_BYTES) return false
        val ok = EpiphyNetwork.sendToPlayer(player, Fx3DWorldConstants.SUBCHANNEL_S2C_WORLD, bytes)
        if (ok) {
            framesDispatched.incrementAndGet()
            bytesDispatched.addAndGet(bytes.size.toLong())
        }
        return ok
    }

    fun sendToPlayers(players: Iterable<ServerPlayer>, envelope: Fx3DWorldEnvelope): Int {
        val list = players.toList()
        if (list.isEmpty()) return 0
        trackPersistentMutation(envelope, list.first().serverLevel())
        val bytes = Fx3DWorldBinaryCodec.encodeFrame(envelope)
        if (bytes.size > EpiphyNetwork.MAX_S2C_FRAME_BYTES) return 0
        var count = 0
        for (p in list) {
            if (!p.isRemoved && EpiphyNetwork.sendToPlayer(p, Fx3DWorldConstants.SUBCHANNEL_S2C_WORLD, bytes)) {
                count++
            }
        }
        if (count > 0) {
            framesDispatched.addAndGet(count.toLong())
            bytesDispatched.addAndGet(bytes.size.toLong() * count)
        }
        return count
    }

    fun sendNear(
        level: ServerLevel,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        envelope: Fx3DWorldEnvelope
    ): Int {
        val withPos = if (!envelope.hasWorldPos && envelope.action == Fx3DWorldAction.PUSH && envelope.followEntityUuid.isEmpty()) {
            envelope.copy(hasWorldPos = true, worldX = x, worldY = y, worldZ = z)
        } else {
            envelope
        }
        trackPersistentMutation(withPos, level)
        val bytes = Fx3DWorldBinaryCodec.encodeFrame(withPos)
        if (bytes.size > EpiphyNetwork.MAX_S2C_FRAME_BYTES) return 0
        val count = EpiphyNetwork.sendNear(level, x, y, z, radius, Fx3DWorldConstants.SUBCHANNEL_S2C_WORLD, bytes)
        if (count > 0) {
            framesDispatched.addAndGet(count.toLong())
            bytesDispatched.addAndGet(bytes.size.toLong() * count)
        }
        return count
    }

    fun sendInDimension(level: ServerLevel, envelope: Fx3DWorldEnvelope): Int {
        trackPersistentMutation(envelope, level)
        val bytes = Fx3DWorldBinaryCodec.encodeFrame(envelope)
        if (bytes.size > EpiphyNetwork.MAX_S2C_FRAME_BYTES) return 0
        val count = EpiphyNetwork.sendToDimension(level, Fx3DWorldConstants.SUBCHANNEL_S2C_WORLD, bytes)
        if (count > 0) {
            framesDispatched.addAndGet(count.toLong())
            bytesDispatched.addAndGet(bytes.size.toLong() * count)
        }
        return count
    }

    fun pushMapToPlayer(player: ServerPlayer, rawMap: Map<*, *>): Boolean {
        val env = Fx3DWorldEnvelopeParser.parsePureEnvelope(rawMap)
        return sendToPlayer(player, env)
    }

    fun pushMapNear(level: ServerLevel, x: Double, y: Double, z: Double, radius: Double, rawMap: Map<*, *>): Int {
        val env = Fx3DWorldEnvelopeParser.parsePureEnvelope(rawMap)
        return sendNear(level, x, y, z, radius, env)
    }

    fun patchMapNear(
        level: ServerLevel,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        namespace: String,
        slotId: String,
        vars: Map<*, *>,
        activeHoldTicks: Int = 40
    ): Int {
        val merged = linkedMapOf<String, Any?>(
            "action" to "patch",
            "namespace" to namespace,
            "slotId" to slotId,
            "activeHold" to activeHoldTicks,
            "vars" to vars
        )
        val env = Fx3DWorldEnvelopeParser.parsePureEnvelope(merged, Fx3DWorldAction.PATCH)
        return sendNear(level, x, y, z, radius, env)
    }

    fun clearByOwnerNamespace(namespace: String) {
        val clean = namespace.trim()
        if (clean.isEmpty()) return
        activePersistentEffects.keys.removeIf { it.startsWith("$clean::") }
    }

    fun clearAll() {
        activePersistentEffects.clear()
    }

    fun collectStats(): Map<String, Any> = linkedMapOf(
        "framesDispatched" to framesDispatched.get(),
        "bytesDispatched" to bytesDispatched.get(),
        "activePersistentEffects" to activePersistentEffects.size
    )

    private fun trackPersistentMutation(env: Fx3DWorldEnvelope, level: ServerLevel?) {
        val slotKey = env.slotId.ifEmpty { env.key }
        when (env.action) {
            Fx3DWorldAction.CLEAR, Fx3DWorldAction.DEACTIVATE -> {
                if (slotKey.isNotEmpty() && slotKey != "*") {
                    activePersistentEffects.remove("${env.namespace}::$slotKey")
                } else if (env.group.isNotEmpty() && env.group != "*") {
                    activePersistentEffects.entries.removeIf {
                        it.value.namespace == env.namespace &&
                            it.value.group == env.group &&
                            it.value.priority <= env.priority
                    }
                } else {
                    activePersistentEffects.entries.removeIf {
                        it.value.namespace == env.namespace && it.value.priority <= env.priority
                    }
                }
            }
            Fx3DWorldAction.PATCH -> {
                if (slotKey.isNotEmpty()) {
                    activePersistentEffects.computeIfPresent("${env.namespace}::$slotKey") { _, prev ->
                        prev.copy(
                            vars = prev.vars + env.vars,
                            worldX = if (env.hasWorldPos) env.worldX else prev.worldX,
                            worldY = if (env.hasWorldPos) env.worldY else prev.worldY,
                            worldZ = if (env.hasWorldPos) env.worldZ else prev.worldZ
                        )
                    }
                }
            }
            Fx3DWorldAction.PUSH -> {
                if (slotKey.isNotEmpty() &&
                    (env.lifeMode == Fx3DWorldLifeMode.PERSISTENT || env.lifeMode == Fx3DWorldLifeMode.ACTIVE) &&
                    activePersistentEffects.size < MAX_TRACKED_PERSISTENT_EFFECTS
                ) {
                    val dimId = env.dimension.ifEmpty { level?.dimension()?.location().toString().orEmpty() }
                    activePersistentEffects["${env.namespace}::$slotKey"] = env.copy(dimension = dimId)
                }
            }
        }
    }

    private fun syncVisibleEffectsToPlayer(player: ServerPlayer) {
        if (activePersistentEffects.isEmpty()) return
        val dimStr = player.serverLevel().dimension().location().toString()
        for (fx in activePersistentEffects.values) {
            if (fx.dimension.isNotEmpty() && fx.dimension != dimStr) continue
            if (fx.hasWorldPos) {
                val maxR = fx.maxDistance.toDouble() + 24.0
                val dx = player.x - fx.worldX
                val dy = player.y - fx.worldY
                val dz = player.z - fx.worldZ
                if (dx * dx + dy * dy + dz * dz > maxR * maxR) continue
            }
            val bytes = Fx3DWorldBinaryCodec.encodeFrame(fx)
            if (bytes.size <= EpiphyNetwork.MAX_S2C_FRAME_BYTES) {
                EpiphyNetwork.sendToPlayer(player, Fx3DWorldConstants.SUBCHANNEL_S2C_WORLD, bytes)
            }
        }
    }

    private fun onPlayerLoggedIn(event: PlayerEvent.PlayerLoggedInEvent) {
        val sp = event.entity as? ServerPlayer ?: return
        syncVisibleEffectsToPlayer(sp)
    }

    private fun onPlayerChangedDimension(event: PlayerEvent.PlayerChangedDimensionEvent) {
        val sp = event.entity as? ServerPlayer ?: return
        syncVisibleEffectsToPlayer(sp)
    }

    private fun onServerStopped(@Suppress("UNUSED_PARAMETER") event: ServerStoppedEvent) {
        clearAll()
    }
}
