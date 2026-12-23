// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.time

import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.bus.ControlBusSpi
import dev.epiphy.api.bus.CoreFrameClockView
import dev.epiphy.api.bus.CorePrimitiveTarget
import dev.epiphy.api.bus.CoreTelemetryWriteView
import dev.epiphy.api.bus.DirectCoreWindow
import dev.epiphy.api.bus.InternalModuleCredential
import dev.epiphy.api.bus.WindowRequest
import dev.epiphy.api.bus.withDirectCore

/**
 * 面向渲染与视觉子模块的受控直通窗口与单调时钟协调器。
 *
 * 统一承载三类跨模块通用职责：
 * 1. 向控制总线申请并续租 `FRAME_CLOCK` 与 `TELEMETRY_WRITE` 直通窗口及模块凭证；
 * 2. 在热路径无堆分配读取单调动画时钟（通过 [AnimationTimeline] 保证直通时钟与本地 `System.nanoTime()` 切换时连续单调，致命 JVM 错误原样重抛）；
 * 3. 在渲染异常熔断时通过控制总线标准 `trip` 信号上报治理层。
 *
 * 已知边界：
 * - [readMonotonicNowNano] 仅用于动画时间轴推进，CPU 帧耗时预算测量必须直接对比同源物理 `System.nanoTime()`；
 * - 总线处于 `FAULT_QUARANTINED` 或窗口被撤销时自动回退至本地单调时间轴，不中断渲染主循环。
 */
class ManagedClientDirectWindow(
    private val ownerModuleId: String,
    private val clockFeatureId: String,
    private val clockReason: String,
    private val telemetryFeatureId: String,
    private val telemetryReason: String,
    private val telemetryChannelId: String,
    private val tripTarget: String,
    private val tripChannel: String
) {
    private class Binding(
        val bus: ControlBusSpi,
        val clock: DirectCoreWindow<CoreFrameClockView>?,
        val telemetry: DirectCoreWindow<CoreTelemetryWriteView>?,
        val credential: InternalModuleCredential?,
        val retryAt: Long
    ) {
        fun usable(): Boolean {
            if (clock?.isActive == false || telemetry?.isActive == false) return false
            return (clock != null && telemetry != null && credential != null) || System.nanoTime() - retryAt < 0
        }
    }

    @Volatile private var binding: Binding? = null

    private val baseNanoOrigin: Long = System.nanoTime()
    private val localClockSourceIdentity = Any()
    private val timeline = AnimationTimeline(localClockSourceIdentity, baseNanoOrigin)

    fun bindWindows() {
        renew(true)
    }

    private fun current(): Binding? {
        val bus = ControlBusHolder.currentOrNull()
        val cached = binding
        if (bus == null || bus.isQuarantined) {
            if (cached != null) renew(false)
            return null
        }
        return if (cached != null && cached.bus === bus && cached.usable()) cached else renew(false)
    }

    private inline fun <T> request(block: () -> T): T? = try {
        block()
    } catch (t: Throwable) {
        if (t is VirtualMachineError || t is LinkageError || t is ThreadDeath) throw t
        null
    }

    // Only cold paths take the lock. A denied facet must not suppress independent grants.
    @Synchronized
    private fun renew(explicit: Boolean): Binding? {
        val bus = ControlBusHolder.currentOrNull()
        if (bus == null || bus.isQuarantined) {
            binding = null
            return null
        }
        val old = binding?.takeIf { it.bus === bus }
        if (!explicit && old != null && old.usable()) return old
        val credential = old?.credential ?: request { bus.issueModuleCredential(ownerModuleId) }
        val clock = old?.clock?.takeIf { it.isActive } ?: request {
            bus.requestDirectWindow(
                WindowRequest(featureId = clockFeatureId, ownerModuleId = ownerModuleId,
                    targetPrimitive = CorePrimitiveTarget.FRAME_CLOCK, reason = clockReason),
                CoreFrameClockView::class.java
            )
        }
        val telemetry = old?.telemetry?.takeIf { it.isActive } ?: request {
            bus.requestDirectWindow(
                WindowRequest(featureId = telemetryFeatureId, ownerModuleId = ownerModuleId,
                    targetPrimitive = CorePrimitiveTarget.TELEMETRY_WRITE, reason = telemetryReason),
                CoreTelemetryWriteView::class.java
            )
        }
        if (ControlBusHolder.currentOrNull() !== bus || bus.isQuarantined) {
            binding = null
            return null
        }
        return Binding(bus, clock, telemetry, credential, System.nanoTime() + 1_000_000_000L)
            .also { binding = it }
    }

    // A failed in-flight read must never invalidate a newer grant.
    @Synchronized
    private fun pauseFailedFacet(lease: Binding, clockFailed: Boolean) {
        if (binding !== lease) return
        binding = Binding(lease.bus, if (clockFailed) null else lease.clock,
            if (clockFailed) lease.telemetry else null, lease.credential, System.nanoTime() + 1_000_000_000L)
    }

    fun readMonotonicNowNano(): Long {
        val lease = current()
        val bus = lease?.bus
        val win = lease?.clock
        var source: Any = localClockSourceIdentity
        val wallNow: Long
        val rawSourceNano: Long
        if (bus != null && win != null) {
            var winRead = 0L
            var winOk = false
            try {
                winRead = bus.withDirectCore(win) { it.nowNano() }
                winOk = true
            } catch (t: Throwable) {
                if (t is VirtualMachineError || t is LinkageError || t is ThreadDeath) throw t
                pauseFailedFacet(lease, clockFailed = true)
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

    fun recordSampleNanos(durationNs: Long) {
        val lease = current()
        val bus = lease?.bus
        val win = lease?.telemetry
        if (bus != null && win != null) {
            try {
                bus.withDirectCore(win) { it.recordSampleNanos(telemetryChannelId, durationNs) }
            } catch (t: Throwable) {
                if (t is VirtualMachineError || t is LinkageError || t is ThreadDeath) throw t
                pauseFailedFacet(lease, clockFailed = false)
            }
        }
    }

    fun emitTripSignal() {
        val lease = current() ?: return
        val bus = lease.bus
        val cred = lease.credential ?: return
        try {
            bus.emitModuleSignal(
                credential = cred,
                op = "trip",
                target = tripTarget,
                params = mapOf("channel" to tripChannel, "suspend" to false)
            )
        } catch (t: Throwable) {
            if (t is VirtualMachineError || t is LinkageError || t is ThreadDeath) throw t
        }
    }
}
