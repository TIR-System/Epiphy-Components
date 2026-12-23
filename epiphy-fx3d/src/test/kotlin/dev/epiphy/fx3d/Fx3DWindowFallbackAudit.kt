// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d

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
import dev.epiphy.fx3d.client.material.Fx3DRenderTypePool
import dev.epiphy.fx3d.client.world.Fx3DWorldClientEngine
import dev.epiphy.fx3d.common.Fx3DBlendMode
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * `epiphy-fx3d` 时钟窗口、遥测窗口、信号回退与材质告警日志异常边界审查。
 *
 * - **Control**：窗口活跃时正常直读核心单调时钟；当窗口被吊销（[RevokedCoreWindowException]）、总线进入隔离态或抛出普通可恢复 [RuntimeException] 时平滑降级回退至本地 `System.nanoTime()` 且不中断主流程；
 * - **Red**：当遇到 [VirtualMachineError]（如 OOM / StackOverflow）或 [LinkageError] 等严重 JVM 错误时，必须原样向外传播，严禁以无保护的 `catch (Throwable)` 静默吞没。
 */
object Fx3DWindowFallbackAudit {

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
        var controlledNano: Long = 777_888_999L
        val recordedTelemetryNanos = AtomicLong(-1L)
        val signalsEmitted = AtomicInteger(0)
        private val issuer = ModuleCredentialIssuer(20261214L)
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
                    signalsEmitted.incrementAndGet()
                    true
                }
                "toString" -> "ProgrammableBusDriver"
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

            // 1. Control + Red on bindControlBusWindows (credential & window request)
            driver.credentialThrow = IllegalStateException("bus warming up")
            try {
                Fx3DWorldClientEngine.bindControlBusWindows()
            } catch (t: Throwable) {
                failures.add("Control failed: recoverable IllegalStateException in bindControlBusWindows escaped: $t")
            }

            driver.credentialThrow = SimulatedVmFault("fatal OOM during credential issue")
            expectFatalPropagated("Fx3DWorldClientEngine.bindControlBusWindows(VirtualMachineError)", SimulatedVmFault::class.java, failures) {
                Fx3DWorldClientEngine.bindControlBusWindows()
            }
            driver.credentialThrow = null
            // A failed credential request no longer prevents either independent window grant.
            // Force the request under test even if both earlier grants are still active.
            driver.clockEpoch.incrementAndGet()


            driver.windowRequestThrow = SimulatedLinkageFault("fatal linkage error during requestDirectWindow")
            expectFatalPropagated("Fx3DWorldClientEngine.bindControlBusWindows(LinkageError)", SimulatedLinkageFault::class.java, failures) {
                Fx3DWorldClientEngine.bindControlBusWindows()
            }
            driver.windowRequestThrow = null

            // Bind healthy windows at a distinct clock epoch (e.g. 500_000_000L, far from System.nanoTime())
            // and verify monotonic progression, seamless fallback continuity, real-time fallback progression, and recovery.
            Fx3DWorldClientEngine.bindControlBusWindows()
            driver.controlledNano = 500_000_000L
            val activeT0 = Fx3DWorldClientEngine.readMonotonicNowNano()
            val activeMs0 = Fx3DWorldClientEngine.readMonotonicNowMs()
            driver.controlledNano = 520_000_000L // +20ms
            val activeT1 = Fx3DWorldClientEngine.readMonotonicNowNano()
            val activeMs1 = Fx3DWorldClientEngine.readMonotonicNowMs()
            driver.controlledNano = 555_000_000L // +35ms
            val activeT2 = Fx3DWorldClientEngine.readMonotonicNowNano()
            val activeMs2 = Fx3DWorldClientEngine.readMonotonicNowMs()
            if ((activeT1 - activeT0) != 20_000_000L || (activeT2 - activeT1) != 35_000_000L) {
                failures.add(
                    "Active clock window progression mismatch: expected deltas (+20ms, +35ms), got (${activeT1 - activeT0}ns, ${activeT2 - activeT1}ns)"
                )
            }
            if (kotlin.math.abs((activeMs1 - activeMs0) - 20.0) > 1e-3 || kotlin.math.abs((activeMs2 - activeMs1) - 35.0) > 1e-3) {
                failures.add("Active readMonotonicNowMs delta mismatch: ms0=$activeMs0, ms1=$activeMs1, ms2=$activeMs2")
            }

            // 2a. Transition continuity (Active -> Revoked Fallback): must neither jump backwards nor leap across clock epochs
            driver.clockNowThrow = RevokedCoreWindowException("concurrent epoch revocation mid-read")
            val wallAtRevoke = System.nanoTime()
            val fbT0 = Fx3DWorldClientEngine.readMonotonicNowNano()
            val wallAfterFb0 = System.nanoTime()
            val maxSwitchOverheadNs = kotlin.math.max(50_000_000L, (wallAfterFb0 - wallAtRevoke) + 50_000_000L)
            val switchDeltaNs = fbT0 - activeT2
            if (switchDeltaNs < 0L || switchDeltaNs > maxSwitchOverheadNs) {
                failures.add(
                    "Clock discontinuity on window revocation: activeT2=$activeT2, fbT0=$fbT0, switchDeltaNs=$switchDeltaNs " +
                        "(expected monotonic non-negative delta <= $maxSwitchOverheadNs)"
                )
            }

            // 2b. Fallback real-time progression: must advance with physical monotonic time (catches constant `1L`, frozen value, or fake +1ns counter)
            val wallBeforeSleep = System.nanoTime()
            val fbBeforeSleep = Fx3DWorldClientEngine.readMonotonicNowNano()
            val fbMsBeforeSleep = Fx3DWorldClientEngine.readMonotonicNowMs()
            Thread.sleep(25L)
            val fbAfterSleep = Fx3DWorldClientEngine.readMonotonicNowNano()
            val fbMsAfterSleep = Fx3DWorldClientEngine.readMonotonicNowMs()
            val wallAfterSleep = System.nanoTime()
            val physicalElapsedNs = wallAfterSleep - wallBeforeSleep
            val fallbackAdvancedNs = fbAfterSleep - fbBeforeSleep
            val minExpectedAdvanceNs = kotlin.math.max(10_000_000L, physicalElapsedNs / 2L)
            val maxExpectedAdvanceNs = physicalElapsedNs * 2L + 30_000_000L
            if (fallbackAdvancedNs < minExpectedAdvanceNs || fallbackAdvancedNs > maxExpectedAdvanceNs) {
                failures.add(
                    "Fallback clock failed real-time progression check: advanced=${fallbackAdvancedNs}ns over physical=${physicalElapsedNs}ns " +
                        "(expected in [$minExpectedAdvanceNs, $maxExpectedAdvanceNs])"
                )
            }
            val fallbackAdvancedMs = fbMsAfterSleep - fbMsBeforeSleep
            if (fallbackAdvancedMs < (minExpectedAdvanceNs / 1_000_000.0 - 0.5)) {
                failures.add("Fallback readMonotonicNowMs stalled: advancedMs=$fallbackAdvancedMs")
            }

            // 2c. Recovery continuity & progression (Fallback -> New Window at a completely different origin, e.g. 10_000L)
            driver.clockNowThrow = null
            driver.clockEpoch.incrementAndGet()
            driver.controlledNano = 10_000L
            Fx3DWorldClientEngine.bindControlBusWindows()
            val wallBeforeRec = System.nanoTime()
            val recT0 = Fx3DWorldClientEngine.readMonotonicNowNano()
            val wallAfterRec = System.nanoTime()
            val maxRecOverheadNs = kotlin.math.max(50_000_000L, (wallAfterRec - wallBeforeRec) + 50_000_000L)
            val recSwitchDeltaNs = recT0 - fbAfterSleep
            if (recSwitchDeltaNs < 0L || recSwitchDeltaNs > maxRecOverheadNs) {
                failures.add(
                    "Clock discontinuity on window recovery: fbAfterSleep=$fbAfterSleep, recT0=$recT0, recSwitchDeltaNs=$recSwitchDeltaNs " +
                        "(expected monotonic non-negative delta <= $maxRecOverheadNs)"
                )
            }
            driver.controlledNano = 50_010_000L // +50ms on recovered window
            val recT1 = Fx3DWorldClientEngine.readMonotonicNowNano()
            if ((recT1 - recT0) != 50_000_000L) {
                failures.add("Recovered window failed to drive clock progression: expected +50000000ns, got ${recT1 - recT0}ns")
            }
            driver.clockNowThrow = SimulatedVmFault("fatal StackOverflow/OOM inside clock facet")
            expectFatalPropagated("Fx3DWorldClientEngine.readMonotonicNowNano(VirtualMachineError)", SimulatedVmFault::class.java, failures) {
                Fx3DWorldClientEngine.readMonotonicNowNano()
            }
            driver.clockNowThrow = SimulatedLinkageFault("fatal LinkageError inside clock facet")
            expectFatalPropagated("Fx3DWorldClientEngine.readMonotonicNowNano(LinkageError)", SimulatedLinkageFault::class.java, failures) {
                Fx3DWorldClientEngine.readMonotonicNowNano()
            }
            driver.clockNowThrow = null

            // 3. Control + Red on circuit breaker trip signal emission
            Fx3DWorldClientEngine.circuitBreaker.reset()
            driver.signalThrow = IllegalStateException("recoverable signal rejection")
            repeat(Fx3DWorldClientEngine.circuitBreaker.tripThreshold) {
                Fx3DWorldClientEngine.circuitBreaker.recordFailure(RuntimeException("render glitch $it"), "audit")
            }
            Fx3DWorldClientEngine.circuitBreaker.reset()
            driver.signalThrow = SimulatedVmFault("fatal VM error during emitModuleSignal")
            expectFatalPropagated("Fx3DWorldClientEngine.onWorldCompositorTripped(VirtualMachineError)", SimulatedVmFault::class.java, failures) {
                repeat(Fx3DWorldClientEngine.circuitBreaker.tripThreshold) {
                    Fx3DWorldClientEngine.circuitBreaker.recordFailure(RuntimeException("render glitch $it"), "audit")
                }
            }
            driver.signalThrow = null
            Fx3DWorldClientEngine.circuitBreaker.reset()

            // 4. Control: Fx3DBlendMode.parseOrWarn still degrades cleanly on unknown value
            if (Fx3DBlendMode.parseOrWarn("__audit_unknown_mode__") != Fx3DBlendMode.TRANSLUCENT) {
                failures.add("Control failed: Fx3DBlendMode.parseOrWarn did not degrade to TRANSLUCENT")
            }

            // 5. Red structural bytecode invariant across all methods (including telemetry write inside render stage,
            // Fx3DMaterialEnums, and Fx3DRenderTypePool): no catch(java/lang/Throwable) block may silently swallow fatal JVM Errors.
            for (targetClass in listOf(
                Fx3DWorldClientEngine::class.java,
                Fx3DBlendMode::class.java,
                Fx3DBlendMode.Companion::class.java,
                Fx3DRenderTypePool::class.java
            )) {
                val swallowingHandlers = findUnfilteredThrowableSwallowers(targetClass)
                if (swallowingHandlers.isNotEmpty()) {
                    failures.add(
                        "${targetClass.simpleName} contains unfiltered catch(Throwable) handlers that swallow fatal JVM Errors: $swallowingHandlers"
                    )
                }
            }
            // 6. Red cross-clock-domain subtraction invariant: animation clock (readMonotonicNowNano) must never be
            // subtracted from or by physical CPU stopwatch (System.nanoTime) for frame budget or telemetry duration.
            val controls = findCrossClockDomainSubtractions(DomainControl::class.java)
            check(controls.map { it.substringBefore("(") }.toSet() == setOf("mixed", "direct", "viaField")) { "Clock wrapper/branch controls: $controls" }
            val crossClockMixes = findCrossClockDomainSubtractions(Fx3DWorldClientEngine::class.java)
            if (crossClockMixes.isNotEmpty()) {
                failures.add(
                    "Fx3DWorldClientEngine mixes animation clock and physical System.nanoTime() in elapsed-time subtraction: $crossClockMixes"
                )
            }

            // Behavioral skew verification: even when animation clock is skewed +/-10s relative to System.nanoTime(),
            // physical CPU telemetry duration stays accurate in microseconds without truncation or multi-second distortion.
            driver.telemetryEpoch.incrementAndGet()
            Fx3DWorldClientEngine.bindControlBusWindows()
            driver.controlledNano = System.nanoTime() - 10_000_000_000L
            Fx3DWorldClientEngine.readMonotonicNowNano()
            val cpuStartLag = System.nanoTime()
            val recordedLagNs = Fx3DWorldClientEngine.finishWorldRenderCpuPass(cpuStartLag, cpuStartLag + 420_000L)
            if (recordedLagNs != 420_000L || driver.recordedTelemetryNanos.get() != 420_000L || Fx3DWorldClientEngine.lastRenderUs != 420L) {
                failures.add(
                    "Physical CPU telemetry distorted under -10s animation skew: dtNs=$recordedLagNs, bus=${driver.recordedTelemetryNanos.get()}, lastUs=${Fx3DWorldClientEngine.lastRenderUs}"
                )
            }
            driver.controlledNano = System.nanoTime() + 10_000_000_000L
            Fx3DWorldClientEngine.readMonotonicNowNano()
            val cpuStartLead = System.nanoTime()
            val recordedLeadNs = Fx3DWorldClientEngine.finishWorldRenderCpuPass(cpuStartLead, cpuStartLead + 315_000L)
            if (recordedLeadNs != 315_000L || driver.recordedTelemetryNanos.get() != 315_000L || Fx3DWorldClientEngine.lastRenderUs != 315L) {
                failures.add(
                    "Physical CPU telemetry truncated/distorted under +10s animation skew: dtNs=$recordedLeadNs, bus=${driver.recordedTelemetryNanos.get()}, lastUs=${Fx3DWorldClientEngine.lastRenderUs}"
                )
            }

            // 7. High-frequency clock sampling allocation & concurrent clock-source switching stress test
            verifyHighFreqClockAllocationAndConcurrentSwitch(driver, failures)
        } finally {
            Fx3DWorldClientEngine.circuitBreaker.reset()
            driver.clockEpoch.incrementAndGet()
            driver.telemetryEpoch.incrementAndGet()
            ControlBusHolder.resetForTest(previousBus)
        }

        if (failures.isNotEmpty()) {
            failures.forEach { System.err.println("[Fx3DWindowFallbackAudit] FAIL: $it") }
            throw AssertionError("Fx3DWindowFallbackAudit failed (${failures.size}): $failures")
        }
        println("[Fx3DWindowFallbackAudit] Control + Red invariants passed.")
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
            Fx3DWorldClientEngine.bindControlBusWindows()
            // Warm up JIT
            dev.epiphy.verification.ClockAllocation.verify(allocBean) {
                driver.controlledNano += 1_000L
                Fx3DWorldClientEngine.readMonotonicNowNano()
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
                        Fx3DWorldClientEngine.bindControlBusWindows()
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
                    Fx3DWorldClientEngine.bindControlBusWindows()
                    switcherActive.set(false)
                    switchDone.set(true)
                }
            })
            repeat(readerCount) { workerIdx ->
                futures.add(pool.submit {
                    var prev = Fx3DWorldClientEngine.readMonotonicNowNano()
                    preSwitchReads.set(workerIdx, prev)
                    readersEntered.countDown()
                    startSwitch.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    var lastSeenRound = 0
                    var distinct = 0
                    var postReads = 0
                    while (!switchDone.get() || postReads < 200) {
                        val activeNow = switcherActive.get()
                        val roundNow = switchRound.get()
                        val cur = Fx3DWorldClientEngine.readMonotonicNowNano()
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
            "[Fx3DWindowFallbackAudit] Concurrent switch overlapReads=$observedOverlap, minDistinctRoundsPerReader=$minRounds/$switchRounds"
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

    private fun findUnfilteredThrowableSwallowers(cls: Class<*>): List<String> {
        val resPath = cls.name.replace('.', '/') + ".class"
        val bytes = cls.classLoader.getResourceAsStream(resPath)?.use { it.readBytes() }
            ?: error("Cannot read bytecode for $resPath")
        val cn = ClassNode(Opcodes.ASM9)
        ClassReader(bytes).accept(cn, 0)
        val offenders = ArrayList<String>()
        for (mn in cn.methods) {
            for (tcb in mn.tryCatchBlocks) {
                if (tcb.type != "java/lang/Throwable" && tcb.type != "java/lang/Error") continue
                // Walk instructions from handler label up to the next label/return to verify fatal JVM errors are rethrown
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
