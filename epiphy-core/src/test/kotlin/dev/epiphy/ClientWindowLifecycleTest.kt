// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy

import dev.epiphy.api.bus.*
import dev.epiphy.core.time.ManagedClientDirectWindow
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ClientWindowLifecycleTest {
    private class Host {
        val epoch = AtomicInteger()
        val credentials = ModuleCredentialIssuer()
        var reads = 0
        var written = 0L
        var trips = 0
        var grants = 0
        var denyClock = false
        var failRead = false
        var quarantined = false
        val bus = java.lang.reflect.Proxy.newProxyInstance(ControlBusSpi::class.java.classLoader,
            arrayOf(ControlBusSpi::class.java)) { _, method, args ->
            when (method.name) {
                "getMode" -> if (quarantined) BusOperatingMode.FAULT_QUARANTINED else BusOperatingMode.GOVERNED_CORE_BUS
                "isQuarantined", "getIsQuarantined" -> quarantined
                "issueModuleCredential" -> credentials.issue(args[0] as String)
                "requestDirectWindow" -> {
                    val req = args[0] as WindowRequest
                    grants++
                    if (denyClock && req.targetPrimitive == CorePrimitiveTarget.FRAME_CLOCK) throw SecurityException("denied")
                    val facet = if (req.targetPrimitive == CorePrimitiveTarget.FRAME_CLOCK) object : CoreFrameClockView {
                        override fun nowNano(): Long {
                            reads++
                            if (failRead) error("transient clock failure")
                            return System.nanoTime()
                        }
                        override fun elapsedMillis() = 0.0
                    } else object : CoreTelemetryWriteView {
                        override fun recordSampleNanos(channelId: String, durationNanos: Long) { written += durationNanos }
                    }
                    DirectCoreWindow(req.featureId, req.ownerModuleId, req.targetPrimitive, req.reason, epoch.get(), epoch, facet)
                }
                "emitModuleSignal" -> credentials.verify(args[0] as InternalModuleCredential).also { if (it) trips++ }
                else -> error(method.name)
            }
        } as ControlBusSpi
    }

    @Test
    fun replacementRevocationAndQuarantine() {
        val old = ControlBusHolder.currentOrNull()
        val a = Host()
        val b = Host()
        val windows = ManagedClientDirectWindow("probe", "clock", "clock probe", "stats", "stats probe", "test", "test", "test")
        try {
            ControlBusHolder.resetForTest(a.bus)
            windows.bindWindows()
            val before = windows.readMonotonicNowNano()
            windows.recordSampleNanos(11)
            ControlBusHolder.resetForTest(b.bus)
            assertTrue(windows.readMonotonicNowNano() >= before)
            windows.recordSampleNanos(13)
            windows.emitTripSignal()
            assertEquals(11L, a.written)
            assertEquals(1, a.reads)
            assertEquals(13L, b.written)
            assertEquals(1, b.trips)
            b.epoch.incrementAndGet()
            windows.readMonotonicNowNano()
            windows.recordSampleNanos(17)
            assertEquals(30L, b.written)
            b.quarantined = true
            windows.recordSampleNanos(100)
            windows.emitTripSignal()
            assertEquals(30L, b.written)
            assertEquals(1, b.trips)
            b.quarantined = false
            windows.recordSampleNanos(19)
            assertEquals(49L, b.written)
            val partial = Host().apply { denyClock = true }
            ControlBusHolder.resetForTest(partial.bus)
            repeat(100) { windows.readMonotonicNowNano() }
            windows.recordSampleNanos(23)
            assertEquals(2, partial.grants)
            assertEquals(23L, partial.written)
            partial.denyClock = false
            windows.bindWindows()
            windows.readMonotonicNowNano()
            assertEquals(1, partial.reads)
            assertEquals(3, partial.grants)
            partial.failRead = true
            repeat(100) { windows.readMonotonicNowNano() }
            assertEquals(2, partial.reads)
            windows.recordSampleNanos(5)
            assertEquals(28L, partial.written)
            partial.failRead = false
            windows.bindWindows()
            windows.readMonotonicNowNano()
            assertEquals(3, partial.reads)
        } finally { ControlBusHolder.resetForTest(old) }
    }
}
