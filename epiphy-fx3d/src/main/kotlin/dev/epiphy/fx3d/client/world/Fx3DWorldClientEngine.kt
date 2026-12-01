// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.client.world

import com.mojang.blaze3d.vertex.PoseStack
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.bus.CoreFrameClockView
import dev.epiphy.api.bus.CorePrimitiveTarget
import dev.epiphy.api.bus.CoreTelemetryWriteView
import dev.epiphy.api.bus.DirectCoreWindow
import dev.epiphy.api.bus.InternalModuleCredential
import dev.epiphy.api.bus.WindowRequest
import dev.epiphy.api.bus.withDirectCore
import dev.epiphy.api.track.TrackInterpolator
import dev.epiphy.client.util.PoseStackWatermark
import dev.epiphy.client.util.RenderFaultCircuitBreaker
import dev.epiphy.client.util.withPose
import dev.epiphy.core.network.EpiphyNetwork
import dev.epiphy.fx3d.EpiphyFx3DMod
import dev.epiphy.fx3d.common.Fx3DShapeKind
import dev.epiphy.fx3d.common.Fx3DTrackSpec
import dev.epiphy.fx3d.common.Fx3DVarValue
import dev.epiphy.fx3d.common.Fx3DWorldAction
import dev.epiphy.fx3d.common.Fx3DWorldBinaryCodec
import dev.epiphy.fx3d.common.Fx3DWorldConstants
import dev.epiphy.fx3d.common.Fx3DWorldEnvelope
import dev.epiphy.fx3d.common.Fx3DWorldLifeMode
import dev.epiphy.fx3d.common.Fx3DWorldShapeSpec
import dev.epiphy.fx3d.config.Fx3DConfig
import dev.epiphy.fx3d.world.NativeWorld3DBatchRenderer
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.RenderType
import net.minecraft.world.phys.AABB
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.client.event.RenderLevelStageEvent
import net.minecraftforge.eventbus.api.IEventBus
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * `epiphy-fx3d` 客户端世界空间 3D 特效生命周期管理、视锥剔除与按材质分桶合批渲染引擎（接替已退役脚本 `Epiphy的-空间特效渲染器.js`）。
 *
 * 工作机制：
 * 1. 通过 `epiphy:main` 子通道 `fx3d/s2c_world` 或本地直投接收 [Fx3DWorldEnvelope]，在有界待处理队列内原地合并同槽位未消费 `PATCH`；
 * 2. 维护 `'player'`（单命名空间上限 [Fx3DWorldConstants.PLAYER_NAMESPACE_MAX_ACTIVE]）与 `'system'`（总上限 [Fx3DWorldConstants.SYSTEM_TOTAL_MAX_ACTIVE]）隔离淘汰、`TIMED / ACTIVE / PERSISTENT` 淡入淡出包络与 [TrackInterpolator] 连续变量插值；
 * 3. 在 `RenderLevelStageEvent.Stage.AFTER_PARTICLES` 阶段执行维度过滤、实体平滑插值追踪、距离裁剪与 `Frustum` 视锥包围盒剔除，
 *    将当帧全部可见图元按目标 `RenderType` 归入材质桶集中发射，每个 `RenderType` 全帧仅获取一次缓冲并统一刷写；
 * 4. 通过控制总线签发的 [DirectCoreWindow] 读取共享无装箱时钟、上报采样耗时，并在连续异常熔断时经 `bus.signal (op="trip")` 上报总线。
 *
 * 已知边界：
 * - 待处理队列容量上界为 [MAX_PENDING_QUEUE]，超出容量时优先保留控制动作（`CLEAR / DEACTIVATE / PATCH`）并淘汰最早的普通 `PUSH`；
 * - 跟随实体在客户端视距外或已销毁时保留最后一次已知世界坐标直至生命周期自然结束。
 */
object Fx3DWorldClientEngine {
    const val MAX_PENDING_QUEUE: Int = 128
    const val MAX_CONSUME_PER_FRAME: Int = 32

    class ActiveWorldEffect(
        var env: Fx3DWorldEnvelope,
        val resolvedKey: String,
        val bornMs: Double,
        var lastRenewMs: Double
    ) {
        val vars = LinkedHashMap<String, Fx3DVarValue>(env.vars)
        val tracks = TrackInterpolator()
        var hasLastPos: Boolean = env.hasWorldPos
        var lastX: Double = env.worldX
        var lastY: Double = env.worldY
        var lastZ: Double = env.worldZ
        var forceDeactivatedAtMs: Double = Double.NaN
        var maxExtentRadius: Double = computeMaxExtent(env)

        init {
            rebuildTracks()
        }

        fun rebuildTracks() {
            for ((tName, spec) in env.tracks) {
                val initVal = vars[spec.sourceVar]?.asDouble(0.0) ?: 0.0
                val ch = when (spec) {
                    is Fx3DTrackSpec.Lerp -> TrackInterpolator.ChannelState(
                        name = tName,
                        mode = TrackInterpolator.Mode.LERP,
                        durationMs = spec.durationMs,
                        easing = when (spec.easing) {
                            "linear" -> TrackInterpolator.Easing.LINEAR
                            "out_quad" -> TrackInterpolator.Easing.OUT_QUAD
                            else -> TrackInterpolator.Easing.OUT_CUBIC
                        },
                        initialValue = initVal
                    )
                    is Fx3DTrackSpec.Trail -> TrackInterpolator.ChannelState(
                        name = tName,
                        mode = TrackInterpolator.Mode.TRAIL,
                        delayMs = spec.delayMs,
                        speedPerSec = spec.speedPerSec,
                        initialValue = initVal
                    )
                    is Fx3DTrackSpec.Impulse -> TrackInterpolator.ChannelState(
                        name = tName,
                        mode = TrackInterpolator.Mode.IMPULSE,
                        durationMs = spec.decayMs,
                        initialValue = 0.0
                    )
                }
                tracks.defineChannel(ch)
            }
        }

        fun applyPatch(patch: Fx3DWorldEnvelope, nowMs: Double) {
            for ((k, v) in patch.vars) {
                vars[k] = v
                for ((tName, spec) in env.tracks) {
                    if (spec.sourceVar == k) {
                        tracks.updateTarget(tName, v.asDouble(0.0))
                    }
                }
            }
            if (patch.hasWorldPos) {
                hasLastPos = true
                lastX = patch.worldX
                lastY = patch.worldY
                lastZ = patch.worldZ
            }
            if (patch.activeHoldMs > 0) {
                env = env.copy(activeHoldMs = patch.activeHoldMs)
            }
            lastRenewMs = nowMs
        }

        fun readVarOrTrack(name: String, fallback: Float): Float {
            if (name.isEmpty()) return fallback
            val trVal = tracks.getValue(name, Double.NaN)
            if (trVal.isFinite()) return trVal.toFloat()
            return vars[name]?.asDouble(fallback.toDouble())?.toFloat() ?: fallback
        }
    }

    private data class QueuedShapeDraw(
        val inst: ActiveWorldEffect,
        val shape: Fx3DWorldShapeSpec,
        val relX: Float,
        val relY: Float,
        val relZ: Float,
        val ageSec: Float,
        val lifeProgress: Float,
        val effAlpha: Float,
        val effRadius: Float
    )

    private val pendingQueue = ConcurrentLinkedDeque<Fx3DWorldEnvelope>()
    private val activeEffects = ArrayList<ActiveWorldEffect>(24)
    private val entityPosScratch = DoubleArray(3)
    private val frameDrawBuckets = LinkedHashMap<RenderType, ArrayList<QueuedShapeDraw>>(8)

    private var clockWindow: DirectCoreWindow<CoreFrameClockView>? = null
    private var telemetryWindow: DirectCoreWindow<CoreTelemetryWriteView>? = null
    private var moduleCredential: InternalModuleCredential? = null
    private val baseNanoOrigin: Long = System.nanoTime()

    val framesRendered = AtomicLong(0L)
    val shapesSubmitted = AtomicLong(0L)
    val culledByFrustum = AtomicLong(0L)
    @Volatile var lastRenderUs: Long = 0L
    @Volatile var maxRenderUs: Long = 0L

    val circuitBreaker = RenderFaultCircuitBreaker(
        module = "EpiphyFx3D",
        channelTag = "Fx3DWorldCompositor",
        tripThreshold = 8,
        warnRateLimitMs = 5_000L,
        onTripCallback = ::onWorldCompositorTripped
    )

    fun initClient(forgeBus: IEventBus) {
        bindControlBusWindows()
        EpiphyNetwork.registerS2CHandler(Fx3DWorldConstants.SUBCHANNEL_S2C_WORLD) { _, payload ->
            runCatching { Fx3DWorldBinaryCodec.decodeFrame(payload) }
                .onSuccess(::enqueueEnvelope)
        }
        forgeBus.addListener(::onRenderLevelStage)
        forgeBus.addListener(::onClientLoggingOut)
    }

    fun bindControlBusWindows() {
        val bus = ControlBusHolder.currentOrNull() ?: return
        if (bus.isQuarantined) return
        runCatching {
            if (moduleCredential == null) {
                moduleCredential = bus.issueModuleCredential(EpiphyFx3DMod.ID)
            }
            if (clockWindow == null || clockWindow?.isActive != true) {
                clockWindow = bus.requestDirectWindow(
                    WindowRequest(
                        featureId = "fx3d.world_clock",
                        ownerModuleId = EpiphyFx3DMod.ID,
                        targetPrimitive = CorePrimitiveTarget.FRAME_CLOCK,
                        reason = "Read shared monotonic clock for world 3D animation envelopes"
                    ),
                    CoreFrameClockView::class.java
                )
            }
            if (telemetryWindow == null || telemetryWindow?.isActive != true) {
                telemetryWindow = bus.requestDirectWindow(
                    WindowRequest(
                        featureId = "fx3d.world_telemetry",
                        ownerModuleId = EpiphyFx3DMod.ID,
                        targetPrimitive = CorePrimitiveTarget.TELEMETRY_WRITE,
                        reason = "Record per-frame world 3D batch submission CPU duration"
                    ),
                    CoreTelemetryWriteView::class.java
                )
            }
        }
    }

    fun readMonotonicNowNano(): Long {
        val bus = ControlBusHolder.currentOrNull()
        val win = clockWindow
        if (bus != null && win != null && !bus.isQuarantined && win.isActive) {
            return runCatching { bus.withDirectCore(win) { it.nowNano() } }
                .getOrElse { System.nanoTime() }
        }
        return System.nanoTime()
    }

    fun readMonotonicNowMs(): Double = (readMonotonicNowNano() - baseNanoOrigin) / 1_000_000.0

    private fun onWorldCompositorTripped() {
        val bus = ControlBusHolder.currentOrNull() ?: return
        val cred = moduleCredential ?: return
        runCatching {
            bus.emitModuleSignal(
                credential = cred,
                op = "trip",
                target = "fx3d.world",
                params = mapOf("channel" to "Fx3DWorldCompositor", "suspend" to false)
            )
        }
    }

    fun enqueueEnvelope(env: Fx3DWorldEnvelope) {
        synchronized(pendingQueue) {
            val slot = env.slotId.ifEmpty { env.key }
            if (env.action == Fx3DWorldAction.PATCH && slot.isNotEmpty()) {
                val iter = pendingQueue.descendingIterator()
                while (iter.hasNext()) {
                    val prev = iter.next()
                    val prevSlot = prev.slotId.ifEmpty { prev.key }
                    if (prev.action == Fx3DWorldAction.PATCH && prev.namespace == env.namespace && prevSlot == slot) {
                        iter.remove()
                        pendingQueue.addLast(
                            prev.copy(
                                vars = prev.vars + env.vars,
                                hasWorldPos = env.hasWorldPos || prev.hasWorldPos,
                                worldX = if (env.hasWorldPos) env.worldX else prev.worldX,
                                worldY = if (env.hasWorldPos) env.worldY else prev.worldY,
                                worldZ = if (env.hasWorldPos) env.worldZ else prev.worldZ,
                                activeHoldMs = if (env.activeHoldMs > 0) env.activeHoldMs else prev.activeHoldMs
                            )
                        )
                        return
                    }
                }
            }
            if (pendingQueue.size >= MAX_PENDING_QUEUE) {
                if (env.action != Fx3DWorldAction.PUSH) {
                    val victim = pendingQueue.firstOrNull { it.action == Fx3DWorldAction.PUSH }
                    if (victim != null) pendingQueue.remove(victim) else pendingQueue.pollFirst()
                } else {
                    pendingQueue.pollFirst()
                }
            }
            pendingQueue.addLast(env)
        }
    }

    fun pumpQueueAndLifecycle(nowMs: Double = readMonotonicNowMs()) {
        var processed = 0
        while (processed < MAX_CONSUME_PER_FRAME) {
            val next = synchronized(pendingQueue) { pendingQueue.pollFirst() } ?: break
            applyEnvelopeNow(next, nowMs)
            processed++
        }
        pruneExpired(nowMs)
    }

    fun clearAll() {
        synchronized(pendingQueue) { pendingQueue.clear() }
        activeEffects.clear()
        frameDrawBuckets.clear()
        circuitBreaker.reset()
    }

    fun clearByOwnerNamespace(namespace: String) {
        val clean = namespace.trim()
        if (clean.isEmpty()) return
        activeEffects.removeIf { it.env.namespace == clean }
    }

    fun activeCount(): Int = activeEffects.size

    fun activeSnapshotsForTest(): List<ActiveWorldEffect> = activeEffects.toList()

    fun collectStats(): Map<String, Any?> = linkedMapOf(
        "activeWorldEffects" to activeEffects.size,
        "pendingQueue" to pendingQueue.size,
        "framesRendered" to framesRendered.get(),
        "shapesSubmitted" to shapesSubmitted.get(),
        "culledByFrustum" to culledByFrustum.get(),
        "lastRenderUs" to lastRenderUs,
        "maxRenderUs" to maxRenderUs,
        "circuitTripped" to circuitBreaker.isTripped
    )

    private fun applyEnvelopeNow(env: Fx3DWorldEnvelope, nowMs: Double) {
        val targetSlot = env.slotId.ifEmpty { env.key }
        when (env.action) {
            Fx3DWorldAction.CLEAR -> {
                activeEffects.removeIf { inst ->
                    inst.env.namespace == env.namespace &&
                        (env.group.isEmpty() || env.group == "*" || env.group == "default" || inst.env.group == env.group) &&
                        (targetSlot.isEmpty() || targetSlot == "*" || inst.resolvedKey == targetSlot || inst.env.slotId == targetSlot) &&
                        inst.env.priority <= env.priority
                }
            }
            Fx3DWorldAction.DEACTIVATE -> {
                for (inst in activeEffects) {
                    if (inst.env.namespace == env.namespace &&
                        (env.group.isEmpty() || env.group == "*" || inst.env.group == env.group) &&
                        (targetSlot.isEmpty() || targetSlot == "*" || inst.resolvedKey == targetSlot || inst.env.slotId == targetSlot) &&
                        inst.env.priority <= env.priority &&
                        (env.includeOnce || inst.env.lifeMode != Fx3DWorldLifeMode.TIMED) &&
                        inst.forceDeactivatedAtMs.isNaN()
                    ) {
                        inst.forceDeactivatedAtMs = nowMs
                        if (env.fadeOutMs > 0) {
                            inst.env = inst.env.copy(fadeOutMs = env.fadeOutMs)
                        }
                    }
                }
            }
            Fx3DWorldAction.PATCH -> {
                if (targetSlot.isEmpty()) return
                val hit = activeEffects.firstOrNull {
                    it.env.namespace == env.namespace && (it.resolvedKey == targetSlot || it.env.slotId == targetSlot)
                } ?: return
                hit.applyPatch(env, nowMs)
            }
            Fx3DWorldAction.PUSH -> {
                if (env.shapes.isEmpty()) return
                val resolvedKey = targetSlot.ifEmpty {
                    if (env.lifeMode == Fx3DWorldLifeMode.ACTIVE || env.lifeMode == Fx3DWorldLifeMode.PERSISTENT) {
                        "auto:${env.group}"
                    } else {
                        ""
                    }
                }
                val existing = if (resolvedKey.isNotEmpty()) {
                    activeEffects.firstOrNull { it.env.namespace == env.namespace && it.resolvedKey == resolvedKey }
                } else {
                    null
                }
                if (existing != null) {
                    val nextBorn = if (env.restart) nowMs else existing.bornMs
                    existing.env = env
                    existing.lastRenewMs = nowMs
                    existing.forceDeactivatedAtMs = Double.NaN
                    existing.maxExtentRadius = computeMaxExtent(env)
                    existing.applyPatch(env, nowMs)
                    if (env.restart) {
                        activeEffects.remove(existing)
                        activeEffects.add(ActiveWorldEffect(env, resolvedKey, nextBorn, nowMs))
                    }
                    return
                }

                // 玩家级与全局配额淘汰
                if (env.tier == "player" || env.namespace.startsWith("u:")) {
                    val sameNs = activeEffects.filter { it.env.namespace == env.namespace }
                    if (sameNs.size >= Fx3DWorldConstants.PLAYER_NAMESPACE_MAX_ACTIVE) {
                        sameNs.minByOrNull { it.bornMs }?.let { activeEffects.remove(it) }
                    }
                }
                if (activeEffects.size >= Fx3DWorldConstants.SYSTEM_TOTAL_MAX_ACTIVE) {
                    val lowest = activeEffects.minWithOrNull(compareBy<ActiveWorldEffect> { it.env.priority }.thenBy { it.bornMs })
                    if (lowest != null && lowest.env.priority <= env.priority) {
                        activeEffects.remove(lowest)
                    } else {
                        return
                    }
                }

                activeEffects.add(ActiveWorldEffect(env, resolvedKey, nowMs, nowMs))
            }
        }
    }

    private fun computeEnvelopeAlpha(inst: ActiveWorldEffect, nowMs: Double): Pair<Float, Float> {
        val env = inst.env
        val ageMs = max(0.0, nowMs - inst.bornMs)
        val fadeStartMs = when {
            !inst.forceDeactivatedAtMs.isNaN() -> inst.forceDeactivatedAtMs - inst.bornMs
            env.lifeMode == Fx3DWorldLifeMode.PERSISTENT -> Double.POSITIVE_INFINITY
            env.lifeMode == Fx3DWorldLifeMode.ACTIVE -> (inst.lastRenewMs - inst.bornMs) + env.activeHoldMs.toDouble()
            else -> env.stayMs.toDouble()
        }
        val totalSpan = if (fadeStartMs.isInfinite()) 3000.0 else max(100.0, fadeStartMs + env.fadeOutMs.toDouble())
        val progress = (ageMs / totalSpan).toFloat().coerceIn(0f, 1f)

        val inFactor = if (env.fadeInMs > 0 && ageMs < env.fadeInMs) {
            (ageMs / env.fadeInMs.toDouble()).toFloat().coerceIn(0f, 1f)
        } else {
            1f
        }
        if (ageMs < fadeStartMs) return inFactor to progress
        if (env.fadeOutMs <= 0) return -1f to 1f
        val outProg = ((ageMs - fadeStartMs) / env.fadeOutMs.toDouble()).toFloat()
        if (outProg >= 1f) return -1f to 1f
        return (inFactor * (1f - outProg)).coerceIn(0f, 1f) to progress
    }

    private fun pruneExpired(nowMs: Double) {
        if (activeEffects.isEmpty()) return
        val iter = activeEffects.iterator()
        while (iter.hasNext()) {
            val (alpha, _) = computeEnvelopeAlpha(iter.next(), nowMs)
            if (alpha < 0f) iter.remove()
        }
    }

    private fun computeMaxExtent(env: Fx3DWorldEnvelope): Double {
        var maxR = 1.0
        for (s in env.shapes) {
            val ext = max(s.radius, s.height) + max(kotlin.math.abs(s.offsetX), max(kotlin.math.abs(s.offsetY), kotlin.math.abs(s.offsetZ))) + 1.0f
            if (ext > maxR) maxR = ext.toDouble()
        }
        return maxR
    }

    private fun onClientLoggingOut(@Suppress("UNUSED_PARAMETER") event: ClientPlayerNetworkEvent.LoggingOut) {
        clearAll()
    }

    private fun onRenderLevelStage(event: RenderLevelStageEvent) {
        if (event.stage != RenderLevelStageEvent.Stage.AFTER_PARTICLES) return
        if (!Fx3DConfig.world3DEnabled || circuitBreaker.isTripped) return
        val mc = Minecraft.getInstance() ?: return
        val level = mc.level ?: return

        val t0Ns = readMonotonicNowNano()
        val nowMs = (t0Ns - baseNanoOrigin) / 1_000_000.0
        pumpQueueAndLifecycle(nowMs)
        if (activeEffects.isEmpty()) return

        val dimStr = level.dimension().location().toString()
        val camPos = event.camera.position
        val partialTick = event.partialTick
        val frustum = event.frustum
        val bufferSource = mc.renderBuffers().bufferSource()

        frameDrawBuckets.values.forEach { it.clear() }
        var queuedCount = 0

        for (i in activeEffects.indices) {
            val inst = activeEffects[i]
            val env = inst.env
            if (env.dimension.isNotEmpty() && env.dimension != dimStr) continue

            // 解析实体平滑位置或固定世界位置
            var wx = inst.lastX
            var wy = inst.lastY
            var wz = inst.lastZ
            if (env.followEntityUuid.isNotEmpty()) {
                if (NativeWorld3DBatchRenderer.resolveEntityInterpolatedPos(env.followEntityUuid, partialTick, entityPosScratch)) {
                    wx = entityPosScratch[0] + env.offsetX
                    wy = entityPosScratch[1] + env.offsetY
                    wz = entityPosScratch[2] + env.offsetZ
                    inst.lastX = wx; inst.lastY = wy; inst.lastZ = wz
                    inst.hasLastPos = true
                } else if (!inst.hasLastPos) {
                    continue
                }
            } else if (!inst.hasLastPos) {
                continue
            } else {
                wx = env.worldX + env.offsetX
                wy = env.worldY + env.offsetY
                wz = env.worldZ + env.offsetZ
            }

            val dx = wx - camPos.x
            val dy = wy - camPos.y
            val dz = wz - camPos.z
            if (dx * dx + dy * dy + dz * dz > (env.maxDistance * env.maxDistance).toDouble()) continue

            val rBound = inst.maxExtentRadius
            if (!frustum.isVisible(AABB(wx - rBound, wy - rBound, wz - rBound, wx + rBound, wy + rBound, wz + rBound))) {
                culledByFrustum.incrementAndGet()
                continue
            }

            val (envAlpha, progress) = computeEnvelopeAlpha(inst, nowMs)
            if (envAlpha <= 0.004f) continue
            inst.tracks.step(nowMs)
            val ageSec = (max(0.0, nowMs - inst.bornMs) * 0.001).toFloat()

            for (sIdx in env.shapes.indices) {
                val sh = env.shapes[sIdx]
                val shAlpha = (envAlpha * inst.readVarOrTrack(sh.alphaVar, sh.alpha)).coerceIn(0f, 1f)
                if (shAlpha <= 0.004f) continue
                val shRadius = inst.readVarOrTrack(sh.radiusVar, sh.radius).coerceAtLeast(0.05f)
                val rt = NativeWorld3DBatchRenderer.resolveWorldRenderType(sh.texture, sh.blendMode, sh.seeThrough)
                val bucket = frameDrawBuckets.getOrPut(rt) { ArrayList(16) }
                bucket.add(
                    QueuedShapeDraw(
                        inst = inst,
                        shape = sh,
                        relX = (dx + sh.offsetX).toFloat(),
                        relY = (dy + sh.offsetY).toFloat(),
                        relZ = (dz + sh.offsetZ).toFloat(),
                        ageSec = ageSec,
                        lifeProgress = progress,
                        effAlpha = shAlpha,
                        effRadius = shRadius
                    )
                )
                queuedCount++
            }
        }

        if (queuedCount == 0) return

        val poseStack: PoseStack = event.poseStack
        PoseStackWatermark.runGuarded(poseStack, circuitBreaker, "fx3d.world.batch") {
            for ((rt, draws) in frameDrawBuckets) {
                if (draws.isEmpty()) continue
                val vc = bufferSource.getBuffer(rt)
                for (dIdx in draws.indices) {
                    val d = draws[dIdx]
                    val sh = d.shape
                    val rx = Math.toRadians(sh.tiltXDeg.toDouble()).toFloat()
                    val ry = Math.toRadians(sh.tiltYDeg.toDouble()).toFloat() + d.ageSec * sh.speed
                    val rz = Math.toRadians(sh.tiltZDeg.toDouble()).toFloat()
                    when (sh.kind) {
                        Fx3DShapeKind.RING -> NativeWorld3DBatchRenderer.emitRing(
                            poseStack, vc, d.relX, d.relY, d.relZ, rx, ry, rz,
                            d.effRadius, sh.width, sh.segments, sh.colorRgb, d.effAlpha
                        )
                        Fx3DShapeKind.BEAM -> NativeWorld3DBatchRenderer.emitBeam(
                            poseStack, vc, d.relX, d.relY, d.relZ, rx, ry, rz,
                            sh.height, sh.width, sh.colorRgb, d.effAlpha
                        )
                        Fx3DShapeKind.HELIX -> NativeWorld3DBatchRenderer.emitHelix(
                            poseStack, vc, d.relX, d.relY, d.relZ, rx, ry, rz,
                            d.effRadius, sh.height, sh.width, sh.segments, sh.turns, sh.colorRgb, d.effAlpha
                        )
                        Fx3DShapeKind.SPHERE -> NativeWorld3DBatchRenderer.emitSphere(
                            poseStack, vc, d.relX, d.relY, d.relZ, rx, ry, rz,
                            d.effRadius, sh.segments, sh.colorRgb, d.effAlpha
                        )
                        Fx3DShapeKind.SHOCKWAVE -> {
                            val curR = d.effRadius * (sh.expandFromRatio + (1f - sh.expandFromRatio) * d.lifeProgress)
                            val waveAlpha = d.effAlpha * (1f - d.lifeProgress * 0.55f)
                            NativeWorld3DBatchRenderer.emitShockwaveDome(
                                poseStack, vc, d.relX, d.relY, d.relZ, rx, ry, rz,
                                curR, sh.width, sh.segments, sh.colorRgb, waveAlpha
                            )
                        }
                        Fx3DShapeKind.POLY_RING -> NativeWorld3DBatchRenderer.emitPolygonRing(
                            poseStack, vc, d.relX, d.relY, d.relZ, rx, ry, rz,
                            d.effRadius, sh.width, sh.polySides, sh.starStep, sh.colorRgb, d.effAlpha
                        )
                        Fx3DShapeKind.POINT_INSTANCE -> NativeWorld3DBatchRenderer.emitPointInstances(
                            poseStack, vc, d.relX, d.relY, d.relZ, rx, ry, rz,
                            d.effRadius, sh.width * 2.0f, sh.pointCount, sh.seed,
                            sh.pointShape, d.ageSec, sh.speed, sh.colorRgb, d.effAlpha
                        )
                    }
                }
                bufferSource.endBatch(rt)
            }
        }

        framesRendered.incrementAndGet()
        shapesSubmitted.addAndGet(queuedCount.toLong())
        val dtNs = max(0L, System.nanoTime() - t0Ns)
        val dtUs = dtNs / 1_000L
        lastRenderUs = dtUs
        if (dtUs > maxRenderUs) maxRenderUs = dtUs

        val bus = ControlBusHolder.currentOrNull()
        val win = telemetryWindow
        if (bus != null && win != null && !bus.isQuarantined && win.isActive) {
            runCatching { bus.withDirectCore(win) { it.recordSampleNanos("fx3d.world", dtNs) } }
        }
    }
}
