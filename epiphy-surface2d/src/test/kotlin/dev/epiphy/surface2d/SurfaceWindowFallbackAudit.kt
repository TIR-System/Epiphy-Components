// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.bus.ControlBusSpi
import dev.epiphy.api.bus.CoordinationBroker
import dev.epiphy.api.bus.CoreFrameClockView
import dev.epiphy.api.bus.CoreTelemetryWriteView
import dev.epiphy.api.bus.DirectCoreWindow
import dev.epiphy.api.bus.ModuleCredentialIssuer
import dev.epiphy.api.bus.RevokedCoreWindowException
import dev.epiphy.api.bus.WindowRequest
import dev.epiphy.surface2d.client.scene.Surface2DClientEngine
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/**
 * `epiphy-surface2d` 时钟窗口、遥测窗口与熔断信号回退异常边界兄弟审查（与 `epiphy-fx3d` 同机制横向核验）。
 *
 * - **Control**：活跃窗口直读单调时钟；窗口被吊销（[RevokedCoreWindowException]）或抛出普通可恢复 [RuntimeException] 时平滑降级回退至 `System.nanoTime()`；
 * - **Red**：遇到 [VirtualMachineError] 或 [LinkageError] 等严重 JVM 错误时必须向外传播，不得被 `catch (Throwable)` 静默吞没。
 */
object SurfaceWindowFallbackAudit {

    private class SimulatedVmFault(msg: String) : VirtualMachineError(msg)
    private class SimulatedLinkageFault(msg: String) : LinkageError(msg)

    private class ProgrammableBusDriver {
        var mode: BusOperatingMode = BusOperatingMode.GOVERNED_CORE_BUS
        val clockEpoch = AtomicInteger(1)
        val telemetryEpoch = AtomicInteger(1)
        var credentialThrow: Throwable? = null
        var windowRequestThrow: Throwable? = null
        var clockNowThrow: Throwable? = null
        var telemetryRecordThrow: Throwable? = null
        var signalThrow: Throwable? = null
        var controlledNano: Long = 333_444_555L
        val recordedTelemetryNanos = java.util.concurrent.atomic.AtomicLong(-1L)
        private val issuer = ModuleCredentialIssuer(2026121402L)
        private val broker = CoordinationBroker()

        val proxy: ControlBusSpi = Proxy.newProxyInstance(
            ControlBusSpi::class.java.classLoader,
            arrayOf(ControlBusSpi::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getMode" -> mode
                "isGoverned" -> mode == BusOperatingMode.GOVERNED_CORE_BUS
                "isQuarantined" -> mode == BusOperatingMode.FAULT_QUARANTINED
                "isDirectEngineAccessAllowed" -> false
                "getCoordinationBroker" -> broker
                "getEomBridge" -> null
                "issueModuleCredential" -> {
                    credentialThrow?.let { throw it }
                    issuer.issue(args[0] as String)
                }
                "requestDirectWindow" -> {
                    windowRequestThrow?.let { throw it }
                    val req = args[0] as WindowRequest
                    val expected = args[1] as Class<*>
                    when (expected) {
                        CoreFrameClockView::class.java -> DirectCoreWindow(
                            featureId = req.featureId,
                            ownerModuleId = req.ownerModuleId,
                            targetPrimitive = req.targetPrimitive,
                            reason = req.reason,
                            grantedEpoch = clockEpoch.get(),
                            epochSlot = clockEpoch,
                            rawFacet = object : CoreFrameClockView {
                                override fun nowNano(): Long {
                                    clockNowThrow?.let { throw it }
                                    return controlledNano
                                }
                                override fun elapsedMillis(): Double = controlledNano / 1_000_000.0
                            }
                        )
                        CoreTelemetryWriteView::class.java -> DirectCoreWindow(
                            featureId = req.featureId,
                            ownerModuleId = req.ownerModuleId,
                            targetPrimitive = req.targetPrimitive,
                            reason = req.reason,
                            grantedEpoch = telemetryEpoch.get(),
                            epochSlot = telemetryEpoch,
                            rawFacet = object : CoreTelemetryWriteView {
                                override fun recordSampleNanos(channelId: String, durationNanos: Long) {
                                    telemetryRecordThrow?.let { throw it }
                                    recordedTelemetryNanos.set(durationNanos)
                                }
                            }
                        )
                        else -> throw UnsupportedOperationException("Unexpected window facet: $expected")
                    }
                }
                "emitModuleSignal" -> {
                    signalThrow?.let { throw it }
                    true
                }
                "toString" -> "SurfaceProgrammableBusDriver"
                "hashCode" -> System.identityHashCode(this)
                "equals" -> args?.getOrNull(0) === this
                else -> throw UnsupportedOperationException("Unhandled ControlBusSpi call: ${method.name}")
            }
        } as ControlBusSpi
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val previousBus = ControlBusHolder.currentOrNull()
        val failures = ArrayList<String>()
        val driver = ProgrammableBusDriver()
        try {
            ControlBusHolder.resetForTest(driver.proxy)

            driver.credentialThrow = IllegalStateException("recoverable startup race")
            try {
                Surface2DClientEngine.bindControlBusWindows()
            } catch (t: Throwable) {
                failures.add("Control failed: recoverable exception escaped Surface2DClientEngine.bindControlBusWindows: $t")
            }

            driver.credentialThrow = SimulatedVmFault("fatal OOM in Surface2D credential issue")
            expectFatalPropagated("Surface2DClientEngine.bindControlBusWindows(VirtualMachineError)", SimulatedVmFault::class.java, failures) {
                Surface2DClientEngine.bindControlBusWindows()
            }
            driver.credentialThrow = null
            // A failed credential request no longer prevents either independent window grant.
            // Force the request under test even if both earlier grants are still active.
            driver.clockEpoch.incrementAndGet()
            driver.windowRequestThrow = SimulatedLinkageFault("fatal failure on clock renewal")
            expectFatalPropagated("Surface2DClientEngine.bindControlBusWindows(LinkageError)", SimulatedLinkageFault::class.java, failures) {
                Surface2DClientEngine.bindControlBusWindows()
            }
            driver.windowRequestThrow = null


            Surface2DClientEngine.bindControlBusWindows()
            driver.controlledNano = 500_000_000L
            val activeT0 = Surface2DClientEngine.readMonotonicNowNano()
            val activeMs0 = Surface2DClientEngine.readMonotonicNowMs()
            driver.controlledNano = 518_000_000L // +18ms
            val activeT1 = Surface2DClientEngine.readMonotonicNowNano()
            val activeMs1 = Surface2DClientEngine.readMonotonicNowMs()
            driver.controlledNano = 548_000_000L // +30ms
            val activeT2 = Surface2DClientEngine.readMonotonicNowNano()
            val activeMs2 = Surface2DClientEngine.readMonotonicNowMs()
            if ((activeT1 - activeT0) != 18_000_000L || (activeT2 - activeT1) != 30_000_000L) {
                failures.add(
                    "Active Surface2D clock window progression mismatch: expected (+18ms, +30ms), got (${activeT1 - activeT0}ns, ${activeT2 - activeT1}ns)"
                )
            }
            if (kotlin.math.abs((activeMs1 - activeMs0) - 18.0) > 1e-3 || kotlin.math.abs((activeMs2 - activeMs1) - 30.0) > 1e-3) {
                failures.add("Active Surface2D readMonotonicNowMs delta mismatch: ms0=$activeMs0, ms1=$activeMs1, ms2=$activeMs2")
            }

            // Transition continuity (Active -> Revoked Fallback)
            driver.clockNowThrow = RevokedCoreWindowException("window revoked mid-frame")
            val wallAtRevoke = System.nanoTime()
            val fbT0 = Surface2DClientEngine.readMonotonicNowNano()
            val wallAfterFb0 = System.nanoTime()
            val maxSwitchOverheadNs = kotlin.math.max(50_000_000L, (wallAfterFb0 - wallAtRevoke) + 50_000_000L)
            val switchDeltaNs = fbT0 - activeT2
            if (switchDeltaNs < 0L || switchDeltaNs > maxSwitchOverheadNs) {
                failures.add(
                    "Surface2D clock discontinuity on window revocation: activeT2=$activeT2, fbT0=$fbT0, switchDeltaNs=$switchDeltaNs " +
                        "(expected monotonic non-negative delta <= $maxSwitchOverheadNs)"
                )
            }

            // Fallback real-time progression (catches constant `1L`, frozen value, or fake +1ns counter)
            val wallBeforeSleep = System.nanoTime()
            val fbBeforeSleep = Surface2DClientEngine.readMonotonicNowNano()
            val fbMsBeforeSleep = Surface2DClientEngine.readMonotonicNowMs()
            Thread.sleep(25L)
            val fbAfterSleep = Surface2DClientEngine.readMonotonicNowNano()
            val fbMsAfterSleep = Surface2DClientEngine.readMonotonicNowMs()
            val wallAfterSleep = System.nanoTime()
            val physicalElapsedNs = wallAfterSleep - wallBeforeSleep
            val fallbackAdvancedNs = fbAfterSleep - fbBeforeSleep
            val minExpectedAdvanceNs = kotlin.math.max(10_000_000L, physicalElapsedNs / 2L)
            val maxExpectedAdvanceNs = physicalElapsedNs * 2L + 30_000_000L
            if (fallbackAdvancedNs < minExpectedAdvanceNs || fallbackAdvancedNs > maxExpectedAdvanceNs) {
                failures.add(
                    "Surface2D fallback clock failed real-time progression check: advanced=${fallbackAdvancedNs}ns over physical=${physicalElapsedNs}ns " +
                        "(expected in [$minExpectedAdvanceNs, $maxExpectedAdvanceNs])"
                )
            }
            if ((fbMsAfterSleep - fbMsBeforeSleep) < (minExpectedAdvanceNs / 1_000_000.0 - 0.5)) {
                failures.add("Surface2D fallback readMonotonicNowMs stalled: advancedMs=${fbMsAfterSleep - fbMsBeforeSleep}")
            }

            // Recovery continuity & progression (Fallback -> New Window at origin 20_000L)
            driver.clockNowThrow = null
            driver.clockEpoch.incrementAndGet()
            driver.controlledNano = 20_000L
            Surface2DClientEngine.bindControlBusWindows()
            val wallBeforeRec = System.nanoTime()
            val recT0 = Surface2DClientEngine.readMonotonicNowNano()
            val wallAfterRec = System.nanoTime()
            val maxRecOverheadNs = kotlin.math.max(50_000_000L, (wallAfterRec - wallBeforeRec) + 50_000_000L)
            val recSwitchDeltaNs = recT0 - fbAfterSleep
            if (recSwitchDeltaNs < 0L || recSwitchDeltaNs > maxRecOverheadNs) {
                failures.add(
                    "Surface2D clock discontinuity on window recovery: fbAfterSleep=$fbAfterSleep, recT0=$recT0, recSwitchDeltaNs=$recSwitchDeltaNs " +
                        "(expected monotonic non-negative delta <= $maxRecOverheadNs)"
                )
            }
            driver.controlledNano = 45_020_000L // +45ms from 20_000L
            val recT1 = Surface2DClientEngine.readMonotonicNowNano()
            if ((recT1 - recT0) != 45_000_000L) {
                failures.add("Surface2D recovered window failed to drive clock progression: expected +45000000ns, got ${recT1 - recT0}ns")
            }
            driver.clockNowThrow = SimulatedVmFault("fatal VM error in Surface2D clock read")
            expectFatalPropagated("Surface2DClientEngine.readMonotonicNowNano(VirtualMachineError)", SimulatedVmFault::class.java, failures) {
                Surface2DClientEngine.readMonotonicNowNano()
            }
            driver.clockNowThrow = SimulatedLinkageFault("fatal LinkageError in Surface2D clock read")
            expectFatalPropagated("Surface2DClientEngine.readMonotonicNowNano(LinkageError)", SimulatedLinkageFault::class.java, failures) {
                Surface2DClientEngine.readMonotonicNowNano()
            }
            driver.clockNowThrow = null

            val swallowing = findWindowMethodThrowableSwallowers(Surface2DClientEngine::class.java)
            if (swallowing.isNotEmpty()) {
                failures.add("Surface2DClientEngine window/telemetry/trip paths swallow fatal JVM Errors: $swallowing")
            }
            val controls = findCrossClockDomainSubtractions(DomainControl::class.java)
            check(controls.map { it.substringBefore("(") }.toSet() == setOf("mixed", "direct", "viaField")) { "Clock wrapper/branch controls: $controls" }
            val crossClockMixes = findCrossClockDomainSubtractions(Surface2DClientEngine::class.java)
            if (crossClockMixes.isNotEmpty()) {
                failures.add(
                    "Surface2DClientEngine mixes animation clock and physical System.nanoTime() in elapsed-time subtraction: $crossClockMixes"
                )
            }

            // Behavioral skew verification: +/-10s animation clock skew must neither falsely trip low-priority frame budget
            // nor distort physical compositor CPU telemetry.
            driver.telemetryEpoch.incrementAndGet()
            Surface2DClientEngine.bindControlBusWindows()
            driver.controlledNano = System.nanoTime() - 10_000_000_000L
            Surface2DClientEngine.readMonotonicNowNano()
            val cpuStart = System.nanoTime()
            val budget2Ms = 2_000_000L
            if (Surface2DClientEngine.isOverFrameCpuBudget(cpuStart, budget2Ms, instancePriority = 1, cpuNowNano = cpuStart + 250_000L)) {
                failures.add("Low-priority Surface2D layer falsely throttled at 0.25ms physical CPU elapsed under -10s animation clock skew")
            }
            if (!Surface2DClientEngine.isOverFrameCpuBudget(cpuStart, budget2Ms, instancePriority = 1, cpuNowNano = cpuStart + 2_500_000L)) {
                failures.add("Low-priority Surface2D layer failed to throttle at 2.5ms physical CPU elapsed")
            }
            if (Surface2DClientEngine.isOverFrameCpuBudget(cpuStart, budget2Ms, instancePriority = 3, cpuNowNano = cpuStart + 2_500_000L)) {
                failures.add("High-priority (priority=3) Surface2D layer must remain exempt from low-priority budget throttling")
            }
            val compElapsed = Surface2DClientEngine.finishCompositorCpuPass(cpuStart, cpuStart + 640_000L)
            if (compElapsed != 640_000L || driver.recordedTelemetryNanos.get() != 640_000L) {
                failures.add("Surface2D compositor physical telemetry distorted under animation skew: elapsed=$compElapsed, recorded=${driver.recordedTelemetryNanos.get()}")
            }

            // High-frequency clock sampling allocation & concurrent clock-source switching stress test
            verifyHighFreqClockAllocationAndConcurrentSwitch(driver, failures)
        } finally {
            driver.clockEpoch.incrementAndGet()
            driver.telemetryEpoch.incrementAndGet()
            ControlBusHolder.resetForTest(previousBus)
        }

        if (failures.isNotEmpty()) {
            failures.forEach { System.err.println("[SurfaceWindowFallbackAudit] FAIL: $it") }
            throw AssertionError("SurfaceWindowFallbackAudit failed (${failures.size}): $failures")
        }
        println("[SurfaceWindowFallbackAudit] Control + Red invariants passed.")
    }

    private fun verifyHighFreqClockAllocationAndConcurrentSwitch(
        driver: ProgrammableBusDriver,
        failures: MutableList<String>
    ) {
        val allocBean = java.lang.management.ManagementFactory.getPlatformMXBean(
            com.sun.management.ThreadMXBean::class.java
        )
        if (allocBean != null && allocBean.isThreadAllocatedMemorySupported) {
            if (!allocBean.isThreadAllocatedMemoryEnabled) {
                allocBean.isThreadAllocatedMemoryEnabled = true
            }
            driver.clockNowThrow = null
            driver.clockEpoch.incrementAndGet()
            driver.controlledNano = System.nanoTime()
            Surface2DClientEngine.bindControlBusWindows()
            dev.epiphy.verification.ClockAllocation.verify(allocBean) {
                driver.controlledNano += 1_000L
                Surface2DClientEngine.readMonotonicNowNano()
            }
        } else {
            println("UNMEASURED: thread allocation counting unavailable")
        }

        // Synchronized concurrent clock-source switching: barrier ensures all 6 readers are live BEFORE switching begins,
        // and switcher paces rounds against actual reader progress so concurrent overlap is provably exercised.
        val readerCount = 6
        val switchRounds = 60
        val readersEntered = java.util.concurrent.CountDownLatch(readerCount)
        val startSwitch = java.util.concurrent.CountDownLatch(1)
        val switcherActive = java.util.concurrent.atomic.AtomicBoolean(false)
        val switchDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val switchRound = java.util.concurrent.atomic.AtomicInteger(0)
        val readsPerReader = java.util.concurrent.atomic.AtomicLongArray(readerCount)
        val overlapReads = java.util.concurrent.atomic.AtomicLong(0)
        val preSwitchReads = java.util.concurrent.atomic.AtomicLongArray(readerCount)
        val postSwitchReads = java.util.concurrent.atomic.AtomicLongArray(readerCount)
        val distinctRoundsSeen = java.util.concurrent.atomic.AtomicIntegerArray(readerCount)
        val concurrencyErrors = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(readerCount + 1)
        try {
            val futures = ArrayList<java.util.concurrent.Future<*>>()
            futures.add(pool.submit {
                if (!readersEntered.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    concurrencyErrors.add("Timed out waiting for all $readerCount reader threads to enter pre-switch barrier")
                    startSwitch.countDown()
                    switchDone.set(true)
                    return@submit
                }
                switcherActive.set(true)
                startSwitch.countDown()
                try {
                    val baselinePerReader = LongArray(readerCount)
                    for (round in 1..switchRounds) {
                        for (i in 0 until readerCount) {
                            baselinePerReader[i] = readsPerReader.get(i)
                        }
                        driver.mode = if (round % 3 == 0) BusOperatingMode.FAULT_QUARANTINED else BusOperatingMode.GOVERNED_CORE_BUS
                        driver.clockEpoch.incrementAndGet()
                        driver.controlledNano = round * 1_000_000L
                        Surface2DClientEngine.bindControlBusWindows()
                        switchRound.set(round)
                        val waitDeadline = System.nanoTime() + 50_000_000L
                        while (System.nanoTime() < waitDeadline) {
                            var allAdvanced = true
                            for (i in 0 until readerCount) {
                                if (readsPerReader.get(i) <= baselinePerReader[i]) {
                                    allAdvanced = false
                                    break
                                }
                            }
                            if (allAdvanced) break
                            Thread.onSpinWait()
                        }
                    }
                } finally {
                    driver.mode = BusOperatingMode.GOVERNED_CORE_BUS
                    driver.clockEpoch.incrementAndGet()
                    Surface2DClientEngine.bindControlBusWindows()
                    switcherActive.set(false)
                    switchDone.set(true)
                }
            })
            repeat(readerCount) { workerIdx ->
                futures.add(pool.submit {
                    var prev = Surface2DClientEngine.readMonotonicNowNano()
                    preSwitchReads.set(workerIdx, prev)
                    readersEntered.countDown()
                    startSwitch.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    var lastSeenRound = 0
                    var distinct = 0
                    var postReads = 0
                    while (!switchDone.get() || postReads < 200) {
                        val activeNow = switcherActive.get()
                        val roundNow = switchRound.get()
                        val cur = Surface2DClientEngine.readMonotonicNowNano()
                        if (cur < prev) {
                            concurrencyErrors.add("Worker #$workerIdx observed backward clock jump during concurrent source switch: prev=$prev -> cur=$cur")
                            break
                        }
                        prev = cur
                        readsPerReader.incrementAndGet(workerIdx)
                        if (activeNow) {
                            overlapReads.incrementAndGet()
                        }
                        if (roundNow != lastSeenRound) {
                            lastSeenRound = roundNow
                            distinct++
                        }
                        if (switchDone.get()) {
                            postReads++
                        }
                    }
                    postSwitchReads.set(workerIdx, prev)
                    distinctRoundsSeen.set(workerIdx, distinct)
                })
            }
            for (f in futures) f.get()
        } finally {
            switcherActive.set(false)
            switchDone.set(true)
            startSwitch.countDown()
            driver.mode = BusOperatingMode.GOVERNED_CORE_BUS
            pool.shutdownNow()
        }
        val observedOverlap = overlapReads.get()
        val minRounds = (0 until readerCount).minOf { distinctRoundsSeen.get(it) }
        println(
            "[SurfaceWindowFallbackAudit] Concurrent switch overlapReads=$observedOverlap, minDistinctRoundsPerReader=$minRounds/$switchRounds"
        )
        if (concurrencyErrors.isNotEmpty()) {
            failures.add("Concurrent clock-source switch failed: ${concurrencyErrors.peek()}")
        }
        if (observedOverlap < 500L) {
            failures.add("Concurrent clock-source switch lacked real overlap: overlapReads=$observedOverlap (expected >= 500)")
        }
        for (i in 0 until readerCount) {
            val pre = preSwitchReads.get(i)
            val post = postSwitchReads.get(i)
            val seen = distinctRoundsSeen.get(i)
            if (pre <= 0L || post < pre) {
                failures.add("Reader #$i pre/post switch monotonicity evidence invalid: pre=$pre, post=$post")
            }
            if (seen < 5) {
                failures.add("Reader #$i did not span enough concurrent switch rounds: seen=$seen (expected >= 5)")
            }
        }
    }

    private fun expectFatalPropagated(
        site: String,
        expectedType: Class<out Error>,
        failures: MutableList<String>,
        block: () -> Unit
    ) {
        try {
            block()
            failures.add("$site swallowed fatal ${expectedType.simpleName} instead of propagating it")
        } catch (t: Throwable) {
            if (!expectedType.isInstance(t)) {
                failures.add("$site threw unexpected ${t::class.java.name} instead of ${expectedType.simpleName}")
            }
        }
    }

    private object DomainControl {
        private val clock = dev.epiphy.core.time.AnimationTimeline(this, 0L)
        fun readMonotonicNowNano(): Long = clock.map(this, 7L, 7L)
        fun throughHelper(): Long = readMonotonicNowNano()
        fun mixed(flag: Boolean): Long {
            val sample = if (flag) throughHelper() else 0L
            return System.nanoTime() - sample
        }
        fun direct(): Long = System.nanoTime() - readMonotonicNowNano()
        private var stored = 0L
        fun viaField(): Long {
            stored = throughHelper()
            return System.nanoTime() - stored
        }
        fun valid(): Long = throughHelper() - readMonotonicNowNano()
    }

    private fun findCrossClockDomainSubtractions(cls: Class<*>): List<String> =
        dev.epiphy.verification.ClockDomains.inspect(cls)

    private fun findWindowMethodThrowableSwallowers(cls: Class<*>): List<String> {
        val resPath = cls.name.replace('.', '/') + ".class"
        val bytes = cls.classLoader.getResourceAsStream(resPath)?.use { it.readBytes() }
            ?: error("Cannot read bytecode for $resPath")
        val cn = ClassNode(Opcodes.ASM9)
        ClassReader(bytes).accept(cn, 0)
        val offenders = ArrayList<String>()
        for (mn in cn.methods) {
            for (tcb in mn.tryCatchBlocks) {
                if (tcb.type != "java/lang/Throwable" && tcb.type != "java/lang/Error") continue
                var cur = tcb.handler.next
                var guardsFatal = false
                var steps = 0
                while (cur != null && steps < 40) {
                    if (cur.opcode == Opcodes.ATHROW) {
                        guardsFatal = true
                        break
                    }
                    if (cur is MethodInsnNode && (
                        cur.name.contains("rethrowIfFatal", ignoreCase = true) ||
                            cur.name == "recordFailure"
                        )
                    ) {
                        guardsFatal = true
                        break
                    }
                    if (cur.opcode in Opcodes.IRETURN..Opcodes.RETURN) {
                        break
                    }
                    cur = cur.next
                    steps++
                }
                if (!guardsFatal) {
                    offenders.add("${mn.name}${mn.desc} catches ${tcb.type} without fatal Error rethrow")
                }
            }
        }
        return offenders
    }
}
