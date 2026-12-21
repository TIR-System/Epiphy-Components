// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.kernel

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.bus.BusSignalValidator
import dev.epiphy.api.bus.CapabilityAvailability
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.bus.ControlBusSpi
import dev.epiphy.api.bus.CoordinationBroker
import dev.epiphy.api.bus.CoreFrameClockView
import dev.epiphy.api.bus.CorePrimitiveTarget
import dev.epiphy.api.bus.CoreShaderReadView
import dev.epiphy.api.bus.CoreTelemetryWriteView
import dev.epiphy.api.bus.CoreWindowFacet
import dev.epiphy.api.bus.DirectCoreWindow
import dev.epiphy.api.bus.EomGovernanceBridge
import dev.epiphy.api.bus.InternalModuleCredential
import dev.epiphy.api.bus.ModuleCredentialIssuer
import dev.epiphy.api.bus.RevokedCoreWindowException
import dev.epiphy.api.bus.UpwardSignalEnvelope
import dev.epiphy.api.bus.WindowRequest
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7ProgramManifest
import dev.epiphy.api.v7.V7ValidationReport
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import net.minecraftforge.eventbus.api.IEventBus
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 供打包期嵌合进 `core-bus` 的 `epiphy-bus` 子模块通过同 ClassLoader `ServiceLoader` 实现的内部引导钩子。
 * 在极简 `core-lite` 产物中不存在该实现类，底座将自动锁定至 [LitePassthroughControlBus]。
 */
interface BusBootstrapHook {
    val providerId: String
    fun bootstrap(modBus: IEventBus, forgeBus: IEventBus)
}

/**
 * `[2. 核心]` 面向唯一认领方（`epiphy-bus` 或 `core-lite` 内置直通桩）移交的受限内核句柄。
 */
class KernelPrivilegedHandle internal constructor() {
    fun resolveCoreFacet(target: CorePrimitiveTarget): CoreWindowFacet = CoreKernelBridge.resolveInternalFacet(target)

    fun writeAuditLog(tag: String, message: String) {
        EpiphyRuntime.ensureInitialized()
        EpiphyRuntime.logEngine.info("EpiphyBus", tag, message)
    }

    fun writeWarnLog(tag: String, message: String) {
        EpiphyRuntime.ensureInitialized()
        EpiphyRuntime.logEngine.warn("EpiphyBus", tag, message, rateLimitMs = 0L)
    }
}

/**
 * `[2. 核心]` 与 `[3. 控制总线]` 之间的单次认领闭环桥及握手故障隔离控制器。
 *
 * 防冒用与故障隔离机制：
 * - 编译期 `epiphy-core` 零依赖 `epiphy-bus`；运行期由 [claimed]（`AtomicBoolean`）保证整个进程周期内仅可被认领一次；
 * - **禁止向 `core-lite` 静默降级（Fail-Open 阻断）**：若类路径中检测到 `epiphy-bus` 资源在场，但 `ServiceLoader` 实例化、`bootstrap` 或 `claimKernelBridge` 握手失败，
 *   立即回滚半初始化状态并切入 [QuarantinedSafeModeControlBus]（`mode = FAULT_QUARANTINED`），全面拒绝动态派发、新窗口申请与直通获取，仅保留只读诊断；
 * - 已知边界：`-Depiphy.devMode=true` JVM 启动参数为进程级全局开发排错开关（在 `FAULT_QUARANTINED` 隔离态下强制失效），生产环境不应附带该参数。
 */
object CoreKernelBridge {
    const val DEV_MODE_JVM_PROPERTY: String = "epiphy.devMode"
    const val BUS_SERVICE_RESOURCE: String = "META-INF/services/dev.epiphy.core.kernel.BusBootstrapHook"

    private val T0_NANOS: Long = System.nanoTime()
    private val claimed = AtomicBoolean(false)

    @Volatile
    private var claimedBy: String = "<unclaimed>"

    @Volatile
    private var clientShaderView: CoreShaderReadView? = null

    /** 供单元测试覆盖 `-Depiphy.devMode` 读取，生产环境保持为 `null`。 */
    @Volatile
    internal var devModeOverrideForTest: Boolean? = null

    /** 供单元测试模拟 `epiphy-bus` 资源在场状态，生产环境保持为 `null`。 */
    @Volatile
    internal var busPresenceOverrideForTest: Boolean? = null

    private val frameClockView = object : CoreFrameClockView {
        override fun nowNano(): Long = System.nanoTime()
        override fun elapsedMillis(): Double = (System.nanoTime() - T0_NANOS) / 1_000_000.0
    }

    private const val MAX_TELEMETRY_CHANNELS: Int = 64
    private val telemetrySamplers = ConcurrentHashMap<String, dev.epiphy.core.debug.RollingNanoSampler>()

    private val telemetryWriteView = object : CoreTelemetryWriteView {
        override fun recordSampleNanos(channelId: String, durationNanos: Long) {
            val clean = channelId.trim()
            if (clean.isEmpty()) return
            val existing = telemetrySamplers[clean]
            if (existing != null) {
                existing.recordNanos(durationNanos)
                return
            }
            // Only new channels contend with admission/reset. Recheck the key before capacity.
            synchronized(telemetrySamplers) {
                val sampler = telemetrySamplers[clean] ?: run {
                    if (telemetrySamplers.size >= MAX_TELEMETRY_CHANNELS) return
                    dev.epiphy.core.debug.RollingNanoSampler(128).also { telemetrySamplers[clean] = it }
                }
                sampler.recordNanos(durationNanos)
            }
        }
    }

    internal fun snapshotTelemetryChannels(): Map<String, dev.epiphy.core.debug.RollingNanoSampler.PerfSnapshot> {
        if (telemetrySamplers.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, dev.epiphy.core.debug.RollingNanoSampler.PerfSnapshot>()
        for (key in telemetrySamplers.keys.sorted()) {
            val snap = telemetrySamplers[key]?.snapshot() ?: continue
            if (snap.totalCalls > 0L) {
                out[key] = snap
            }
        }
        return out
    }

    internal fun resetTelemetrySamples(): Int = synchronized(telemetrySamplers) {
        val count = telemetrySamplers.size
        telemetrySamplers.clear()
        count
    }

    fun isDevModeJvmFlagEnabled(): Boolean {
        devModeOverrideForTest?.let { return it }
        return System.getProperty(DEV_MODE_JVM_PROPERTY, "false").toBoolean()
    }

    fun isClaimed(): Boolean = claimed.get()

    fun claimedOwner(): String = claimedBy

    fun isEmbeddedBusResourcePresent(classLoader: ClassLoader = CoreKernelBridge::class.java.classLoader): Boolean {
        busPresenceOverrideForTest?.let { return it }
        return classLoader.getResource(BUS_SERVICE_RESOURCE) != null
    }

    fun registerClientShaderReadView(view: CoreShaderReadView) {
        clientShaderView = view
    }

    internal fun resolveInternalFacet(target: CorePrimitiveTarget): CoreWindowFacet = when (target) {
        CorePrimitiveTarget.SHADER_READ -> {
            if (!EpiphyBridgeRegistry.isClientDist()) {
                throw IllegalStateException("CorePrimitiveTarget.SHADER_READ is client-only and unavailable on Dedicated Server")
            }
            clientShaderView ?: throw IllegalStateException("Client CoreShaderReadView has not been initialized yet")
        }
        CorePrimitiveTarget.FRAME_CLOCK -> frameClockView
        CorePrimitiveTarget.TELEMETRY_WRITE -> telemetryWriteView
    }

    /**
     * 统一执行底座引导状态机：
     * - 纯净 `core-lite`（无 `epiphy-bus` 资源） ➔ 进入 [LitePassthroughControlBus]；
     * - `core-bus` 嵌合环境 ➔ 执行同加载器引导并核验认领闭环；若任一阶段失败 ➔ 原子回滚并锁定至 [QuarantinedSafeModeControlBus]。
     */
    fun bootstrapBusOrFallback(
        ownClassLoader: ClassLoader,
        modBus: IEventBus,
        forgeBus: IEventBus,
        hookSupplier: (() -> List<BusBootstrapHook>)? = null
    ): ControlBusSpi {
        val busPresent = isEmbeddedBusResourcePresent(ownClassLoader) || hookSupplier != null
        if (!busPresent) {
            return ensureLiteFallbackIfUnclaimed(ownClassLoader)
        }

        return try {
            val hooks = hookSupplier?.invoke() ?: ServiceLoader.load(BusBootstrapHook::class.java, ownClassLoader)
                .filter { it::class.java.classLoader === ownClassLoader && it::class.java.name.startsWith("dev.epiphy.bus.") }
            if (hooks.isEmpty()) {
                throw IllegalStateException("epiphy-bus resources detected on classpath, but no valid same-ClassLoader BusBootstrapHook was loaded")
            }
            hooks.first().bootstrap(modBus, forgeBus)
            val bound = ControlBusHolder.currentOrNull()
            if (!claimed.get() || bound == null || bound.mode != BusOperatingMode.GOVERNED_CORE_BUS) {
                throw IllegalStateException(
                    "BusBootstrapHook '${hooks.first().providerId}' returned without completing claimKernelBridge (claimed=${claimed.get()}, mode=${bound?.mode})"
                )
            }
            bound
        } catch (ex: Throwable) {
            enterQuarantinedSafeMode("bus_bootstrap_handshake", ex)
        }
    }

    /**
     * 当 `epiphy-bus` 存在但引导或握手失败时，回滚半挂载状态并强制切入 Fail-Closed `FAULT_QUARANTINED` 只读故障隔离态。
     */
    fun enterQuarantinedSafeMode(stage: String, cause: Throwable): ControlBusSpi {
        claimed.set(true)
        claimedBy = "epiphy-fault-quarantined"
        runCatching {
            EpiphyRuntime.ensureInitialized()
            EpiphyRuntime.v7Runtime.reloadAll(emptyList())
        }
        val quarantinedBus = QuarantinedSafeModeControlBus(stage, cause)
        ControlBusHolder.bindFromBootstrap(quarantinedBus)
        runCatching {
            quarantinedBus.eomBridge?.activateAsPrimary(quarantinedBus.javaClass.classLoader)
        }
        runCatching {
            EpiphyRuntime.ensureInitialized()
            EpiphyRuntime.logEngine.error(
                "EpiphyCore",
                "BusHandshakeQuarantined",
                "ControlBus handshake failed at stage '$stage' (${cause::class.java.simpleName}: ${cause.message}); " +
                    "locked into FAULT_QUARANTINED Fail-Closed safe mode (downgrade to core-lite blocked). Inspect /epiphy debug or diagnostics.",
                rateLimitMs = 0L
            )
        }
        return quarantinedBus
    }

    /**
     * 执行唯一单次内核桥认领：仅允许合法的 `dev.epiphy.bus.*` 控制总线引导类认领一次。
     */
    fun claimKernelBridge(
        claimerId: String,
        busFactory: (KernelPrivilegedHandle) -> ControlBusSpi
    ): ControlBusSpi {
        val cleanClaimer = claimerId.trim()
        require(cleanClaimer.isNotEmpty()) { "claimerId must not be blank" }

        val callerClassName = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
            .walk { frames ->
                frames.map { it.declaringClass.name }
                    .filter { it != CoreKernelBridge::class.java.name }
                    .findFirst()
                    .orElse("")
            }
        val trustedCaller = callerClassName.startsWith("dev.epiphy.bus.") ||
            callerClassName.startsWith("dev.epiphy.core.") ||
            callerClassName == "dev.epiphy.EpiphyMod"
        if (!trustedCaller) {
            throw SecurityException(
                "Unauthorized caller '$callerClassName' attempted to claim Epiphy CoreKernelBridge as '$cleanClaimer'"
            )
        }

        if (!claimed.compareAndSet(false, true)) {
            throw SecurityException(
                "CoreKernelBridge is single-claim only and has already been claimed by '$claimedBy' (rejected '$cleanClaimer' from '$callerClassName')"
            )
        }

        val handle = KernelPrivilegedHandle()
        val bus = try {
            busFactory(handle)
        } catch (ex: Throwable) {
            claimed.set(false)
            throw ex
        }
        claimedBy = cleanClaimer
        ControlBusHolder.bindFromBootstrap(bus)
        runCatching {
            bus.eomBridge?.activateAsPrimary(bus.javaClass.classLoader)
        }
        return bus
    }

    /**
     * 仅当类路径物理不含 `epiphy-bus` 时允许进入 `core-lite` 直通桩；若 `epiphy-bus` 在场则严禁 Fail-Open 降级。
     */
    fun ensureLiteFallbackIfUnclaimed(
        classLoader: ClassLoader = CoreKernelBridge::class.java.classLoader
    ): ControlBusSpi {
        if (isEmbeddedBusResourcePresent(classLoader)) {
            throw SecurityException(
                "Fail-Open downgrade blocked: cannot enter PASSTHROUGH_CORE_LITE when epiphy-bus resources are present on classpath"
            )
        }
        ControlBusHolder.currentOrNull()?.let { return it }
        if (claimed.compareAndSet(false, true)) {
            val liteBus = LitePassthroughControlBus(KernelPrivilegedHandle())
            claimedBy = "epiphy-core-lite"
            ControlBusHolder.bindFromBootstrap(liteBus)
            runCatching {
                liteBus.eomBridge?.activateAsPrimary(liteBus.javaClass.classLoader)
            }
            runCatching {
                EpiphyRuntime.ensureInitialized()
                EpiphyRuntime.logEngine.warn(
                    "EpiphyCore",
                    "CoreLiteMode",
                    "Running in 'core-lite' passthrough mode (epiphy-bus not bundled): permission valve governance is inactive and direct engine getters remain open.",
                    rateLimitMs = 0L
                )
            }
            return liteBus
        }
        return ControlBusHolder.requireCurrent()
    }

    private fun requireJUnitTestStack() = dev.epiphy.core.util.requireJUnitTestStack("kernel")

    fun setDevModeOverrideForTest(override: Boolean?) {
        requireJUnitTestStack()
        devModeOverrideForTest = override
    }

    fun setBusPresenceOverrideForTest(present: Boolean?) {
        requireJUnitTestStack()
        busPresenceOverrideForTest = present
    }

    fun resetForTestOnly() {
        requireJUnitTestStack()
        claimed.set(false)
        claimedBy = "<unclaimed>"
        busPresenceOverrideForTest = null
        ControlBusHolder.currentOrNull()?.eomBridge?.unbind()
        PresetRegistry.globalRedirectResolver = null
        ControlBusHolder.resetForTest(null)
    }
}

/**
 * 面向 `core-lite` 极简发行包的轻量 `ControlBusSpi` 无审批直通实现（不外借也不依赖 `epiphy-bus`）。
 */
class LitePassthroughControlBus internal constructor(
    private val kernelHandle: KernelPrivilegedHandle
) : ControlBusSpi {
    override val mode: BusOperatingMode = BusOperatingMode.PASSTHROUGH_CORE_LITE
    override val isDirectEngineAccessAllowed: Boolean = true
    override val coordinationBroker: CoordinationBroker = CoordinationBroker()
    override val eomBridge: EomGovernanceBridge? = EomOptionalIntegration.createBridgeIfPresent()

    private val credentialIssuer = ModuleCredentialIssuer()
    private val windowEpochs = ConcurrentHashMap<String, AtomicInteger>()
    private val signalQueue = ConcurrentLinkedDeque<UpwardSignalEnvelope>()
    private val droppedSignals = AtomicLong(0L)

    override fun checkAvailability(domainId: String, requiredMajor: Int?): CapabilityAvailability =
        EpiphyBridgeRegistry.checkCapabilityAvailability(domainId, requiredMajor)

    override fun validateV7(programs: List<V7ProgramManifest>): V7ValidationReport =
        EpiphyRuntime.v7Runtime.validateBatch(programs)

    override fun submitV7Batch(programs: List<V7ProgramManifest>): V7ValidationReport =
        EpiphyRuntime.v7Runtime.loadBatch(programs)

    override fun upsertV7Batch(programs: List<V7ProgramManifest>): V7ValidationReport =
        EpiphyRuntime.v7Runtime.upsertBatch(programs)

    override fun reloadV7All(programs: List<V7ProgramManifest>): V7ValidationReport =
        EpiphyRuntime.v7Runtime.reloadAll(programs)

    override fun revokeV7Program(programId: String): Boolean =
        EpiphyRuntime.v7Runtime.revokeProgram(programId)

    override fun revokeOwner(owner: String): Int {
        val normOwner = V7Capability.normalizeId(owner)
        if (normOwner.isEmpty()) return 0
        val revokedProgs = EpiphyRuntime.v7Runtime.revokeProgramsByOwner(normOwner).size
        val revokedEom = eomBridge?.revokeOwner(normOwner) ?: 0
        windowEpochs.forEach { (key, slot) ->
            if (key.startsWith("$normOwner::")) {
                slot.incrementAndGet()
            }
        }
        return revokedProgs + revokedEom
    }

    override fun triggerV7Runtime(
        programId: String,
        runtimeContext: Map<String, Any?>,
        capabilityFilter: String?
    ): Int = EpiphyRuntime.v7Runtime.triggerRuntimeSteps(programId, runtimeContext, capabilityFilter)

    override fun <F : CoreWindowFacet> requestDirectWindow(request: WindowRequest, expectedType: Class<F>): DirectCoreWindow<F> {
        val normOwner = V7Capability.normalizeId(request.ownerModuleId)
        val slotKey = "$normOwner::${request.featureId.trim()}::${request.targetPrimitive.id}"
        val slot = windowEpochs.computeIfAbsent(slotKey) { AtomicInteger(1) }
        val epoch = slot.get()
        val rawFacet = kernelHandle.resolveCoreFacet(request.targetPrimitive)
        if (!expectedType.isInstance(rawFacet)) {
            throw IllegalArgumentException(
                "Requested facet type '${expectedType.name}' does not match primitive '${request.targetPrimitive.id}' (${rawFacet::class.java.name})"
            )
        }
        kernelHandle.writeAuditLog(
            "DirectWindowLite",
            "Issued DirectCoreWindow [mode=core-lite] feature='${request.featureId}', owner='$normOwner', target='${request.targetPrimitive.id}', epoch=$epoch, reason='${request.reason.trim()}'"
        )
        @Suppress("UNCHECKED_CAST")
        return DirectCoreWindow(
            featureId = request.featureId.trim(),
            ownerModuleId = normOwner,
            targetPrimitive = request.targetPrimitive,
            reason = request.reason.trim(),
            grantedEpoch = epoch,
            epochSlot = slot,
            rawFacet = rawFacet as F
        )
    }

    override fun issueModuleCredential(moduleId: String): InternalModuleCredential =
        credentialIssuer.issue(moduleId)

    override fun emitModuleSignal(
        credential: InternalModuleCredential,
        op: String,
        target: String?,
        params: Map<String, Any?>
    ): Boolean {
        if (!credentialIssuer.verify(credential)) {
            throw SecurityException("Forged or stale InternalModuleCredential for module '${credential.moduleId}'")
        }
        BusSignalValidator.validateInternalSignalOp(op)
        BusSignalValidator.enqueueBounded(
            signalQueue,
            droppedSignals,
            UpwardSignalEnvelope(
                sourceModuleId = credential.moduleId,
                op = V7Capability.normalizeId(op),
                target = target,
                params = LinkedHashMap(params)
            )
        )
        return true
    }

    override fun drainRecentSignals(maxCount: Int): List<UpwardSignalEnvelope> {
        val cap = maxCount.coerceAtLeast(1)
        val out = ArrayList<UpwardSignalEnvelope>(cap.coerceAtMost(signalQueue.size + 1))
        while (out.size < cap) {
            val next = signalQueue.pollFirst() ?: break
            out.add(next)
        }
        return out
    }

    override fun diagnosticsSnapshot(): Map<String, Any> = linkedMapOf(
        "mode" to mode.name,
        "permissionGovernanceActive" to false,
        "directEngineAccessAllowed" to isDirectEngineAccessAllowed,
        "activeWindowSlots" to windowEpochs.size,
        "queuedSignals" to signalQueue.size,
        "droppedSignals" to droppedSignals.get(),
        "coordDroppedLoops" to coordinationBroker.droppedLoopEvents,
        "eomDecisionTrees" to (eomBridge?.exportAllDecisionTrees() ?: emptyMap<String, Map<String, Any>>())
    )
}

/**
 * 当 `epiphy-bus` 在场但引导/握手失败时启用的 Fail-Closed 故障隔离安全总线：
 * - 强制锁定 `isDirectEngineAccessAllowed = false`（忽略 `-Depiphy.devMode=true`）；
 * - 拒绝一切动态 V7 清单提交、运行期触发与 `DirectCoreWindow` 申请；
 * - 完整保留握手失败阶段与异常诊断快照，避免静默降级为无权限检查状态。
 */
class QuarantinedSafeModeControlBus internal constructor(
    val failedStage: String,
    val failureCause: Throwable
) : ControlBusSpi {
    override val mode: BusOperatingMode = BusOperatingMode.FAULT_QUARANTINED
    override val isDirectEngineAccessAllowed: Boolean = false
    override val coordinationBroker: CoordinationBroker = CoordinationBroker()
    override val eomBridge: EomGovernanceBridge? = EomOptionalIntegration.createBridgeIfPresent()
    private val credentialIssuer = ModuleCredentialIssuer()

    private val failureSummary: String =
        "[FAULT_QUARANTINED] ControlBus handshake failed at '$failedStage' (${failureCause::class.java.simpleName}: ${failureCause.message})"

    override fun checkAvailability(domainId: String, requiredMajor: Int?): CapabilityAvailability =
        CapabilityAvailability.NOT_BOOTSTRAPPED

    override fun validateV7(programs: List<V7ProgramManifest>): V7ValidationReport =
        V7ValidationReport(false, listOf(failureSummary), emptySet(), 0, 0, 0)

    override fun submitV7Batch(programs: List<V7ProgramManifest>): V7ValidationReport =
        V7ValidationReport(false, listOf(failureSummary), emptySet(), 0, 0, 0)

    override fun reloadV7All(programs: List<V7ProgramManifest>): V7ValidationReport =
        V7ValidationReport(false, listOf(failureSummary), emptySet(), 0, 0, 0)

    override fun revokeV7Program(programId: String): Boolean = false

    override fun revokeOwner(owner: String): Int = eomBridge?.revokeOwner(owner) ?: 0

    override fun triggerV7Runtime(programId: String, runtimeContext: Map<String, Any?>, capabilityFilter: String?): Int {
        throw IllegalStateException(failureSummary)
    }

    override fun <F : CoreWindowFacet> requestDirectWindow(request: WindowRequest, expectedType: Class<F>): DirectCoreWindow<F> {
        throw RevokedCoreWindowException(failureSummary)
    }

    override fun issueModuleCredential(moduleId: String): InternalModuleCredential =
        credentialIssuer.issue(moduleId)

    override fun emitModuleSignal(
        credential: InternalModuleCredential,
        op: String,
        target: String?,
        params: Map<String, Any?>
    ): Boolean = false

    override fun drainRecentSignals(maxCount: Int): List<UpwardSignalEnvelope> = emptyList()

    override fun diagnosticsSnapshot(): Map<String, Any> = linkedMapOf(
        "mode" to mode.name,
        "permissionGovernanceActive" to false,
        "quarantined" to true,
        "directEngineAccessAllowed" to false,
        "failedStage" to failedStage,
        "errorType" to failureCause::class.java.name,
        "errorMessage" to (failureCause.message ?: ""),
        "stackPreview" to failureCause.stackTrace.take(8).map { it.toString() }
    )
}
