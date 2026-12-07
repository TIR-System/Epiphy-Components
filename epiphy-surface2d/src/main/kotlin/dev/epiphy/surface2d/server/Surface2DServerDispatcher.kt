// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.server

import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.math.PlaneRayProjector
import dev.epiphy.api.track.SceneVarValue
import dev.epiphy.api.v7.PureDataGuard
import dev.epiphy.core.network.EpiphyNetwork
import dev.epiphy.surface2d.EpiphySurface2DMod
import dev.epiphy.surface2d.common.Surface2DBinaryCodec
import dev.epiphy.surface2d.common.Surface2DConstants
import dev.epiphy.surface2d.common.Surface2DEnvelopeParser
import dev.epiphy.surface2d.common.Surface2DFrameEnvelope
import dev.epiphy.surface2d.common.SurfaceAction
import dev.epiphy.surface2d.common.SurfaceCarrier
import dev.epiphy.surface2d.common.SurfaceLifeMode
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.ClipContext
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.event.server.ServerStoppedEvent
import net.minecraftforge.eventbus.api.IEventBus
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max

/**
 * `epiphy-surface2d` 服务端空间分发器与公开世界悬浮平面（`world_plane`）同步中心。
 *
 * 工作机制：
 * 1. 将归一化后的 [Surface2DFrameEnvelope] 编码为紧凑二进制帧，经 `epiphy:main` 子通道下发给单个玩家、球形半径内玩家或同维度玩家；
 * 2. 仅对公开空间/维度广播（[sendNear] / [sendInDimension]）的常驻或短期激活 `world_plane` 按 `namespace::slotId` 维护服务端镜像（单人私密下发 [sendToPlayer] 不写入公共镜像以防串漏），并在同步时惰性剔除已超出维持窗口的 `ACTIVE` 条目；
 * 3. 接收客户端上报的 `world_plane` 点击报文，在服务端复核局部坐标有限性、维度、实际点击点距离上界与方块碰撞遮挡，核验通过后投递至控制总线 `coordinationBroker`。
 *
 * 已知边界：
 * - 本类严格位于双端安全的服务端包路径，零客户端类引用；
 * - 服务端 `world_plane` 镜像属于运行期会话状态，服务器重启后由对应的静态 V7 清单或业务数据源重新注册。
 */
object Surface2DServerDispatcher {
    private const val MAX_TRACKED_WORLD_PLANES: Int = 256
    private const val MAX_LOCAL_CLICK_COORD: Float = 4096f
    private const val INTERACT_COOLDOWN_MS: Long = 50L

    private data class TrackedWorldPlane(
        val env: Surface2DFrameEnvelope,
        val updatedAtMs: Long
    ) {
        fun isExpiredAt(nowMs: Long): Boolean {
            return when (env.lifeMode) {
                SurfaceLifeMode.ACTIVE -> {
                    val ttlMs = max(env.activeHoldMs.toLong() * 3L, 5_000L)
                    (nowMs - updatedAtMs) > ttlMs
                }
                SurfaceLifeMode.TIMED -> {
                    val ttlMs = max(env.stayMs.toLong() + env.fadeMs.toLong() + 2_000L, 5_000L)
                    (nowMs - updatedAtMs) > ttlMs
                }
                else -> false
            }
        }
    }

    private val activeWorldPlanes = ConcurrentHashMap<String, TrackedWorldPlane>()
    private val lastInteractMsByPlayer = ConcurrentHashMap<UUID, Long>()

    val framesDispatched = AtomicLong(0L)
    val bytesDispatched = AtomicLong(0L)
    val validatedPlaneClicks = AtomicLong(0L)
    val rejectedPlaneClicks = AtomicLong(0L)

    fun registerEvents(forgeBus: IEventBus) {
        EpiphyNetwork.registerC2SHandler(Surface2DConstants.SUBCHANNEL_C2S_INTERACT) { sender, _, payload ->
            handleClientInteract(sender, payload)
        }
        forgeBus.addListener(::onPlayerLoggedIn)
        forgeBus.addListener(::onPlayerLoggedOut)
        forgeBus.addListener(::onPlayerChangedDimension)
        forgeBus.addListener(::onServerStopped)
    }

    fun sendToPlayer(player: ServerPlayer, envelope: Surface2DFrameEnvelope): Boolean {
        val bytes = Surface2DBinaryCodec.encodeFrame(envelope)
        if (bytes.size > EpiphyNetwork.MAX_S2C_FRAME_BYTES) return false
        val ok = EpiphyNetwork.sendToPlayer(player, Surface2DConstants.SUBCHANNEL_S2C_FRAME, bytes)
        if (ok) {
            framesDispatched.incrementAndGet()
            bytesDispatched.addAndGet(bytes.size.toLong())
        }
        return ok
    }

    fun sendToPlayers(players: Iterable<ServerPlayer>, envelope: Surface2DFrameEnvelope): Int {
        val list = players.toList()
        if (list.isEmpty()) return 0
        val bytes = Surface2DBinaryCodec.encodeFrame(envelope)
        if (bytes.size > EpiphyNetwork.MAX_S2C_FRAME_BYTES) return 0
        var count = 0
        for (p in list) {
            if (!p.isRemoved && EpiphyNetwork.sendToPlayer(p, Surface2DConstants.SUBCHANNEL_S2C_FRAME, bytes)) {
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
        envelope: Surface2DFrameEnvelope
    ): Int {
        trackPublicWorldPlaneMutation(envelope, level)
        val bytes = Surface2DBinaryCodec.encodeFrame(envelope)
        if (bytes.size > EpiphyNetwork.MAX_S2C_FRAME_BYTES) return 0
        val count = EpiphyNetwork.sendNear(level, x, y, z, radius, Surface2DConstants.SUBCHANNEL_S2C_FRAME, bytes)
        if (count > 0) {
            framesDispatched.addAndGet(count.toLong())
            bytesDispatched.addAndGet(bytes.size.toLong() * count)
        }
        return count
    }

    fun sendInDimension(level: ServerLevel, envelope: Surface2DFrameEnvelope): Int {
        trackPublicWorldPlaneMutation(envelope, level)
        val bytes = Surface2DBinaryCodec.encodeFrame(envelope)
        if (bytes.size > EpiphyNetwork.MAX_S2C_FRAME_BYTES) return 0
        val count = EpiphyNetwork.sendToDimension(level, Surface2DConstants.SUBCHANNEL_S2C_FRAME, bytes)
        if (count > 0) {
            framesDispatched.addAndGet(count.toLong())
            bytesDispatched.addAndGet(bytes.size.toLong() * count)
        }
        return count
    }

    fun pushMapToPlayer(player: ServerPlayer, rawMap: Map<*, *>): Boolean {
        val env = Surface2DEnvelopeParser.parsePureEnvelope(rawMap)
        return sendToPlayer(player, env)
    }

    fun pushMapNear(level: ServerLevel, x: Double, y: Double, z: Double, radius: Double, rawMap: Map<*, *>): Int {
        val env = Surface2DEnvelopeParser.parsePureEnvelope(rawMap)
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
        activeHoldTicks: Int = 28
    ): Int {
        PureDataGuard.assertPureDataTree(vars, "patch.vars")
        val env = Surface2DFrameEnvelope(
            action = SurfaceAction.PATCH,
            namespace = namespace.trim().ifEmpty { "default" },
            slotId = slotId.trim(),
            key = slotId.trim(),
            activeHoldMs = (activeHoldTicks.coerceIn(2, 12_000) * 50),
            vars = SceneVarValue.parseVarsMap(vars, Surface2DConstants.MAX_VARS_PER_FRAME)
        )
        return sendNear(level, x, y, z, radius, env)
    }

    fun deactivateNear(
        level: ServerLevel,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        namespace: String,
        group: String = "",
        slotIdOrKey: String = "",
        fadeOutTicks: Int = 10,
        maxPriority: Int = 10
    ): Int {
        val env = Surface2DFrameEnvelope(
            action = SurfaceAction.DEACTIVATE,
            namespace = namespace.trim().ifEmpty { "default" },
            group = group.trim(),
            slotId = slotIdOrKey.trim(),
            key = slotIdOrKey.trim(),
            fadeMs = (fadeOutTicks.coerceIn(0, 600) * 50),
            priority = maxPriority.coerceIn(0, 10)
        )
        return sendNear(level, x, y, z, radius, env)
    }

    fun clearNear(
        level: ServerLevel,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        namespace: String,
        group: String = "",
        maxPriority: Int = 10
    ): Int {
        val env = Surface2DFrameEnvelope(
            action = SurfaceAction.CLEAR,
            namespace = namespace.trim().ifEmpty { "default" },
            group = group.trim(),
            priority = maxPriority.coerceIn(0, 10)
        )
        return sendNear(level, x, y, z, radius, env)
    }

    fun clearByOwnerNamespace(namespace: String) {
        val clean = namespace.trim()
        if (clean.isEmpty()) return
        activeWorldPlanes.keys.removeIf { it.startsWith("$clean::") }
    }

    fun clearAll() {
        activeWorldPlanes.clear()
        lastInteractMsByPlayer.clear()
    }

    fun collectStats(): Map<String, Any> = linkedMapOf(
        "framesDispatched" to framesDispatched.get(),
        "bytesDispatched" to bytesDispatched.get(),
        "activeWorldPlanes" to activeWorldPlanes.size,
        "validatedPlaneClicks" to validatedPlaneClicks.get(),
        "rejectedPlaneClicks" to rejectedPlaneClicks.get()
    )

    private fun trackPublicWorldPlaneMutation(env: Surface2DFrameEnvelope, level: ServerLevel?) {
        if (env.surface != SurfaceCarrier.WORLD_PLANE && env.action != SurfaceAction.CLEAR && env.action != SurfaceAction.DEACTIVATE) {
            return
        }
        val nowMs = System.currentTimeMillis()
        val slotKey = env.slotId.ifEmpty { env.key }
        when (env.action) {
            SurfaceAction.CLEAR -> {
                if (slotKey.isNotEmpty()) {
                    activeWorldPlanes.remove("${env.namespace}::$slotKey")
                } else if (env.group.isNotEmpty()) {
                    activeWorldPlanes.entries.removeIf { it.value.env.namespace == env.namespace && it.value.env.group == env.group }
                } else {
                    activeWorldPlanes.keys.removeIf { it.startsWith("${env.namespace}::") }
                }
            }
            SurfaceAction.DEACTIVATE -> {
                if (slotKey.isNotEmpty()) {
                    activeWorldPlanes.remove("${env.namespace}::$slotKey")
                } else if (env.group.isNotEmpty()) {
                    activeWorldPlanes.entries.removeIf {
                        it.value.env.namespace == env.namespace &&
                            it.value.env.group == env.group &&
                            it.value.env.priority <= env.priority
                    }
                } else {
                    activeWorldPlanes.entries.removeIf {
                        it.value.env.namespace == env.namespace && it.value.env.priority <= env.priority
                    }
                }
            }
            SurfaceAction.PATCH -> {
                if (slotKey.isNotEmpty()) {
                    val mapKey = "${env.namespace}::$slotKey"
                    activeWorldPlanes.computeIfPresent(mapKey) { _, prev ->
                        val nextHold = if (env.activeHoldMs > 0) env.activeHoldMs else prev.env.activeHoldMs
                        TrackedWorldPlane(
                            env = prev.env.copy(vars = prev.env.vars + env.vars, activeHoldMs = nextHold),
                            updatedAtMs = nowMs
                        )
                    }
                }
            }
            SurfaceAction.PUSH -> {
                val shouldTrack = env.surface == SurfaceCarrier.WORLD_PLANE &&
                    slotKey.isNotEmpty() &&
                    (env.lifeMode == SurfaceLifeMode.PERSISTENT ||
                        env.lifeMode == SurfaceLifeMode.ACTIVE ||
                        (env.lifeMode == SurfaceLifeMode.TIMED && env.interactive))
                if (shouldTrack) {
                    val mapKey = "${env.namespace}::$slotKey"
                    if (activeWorldPlanes.containsKey(mapKey) || activeWorldPlanes.size < MAX_TRACKED_WORLD_PLANES) {
                        val dimId = env.worldDimension.ifEmpty { level?.dimension()?.location()?.toString().orEmpty() }
                        activeWorldPlanes[mapKey] = TrackedWorldPlane(env.copy(worldDimension = dimId), nowMs)
                    }
                }
            }
        }
    }

    private fun syncVisibleWorldPlanesToPlayer(player: ServerPlayer) {
        if (activeWorldPlanes.isEmpty()) return
        val nowMs = System.currentTimeMillis()
        val dimStr = player.serverLevel().dimension().location().toString()
        for ((key, entry) in activeWorldPlanes) {
            if (entry.isExpiredAt(nowMs)) {
                activeWorldPlanes.remove(key, entry)
                continue
            }
            val plane = entry.env
            if (plane.worldDimension.isNotEmpty() && plane.worldDimension != dimStr) continue
            val maxR = plane.maxDistance.toDouble() + 24.0
            val dx = player.x - plane.worldX
            val dy = player.y - plane.worldY
            val dz = player.z - plane.worldZ
            if (dx * dx + dy * dy + dz * dz <= maxR * maxR) {
                val bytes = Surface2DBinaryCodec.encodeFrame(plane)
                if (bytes.size <= EpiphyNetwork.MAX_S2C_FRAME_BYTES) {
                    EpiphyNetwork.sendToPlayer(player, Surface2DConstants.SUBCHANNEL_S2C_FRAME, bytes)
                }
            }
        }
    }

    private fun handleClientInteract(sender: ServerPlayer, payload: ByteArray) {
        val nowMs = System.currentTimeMillis()
        val prevMs = lastInteractMsByPlayer[sender.uuid] ?: 0L
        if (nowMs - prevMs < INTERACT_COOLDOWN_MS) {
            rejectedPlaneClicks.incrementAndGet()
            return
        }
        lastInteractMsByPlayer[sender.uuid] = nowMs

        val click = runCatching { Surface2DBinaryCodec.decodeClick(payload) }.getOrNull()
        if (click == null ||
            !click.localX.isFinite() ||
            !click.localY.isFinite() ||
            abs(click.localX) > MAX_LOCAL_CLICK_COORD ||
            abs(click.localY) > MAX_LOCAL_CLICK_COORD
        ) {
            rejectedPlaneClicks.incrementAndGet()
            return
        }
        val mapKey = "${click.namespace}::${click.slotId}"
        val entry = activeWorldPlanes[mapKey]
        if (entry == null || entry.isExpiredAt(nowMs)) {
            if (entry != null) activeWorldPlanes.remove(mapKey, entry)
            rejectedPlaneClicks.incrementAndGet()
            return
        }
        val plane = entry.env
        if (!plane.interactive) {
            rejectedPlaneClicks.incrementAndGet()
            return
        }
        val level = sender.serverLevel()
        val dimStr = level.dimension().location().toString()
        if (plane.worldDimension.isNotEmpty() && plane.worldDimension != dimStr) {
            rejectedPlaneClicks.incrementAndGet()
            return
        }
        val eye = sender.eyePosition
        val basis = PlaneRayProjector.computeBasis(
            plane.billboard,
            plane.worldX, plane.worldY, plane.worldZ,
            eye.x, eye.y, eye.z,
            plane.yawDeg.toDouble(), plane.pitchDeg.toDouble(), plane.rollDeg.toDouble()
        )
        val effBlocksPerPx = (plane.blocksPerPixel * plane.scale).toDouble()
        val hitWorldPos = Vec3(
            plane.worldX + (basis.rightX * click.localX + basis.downX * click.localY) * effBlocksPerPx,
            plane.worldY + (basis.rightY * click.localX + basis.downY * click.localY) * effBlocksPerPx,
            plane.worldZ + (basis.rightZ * click.localX + basis.downZ * click.localY) * effBlocksPerPx
        )
        val limitDist = plane.maxDistance.toDouble() + 2.0
        if (eye.distanceToSqr(hitWorldPos) > limitDist * limitDist) {
            rejectedPlaneClicks.incrementAndGet()
            return
        }
        if (!plane.seeThrough) {
            val hit = level.clip(
                ClipContext(eye, hitWorldPos, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, sender)
            )
            if (hit.type != HitResult.Type.MISS && eye.distanceToSqr(hit.location) + 0.25 < eye.distanceToSqr(hitWorldPos)) {
                rejectedPlaneClicks.incrementAndGet()
                return
            }
        }

        validatedPlaneClicks.incrementAndGet()
        ControlBusHolder.currentOrNull()?.coordinationBroker?.publish(
            ownerModuleId = EpiphySurface2DMod.ID,
            channelKey = "surface2d.world_plane.click",
            payload = linkedMapOf(
                "namespace" to click.namespace,
                "slotId" to click.slotId,
                "playerUuid" to sender.stringUUID,
                "playerName" to (sender.gameProfile.name ?: ""),
                "localX" to click.localX,
                "localY" to click.localY,
                "button" to click.button,
                "dimension" to dimStr
            )
        )
    }

    private fun onPlayerLoggedIn(event: PlayerEvent.PlayerLoggedInEvent) {
        val sp = event.entity as? ServerPlayer ?: return
        syncVisibleWorldPlanesToPlayer(sp)
    }

    private fun onPlayerLoggedOut(event: PlayerEvent.PlayerLoggedOutEvent) {
        val sp = event.entity as? ServerPlayer ?: return
        lastInteractMsByPlayer.remove(sp.uuid)
    }

    private fun onPlayerChangedDimension(event: PlayerEvent.PlayerChangedDimensionEvent) {
        val sp = event.entity as? ServerPlayer ?: return
        syncVisibleWorldPlanesToPlayer(sp)
    }

    private fun onServerStopped(@Suppress("UNUSED_PARAMETER") event: ServerStoppedEvent) {
        clearAll()
    }
}
