// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.scene

import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.bus.CoreFrameClockView
import dev.epiphy.api.bus.CorePrimitiveTarget
import dev.epiphy.api.bus.CoreTelemetryWriteView
import dev.epiphy.api.bus.DirectCoreWindow
import dev.epiphy.api.bus.InternalModuleCredential
import dev.epiphy.api.bus.WindowRequest
import dev.epiphy.api.bus.withDirectCore
import dev.epiphy.api.math.FloatPair
import dev.epiphy.api.math.PlaneRayProjector
import dev.epiphy.api.spec.EpiphyProtocolSpec
import dev.epiphy.api.track.SceneTrackSpec
import dev.epiphy.api.track.SceneVarValue
import dev.epiphy.api.track.TrackInterpolator
import dev.epiphy.client.util.PoseStackWatermark
import dev.epiphy.client.util.RenderFaultCircuitBreaker
import dev.epiphy.client.util.withPose
import dev.epiphy.core.network.EpiphyNetwork
import dev.epiphy.core.world.LevelLookup
import dev.epiphy.surface2d.EpiphySurface2DMod
import dev.epiphy.surface2d.client.EpiphySurface2DClientBootstrap
import dev.epiphy.surface2d.client.hook.GuiInterceptionHooks
import dev.epiphy.surface2d.client.text.NativeTextBatchEngine
import dev.epiphy.surface2d.client.world.WorldPlaneInteraction
import dev.epiphy.surface2d.common.Surface2DBinaryCodec
import dev.epiphy.surface2d.common.Surface2DConstants
import dev.epiphy.surface2d.common.Surface2DFrameEnvelope
import dev.epiphy.surface2d.common.SurfaceAction
import dev.epiphy.surface2d.common.SurfaceCachePolicy
import dev.epiphy.surface2d.common.SurfaceCarrier
import dev.epiphy.surface2d.common.SurfaceLifeMode
import dev.epiphy.surface2d.common.WorldPlaneClickPayload
import dev.epiphy.surface2d.config.Surface2DConfig
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen
import net.minecraft.world.inventory.Slot
import net.minecraft.world.phys.AABB
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.client.event.InputEvent
import net.minecraftforge.client.event.RenderGuiEvent
import net.minecraftforge.client.event.RenderLevelStageEvent
import net.minecraftforge.eventbus.api.IEventBus
import net.minecraftforge.registries.ForgeRegistries
import org.joml.Matrix4f
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ThreadLocalRandom
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * `epiphy-surface2d` 客户端全载体合成引擎（覆盖 `screen`、`gui`、`slot` 与 `world_plane` 四大载体）。
 *
 * 工作机制：
 * 1. 通过 `epiphy:main` 子通道或本地直投接收 [Surface2DFrameEnvelope]，在有界待处理队列中对尚未消费的同 `namespace + slotId` 增量 `PATCH` 原地合并 `vars`；
 * 2. 维护 `(namespace, key)` 哈希索引 `activeBySlot` 与预构建 `sourceVar -> List<SceneTrackSpec>` 映射，使增量 `PATCH` 查找与轨道更新均为 `O(1)`；
 * 3. 通过控制总线签发的 [DirectCoreWindow] 直接采用无装箱 `try / catch` 读取帧时钟并写入采样指标，在连续渲染异常触发熔断时经 `bus.signal (op="trip")` 上报总线；
 * 4. 分别在 `RenderGuiEvent.Pre / Post`、[GuiInterceptionHooks] 四相位夹心回调与 `RenderLevelStageEvent` 中完成各载体绘制。
 *
 * 已知边界：
 * - 单屏并发活跃实例上限为 [MAX_ACTIVE_OVERLAYS]（单个玩家命名空间 `u:*` 上限为 [MAX_PLAYER_NAMESPACE_OVERLAYS]）；
 * - 语义分层：`priority` 控制并发上限淘汰与 `CLEAR/DEACTIVATE` 清除门限，`renderPriority` 控制绘制先后及是否越过原版 HUD（`>= 100` 进入 `RenderGuiEvent.Post`），两者相互独立；
 * - 当单帧累计 CPU 提交耗时超过 `Surface2DConfig.surface2DFrameBudgetMs` 紧急保护阈值时，跳过当帧剩余低优先级（`priority <= 2`）条目以防主线程阻塞。
 */
object Surface2DClientEngine : GuiInterceptionHooks.ContainerPassListener, GuiInterceptionHooks.GeneralScreenPassListener {

    const val MAX_ACTIVE_OVERLAYS: Int = 120
    const val MAX_PLAYER_NAMESPACE_OVERLAYS: Int = 16
    const val MAX_PENDING_QUEUE: Int = 256
    const val MAX_CONSUME_PER_FRAME: Int = 64
    const val ABOVE_VANILLA_HUD_PRIORITY: Int = 100

    private val NUMERIC_NORMALIZE_REGEX = Regex("""\d+(?:\.\d+)?""")

    private data class SlotIndexKey(
        val namespace: String,
        val key: String
    )

    class ActiveSurfaceInstance(
        var env: Surface2DFrameEnvelope,
        val resolvedKey: String,
        val bornMs: Double,
        var lastRenewMs: Double,
        var rx: Float,
        var ry: Float,
        var angleDeg: Float,
        var scale: Float
    ) {
        val vars = LinkedHashMap<String, SceneVarValue>(env.vars)
        val tracks = TrackInterpolator()
        private var tracksBySourceVar: Map<String, List<SceneTrackSpec>> = emptyMap()
        var revision: Long = 1L
        var textCompiled: RichTextLayoutCompiler.CompiledRichTextBlock? = null
        var compiledForScreenW: Int = -1
        var cachedNodeBounds: Surface2DPrimitiveRenderer.Bounds2D = Surface2DPrimitiveRenderer.estimateNodeTreeBounds(env.nodes)
        var forceDeactivatedAtMs: Double = Double.NaN
        var drawErrors: Int = 0
        var hovered: Boolean = false
        var hoverLocalX: Float = 0f
        var hoverLocalY: Float = 0f

        fun refreshNodeBounds() {
            cachedNodeBounds = Surface2DPrimitiveRenderer.estimateNodeTreeBounds(env.nodes)
        }

        init {
            rebuildTracks()
        }

        fun rebuildTracks() {
            if (env.tracks.isEmpty()) {
                tracksBySourceVar = emptyMap()
                return
            }
            val srcMap = LinkedHashMap<String, MutableList<SceneTrackSpec>>()
            for (spec in env.tracks) {
                srcMap.computeIfAbsent(spec.sourceVar) { ArrayList(2) }.add(spec)
                val initVal = if (spec.mode == TrackInterpolator.Mode.IMPULSE) {
                    0.0
                } else {
                    vars[spec.sourceVar]?.asDoubleOr(0.0) ?: 0.0
                }
                tracks.defineChannel(spec.toChannelState(initVal))
            }
            tracksBySourceVar = srcMap
        }

        fun applyVarPatch(incomingVars: Map<String, SceneVarValue>, nowMs: Double) {
            if (incomingVars.isEmpty()) return
            for ((k, v) in incomingVars) {
                val prev = vars.put(k, v)
                val linked = tracksBySourceVar[k]
                if (linked != null) {
                    for (spec in linked) {
                        if (spec.mode == TrackInterpolator.Mode.IMPULSE && v is SceneVarValue.Text) {
                            if (prev != v) {
                                tracks.updateTarget(spec.channelName, tracks.getValue(spec.channelName, 0.0) + 1.0)
                            }
                        } else {
                            tracks.updateTarget(spec.channelName, v.asDoubleOr(0.0))
                        }
                    }
                }
            }
            lastRenewMs = nowMs
            revision++
        }
    }

    private val pendingQueue = ConcurrentLinkedDeque<Surface2DFrameEnvelope>()
    private val activeInstances = ArrayList<ActiveSurfaceInstance>(32)
    private val activeBySlot = HashMap<SlotIndexKey, ActiveSurfaceInstance>(32)
    private val screenInstances = ArrayList<ActiveSurfaceInstance>(24)
    private val guiInstances = ArrayList<ActiveSurfaceInstance>(8)
    private val slotInstances = ArrayList<ActiveSurfaceInstance>(8)
    private val worldPlaneInstances = ArrayList<ActiveSurfaceInstance>(8)
    private var carrierBucketsDirty: Boolean = false
    private var spreadCursor: Int = 0
    private val scratchOrientMat = Matrix4f()

    private var clockWindow: DirectCoreWindow<CoreFrameClockView>? = null
    private var telemetryWindow: DirectCoreWindow<CoreTelemetryWriteView>? = null
    private var moduleCredential: InternalModuleCredential? = null
    private val baseNanoOrigin: Long = System.nanoTime()

    val circuitBreaker = RenderFaultCircuitBreaker(
        module = "EpiphySurface2D",
        channelTag = "Surface2DCompositor",
        tripThreshold = 8,
        warnRateLimitMs = 5_000L,
        onTripCallback = ::onCompositorTripped
    )

    fun initClient(forgeBus: IEventBus) {
        bindControlBusWindows()
        EpiphyNetwork.registerS2CHandler(Surface2DConstants.SUBCHANNEL_S2C_FRAME) { _, payload ->
            try {
                enqueueEnvelope(Surface2DBinaryCodec.decodeFrame(payload))
            } catch (_: Throwable) {
                // 非法或版本不匹配网络帧直接丢弃
            }
        }
        GuiInterceptionHooks.registerListener(this)
        GuiInterceptionHooks.registerScreenListener(this)

        forgeBus.addListener(::onRenderGuiPre)
        forgeBus.addListener(::onRenderGuiPost)
        forgeBus.addListener(::onRenderLevelStage)
        forgeBus.addListener(::onInteractionKeyTriggered)
        forgeBus.addListener(::onClientLoggingOut)
    }

    private fun onClientLoggingOut(@Suppress("UNUSED_PARAMETER") event: ClientPlayerNetworkEvent.LoggingOut) {
        clearAll()
    }

    private fun indexInstance(inst: ActiveSurfaceInstance) {
        if (inst.resolvedKey.isNotEmpty()) {
            activeBySlot[SlotIndexKey(inst.env.namespace, inst.resolvedKey)] = inst
        }
        if (inst.env.slotId.isNotEmpty() && inst.env.slotId != inst.resolvedKey) {
            activeBySlot[SlotIndexKey(inst.env.namespace, inst.env.slotId)] = inst
        }
    }

    private fun unindexInstance(inst: ActiveSurfaceInstance) {
        if (inst.resolvedKey.isNotEmpty()) {
            activeBySlot.remove(SlotIndexKey(inst.env.namespace, inst.resolvedKey), inst)
        }
        if (inst.env.slotId.isNotEmpty() && inst.env.slotId != inst.resolvedKey) {
            activeBySlot.remove(SlotIndexKey(inst.env.namespace, inst.env.slotId), inst)
        }
    }

    private fun ensureCarrierBucketsFresh() {
        if (!carrierBucketsDirty) return
        carrierBucketsDirty = false
        screenInstances.clear()
        guiInstances.clear()
        slotInstances.clear()
        worldPlaneInstances.clear()
        for (i in activeInstances.indices) {
            val inst = activeInstances[i]
            when (inst.env.surface) {
                SurfaceCarrier.SCREEN -> screenInstances.add(inst)
                SurfaceCarrier.GUI -> guiInstances.add(inst)
                SurfaceCarrier.SLOT -> slotInstances.add(inst)
                SurfaceCarrier.WORLD_PLANE -> worldPlaneInstances.add(inst)
            }
        }
    }

    fun bindControlBusWindows() {
        val bus = ControlBusHolder.currentOrNull() ?: return
        if (bus.isQuarantined) return
        try {
            if (moduleCredential == null) {
                moduleCredential = bus.issueModuleCredential(EpiphySurface2DMod.ID)
            }
            if (clockWindow == null || clockWindow?.isActive != true) {
                clockWindow = bus.requestDirectWindow(
                    WindowRequest(
                        featureId = "surface2d.compositor_clock",
                        ownerModuleId = EpiphySurface2DMod.ID,
                        targetPrimitive = CorePrimitiveTarget.FRAME_CLOCK,
                        reason = "Read shared monotonic clock per render frame without lock contention"
                    ),
                    CoreFrameClockView::class.java
                )
            }
            if (telemetryWindow == null || telemetryWindow?.isActive != true) {
                telemetryWindow = bus.requestDirectWindow(
                    WindowRequest(
                        featureId = "surface2d.compositor_telemetry",
                        ownerModuleId = EpiphySurface2DMod.ID,
                        targetPrimitive = CorePrimitiveTarget.TELEMETRY_WRITE,
                        reason = "Record per-frame 2D scene compositor CPU submission duration"
                    ),
                    CoreTelemetryWriteView::class.java
                )
            }
        } catch (_: Throwable) {
            // 总线尚未初始化或处于受限态时保持本地回退
        }
    }

    fun readMonotonicNowNano(): Long {
        val bus = ControlBusHolder.currentOrNull()
        val win = clockWindow
        if (bus != null && win != null && !bus.isQuarantined && win.isActive) {
            return try {
                bus.withDirectCore(win) { it.nowNano() }
            } catch (_: Throwable) {
                System.nanoTime()
            }
        }
        return System.nanoTime()
    }

    fun readMonotonicNowMs(): Double = (readMonotonicNowNano() - baseNanoOrigin) / 1_000_000.0

    private fun recordCompositorNanos(durationNs: Long) {
        val bus = ControlBusHolder.currentOrNull()
        val win = telemetryWindow
        if (bus != null && win != null && !bus.isQuarantined && win.isActive) {
            try {
                bus.withDirectCore(win) { it.recordSampleNanos("surface2d.compositor", durationNs) }
            } catch (_: Throwable) {
                // 遥测窗口撤销时不中断渲染主流程
            }
        }
    }

    private fun onCompositorTripped() {
        val bus = ControlBusHolder.currentOrNull() ?: return
        val cred = moduleCredential ?: return
        try {
            bus.emitModuleSignal(
                credential = cred,
                op = "trip",
                target = "surface2d.hud",
                params = mapOf("channel" to "Surface2DCompositor", "suspend" to false)
            )
        } catch (_: Throwable) {
        }
    }

    fun enqueueEnvelope(env: Surface2DFrameEnvelope) {
        synchronized(pendingQueue) {
            if (env.action == SurfaceAction.PATCH && env.slotId.isNotEmpty()) {
                val iter = pendingQueue.descendingIterator()
                while (iter.hasNext()) {
                    val prev = iter.next()
                    if (prev.namespace == env.namespace && prev.slotId == env.slotId && prev.action == SurfaceAction.PATCH) {
                        iter.remove()
                        pendingQueue.addLast(prev.copy(vars = prev.vars + env.vars, activeHoldMs = env.activeHoldMs))
                        return
                    }
                }
            }
            while (pendingQueue.size >= MAX_PENDING_QUEUE) {
                pendingQueue.pollFirst()
            }
            pendingQueue.addLast(env)
        }
    }

    fun pumpQueueAndLifecycle(nowMs: Double = readMonotonicNowMs(), screenW: Int = 960, font: Font? = null) {
        var processed = 0
        while (processed < MAX_CONSUME_PER_FRAME) {
            val next = synchronized(pendingQueue) { pendingQueue.pollFirst() } ?: break
            applyEnvelopeNow(next, nowMs, screenW, font)
            processed++
        }
        pruneExpiredInstances(nowMs)
    }

    fun clearAll() {
        synchronized(pendingQueue) { pendingQueue.clear() }
        activeInstances.clear()
        activeBySlot.clear()
        screenInstances.clear()
        guiInstances.clear()
        slotInstances.clear()
        worldPlaneInstances.clear()
        carrierBucketsDirty = false
        circuitBreaker.reset()
    }

    fun clearByOwnerNamespace(namespace: String) {
        val clean = namespace.trim()
        if (clean.isEmpty()) return
        var removed = false
        val iter = activeInstances.iterator()
        while (iter.hasNext()) {
            val inst = iter.next()
            if (inst.env.namespace == clean) {
                unindexInstance(inst)
                iter.remove()
                removed = true
            }
        }
        if (removed) {
            carrierBucketsDirty = true
        }
    }

    fun activeCount(): Int = activeInstances.size

    fun activeSnapshotsForTest(): List<ActiveSurfaceInstance> = activeInstances.toList()

    private fun applyEnvelopeNow(env: Surface2DFrameEnvelope, nowMs: Double, screenW: Int, font: Font?) {
        when (env.action) {
            SurfaceAction.CLEAR -> {
                val targetSlot = env.slotId.ifEmpty { env.key }
                var removed = false
                val iter = activeInstances.iterator()
                while (iter.hasNext()) {
                    val inst = iter.next()
                    if (inst.env.namespace == env.namespace &&
                        (env.group.isEmpty() || env.group == "default" || inst.env.group == env.group) &&
                        (targetSlot.isEmpty() || inst.resolvedKey == targetSlot || inst.env.slotId == targetSlot) &&
                        inst.env.priority <= env.priority
                    ) {
                        unindexInstance(inst)
                        iter.remove()
                        removed = true
                    }
                }
                if (removed) {
                    carrierBucketsDirty = true
                }
            }
            SurfaceAction.DEACTIVATE -> {
                val targetSlot = env.slotId.ifEmpty { env.key }
                for (inst in activeInstances) {
                    if (inst.env.namespace == env.namespace &&
                        (env.group.isEmpty() || inst.env.group == env.group) &&
                        (targetSlot.isEmpty() || inst.resolvedKey == targetSlot || inst.env.slotId == targetSlot) &&
                        inst.env.priority <= env.priority &&
                        inst.forceDeactivatedAtMs.isNaN()
                    ) {
                        inst.forceDeactivatedAtMs = nowMs
                        if (env.fadeMs > 0) {
                            inst.env = inst.env.copy(fadeMs = env.fadeMs)
                        }
                    }
                }
            }
            SurfaceAction.PATCH -> {
                val targetSlot = env.slotId.ifEmpty { env.key }
                if (targetSlot.isEmpty()) return
                val hit = activeBySlot[SlotIndexKey(env.namespace, targetSlot)] ?: return
                hit.applyVarPatch(env.vars, nowMs)
                if (env.activeHoldMs > 0) {
                    hit.env = hit.env.copy(activeHoldMs = env.activeHoldMs)
                }
            }
            SurfaceAction.PUSH -> applyPushEnvelope(env, nowMs, screenW, font)
        }
    }

    private fun applyPushEnvelope(env: Surface2DFrameEnvelope, nowMs: Double, screenW: Int, font: Font?) {
        val resolvedKey = computeDedupeKey(env)
        val existing = if (resolvedKey.isNotEmpty()) {
            activeBySlot[SlotIndexKey(env.namespace, resolvedKey)]
        } else {
            null
        }

        if (existing != null) {
            val prevBorn = if (env.restart) nowMs else existing.bornMs
            val nextPos = if (env.movable) resolveScreenPosition(env) else FloatPair.of(existing.rx, existing.ry)
            val nextAngle = if (env.movable) env.angleDeg else existing.angleDeg
            unindexInstance(existing)
            existing.env = env
            existing.rx = nextPos.first
            existing.ry = nextPos.second
            existing.angleDeg = nextAngle
            existing.scale = env.scale
            existing.lastRenewMs = nowMs
            existing.forceDeactivatedAtMs = Double.NaN
            existing.refreshNodeBounds()
            existing.rebuildTracks()
            existing.applyVarPatch(env.vars, nowMs)
            existing.textCompiled = if (env.title.isNotEmpty() || env.sub.isNotEmpty()) {
                RichTextLayoutCompiler.compileEnvelopeText(env, font, screenW)
            } else {
                null
            }
            existing.compiledForScreenW = screenW
            if (env.restart) {
                activeInstances.remove(existing)
                val restarted = ActiveSurfaceInstance(env, resolvedKey, prevBorn, nowMs, nextPos.first, nextPos.second, nextAngle, env.scale).also {
                    it.textCompiled = existing.textCompiled
                    it.compiledForScreenW = screenW
                }
                activeInstances.add(restarted)
                indexInstance(restarted)
            } else {
                indexInstance(existing)
            }
            carrierBucketsDirty = true
            return
        }

        if (env.maxGroup > 0) {
            val sameGroup = activeInstances.filter { it.env.namespace == env.namespace && it.env.group == env.group }
            if (sameGroup.size >= env.maxGroup) {
                val victim = sameGroup.minWithOrNull(compareBy<ActiveSurfaceInstance> { it.env.priority }.thenBy { it.bornMs })
                if (victim != null) {
                    unindexInstance(victim)
                    activeInstances.remove(victim)
                }
            }
        }

        if (env.namespace.startsWith("u:")) {
            val userItems = activeInstances.filter { it.env.namespace == env.namespace }
            if (userItems.size >= MAX_PLAYER_NAMESPACE_OVERLAYS) {
                userItems.minByOrNull { it.bornMs }?.let {
                    unindexInstance(it)
                    activeInstances.remove(it)
                }
            }
        }

        if (activeInstances.size >= MAX_ACTIVE_OVERLAYS) {
            val lowest = activeInstances.minWithOrNull(compareBy<ActiveSurfaceInstance> { it.env.priority }.thenBy { it.bornMs })
            if (lowest != null && lowest.env.priority <= env.priority) {
                unindexInstance(lowest)
                activeInstances.remove(lowest)
            } else {
                return
            }
        }

        val pos = resolveScreenPosition(env)
        val created = ActiveSurfaceInstance(
            env = env,
            resolvedKey = resolvedKey,
            bornMs = nowMs,
            lastRenewMs = nowMs,
            rx = pos.first,
            ry = pos.second,
            angleDeg = env.angleDeg,
            scale = env.scale
        )
        if (env.title.isNotEmpty() || env.sub.isNotEmpty()) {
            created.textCompiled = RichTextLayoutCompiler.compileEnvelopeText(env, font, screenW)
            created.compiledForScreenW = screenW
        }
        activeInstances.add(created)
        indexInstance(created)
        activeInstances.sortWith(compareBy<ActiveSurfaceInstance> { it.env.renderPriority }.thenBy { it.bornMs })
        carrierBucketsDirty = true
    }

    private fun computeDedupeKey(env: Surface2DFrameEnvelope): String {
        if (env.key.isNotEmpty()) return env.key
        if (env.slotId.isNotEmpty()) return env.slotId
        if (env.lifeMode == SurfaceLifeMode.ACTIVE && env.title.isNotEmpty()) {
            return if (env.normalizeKey) {
                "auto:" + env.group + ":" + env.title.replace(NUMERIC_NORMALIZE_REGEX, "#")
            } else {
                "auto:" + env.group + ":" + env.title
            }
        }
        return ""
    }

    private fun resolveScreenPosition(env: Surface2DFrameEnvelope): FloatPair {
        if (env.hasExplicitPos) return FloatPair.of(env.rx, env.ry)
        return when (env.posPreset) {
            "top" -> FloatPair.of(0.50f, 0.14f)
            "bottom" -> FloatPair.of(0.50f, 0.76f)
            "left" -> FloatPair.of(0.18f, 0.48f)
            "right" -> FloatPair.of(0.82f, 0.48f)
            "top_left" -> FloatPair.of(0.20f, 0.16f)
            "top_right" -> FloatPair.of(0.80f, 0.16f)
            "bottom_left" -> FloatPair.of(0.20f, 0.76f)
            "bottom_right" -> FloatPair.of(0.80f, 0.76f)
            "below_minimap" -> FloatPair.of(0.84f, 0.39f)
            "above_hotbar" -> FloatPair.of(0.50f, 0.77f)
            "left_hud" -> FloatPair.of(0.16f, 0.32f)
            "right_hud" -> FloatPair.of(0.84f, 0.54f)
            "edge" -> sampleSafePosition(env, edgeOnly = true)
            "spread", "random" -> sampleSafePosition(env, edgeOnly = false)
            else -> FloatPair.of(0.50f, 0.32f)
        }
    }

    private fun sampleSafePosition(env: Surface2DFrameEnvelope, edgeOnly: Boolean): FloatPair {
        val rng = ThreadLocalRandom.current()
        for (attempt in 0 until 14) {
            val rx: Float
            val ry: Float
            if (edgeOnly) {
                when (rng.nextInt(4)) {
                    0 -> { rx = 0.14f + rng.nextFloat() * 0.50f; ry = 0.09f + rng.nextFloat() * 0.14f }
                    1 -> { rx = 0.14f + rng.nextFloat() * 0.72f; ry = 0.68f + rng.nextFloat() * 0.10f }
                    2 -> { rx = 0.08f + rng.nextFloat() * 0.16f; ry = 0.16f + rng.nextFloat() * 0.58f }
                    else -> { rx = 0.76f + rng.nextFloat() * 0.16f; ry = 0.38f + rng.nextFloat() * 0.38f }
                }
            } else {
                spreadCursor = (spreadCursor + 1 + rng.nextInt(3)) % 11
                val cell = if (spreadCursor >= 3) spreadCursor + 1 else spreadCursor
                val col = cell % 4
                val row = cell / 4
                rx = 0.09f + col * 0.21f + rng.nextFloat() * 0.18f
                ry = 0.10f + row * 0.24f + rng.nextFloat() * 0.20f
            }

            if (env.avoidHud && isInHudForbiddenZone(rx, ry)) continue
            if (env.avoidOverlap) {
                val tooClose = activeInstances.any { other ->
                    other.env.surface == SurfaceCarrier.SCREEN &&
                        other.env.group == env.group &&
                        abs(other.rx - rx) < env.minSepX &&
                        abs(other.ry - ry) < env.minSepY
                }
                if (tooClose && attempt < 11) continue
            }
            return FloatPair.of(rx, ry)
        }
        return FloatPair.of(0.24f, 0.28f)
    }

    private fun isInHudForbiddenZone(rx: Float, ry: Float): Boolean {
        for (rect in EpiphyProtocolSpec.HUD_FORBIDDEN_PRESETS.values) {
            if (rx >= rect.x && rx <= rect.x + rect.w && ry >= rect.y && ry <= rect.y + rect.h) {
                return true
            }
        }
        return false
    }

    private class TimingPhaseScratch {
        var expired: Boolean = false
        var inFade: Boolean = false
        var fadeProgress: Float = 0f
        var visibleMainChars: Int = 0
        var visibleSubChars: Int = 0
        var showCursor: Boolean = false
    }

    private val timingScratch = TimingPhaseScratch()

    private fun evaluateTimingInto(inst: ActiveSurfaceInstance, nowMs: Double, out: TimingPhaseScratch): TimingPhaseScratch {
        val env = inst.env
        val ageMs = max(0.0, nowMs - inst.bornMs)
        val mainTotal = inst.textCompiled?.mainVisCount ?: 0
        val subTotal = inst.textCompiled?.subVisCount ?: 0
        val totalChars = mainTotal + subTotal

        val typeDoneMs = if (env.typewriter && totalChars > 0) {
            (totalChars * env.charMs).toDouble()
        } else {
            0.0
        }

        val visTotal = if (env.typewriter && ageMs < typeDoneMs) {
            (ageMs / env.charMs.coerceAtLeast(8)).toInt().coerceIn(0, totalChars)
        } else {
            totalChars
        }
        val visMain = min(mainTotal, visTotal)
        val visSub = max(0, visTotal - mainTotal)
        val showCursor = env.typewriter && ageMs < typeDoneMs && ((ageMs.toLong() / 90L) and 1L) == 0L

        val fadeDur = env.fadeMs.coerceAtLeast(1).toDouble()
        val fadeStartMs: Double = when {
            !inst.forceDeactivatedAtMs.isNaN() -> inst.forceDeactivatedAtMs - inst.bornMs
            env.lifeMode == SurfaceLifeMode.PERSISTENT || env.lifeMode == SurfaceLifeMode.SCREEN_SESSION -> Double.POSITIVE_INFINITY
            env.lifeMode == SurfaceLifeMode.ACTIVE -> (inst.lastRenewMs - inst.bornMs) + env.activeHoldMs.toDouble()
            else -> typeDoneMs + max(200.0, env.stayMs.toDouble())
        }

        out.visibleMainChars = visMain
        out.visibleSubChars = visSub
        if (ageMs < fadeStartMs) {
            out.expired = false
            out.inFade = false
            out.fadeProgress = 0f
            out.showCursor = showCursor
            return out
        }
        out.showCursor = false
        out.inFade = true
        if (env.fadeMs <= 0) {
            out.expired = true
            out.fadeProgress = 1f
            return out
        }
        val fp = ((ageMs - fadeStartMs) / fadeDur).toFloat()
        if (fp >= 1.0f) {
            out.expired = true
            out.fadeProgress = 1f
        } else {
            out.expired = false
            out.fadeProgress = fp.coerceIn(0f, 1f)
        }
        return out
    }

    private fun pruneExpiredInstances(nowMs: Double) {
        if (activeInstances.isEmpty()) return
        val activeScreen = try { Minecraft.getInstance()?.screen } catch (_: Throwable) { null }
        var removedAny = false
        val iter = activeInstances.iterator()
        while (iter.hasNext()) {
            val inst = iter.next()
            if (inst.drawErrors >= 2) {
                unindexInstance(inst)
                iter.remove()
                removedAny = true
                continue
            }
            if (inst.env.lifeMode == SurfaceLifeMode.SCREEN_SESSION && activeScreen == null) {
                unindexInstance(inst)
                iter.remove()
                removedAny = true
                continue
            }
            if (evaluateTimingInto(inst, nowMs, timingScratch).expired) {
                unindexInstance(inst)
                iter.remove()
                removedAny = true
            }
        }
        if (removedAny) {
            carrierBucketsDirty = true
        }
    }

    private fun onRenderGuiPre(event: RenderGuiEvent.Pre) {
        renderScreenPass(event.guiGraphics, isPostPass = false)
    }

    private fun onRenderGuiPost(event: RenderGuiEvent.Post) {
        renderScreenPass(event.guiGraphics, isPostPass = true)
    }

    private fun renderScreenPass(graphics: GuiGraphics, isPostPass: Boolean) {
        if (!Surface2DConfig.surface2DEnabled || circuitBreaker.isTripped) return
        val mc = Minecraft.getInstance() ?: return
        val screenW = graphics.guiWidth()
        val screenH = graphics.guiHeight()
        val font = mc.font
        val nowNs0 = readMonotonicNowNano()
        val nowMs = (nowNs0 - baseNanoOrigin) / 1_000_000.0

        if (!isPostPass) {
            pumpQueueAndLifecycle(nowMs, screenW, font)
        }
        ensureCarrierBucketsFresh()
        if (screenInstances.isEmpty()) return

        val guiOpen = mc.screen != null
        val budgetNs = (Surface2DConfig.surface2DFrameBudgetMs * 1_000_000.0).toLong()

        for (i in screenInstances.indices) {
            val inst = screenInstances[i]
            val env = inst.env
            val belongsPost = env.renderPriority >= ABOVE_VANILLA_HUD_PRIORITY
            if (belongsPost != isPostPass) continue
            if (guiOpen && !env.showInGui && env.nodes.isEmpty()) continue

            if (inst.textCompiled != null && inst.compiledForScreenW != screenW && env.wrap && env.maxWidth <= 0) {
                inst.textCompiled = RichTextLayoutCompiler.compileEnvelopeText(env, font, screenW)
                inst.compiledForScreenW = screenW
            }

            val elapsedNs = System.nanoTime() - nowNs0
            if (elapsedNs > budgetNs && env.priority <= 2) {
                continue
            }

            PoseStackWatermark.runGuarded(graphics.pose(), circuitBreaker, "screen:${inst.resolvedKey}") {
                renderSingleInstance2D(graphics, font, inst, nowMs, screenW.toFloat(), screenH.toFloat(), inWorldPlane = false)
            }
        }
        recordCompositorNanos(max(0L, System.nanoTime() - nowNs0))
    }

    private fun renderSingleInstance2D(
        graphics: GuiGraphics,
        font: Font?,
        inst: ActiveSurfaceInstance,
        nowMs: Double,
        screenW: Float,
        screenH: Float,
        inWorldPlane: Boolean
    ) {
        val phase = evaluateTimingInto(inst, nowMs, timingScratch)
        if (phase.expired) return

        val env = inst.env
        val ageMs = max(0.0, nowMs - inst.bornMs)
        inst.tracks.step(nowMs)

        if (phase.inFade && env.fadeStyle == "blink" && ((ageMs.toLong() / 55L) and 1L) == 1L) {
            return
        }

        var popMul = 1.0f
        if (!env.typewriter && ageMs < 70.0 && env.nodes.isEmpty()) {
            val u = (ageMs / 70.0).toFloat()
            popMul = 1.0f + sin(u * PI).toFloat() * 0.22f
        }
        val shrinkMul = if (phase.inFade && env.fadeStyle == "shrink") (1.0f - phase.fadeProgress * 0.65f) else 1.0f
        val effScale = (inst.scale * popMul * shrinkMul).coerceAtLeast(0.08f)

        var shakeDx = 0f
        var shakeDy = 0f
        var activeShakeAmp = env.shakeAmp.toDouble()
        if (env.shakeMode != "none" && env.shakeMode != "per_char" && env.shakeAmp > 0f) {
            val envFactor = when (env.shakeMode) {
                "decay" -> max(0.0, 1.0 - ageMs / max(300.0, env.stayMs.toDouble())).toFloat()
                "fade_in" -> min(1.0, ageMs / 600.0).toFloat()
                "pulse" -> 0.35f + 0.65f * abs(sin(ageMs * 0.008)).toFloat()
                else -> 1.0f
            }
            val amp = env.shakeAmp * envFactor
            activeShakeAmp = amp.toDouble()
            shakeDx = sin(ageMs * 0.071 + inst.bornMs * 0.01).toFloat() * amp
            shakeDy = cos(ageMs * 0.089 + inst.bornMs * 0.013).toFloat() * amp
        }

        var anchorX = if (inWorldPlane) env.ox else (inst.rx * screenW + env.ox)
        var anchorY = if (inWorldPlane) env.oy else (inst.ry * screenH + env.oy)

        val compiledText = inst.textCompiled
        if (!inWorldPlane && env.clampToScreen && compiledText != null && env.nodes.isEmpty()) {
            val rad = Math.toRadians(inst.angleDeg.toDouble())
            val c = abs(cos(rad)).toFloat()
            val s = abs(sin(rad)).toFloat()
            val hw = compiledText.blockWidthPx * 0.5f * effScale
            val hh = compiledText.blockHeightPx * 0.5f * effScale
            val aabbHalfW = hw * c + hh * s + 6f
            val aabbHalfH = hw * s + hh * c + 6f
            if (aabbHalfW * 2f < screenW) {
                anchorX = anchorX.coerceIn(aabbHalfW, screenW - aabbHalfW)
            }
            if (aabbHalfH * 2f < screenH) {
                anchorY = anchorY.coerceIn(aabbHalfH, screenH - aabbHalfH)
            }
        }

        val nodeAlpha = if (phase.inFade) (1.0f - phase.fadeProgress).coerceIn(0f, 1f) else 1.0f
        val pose = graphics.pose()

        pose.withPose {
            translate((anchorX + shakeDx).toDouble(), (anchorY + shakeDy).toDouble(), 0.0)
            if (abs(inst.angleDeg) > 0.01f) {
                val rad = Math.toRadians(inst.angleDeg.toDouble()).toFloat()
                last().pose().rotateZ(rad)
                last().normal().rotateZ(rad)
            }
            if (abs(effScale - 1.0f) > 0.005f) {
                scale(effScale, effScale, 1.0f)
            }

            if (env.nodes.isNotEmpty()) {
                val evalCtx = Surface2DPrimitiveRenderer.EvalContext(
                    vars = inst.vars,
                    tracks = inst.tracks,
                    ageSeconds = ageMs * 0.001,
                    parentAlpha = nodeAlpha,
                    inWorldPlane = inWorldPlane,
                    hoverActive = inst.hovered
                )
                if (!inWorldPlane && (env.cachePolicy == SurfaceCachePolicy.STATIC || env.cachePolicy == SurfaceCachePolicy.SUBTREE_ON_PATCH)) {
                    val cacheKey = "${env.namespace}:${inst.resolvedKey.ifEmpty { inst.bornMs.toString() }}"
                    val b = inst.cachedNodeBounds
                    val pad = 8f
                    val drawX = b.minX - pad
                    val drawY = b.minY - pad
                    val fboW = (b.width + pad * 2f).roundToInt().coerceIn(32, 1024)
                    val fboH = (b.height + pad * 2f).roundToInt().coerceIn(32, 1024)
                    EpiphySurface2DClientBootstrap.sharedFboCompositor.renderCachedOrDirect(
                        cacheKey = cacheKey,
                        logicalWidth = fboW,
                        logicalHeight = fboH,
                        revision = inst.revision,
                        poseStack = this,
                        drawX = drawX,
                        drawY = drawY,
                        alpha = nodeAlpha
                    ) {
                        this.withPose {
                            translate((-drawX).toDouble(), (-drawY).toDouble(), 0.0)
                            Surface2DPrimitiveRenderer.renderNodeList(graphics, font, env.nodes, evalCtx)
                        }
                    }
                } else {
                    Surface2DPrimitiveRenderer.renderNodeList(graphics, font, env.nodes, evalCtx)
                }
            }

            if (compiledText != null && (compiledText.mainScene != null || compiledText.subScene != null)) {
                renderCompiledRichText(
                    graphics = graphics,
                    font = font,
                    inst = inst,
                    compiled = compiledText,
                    phase = phase,
                    ageMs = ageMs,
                    activeShakeAmp = activeShakeAmp,
                    px = anchorX + shakeDx,
                    py = anchorY + shakeDy,
                    effScale = effScale,
                    screenW = screenW,
                    screenH = screenH,
                    inWorldPlane = inWorldPlane
                )
            }
        }
    }

    private fun renderCompiledRichText(
        graphics: GuiGraphics,
        font: Font?,
        inst: ActiveSurfaceInstance,
        compiled: RichTextLayoutCompiler.CompiledRichTextBlock,
        phase: TimingPhaseScratch,
        ageMs: Double,
        activeShakeAmp: Double,
        px: Float,
        py: Float,
        effScale: Float,
        screenW: Float,
        screenH: Float,
        inWorldPlane: Boolean
    ) {
        val env = inst.env
        val rad = Math.toRadians(inst.angleDeg.toDouble())
        val cosA = (cos(rad) * effScale).toFloat()
        val sinA = (sin(rad) * effScale).toFloat()
        val bufferSource = graphics.bufferSource()
        val mat: Matrix4f = graphics.pose().last().pose()

        val mainTotal = compiled.mainVisCount
        var startSkip = 0
        var keepEnd = phase.visibleMainChars
        if (phase.inFade) {
            when (env.fadeStyle) {
                "char_first" -> startSkip = (phase.fadeProgress * keepEnd).roundToInt().coerceIn(0, keepEnd)
                "char_last" -> keepEnd = ((1.0f - phase.fadeProgress) * keepEnd).roundToInt().coerceIn(0, keepEnd)
            }
        }

        val mappedFadeStyle = if (env.fadeStyle == "shatter") "split" else env.fadeStyle
        val outlineWire = env.outlineMode.wireName
        if (compiled.mainScene != null && keepEnd > startSkip) {
            NativeTextBatchEngine.INSTANCE.renderScene(
                compiled.mainScene,
                mat,
                bufferSource,
                font,
                inWorldPlane && env.seeThrough,
                startSkip,
                keepEnd,
                ageMs,
                activeShakeAmp,
                env.shakeMode == "per_char",
                env.shadow,
                outlineWire,
                env.outlineColor,
                env.outlineWidth,
                phase.inFade,
                mappedFadeStyle,
                phase.fadeProgress,
                px, py,
                cosA, -sinA, sinA, cosA,
                if (inWorldPlane) 16384f else screenW,
                if (inWorldPlane) 16384f else screenH,
                64f
            )
        }

        if (compiled.subScene != null && phase.visibleSubChars > 0) {
            graphics.pose().withPose {
                translate(0.0, compiled.subOffsetY.toDouble(), 0.0)
                scale(0.82f, 0.82f, 1.0f)
                val subMat = last().pose()
                NativeTextBatchEngine.INSTANCE.renderScene(
                    compiled.subScene,
                    subMat,
                    bufferSource,
                    font,
                    inWorldPlane && env.seeThrough,
                    0,
                    phase.visibleSubChars,
                    ageMs,
                    activeShakeAmp * 0.8,
                    env.shakeMode == "per_char",
                    env.shadow,
                    outlineWire,
                    env.outlineColor,
                    env.outlineWidth,
                    phase.inFade,
                    mappedFadeStyle,
                    phase.fadeProgress,
                    px, py,
                    cosA * 0.82f, -sinA * 0.82f, sinA * 0.82f, cosA * 0.82f,
                    if (inWorldPlane) 16384f else screenW,
                    if (inWorldPlane) 16384f else screenH,
                    64f
                )
            }
        }

        if (phase.showCursor && font != null && env.cursor.isNotEmpty() && mainTotal > 0) {
            val cx = (-compiled.blockWidthPx * 0.5f + (phase.visibleMainChars.toFloat() / mainTotal) * compiled.blockWidthPx).roundToInt()
            graphics.drawString(font, env.cursor, cx, (-compiled.blockHeightPx * 0.5f).roundToInt(), 0xFF000000.toInt() or env.colorRgb, env.shadow)
        }
        graphics.flush()
    }

    // ==================== GUI & Slot 四相位夹心回调 ====================

    private fun screenMatches(screen: Screen, pattern: String): Boolean {
        if (pattern.isEmpty() || pattern == "*") return true
        val clsName = screen.javaClass.name.lowercase(Locale.ROOT)
        val titleStr = screen.title.string.lowercase(Locale.ROOT)
        val p = pattern.lowercase(Locale.ROOT)
        return clsName.contains(p) || titleStr.contains(p)
    }

    private fun applySessionTextureRemaps(screen: Screen) {
        ensureCarrierBucketsFresh()
        if (guiInstances.isEmpty()) return
        for (i in guiInstances.indices) {
            val inst = guiInstances[i]
            if (inst.env.replaceTextures.isNotEmpty() && screenMatches(screen, inst.env.targetScreenMatch)) {
                for ((orig, rep) in inst.env.replaceTextures) {
                    val oRl = LevelLookup.parseResourceLocationCached(orig)
                    val rRl = LevelLookup.parseResourceLocationCached(rep)
                    if (oRl != null && rRl != null) {
                        GuiInterceptionHooks.setTextureRemap(oRl, rRl)
                    }
                }
            }
        }
    }

    override fun onAfterBackground(screen: AbstractContainerScreen<*>, graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        if (!Surface2DConfig.surface2DEnabled) return
        applySessionTextureRemaps(screen)
        renderGuiCarrierPass(screen, graphics, isForeground = false)
    }

    override fun onAfterForeground(screen: AbstractContainerScreen<*>, graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        if (!Surface2DConfig.surface2DEnabled) return
        renderGuiCarrierPass(screen, graphics, isForeground = true)
    }

    override fun onAfterScreenBackground(screen: Screen, graphics: GuiGraphics) {
        if (!Surface2DConfig.surface2DEnabled) return
        applySessionTextureRemaps(screen)
        renderGuiCarrierPass(screen, graphics, isForeground = false)
    }

    override fun onAfterScreenRender(screen: Screen, graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        if (!Surface2DConfig.surface2DEnabled) return
        renderGuiCarrierPass(screen, graphics, isForeground = true)
    }

    override fun onBeforeSlot(screen: AbstractContainerScreen<*>, graphics: GuiGraphics, slot: Slot) {
        if (!Surface2DConfig.surface2DEnabled) return
        renderSlotCarrierPass(screen, graphics, slot, isOverlay = false)
    }

    override fun onAfterSlot(screen: AbstractContainerScreen<*>, graphics: GuiGraphics, slot: Slot) {
        if (!Surface2DConfig.surface2DEnabled) return
        renderSlotCarrierPass(screen, graphics, slot, isOverlay = true)
    }

    private fun renderGuiCarrierPass(screen: Screen, graphics: GuiGraphics, isForeground: Boolean) {
        ensureCarrierBucketsFresh()
        if (guiInstances.isEmpty()) return
        val nowMs = readMonotonicNowMs()
        val font = Minecraft.getInstance()?.font
        val originX = if (screen is AbstractContainerScreen<*>) screen.guiLeft.toFloat() else 0f
        val originY = if (screen is AbstractContainerScreen<*>) screen.guiTop.toFloat() else 0f

        for (i in guiInstances.indices) {
            val inst = guiInstances[i]
            val env = inst.env
            if (!screenMatches(screen, env.targetScreenMatch)) continue
            val targetNodes = if (isForeground) env.fgNodes.ifEmpty { env.nodes } else env.bgNodes
            if (targetNodes.isEmpty()) continue
            inst.tracks.step(nowMs)
            val ctx = Surface2DPrimitiveRenderer.EvalContext(inst.vars, inst.tracks, max(0.0, nowMs - inst.bornMs) * 0.001)
            graphics.pose().withPose {
                translate((originX + env.ox).toDouble(), (originY + env.oy).toDouble(), if (isForeground) 280.0 else 0.0)
                Surface2DPrimitiveRenderer.renderNodeList(graphics, font, targetNodes, ctx)
            }
        }
    }

    private fun renderSlotCarrierPass(screen: AbstractContainerScreen<*>, graphics: GuiGraphics, slot: Slot, isOverlay: Boolean) {
        ensureCarrierBucketsFresh()
        if (slotInstances.isEmpty()) return
        val nowMs = readMonotonicNowMs()
        val font = Minecraft.getInstance()?.font
        for (i in slotInstances.indices) {
            val inst = slotInstances[i]
            val env = inst.env
            if (!screenMatches(screen, env.targetScreenMatch)) continue
            if (env.slotIndex >= 0 && env.slotIndex != slot.index) continue
            if (env.targetItemId.isNotEmpty()) {
                val stack = slot.item
                if (stack.isEmpty) continue
                val actualId = ForgeRegistries.ITEMS.getKey(stack.item)?.toString()
                if (actualId != env.targetItemId) continue
            }
            val targetNodes = if (isOverlay) env.fgNodes.ifEmpty { env.nodes } else env.bgNodes
            if (targetNodes.isEmpty()) continue
            inst.tracks.step(nowMs)
            val ctx = Surface2DPrimitiveRenderer.EvalContext(inst.vars, inst.tracks, max(0.0, nowMs - inst.bornMs) * 0.001)
            graphics.pose().withPose {
                translate(slot.x.toDouble(), slot.y.toDouble(), if (isOverlay) 260.0 else 0.0)
                Surface2DPrimitiveRenderer.renderNodeList(graphics, font, targetNodes, ctx)
            }
        }
    }

    // ==================== World Plane 三维投影与视线交互 ====================

    private fun onRenderLevelStage(event: RenderLevelStageEvent) {
        if (event.stage != RenderLevelStageEvent.Stage.AFTER_PARTICLES) return
        if (!Surface2DConfig.surface2DEnabled || circuitBreaker.isTripped) return
        ensureCarrierBucketsFresh()
        if (worldPlaneInstances.isEmpty()) return
        val mc = Minecraft.getInstance() ?: return
        val level = mc.level ?: return

        val dimStr = level.dimension().location().toString()
        val camPos = event.camera.position
        val partialTick = event.partialTick
        val nowMs = readMonotonicNowMs()
        val font = mc.font
        val bufferSource = mc.renderBuffers().bufferSource()
        val frustum = event.frustum
        var tempGraphics: GuiGraphics? = null

        for (i in worldPlaneInstances.indices) {
            val inst = worldPlaneInstances[i]
            val env = inst.env
            if (env.worldDimension.isNotEmpty() && env.worldDimension != dimStr) continue
            val dx = env.worldX - camPos.x
            val dy = env.worldY - camPos.y
            val dz = env.worldZ - camPos.z
            if (dx * dx + dy * dy + dz * dz > (env.maxDistance * env.maxDistance).toDouble()) {
                inst.hovered = false
                continue
            }

            val nb = inst.cachedNodeBounds
            val ct = inst.textCompiled
            var minLX = if (env.nodes.isNotEmpty()) nb.minX else -32f
            var maxLX = if (env.nodes.isNotEmpty()) nb.maxX else 32f
            var minLY = if (env.nodes.isNotEmpty()) nb.minY else -16f
            var maxLY = if (env.nodes.isNotEmpty()) nb.maxY else 16f
            if (ct != null) {
                val hw = ct.blockWidthPx * 0.5f
                val hh = ct.blockHeightPx * 0.5f
                minLX = min(minLX, -hw)
                maxLX = max(maxLX, hw)
                minLY = min(minLY, -hh)
                maxLY = max(maxLY, hh)
            }
            val bpp = env.blocksPerPixel
            val boundRadius = (max(max(abs(minLX), abs(maxLX)), max(abs(minLY), abs(maxLY))) * inst.scale * bpp).toDouble().coerceAtLeast(0.5)
            if (!frustum.isVisible(
                    AABB(
                        env.worldX - boundRadius, env.worldY - boundRadius, env.worldZ - boundRadius,
                        env.worldX + boundRadius, env.worldY + boundRadius, env.worldZ + boundRadius
                    )
                )
            ) {
                inst.hovered = false
                continue
            }

            val basis = PlaneRayProjector.computeBasis(
                mode = env.billboard,
                planeX = env.worldX, planeY = env.worldY, planeZ = env.worldZ,
                cameraX = camPos.x, cameraY = camPos.y, cameraZ = camPos.z,
                yawDeg = env.yawDeg.toDouble(), pitchDeg = env.pitchDeg.toDouble(), rollDeg = env.rollDeg.toDouble()
            )
            if (!env.doubleSided) {
                val facingDot = (camPos.x - env.worldX) * basis.normalX +
                    (camPos.y - env.worldY) * basis.normalY +
                    (camPos.z - env.worldZ) * basis.normalZ
                if (facingDot <= 0.0) {
                    inst.hovered = false
                    continue
                }
            }

            if (env.interactive) {
                val hit = WorldPlaneInteraction.raycastFromClientCamera(
                    planeX = env.worldX, planeY = env.worldY, planeZ = env.worldZ,
                    mode = env.billboard,
                    yawDeg = env.yawDeg.toDouble(), pitchDeg = env.pitchDeg.toDouble(), rollDeg = env.rollDeg.toDouble(),
                    minLocalX = (minLX - 4f).toDouble(), maxLocalX = (maxLX + 4f).toDouble(),
                    minLocalY = (minLY - 4f).toDouble(), maxLocalY = (maxLY + 4f).toDouble(),
                    blocksPerPixel = bpp.toDouble(),
                    maxDistance = env.maxDistance.toDouble(),
                    seeThrough = env.seeThrough,
                    doubleSided = env.doubleSided,
                    partialTick = partialTick
                )
                inst.hovered = hit != null
                if (hit != null) {
                    inst.hoverLocalX = hit.localX.toFloat()
                    inst.hoverLocalY = hit.localY.toFloat()
                }
            }

            val g = tempGraphics ?: GuiGraphics(mc, bufferSource).also { tempGraphics = it }
            event.poseStack.withPose {
                translate(dx, dy, dz)
                scratchOrientMat.set(
                    (basis.rightX * bpp).toFloat(), (basis.rightY * bpp).toFloat(), (basis.rightZ * bpp).toFloat(), 0f,
                    (basis.downX * bpp).toFloat(), (basis.downY * bpp).toFloat(), (basis.downZ * bpp).toFloat(), 0f,
                    basis.normalX.toFloat(), basis.normalY.toFloat(), basis.normalZ.toFloat(), 0f,
                    0f, 0f, 0f, 1f
                )
                mulPoseMatrix(scratchOrientMat)

                g.pose().withPose {
                    mulPoseMatrix(event.poseStack.last().pose())
                    renderSingleInstance2D(g, font, inst, nowMs, 1024f, 1024f, inWorldPlane = true)
                }
            }
        }
        if (tempGraphics != null) {
            bufferSource.endBatch()
        }
    }

    private fun onInteractionKeyTriggered(event: InputEvent.InteractionKeyMappingTriggered) {
        if (!event.isUseItem || !Surface2DConfig.surface2DEnabled) return
        ensureCarrierBucketsFresh()
        if (worldPlaneInstances.isEmpty()) return
        val hoveredPlane = worldPlaneInstances.firstOrNull {
            it.env.interactive && it.hovered && it.env.slotId.isNotEmpty()
        } ?: return

        val bytes = Surface2DBinaryCodec.encodeClick(
            WorldPlaneClickPayload(
                namespace = hoveredPlane.env.namespace,
                slotId = hoveredPlane.env.slotId,
                localX = hoveredPlane.hoverLocalX,
                localY = hoveredPlane.hoverLocalY,
                button = event.hand.ordinal
            )
        )
        EpiphyNetwork.sendToServer(Surface2DConstants.SUBCHANNEL_C2S_INTERACT, bytes)
    }
}
