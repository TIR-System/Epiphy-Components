// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.bus

import dev.epiphy.api.i18n.BusTextCatalog
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7OperationMatrix
import dev.epiphy.api.v7.V7ProgramManifest
import dev.epiphy.api.v7.V7ValidationReport
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * 底座运行模式（涵盖 `core-bus` 受控态、`core-lite` 极简直通态，以及 `core-bus` 握手故障时的 Fail-Closed 隔离态）。
 */
enum class BusOperatingMode {
    /** 标准 `core-bus` 受控底座：开启三态权限阀、抗回滚撤销墓碑、V7 审查、特权窗口审计与默认关闭直通引擎获取。 */
    GOVERNED_CORE_BUS,

    /** 极简 `core-lite` 底座：类路径物理不含 `epiphy-bus`，无权限阀治理，默认开放 `EpiphyNative.get*`。 */
    PASSTHROUGH_CORE_LITE,

    /** 握手或引导故障隔离态：检测到 `epiphy-bus` 在场但与 `epiphy-core` 握手失败，严禁退化为 `core-lite`，全面封锁动态派发与直通获取，仅保留只读诊断。 */
    FAULT_QUARANTINED
}

/**
 * 仅颁发给已注册原生子模块的内部信号上报凭据（用于 `on = "bus.signal"` 的 `INTERNAL_MODULE_ONLY` 校验）。
 */
class InternalModuleCredential private constructor(
    val moduleId: String,
    private val secretNonce: Long
) {
    internal fun matchesNonce(expectedNonce: Long): Boolean = secretNonce == expectedNonce

    internal companion object {
        fun createInternal(moduleId: String, nonce: Long): InternalModuleCredential =
            InternalModuleCredential(moduleId, nonce)
    }
}

/**
 * 由控制总线实例私有的凭据签发与核验器（外部脚本无法获取总线私有的签发器实例，阻断伪造凭据）。
 */
class ModuleCredentialIssuer(private val secretNonce: Long = java.security.SecureRandom().nextLong()) {
    fun issue(moduleId: String): InternalModuleCredential {
        val norm = V7Capability.normalizeId(moduleId)
        require(norm.isNotEmpty()) { "moduleId must not be blank" }
        return InternalModuleCredential.createInternal(norm, secretNonce)
    }

    fun verify(credential: InternalModuleCredential): Boolean =
        credential.matchesNonce(secretNonce)
}

/**
 * 自下而上 V7 信号条目（`on = "bus.signal"`，只传不可变纯数据快照，不在锁内反向回调上层可变方法）。
 */
data class UpwardSignalEnvelope(
    val sourceModuleId: String,
    val op: String,
    val target: String?,
    val params: Map<String, Any?>,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * 横向协同槽中介器（对应 `on = "bus.coord"`，带线程局部 `MAX_HOP_DEPTH = 4` Ping-Pong 环路截断保护）。
 *
 * 已知边界：
 * - 黑板快照仅保存最近一次不可变值引用，生产方或订阅方未安装时读写自动退化为空值/空操作；
 * - 递推深度基于当前调用线程的 `ThreadLocal` 计数，若下游订阅者自行投递到外部异步线程池，需在任务边界显式重置或维持单向消息约定。
 */
class CoordinationBroker(val maxHopDepth: Int = DEFAULT_MAX_HOP_DEPTH) {
    companion object {
        const val DEFAULT_MAX_HOP_DEPTH: Int = 4
    }

    private val snapshots = ConcurrentHashMap<String, Any>()
    private val subscribers = ConcurrentHashMap<String, CopyOnWriteArrayList<(Map<String, Any?>) -> Unit>>()
    private val hopDepth = ThreadLocal.withInitial { 0 }
    private val loopCutCount = AtomicLong(0L)

    val droppedLoopEvents: Long get() = loopCutCount.get()

    fun putSnapshot(ownerModuleId: String, snapshotKey: String, immutableValue: Any) {
        require(ownerModuleId.isNotBlank() && snapshotKey.isNotBlank()) { "Snapshot owner and key must not be blank" }
        snapshots[V7Capability.normalizeId(snapshotKey)] = immutableValue
    }

    fun readSnapshot(snapshotKey: String): Any? {
        if (snapshotKey.isBlank()) return null
        return snapshots[V7Capability.normalizeId(snapshotKey)]
    }

    fun clearSnapshotsByPrefix(prefix: String) {
        val norm = V7Capability.normalizeId(prefix)
        snapshots.keys.removeIf { it.startsWith(norm) }
    }

    fun subscribe(channelKey: String, listener: (Map<String, Any?>) -> Unit) {
        val norm = V7Capability.normalizeId(channelKey)
        require(norm.isNotEmpty()) { "Coordination channelKey must not be blank" }
        subscribers.computeIfAbsent(norm) { CopyOnWriteArrayList() }.add(listener)
    }

    /**
     * 发布单向协同信令；当同线程互相触发深度超过 [maxHopDepth] 时自动阻断环路并返回 `false`。
     */
    fun publish(ownerModuleId: String, channelKey: String, payload: Map<String, Any?>): Boolean {
        require(ownerModuleId.isNotBlank()) { "ownerModuleId must not be blank" }
        val norm = V7Capability.normalizeId(channelKey)
        val listeners = subscribers[norm] ?: return true
        if (listeners.isEmpty()) return true

        val currentDepth = hopDepth.get()
        if (currentDepth >= maxHopDepth) {
            loopCutCount.incrementAndGet()
            return false
        }
        val cutsBefore = loopCutCount.get()
        val frozenPayload = LinkedHashMap(payload)
        hopDepth.set(currentDepth + 1)
        try {
            for (l in listeners) {
                l.invoke(frozenPayload)
            }
            return loopCutCount.get() == cutsBefore
        } finally {
            if (currentDepth == 0) {
                hopDepth.remove()
            } else {
                hopDepth.set(currentDepth)
            }
        }
    }

    fun clearAll() {
        snapshots.clear()
    }
}

/**
 * 控制总线与可选受管对象模型（EOM）之间的松耦合软联动桥接契约。
 *
 * 已知边界：
 * - `epiphy-object-model` 作为独立的纯 Java 17 通用前置组件存在，不依赖 `epiphy-api`、`epiphy-core` 或 `epiphy-bus`；
 * - 当运行环境同时存在 `epiphy-object-model` 时，底座引导期通过本接口可选挂载协同治理；未安装时 [ControlBusSpi.eomBridge] 返回 `null`。
 */
interface EomGovernanceBridge {
    fun registerUnitFromMap(defaultOwner: String, rawId: String, raw: Map<*, *>): Map<String, Any>
    fun revokeUnit(unitId: String): Boolean
    fun revokeOwner(owner: String): Int
    fun exportAllDecisionTrees(): Map<String, Map<String, Any>>
    fun activateAsPrimary(classLoader: ClassLoader)
    fun unbind()
}

/**
 * 下沉至 `epiphy-api` 的最小控制总线薄契约（`ControlBusSpi`）。
 *
 * 设计契约与管辖边界：
 * - 各功能模块（`epiphy-surface2d`、`epiphy-fx3d` 等）在编译期仅面向本接口与 V7 契约，不硬耦合 `epiphy-bus` 或 `epiphy-object-model` 内部类；
 * - **严格管辖边界**：控制总线仅管理 Epiphy 自身暴露的能力与接口，绝不越界拦截、劫持或干预 KubeJS 原生 API、原版机制或其他 Mod 自带的功能。
 *
 * 已知边界：
 * - 在 `core-lite` 极简模式下，`isGoverned` 为 `false`，三态权限阀与撤销墓碑不生效；在 `FAULT_QUARANTINED` 故障隔离态下，一切动态提交与直通访问均被拒绝。
 */
interface ControlBusSpi {
    val mode: BusOperatingMode

    val isGoverned: Boolean
        get() = mode == BusOperatingMode.GOVERNED_CORE_BUS

    val isQuarantined: Boolean
        get() = mode == BusOperatingMode.FAULT_QUARANTINED

    /** 是否允许脚本/外部调用遗留 `EpiphyNative.get* / require*` 直接获取底层可变引擎引用。 */
    val isDirectEngineAccessAllowed: Boolean

    val coordinationBroker: CoordinationBroker

    /** 可选受管对象模型（EOM）联动桥；当环境未安装 `epiphy-object-model` 时为 `null`。 */
    val eomBridge: EomGovernanceBridge?
        get() = null

    /** 跨模块独立语言包统一拼合与查询中心。 */
    val textCatalog: BusTextCatalog
        get() = BusTextCatalog.sharedBootstrapCatalog()

    fun checkAvailability(domainId: String, requiredMajor: Int? = null): CapabilityAvailability

    fun evaluateCapabilityAction(
        domainId: String,
        requiredMajor: Int? = null,
        strictRequired: Boolean = true,
        crossDistSharedManifest: Boolean = false
    ): CapabilityAction = CapabilityAvailabilityPolicy.resolveAction(
        checkAvailability(domainId, requiredMajor),
        strictRequired = strictRequired,
        crossDistSharedManifest = crossDistSharedManifest
    )

    fun validateV7(programs: List<V7ProgramManifest>): V7ValidationReport

    fun submitV7Batch(programs: List<V7ProgramManifest>): V7ValidationReport

    fun upsertV7Batch(programs: List<V7ProgramManifest>): V7ValidationReport = submitV7Batch(programs)

    fun reloadV7All(programs: List<V7ProgramManifest>): V7ValidationReport

    fun revokeV7Program(programId: String): Boolean

    fun revokeOwner(owner: String): Int

    fun triggerV7Runtime(
        programId: String,
        runtimeContext: Map<String, Any?> = emptyMap(),
        capabilityFilter: String? = null
    ): Int

    /**
     * 按具体功能需求申请跨阶层特权直连窗口（强制要求非空 `featureId` 与 `reason`，并在总线侧输出审计日志）。
     */
    fun <F : CoreWindowFacet> requestDirectWindow(request: WindowRequest, expectedType: Class<F>): DirectCoreWindow<F>

    /**
     * 为原生子模块签发内部上行信号凭据（外部脚本无法获取该凭据，防伪造 `bus.signal`）。
     */
    fun issueModuleCredential(moduleId: String): InternalModuleCredential

    /**
     * 自下而上投递 V7 信号（`on = "bus.signal"`，`op = "pipeline" | "trip" | "pressure" | "telemetry"`）。
     */
    fun emitModuleSignal(
        credential: InternalModuleCredential,
        op: String,
        target: String? = null,
        params: Map<String, Any?> = emptyMap()
    ): Boolean

    fun drainRecentSignals(maxCount: Int = 64): List<UpwardSignalEnvelope>

    fun diagnosticsSnapshot(): Map<String, Any>
}

/**
 * 顶层真 `inline` 作用域回调式跨阶层访问：
 * - 不作为 `interface` 虚方法声明，从而让编译器在调用点直接内联展开闭包与世代号整型比对，消除 `Function1` 分配及基本类型返回值的 `Object` 装箱退化；
 * - 同时联动检查当前控制总线未处于 [BusOperatingMode.FAULT_QUARANTINED] 故障隔离态。
 */
inline fun <F : CoreWindowFacet, R> ControlBusSpi.withDirectCore(
    window: DirectCoreWindow<F>,
    block: (F) -> R
): R {
    if (this.mode == BusOperatingMode.FAULT_QUARANTINED) {
        throw RevokedCoreWindowException(
            "ControlBus is locked in FAULT_QUARANTINED safe mode; DirectCoreWindow '${window.featureId}' access rejected"
        )
    }
    return window.access(block)
}

/**
 * 全局无游戏类依赖的总线访问持有器（由底座引导期注入受控总线、极简直通桩或故障隔离安全桩）。
 */
object ControlBusHolder {
    @Volatile
    private var activeBus: ControlBusSpi? = null

    fun currentOrNull(): ControlBusSpi? = activeBus

    fun requireCurrent(): ControlBusSpi =
        activeBus ?: error("ControlBusSpi has not been initialized yet by epiphy core/bus bootstrap")

    fun bindFromBootstrap(bus: ControlBusSpi) {
        activeBus = bus
    }

    fun resetForTest(bus: ControlBusSpi?) {
        activeBus = bus
    }
}

/**
 * 供上行信号校验复用的纯函数工具。
 */
object BusSignalValidator {
    const val MAX_SIGNAL_QUEUE_SIZE: Int = 256

    fun validateInternalSignalOp(op: String) {
        val rule = V7OperationMatrix.resolve(V7Capability.BUS_SIGNAL.id, op)
            ?: throw IllegalArgumentException(
                "Illegal bus.signal op '$op'; allowed ops=${V7OperationMatrix.allowedOpsFor(V7Capability.BUS_SIGNAL.id)}"
            )
        check(rule.internalModuleOnly) { "bus.signal rule '$op' must remain marked INTERNAL_MODULE_ONLY" }
    }

    fun enqueueBounded(
        queue: ConcurrentLinkedDeque<UpwardSignalEnvelope>,
        droppedCounter: AtomicLong,
        envelope: UpwardSignalEnvelope,
        capacity: Int = MAX_SIGNAL_QUEUE_SIZE
    ) {
        while (queue.size >= capacity) {
            if (queue.pollFirst() != null) {
                droppedCounter.incrementAndGet()
            } else {
                break
            }
        }
        queue.addLast(envelope)
    }
}
