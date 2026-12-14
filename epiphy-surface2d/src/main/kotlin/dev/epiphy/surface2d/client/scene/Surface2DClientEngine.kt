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
import dev.epiphy.api.track.SceneVarTrackState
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
import kotlin.math.sqrt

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
        private val stateBag = SceneVarTrackState(env.vars, env.tracks)
        val vars: LinkedHashMap<String, SceneVarValue> get() = stateBag.vars
        val tracks: TrackInterpolator get() = stateBag.tracks
        var revision: Long = 1L
        var textCompiled: RichTextLayoutCompiler.CompiledRichTextBlock? = null
        var compiledForScreenW: Int = -1
        var cachedNodeBounds: Surface2DPrimitiveRenderer.Bounds2D = Surface2DPrimitiveRenderer.estimateNodeTreeBounds(env.nodes)
        var forceDeactivatedAtMs: Double = Double.NaN
        var drawErrors: Int = 0
        var hovered: Boolean = false
        var hoverLocalX: Float = 0f
        var hoverLocalY: Float = 0f
        var fboCacheKey: String? = null
        var hasDynamicNodes: Boolean = containsDynamicNodeBindings(env.nodes)

        fun refreshNodeBounds() {
            cachedNodeBounds = Surface2DPrimitiveRenderer.estimateNodeTreeBounds(env.nodes)
            hasDynamicNodes = containsDynamicNodeBindings(env.nodes)
        }

        fun rebuildTracks() {
            stateBag.rebuildTracks(env.tracks)
        }

        fun applyVarPatch(incomingVars: Map<String, SceneVarValue>, nowMs: Double) {
            lastRenewMs = nowMs
            if (!stateBag.applyVarPatch(incomingVars)) return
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
    private val appliedSessionRemapKeys = HashSet<net.minecraft.resources.ResourceLocation>()

    private var clockWindow: DirectCoreWindow<CoreFrameClockView>? = null
    private var telemetryWindow: DirectCoreWindow<CoreTelemetryWriteView>? = null
    private var moduleCredential: InternalModuleCredential? = null
    private val baseNanoOrigin: Long = System.nanoTime()
    private val localClockSourceIdentity = Any()
    private val timeline = dev.epiphy.core.time.AnimationTimeline(localClockSourceIdentity, baseNanoOrigin)

    val circuitBreaker = RenderFaultCircuitBreaker(
        "EpiphySurface2D",
        "Surface2DCompositor",
        8,
        5_000L,
        Runnable(::onCompositorTripped)
    )

    fun initClient(forgeBus: IEventBus) {
        bindControlBusWindows()
        EpiphyNetwork.registerS2CHandler(Surface2DConstants.SUBCHANNEL_S2C_FRAME) { _, payload ->
            try {
                enqueueEnvelope(Surface2DBinaryCodec.decodeFrame(payload))
            } catch (t: Throwable) {
                RenderFaultCircuitBreaker.rethrowIfFatalJvmError(t)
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

    private fun releaseInstanceFbo(inst: ActiveSurfaceInstance) {
        val key = inst.fboCacheKey ?: return
        inst.fboCacheKey = null
        if (com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread()) {
            try {
                EpiphySurface2DClientBootstrap.sharedFboPool.release(key)
            } catch (t: Throwable) {
                RenderFaultCircuitBreaker.rethrowIfFatalJvmError(t)
            }
        }
    }

    private fun containsDynamicNodeBindings(nodes: List<dev.epiphy.surface2d.common.SurfaceNode>): Boolean {
        for (n in nodes) {
            val b = n.bind
            if (b != null && (b.rotSpeedDegPerSec != 0f || b.stepHz > 0f || b.vibHz > 0f || b.impulseVar.isNotEmpty())) {
                return true
            }
            when (n) {
                is dev.epiphy.surface2d.common.SurfaceNode.Group -> if (containsDynamicNodeBindings(n.children)) return true
                is dev.epiphy.surface2d.common.SurfaceNode.Rect -> {
                    if (n.fill is dev.epiphy.surface2d.common.FillSpec.Parallax || n.fill is dev.epiphy.surface2d.common.FillSpec.Shader) {
                        return true
                    }
                }
                else -> {}
            }
        }
        return false
    }

    private fun unindexInstance(inst: ActiveSurfaceInstance) {
        releaseInstanceFbo(inst)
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
        } catch (t: Throwable) {
            RenderFaultCircuitBreaker.rethrowIfFatalJvmError(t)
            // 总线尚未初始化或处于受限态时保持本地回退
        }
    }

    fun readMonotonicNowNano(): Long {
        val bus = ControlBusHolder.currentOrNull()
        val win = clockWindow
        var source: Any = localClockSourceIdentity
        val wallNow: Long
        val rawSourceNano: Long
        if (bus != null && win != null && !bus.isQuarantined && win.isActive) {
            var winRead = 0L
            var winOk = false
            try {
                winRead = bus.withDirectCore(win) { it.nowNano() }
                winOk = true
            } catch (t: Throwable) {
                RenderFaultCircuitBreaker.rethrowIfFatalJvmError(t)
                if (!win.isActive) clockWindow = null
            }
            wallNow = System.nanoTime()
            if (winOk) {
                source = win
                rawSourceNano = winRead
            } else {
                rawSourceNano = wallNow
            }
        } else {
            wallNow = System.nanoTime()
            rawSourceNano = wallNow
        }

        return timeline.map(source, rawSourceNano, wallNow)
    }

    fun readMonotonicNowMs(): Double = (readMonotonicNowNano() - baseNanoOrigin) / 1_000_000.0

    internal fun isOverFrameCpuBudget(
        cpuPassStartNano: Long,
        budgetNano: Long,
        instancePriority: Int,
        cpuNowNano: Long = System.nanoTime()
    ): Boolean = instancePriority <= 2 && (cpuNowNano - cpuPassStartNano) > budgetNano

    internal fun finishCompositorCpuPass(cpuPassStartNano: Long, cpuEndNano: Long = System.nanoTime()): Long {
        val elapsedNs = max(0L, cpuEndNano - cpuPassStartNano)
        recordCompositorNanos(elapsedNs)
        return elapsedNs
    }

    private fun recordCompositorNanos(durationNs: Long) {
        val bus = ControlBusHolder.currentOrNull()
        val win = telemetryWindow
        if (bus != null && win != null && !bus.isQuarantined && win.isActive) {
            try {
                bus.withDirectCore(win) { it.recordSampleNanos("surface2d.compositor", durationNs) }
            } catch (t: Throwable) {
                RenderFaultCircuitBreaker.rethrowIfFatalJvmError(t)
                if (!win.isActive) telemetryWindow = null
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
        } catch (t: Throwable) {
            RenderFaultCircuitBreaker.rethrowIfFatalJvmError(t)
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

    fun pumpQueueAndLifecycle(
        nowMs: Double = readMonotonicNowMs(),
        screenW: Int = 960,
        font: Font? = null,
        screenH: Int = 540
    ) {
        var processed = 0
        while (processed < MAX_CONSUME_PER_FRAME) {
            val next = synchronized(pendingQueue) { pendingQueue.pollFirst() } ?: break
            applyEnvelopeNow(next, nowMs, screenW, screenH, font)
            processed++
        }
        pruneExpiredInstances(nowMs)
    }

    fun clearAll() {
        val mc = try {
            Minecraft.getInstance()
        } catch (t: Throwable) {
            RenderFaultCircuitBreaker.rethrowIfFatalJvmError(t)
            null
        }
        if (mc != null && !mc.isSameThread) {
            mc.execute { clearAll() }
            return
        }
        synchronized(pendingQueue) { pendingQueue.clear() }
        for (inst in activeInstances) {
            releaseInstanceFbo(inst)
        }
        activeInstances.clear()
        activeBySlot.clear()
        screenInstances.clear()
        guiInstances.clear()
        slotInstances.clear()
        worldPlaneInstances.clear()
        carrierBucketsDirty = false
        clearManagedSessionRemaps()
        circuitBreaker.reset()
    }

    fun clearByOwnerNamespace(namespace: String) {
        val clean = namespace.trim()
        if (clean.isEmpty()) return
        val mc = try {
            Minecraft.getInstance()
        } catch (t: Throwable) {
            RenderFaultCircuitBreaker.rethrowIfFatalJvmError(t)
            null
        }
        if (mc != null && !mc.isSameThread) {
            mc.execute { clearByOwnerNamespace(clean) }
            return
        }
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

    private fun applyEnvelopeNow(env: Surface2DFrameEnvelope, nowMs: Double, screenW: Int, screenH: Int, font: Font?) {
        when (env.action) {
            SurfaceAction.CLEAR -> {
                val targetSlot = env.slotId.ifEmpty { env.key }
                var removed = false
                val iter = activeInstances.iterator()
                while (iter.hasNext()) {
                    val inst = iter.next()
                    if ((env.namespace == "*" || env.namespace.isEmpty() || inst.env.namespace == env.namespace) &&
                        (env.group.isEmpty() || env.group == "*" || env.group == "default" || inst.env.group == env.group) &&
                        (targetSlot.isEmpty() || targetSlot == "*" || inst.resolvedKey == targetSlot || inst.env.slotId == targetSlot) &&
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
                    if ((env.namespace == "*" || env.namespace.isEmpty() || inst.env.namespace == env.namespace) &&
                        (env.group.isEmpty() || env.group == "*" || env.group == "default" || inst.env.group == env.group) &&
                        (targetSlot.isEmpty() || targetSlot == "*" || inst.resolvedKey == targetSlot || inst.env.slotId == targetSlot) &&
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
            SurfaceAction.PUSH -> applyPushEnvelope(env, nowMs, screenW, screenH, font)
        }
    }

    private fun applyPushEnvelope(env: Surface2DFrameEnvelope, nowMs: Double, screenW: Int, screenH: Int, font: Font?) {
        val resolvedKey = computeDedupeKey(env)
        val existing = if (resolvedKey.isNotEmpty()) {
            activeBySlot[SlotIndexKey(env.namespace, resolvedKey)]
        } else {
            null
        }
        val compiledText = if (env.title.isNotEmpty() || env.sub.isNotEmpty()) {
            RichTextLayoutCompiler.compileEnvelopeText(env, font, screenW)
        } else {
            null
        }

        if (existing != null) {
            val prevBorn = if (env.restart) nowMs else existing.bornMs
            val nextPos = if (env.movable) {
                resolveScreenPosition(env, compiledText, screenW, screenH, ignoreInstance = existing)
            } else {
                FloatPair.of(existing.rx, existing.ry)
            }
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
            existing.textCompiled = compiledText
            existing.compiledForScreenW = screenW
            if (env.restart) {
                activeInstances.remove(existing)
                val restarted = ActiveSurfaceInstance(env, resolvedKey, prevBorn, nowMs, nextPos.first, nextPos.second, nextAngle, env.scale).also {
                    it.textCompiled = compiledText
                    it.compiledForScreenW = screenW
                }
                activeInstances.add(restarted)
                indexInstance(restarted)
            } else {
                indexInstance(existing)
            }
            activeInstances.sortWith(compareBy<ActiveSurfaceInstance> { it.env.renderPriority }.thenBy { it.bornMs })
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

        val pos = resolveScreenPosition(env, compiledText, screenW, screenH, ignoreInstance = null)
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
        if (compiledText != null) {
            created.textCompiled = compiledText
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

    private fun resolveScreenPosition(
        env: Surface2DFrameEnvelope,
        compiledText: RichTextLayoutCompiler.CompiledRichTextBlock?,
        screenW: Int,
        screenH: Int,
        ignoreInstance: ActiveSurfaceInstance?
    ): FloatPair {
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
            "edge" -> sampleSafePosition(env, compiledText, screenW, screenH, edgeOnly = true, ignoreInstance = ignoreInstance)
            "spread", "random" -> sampleSafePosition(env, compiledText, screenW, screenH, edgeOnly = false, ignoreInstance = ignoreInstance)
            else -> FloatPair.of(0.50f, 0.32f)
        }
    }

    private fun estimateLocalHalfExtentsPx(
        env: Surface2DFrameEnvelope,
        compiledText: RichTextLayoutCompiler.CompiledRichTextBlock?,
        scale: Float,
        nodeBounds: Surface2DPrimitiveRenderer.Bounds2D? = null
    ): FloatPair {
        val sc = scale.coerceAtLeast(0.1f)
        if (env.nodes.isNotEmpty()) {
            val b = nodeBounds ?: Surface2DPrimitiveRenderer.estimateNodeTreeBounds(env.nodes)
            return FloatPair.of(b.width * 0.5f * sc + 6f, b.height * 0.5f * sc + 6f)
        }
        if (compiledText != null) {
            return FloatPair.of(compiledText.blockWidthPx * 0.5f * sc + 6f, compiledText.blockHeightPx * 0.5f * sc + 6f)
        }
        val estChars = max(4, env.title.length)
        return FloatPair.of(estChars * 4.5f * sc + 8f, 7f * sc + 5f)
    }

    /**
     * 计算两个旋转矩形（2D OBB）在 4 条分离轴上的最大有向间隙（像素）。
     * 返回值 `< 0` 表示两个 OBB 实际相交重叠；返回值 `>= 0` 表示最小分离净空像素。
     */
    private fun computeObbClearancePx(
        cx1: Float, cy1: Float, hw1: Float, hh1: Float, cos1: Float, sin1: Float,
        cx2: Float, cy2: Float, hw2: Float, hh2: Float, cos2: Float, sin2: Float,
        padPx: Float
    ): Float {
        val dx = cx2 - cx1
        val dy = cy2 - cy1

        // 局部轴 u1 = (cos1, sin1), v1 = (-sin1, cos1); u2 = (cos2, sin2), v2 = (-sin2, cos2)
        val u1u2 = abs(cos1 * cos2 + sin1 * sin2)
        val u1v2 = abs(-cos1 * sin2 + sin1 * cos2)
        val v1u2 = abs(-sin1 * cos2 + cos1 * sin2)
        val v1v2 = abs(sin1 * sin2 + cos1 * cos2)

        val ehw1 = hw1 + padPx
        val ehh1 = hh1 + padPx

        val gapU1 = abs(dx * cos1 + dy * sin1) - (ehw1 + hw2 * u1u2 + hh2 * u1v2)
        val gapV1 = abs(-dx * sin1 + dy * cos1) - (ehh1 + hw2 * v1u2 + hh2 * v1v2)
        val gapU2 = abs(dx * cos2 + dy * sin2) - (hw2 + ehw1 * u1u2 + ehh1 * v1u2)
        val gapV2 = abs(-dx * sin2 + dy * cos2) - (hh2 + ehw1 * u1v2 + ehh1 * v1v2)

        return max(max(gapU1, gapV1), max(gapU2, gapV2))
    }

    private fun sampleSafePosition(
        env: Surface2DFrameEnvelope,
        compiledText: RichTextLayoutCompiler.CompiledRichTextBlock?,
        screenW: Int,
        screenH: Int,
        edgeOnly: Boolean,
        ignoreInstance: ActiveSurfaceInstance?
    ): FloatPair {
        val sw = screenW.coerceAtLeast(320).toFloat()
        val sh = screenH.coerceAtLeast(200).toFloat()
        val rng = ThreadLocalRandom.current()

        val selfExt = estimateLocalHalfExtentsPx(env, compiledText, env.scale)
        val selfHw = selfExt.first
        val selfHh = selfExt.second
        val selfRad = Math.toRadians(env.angleDeg.toDouble())
        val selfCos = cos(selfRad).toFloat()
        val selfSin = sin(selfRad).toFloat()
        val absCos = abs(selfCos)
        val absSin = abs(selfSin)

        val aabbHalfW = selfHw * absCos + selfHh * absSin
        val aabbHalfH = selfHw * absSin + selfHh * absCos

        val minRx = if (env.clampToScreen && env.nodes.isEmpty()) (aabbHalfW / sw).coerceIn(0.05f, 0.48f) else 0.06f
        val maxRx = (1.0f - minRx).coerceAtLeast(minRx)
        val minRy = if (env.clampToScreen && env.nodes.isEmpty()) (aabbHalfH / sh).coerceIn(0.06f, 0.45f) else 0.08f
        val maxRy = (1.0f - minRy).coerceAtLeast(minRy)

        val safeMinX = max(0.08f, minRx)
        val safeMaxX = max(safeMinX, min(0.92f, maxRx))
        val safeMinY = max(0.10f, minRy)
        val safeMaxY = max(safeMinY, min(0.76f, maxRy))

        val sepX = env.minSepX.coerceAtLeast(0.06f)
        val sepY = env.minSepY.coerceAtLeast(0.06f)

        var bestRx = (safeMinX + safeMaxX) * 0.5f
        var bestRy = (safeMinY + safeMaxY) * 0.5f
        var bestScore = Float.NEGATIVE_INFINITY

        for (attempt in 0 until 24) {
            var candRx: Float
            var candRy: Float
            if (edgeOnly) {
                when (rng.nextInt(4)) {
                    0 -> {
                        candRx = safeMinX + rng.nextFloat() * (safeMaxX - safeMinX)
                        candRy = safeMinY + rng.nextFloat() * min(0.14f, safeMaxY - safeMinY)
                    }
                    1 -> {
                        candRx = safeMinX + rng.nextFloat() * (safeMaxX - safeMinX)
                        val band = min(0.12f, safeMaxY - safeMinY)
                        candRy = safeMaxY - band + rng.nextFloat() * band
                    }
                    2 -> {
                        val band = min(0.16f, safeMaxX - safeMinX)
                        candRx = safeMinX + rng.nextFloat() * band
                        candRy = safeMinY + rng.nextFloat() * (safeMaxY - safeMinY)
                    }
                    else -> {
                        val band = min(0.16f, safeMaxX - safeMinX)
                        candRx = safeMaxX - band + rng.nextFloat() * band
                        candRy = safeMinY + rng.nextFloat() * (safeMaxY - safeMinY)
                    }
                }
            } else {
                spreadCursor = (spreadCursor + 1 + rng.nextInt(2)) % 9
                var cell = spreadCursor
                if (cell == 4 && rng.nextFloat() < 0.70f) {
                    cell = (cell + 1 + rng.nextInt(4)) % 9
                }
                val col = cell % 3
                val row = cell / 3
                val cellW = (safeMaxX - safeMinX) / 3.0f
                val cellH = (safeMaxY - safeMinY) / 3.0f
                candRx = safeMinX + (col + 0.08f + rng.nextFloat() * 0.84f) * cellW
                candRy = safeMinY + (row + 0.08f + rng.nextFloat() * 0.84f) * cellH
            }

            candRx = candRx.coerceIn(minRx, maxRx)
            candRy = candRy.coerceIn(minRy, maxRy)

            val inHud = env.avoidHud && isInHudForbiddenZone(candRx, candRy)
            var minEllipRatio = 4.0f
            var minObbNorm = 4.0f
            var hasCollision = false

            if (env.avoidOverlap && activeInstances.isNotEmpty()) {
                val candCx = candRx * sw + env.ox
                val candCy = candRy * sh + env.oy

                for (i in activeInstances.indices) {
                    val other = activeInstances[i]
                    if (other === ignoreInstance || other.env.surface != SurfaceCarrier.SCREEN) continue
                    val sameGroup = other.env.group == env.group
                    val weight = if (sameGroup) 1.0f else 0.72f

                    val dxNorm = (candRx - other.rx) / (sepX * weight)
                    val dyNorm = (candRy - other.ry) / (sepY * weight)
                    val ellip = sqrt(dxNorm * dxNorm + dyNorm * dyNorm)
                    if (sameGroup && ellip < minEllipRatio) {
                        minEllipRatio = ellip
                    }

                    val otherExt = estimateLocalHalfExtentsPx(other.env, other.textCompiled, other.scale, other.cachedNodeBounds)
                    val otherRad = Math.toRadians(other.angleDeg.toDouble())
                    val otherCx = other.rx * sw + other.env.ox
                    val otherCy = other.ry * sh + other.env.oy
                    val gapPx = computeObbClearancePx(
                        candCx, candCy, selfHw, selfHh, selfCos, selfSin,
                        otherCx, otherCy, otherExt.first, otherExt.second, cos(otherRad).toFloat(), sin(otherRad).toFloat(),
                        padPx = if (sameGroup) 10f else 6f
                    )
                    val obbNorm = 1.0f + (gapPx / 36.0f)
                    if (obbNorm < minObbNorm) {
                        minObbNorm = obbNorm
                    }
                    if (gapPx < 0f || (sameGroup && ellip < 1.0f)) {
                        hasCollision = true
                    }
                }
            }

            if (!inHud && !hasCollision) {
                return FloatPair.of(candRx, candRy)
            }

            val score = min(minEllipRatio, minObbNorm) - (if (inHud) 3.0f else 0.0f)
            if (score > bestScore) {
                bestScore = score
                bestRx = candRx
                bestRy = candRy
            }
        }
        return FloatPair.of(bestRx, bestRy)
    }

    private fun isInHudForbiddenZone(rx: Float, ry: Float): Boolean {
        if (rx <= 0.075f && ry in 0.16f..0.62f) {
            return true
        }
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
        val activeScreen = try {
            Minecraft.getInstance()?.screen
        } catch (t: Throwable) {
            RenderFaultCircuitBreaker.rethrowIfFatalJvmError(t)
            null
        }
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
        if (isPostPass) {
            dev.epiphy.surface2d.client.panel.OverviewRuntimeSampler.recordFrameSample(System.nanoTime())
        }
        if (!Surface2DConfig.surface2DEnabled) {
            if (!isPostPass) {
                // 总开关关闭期间保持排空待处理队列并清理过期实例，避免重新开启时堆积的陈旧弹幕瞬间爆发
                synchronized(pendingQueue) { pendingQueue.clear() }
                pruneExpiredInstances(readMonotonicNowMs())
            }
            return
        }
        if (circuitBreaker.isTripped) return
        val mc = Minecraft.getInstance() ?: return
        val screenW = graphics.guiWidth()
        val screenH = graphics.guiHeight()
        val font = mc.font
        val animNowMs = readMonotonicNowMs()
        val cpuPassStartNs = System.nanoTime()

        if (!isPostPass) {
            pumpQueueAndLifecycle(animNowMs, screenW, font, screenH)
        }
        ensureCarrierBucketsFresh()
        if (screenInstances.isEmpty()) return

        val guiOpen = mc.screen != null
        val budgetNs = (Surface2DConfig.surface2DFrameBudgetMs * 1_000_000.0).toLong()
        var lastRenderPriority = Int.MIN_VALUE
        var renderedAny = false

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

            if (isOverFrameCpuBudget(cpuPassStartNs, budgetNs, env.priority)) {
                continue
            }

            // 只在实际绘制的层级之间提交延迟字形，保持 HUD 各层的合成顺序。
            if (renderedAny && env.renderPriority != lastRenderPriority) {
                graphics.flush()
            }
            lastRenderPriority = env.renderPriority
            renderedAny = true

            PoseStackWatermark.runGuarded(graphics.pose(), circuitBreaker, "screen:${inst.resolvedKey}") {
                renderSingleInstance2D(graphics, font, inst, animNowMs, screenW.toFloat(), screenH.toFloat(), inWorldPlane = false)
            }
        }
        // 阶段尾刷写延迟缓冲，确保 Pre 阶段的 Surface2D 文本在原版 HUD / 顶部方块提示绘制前全部落地
        if (renderedAny) {
            graphics.flush()
        }
        finishCompositorCpuPass(cpuPassStartNs)
    }

    /**
     * 在独立 Studio 创作台 Screen 之上主动投影指定命名空间的实时 2D 试播层，不受 Screen 遮罩掩盖。
     */
    fun renderStudioPreviewOverlay(graphics: GuiGraphics, namespace: String = "studio_preview") {
        if (!Surface2DConfig.surface2DEnabled || circuitBreaker.isTripped) return
        val mc = Minecraft.getInstance() ?: return
        val screenW = graphics.guiWidth()
        val screenH = graphics.guiHeight()
        val font = mc.font
        val nowMs = readMonotonicNowMs()
        pumpQueueAndLifecycle(nowMs, screenW, font, screenH)
        ensureCarrierBucketsFresh()
        if (screenInstances.isEmpty()) return

        var renderedAny = false
        for (i in screenInstances.indices) {
            val inst = screenInstances[i]
            if (inst.env.namespace != namespace) continue
            if (inst.textCompiled != null && inst.compiledForScreenW != screenW && inst.env.wrap && inst.env.maxWidth <= 0) {
                inst.textCompiled = RichTextLayoutCompiler.compileEnvelopeText(inst.env, font, screenW)
                inst.compiledForScreenW = screenW
            }
            renderedAny = true
            PoseStackWatermark.runGuarded(graphics.pose(), circuitBreaker, "studio:${inst.resolvedKey}") {
                renderSingleInstance2D(graphics, font, inst, nowMs, screenW.toFloat(), screenH.toFloat(), inWorldPlane = false)
            }
        }
        if (renderedAny) {
            graphics.flush()
        }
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
                val canUseStaticFbo = !inWorldPlane &&
                    (env.cachePolicy == SurfaceCachePolicy.STATIC || env.cachePolicy == SurfaceCachePolicy.SUBTREE_ON_PATCH) &&
                    env.tracks.isEmpty() &&
                    !inst.hasDynamicNodes
                if (canUseStaticFbo) {
                    val cacheKey = "${env.namespace}:${inst.resolvedKey.ifEmpty { "anon" }}:${inst.bornMs.toLong()}"
                    inst.fboCacheKey = cacheKey
                    val b = inst.cachedNodeBounds
                    val pad = 8f
                    val drawX = b.minX - pad
                    val drawY = b.minY - pad
                    val fboW = (b.width + pad * 2f).roundToInt().coerceIn(32, 1024)
                    val fboH = (b.height + pad * 2f).roundToInt().coerceIn(32, 1024)
                    val guiScale = (try {
                        Minecraft.getInstance()?.window?.guiScale?.toFloat() ?: 1f
                    } catch (t: Throwable) {
                        RenderFaultCircuitBreaker.rethrowIfFatalJvmError(t)
                        1f
                    }).coerceIn(1f, 4f)
                    val backingW = (fboW * guiScale).roundToInt().coerceIn(32, 2048)
                    val backingH = (fboH * guiScale).roundToInt().coerceIn(32, 2048)
                    val fboEvalCtx = Surface2DPrimitiveRenderer.EvalContext(
                        vars = inst.vars,
                        tracks = inst.tracks,
                        ageSeconds = ageMs * 0.001,
                        parentAlpha = 1.0f,
                        inWorldPlane = false,
                        hoverActive = inst.hovered
                    )
                    EpiphySurface2DClientBootstrap.sharedFboCompositor.renderCachedOrDirect(
                        cacheKey = cacheKey,
                        logicalWidth = fboW,
                        logicalHeight = fboH,
                        revision = inst.revision,
                        poseStack = this,
                        drawX = drawX,
                        drawY = drawY,
                        alpha = nodeAlpha,
                        backingWidth = backingW,
                        backingHeight = backingH,
                        beforeOffscreenBind = { graphics.flush() },
                        directRenderer = {
                            Surface2DPrimitiveRenderer.renderNodeList(graphics, font, env.nodes, evalCtx)
                        }
                    ) {
                        this.withPose {
                            last().pose().identity()
                            last().normal().identity()
                            scale(guiScale, guiScale, 1.0f)
                            translate((-drawX).toDouble(), (-drawY).toDouble(), 0.0)
                            Surface2DPrimitiveRenderer.renderNodeList(graphics, font, env.nodes, fboEvalCtx)
                            graphics.flush()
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

        val mappedFadeStyle = env.fadeStyle
        val outlineWire = env.outlineMode.wireName
        val hasBlinkCursor = phase.showCursor && env.cursor.isNotEmpty()
        val cursorOnMain = hasBlinkCursor && (compiled.subScene == null || phase.visibleMainChars < mainTotal || compiled.subVisCount <= 0)
        val cursorOnSub = hasBlinkCursor && !cursorOnMain && compiled.subScene != null

        if (compiled.mainScene != null && (keepEnd > startSkip || cursorOnMain)) {
            val mainRendered = NativeTextBatchEngine.INSTANCE.renderScene(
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
                64f,
                if (cursorOnMain) env.cursor else null
            )
            if (!mainRendered && font != null) {
                renderPlainRichTextFallback(
                    graphics = graphics,
                    font = font,
                    rawText = env.title,
                    startSkip = startSkip,
                    keepEnd = keepEnd,
                    rgbColor = env.colorRgb,
                    fadeAlpha = if (phase.inFade) (1.0f - phase.fadeProgress).coerceIn(0f, 1f) else 1.0f,
                    shadow = env.shadow,
                    seeThrough = inWorldPlane && env.seeThrough,
                    cursor = if (cursorOnMain) env.cursor else null
                )
            }
        }

        if (compiled.subScene != null && (phase.visibleSubChars > 0 || cursorOnSub)) {
            graphics.pose().withPose {
                translate(0.0, compiled.subOffsetY.toDouble(), 0.0)
                scale(0.82f, 0.82f, 1.0f)
                val subMat = last().pose()
                val subRendered = NativeTextBatchEngine.INSTANCE.renderScene(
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
                    64f,
                    if (cursorOnSub) env.cursor else null
                )
                if (!subRendered && font != null) {
                    renderPlainRichTextFallback(
                        graphics = graphics,
                        font = font,
                        rawText = env.sub,
                        startSkip = 0,
                        keepEnd = phase.visibleSubChars,
                        rgbColor = env.subColorRgb,
                        fadeAlpha = if (phase.inFade) (1.0f - phase.fadeProgress).coerceIn(0f, 1f) else 1.0f,
                        shadow = env.shadow,
                        seeThrough = inWorldPlane && env.seeThrough,
                        cursor = if (cursorOnSub) env.cursor else null
                    )
                }
            }
        }
        graphics.flush()
    }

    private fun renderPlainRichTextFallback(
        graphics: GuiGraphics,
        font: Font,
        rawText: String,
        startSkip: Int,
        keepEnd: Int,
        rgbColor: Int,
        fadeAlpha: Float,
        shadow: Boolean,
        seeThrough: Boolean,
        cursor: String?
    ) {
        val alphaByte = (fadeAlpha * 255f).roundToInt().coerceIn(0, 255)
        if (alphaByte < 5) return
        val stripped = rawText.replace(Regex("§."), "")
        val safeStart = startSkip.coerceIn(0, stripped.length)
        val safeEnd = keepEnd.coerceIn(safeStart, stripped.length)
        var text = stripped.substring(safeStart, safeEnd)
        if (!cursor.isNullOrEmpty()) text += cursor
        if (text.isEmpty()) return
        val lines = text.split('\n')
        val lineH = font.lineHeight + 2
        val totalH = lines.size * lineH
        val argb = (alphaByte shl 24) or (rgbColor and 0xFFFFFF)
        val mat = graphics.pose().last().pose()
        val buf = graphics.bufferSource()
        val mode = if (seeThrough) Font.DisplayMode.SEE_THROUGH else Font.DisplayMode.NORMAL
        for (idx in lines.indices) {
            val line = lines[idx]
            if (line.isEmpty()) continue
            val lx = -font.width(line) * 0.5f
            val ly = -totalH * 0.5f + idx * lineH
            font.drawInBatch(line, lx, ly, argb, shadow, mat, buf, mode, 0, 15728880)
        }
    }

    // ==================== GUI & Slot 四相位夹心回调 ====================

    internal fun matchesScreenPattern(
        fullClassName: String,
        simpleClassName: String,
        titleText: String,
        pattern: String
    ): Boolean {
        val raw = pattern.trim()
        if (raw.isEmpty() || raw == "*") return true
        val clsLower = fullClassName.lowercase(Locale.ROOT)
        val simpleLower = simpleClassName.lowercase(Locale.ROOT)
        val titleLower = titleText.trim().lowercase(Locale.ROOT)
        val p = raw.lowercase(Locale.ROOT)
        if (p.startsWith("class:")) {
            val target = p.removePrefix("class:").trim()
            if (target.isEmpty()) return false
            return clsLower == target || (!target.contains('.') && simpleLower == target)
        }
        if (p.startsWith("title:")) {
            val target = p.removePrefix("title:").trim()
            if (target.isEmpty()) return false
            return titleLower == target
        }
        if (p.contains('.')) {
            return clsLower == p || clsLower.endsWith(".$p")
        }
        return simpleLower == p || titleLower == p
    }

    private fun screenMatches(screen: Screen, pattern: String): Boolean =
        matchesScreenPattern(
            fullClassName = screen.javaClass.name,
            simpleClassName = screen.javaClass.simpleName,
            titleText = screen.title.string,
            pattern = pattern
        )

    private fun clearManagedSessionRemaps() {
        if (appliedSessionRemapKeys.isEmpty()) return
        for (rl in appliedSessionRemapKeys) {
            GuiInterceptionHooks.clearTextureRemap(rl)
        }
        appliedSessionRemapKeys.clear()
    }

    private fun applySessionTextureRemaps(screen: Screen) {
        if (!Surface2DConfig.guiTextureRemapEnabled) {
            clearManagedSessionRemaps()
            return
        }
        ensureCarrierBucketsFresh()
        val activeNow = HashSet<net.minecraft.resources.ResourceLocation>()
        for (i in guiInstances.indices) {
            val inst = guiInstances[i]
            if (inst.env.replaceTextures.isNotEmpty() && screenMatches(screen, inst.env.targetScreenMatch)) {
                for ((orig, rep) in inst.env.replaceTextures) {
                    val oRl = LevelLookup.parseResourceLocationCached(orig)
                    val rRl = LevelLookup.parseResourceLocationCached(rep)
                    if (oRl != null && rRl != null) {
                        GuiInterceptionHooks.setTextureRemap(oRl, rRl)
                        activeNow.add(oRl)
                    }
                }
            }
        }
        if (appliedSessionRemapKeys.isNotEmpty()) {
            val staleIter = appliedSessionRemapKeys.iterator()
            while (staleIter.hasNext()) {
                val old = staleIter.next()
                if (old !in activeNow) {
                    GuiInterceptionHooks.clearTextureRemap(old)
                    staleIter.remove()
                }
            }
        }
        appliedSessionRemapKeys.addAll(activeNow)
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
            val phase = evaluateTimingInto(inst, nowMs, timingScratch)
            if (phase.expired) continue
            val alpha = if (phase.inFade) (1.0f - phase.fadeProgress).coerceIn(0f, 1f) else 1.0f
            if (alpha <= 0.005f) continue
            inst.tracks.step(nowMs)
            val ctx = Surface2DPrimitiveRenderer.EvalContext(
                vars = inst.vars,
                tracks = inst.tracks,
                ageSeconds = max(0.0, nowMs - inst.bornMs) * 0.001,
                parentAlpha = alpha
            )
            graphics.pose().withPose {
                translate((originX + env.ox).toDouble(), (originY + env.oy).toDouble(), if (isForeground) 280.0 else 0.0)
                if (abs(inst.angleDeg) > 0.01f) {
                    val rad = Math.toRadians(inst.angleDeg.toDouble()).toFloat()
                    last().pose().rotateZ(rad)
                    last().normal().rotateZ(rad)
                }
                if (abs(inst.scale - 1.0f) > 0.005f) {
                    scale(inst.scale, inst.scale, 1.0f)
                }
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
            val phase = evaluateTimingInto(inst, nowMs, timingScratch)
            if (phase.expired) continue
            val alpha = if (phase.inFade) (1.0f - phase.fadeProgress).coerceIn(0f, 1f) else 1.0f
            if (alpha <= 0.005f) continue
            inst.tracks.step(nowMs)
            val ctx = Surface2DPrimitiveRenderer.EvalContext(
                vars = inst.vars,
                tracks = inst.tracks,
                ageSeconds = max(0.0, nowMs - inst.bornMs) * 0.001,
                parentAlpha = alpha
            )
            graphics.pose().withPose {
                translate((slot.x + env.ox).toDouble(), (slot.y + env.oy).toDouble(), if (isOverlay) 260.0 else 0.0)
                if (abs(inst.angleDeg) > 0.01f) {
                    val rad = Math.toRadians(inst.angleDeg.toDouble()).toFloat()
                    last().pose().rotateZ(rad)
                    last().normal().rotateZ(rad)
                }
                if (abs(inst.scale - 1.0f) > 0.005f) {
                    scale(inst.scale, inst.scale, 1.0f)
                }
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
                env.billboard,
                env.worldX, env.worldY, env.worldZ,
                camPos.x, camPos.y, camPos.z,
                env.yawDeg.toDouble(), env.pitchDeg.toDouble(), env.rollDeg.toDouble()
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
                val effSc = inst.scale.coerceAtLeast(0.08f)
                val rad = Math.toRadians(inst.angleDeg.toDouble())
                val cosR = cos(rad).toFloat()
                val sinR = sin(rad).toFloat()
                val padMinX = (minLX - 4f) * effSc
                val padMaxX = (maxLX + 4f) * effSc
                val padMinY = (minLY - 4f) * effSc
                val padMaxY = (maxLY + 4f) * effSc
                val cornersX = floatArrayOf(padMinX, padMaxX, padMinX, padMaxX)
                val cornersY = floatArrayOf(padMinY, padMinY, padMaxY, padMaxY)
                var rotMinX = Float.POSITIVE_INFINITY
                var rotMaxX = Float.NEGATIVE_INFINITY
                var rotMinY = Float.POSITIVE_INFINITY
                var rotMaxY = Float.NEGATIVE_INFINITY
                for (ci in 0 until 4) {
                    val rxC = cornersX[ci] * cosR - cornersY[ci] * sinR + env.ox
                    val ryC = cornersX[ci] * sinR + cornersY[ci] * cosR + env.oy
                    if (rxC < rotMinX) rotMinX = rxC
                    if (rxC > rotMaxX) rotMaxX = rxC
                    if (ryC < rotMinY) rotMinY = ryC
                    if (ryC > rotMaxY) rotMaxY = ryC
                }
                val hit = WorldPlaneInteraction.raycastFromClientCamera(
                    planeX = env.worldX, planeY = env.worldY, planeZ = env.worldZ,
                    mode = env.billboard,
                    yawDeg = env.yawDeg.toDouble(), pitchDeg = env.pitchDeg.toDouble(), rollDeg = env.rollDeg.toDouble(),
                    minLocalX = rotMinX.toDouble(), maxLocalX = rotMaxX.toDouble(),
                    minLocalY = rotMinY.toDouble(), maxLocalY = rotMaxY.toDouble(),
                    blocksPerPixel = bpp.toDouble(),
                    maxDistance = env.maxDistance.toDouble(),
                    seeThrough = env.seeThrough,
                    doubleSided = env.doubleSided,
                    partialTick = partialTick
                )
                if (hit != null) {
                    val shiftedX = hit.localX.toFloat() - env.ox
                    val shiftedY = hit.localY.toFloat() - env.oy
                    val unrotX = (shiftedX * cosR + shiftedY * sinR) / effSc
                    val unrotY = (-shiftedX * sinR + shiftedY * cosR) / effSc
                    val inside = unrotX in (minLX - 4f)..(maxLX + 4f) && unrotY in (minLY - 4f)..(maxLY + 4f)
                    inst.hovered = inside
                    if (inside) {
                        inst.hoverLocalX = unrotX
                        inst.hoverLocalY = unrotY
                    }
                } else {
                    inst.hovered = false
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
