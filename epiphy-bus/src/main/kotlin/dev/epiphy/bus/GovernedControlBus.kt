// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.bus.BusSignalValidator
import dev.epiphy.api.bus.CapabilityAction
import dev.epiphy.api.bus.CapabilityAvailability
import dev.epiphy.api.bus.CapabilityAvailabilityPolicy
import dev.epiphy.api.bus.ControlBusSpi
import dev.epiphy.api.bus.CoordinationBroker
import dev.epiphy.api.bus.CoreWindowFacet
import dev.epiphy.api.bus.DirectCoreWindow
import dev.epiphy.api.bus.EomGovernanceBridge
import dev.epiphy.api.bus.InternalModuleCredential
import dev.epiphy.api.bus.ModuleCredentialIssuer
import dev.epiphy.api.bus.UpwardSignalEnvelope
import dev.epiphy.api.bus.WindowRequest
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7ProgramManifest
import dev.epiphy.api.v7.V7ValidationReport
import dev.epiphy.bus.audit.ForeignMixinAuditor
import dev.epiphy.bus.valve.NativePermissionValve
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.kernel.CoreKernelBridge
import dev.epiphy.core.kernel.EomOptionalIntegration
import dev.epiphy.core.kernel.KernelPrivilegedHandle
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 标准 `core-bus` 受控控制总线实现（整合三态权限阀、V7 六态审查、带原因审计日志与逐次 `epoch` 校验的特权直连窗口、`bus.signal` / `bus.coord` 及 EOM 治理桥）。
 * 业务步骤由调用方或预设决定。总线负责准入、过滤和转发，不追加业务动作。
 *
 * 管辖边界与已知边界：
 * - 控制总线仅审批和治理针对 Epiphy 自身能力与接口的调用，绝不拦截、篡改或挂钩 KubeJS 原生 API、原版机制或其他 Mod 自带的方块、实体与命令功能；
 * - 本地脚本与数据包遵循「不裸调即适用」原则：通过本总线提交合法命名空间与配额内的声明式清单自动放行，除非对应 `owner` 被管理员显式列入封禁名单；
 * - 已知边界：在显式附带 `-Depiphy.devMode=true` JVM 参数的开发环境下，`isDirectEngineAccessAllowed` 会转为 `true` 并输出启动告警，生产整合包不应携带该启动参数。
 */
class GovernedControlBus(
    private val kernelHandle: KernelPrivilegedHandle,
    val permissionValve: NativePermissionValve
) : ControlBusSpi {

    data class WindowGrantAuditEntry(
        val featureId: String,
        val ownerModuleId: String,
        val targetPrimitiveId: String,
        val epoch: Int,
        val reason: String,
        val grantedAtMs: Long = System.currentTimeMillis()
    )

    override val mode: BusOperatingMode = BusOperatingMode.GOVERNED_CORE_BUS

    override val isDirectEngineAccessAllowed: Boolean
        get() = CoreKernelBridge.isDevModeJvmFlagEnabled()

    override val coordinationBroker: CoordinationBroker = CoordinationBroker()

    override val eomBridge: EomGovernanceBridge? = EomOptionalIntegration.createBridgeIfPresent()

    private val credentialIssuer = ModuleCredentialIssuer()
    private val deniedOwners = ConcurrentHashMap.newKeySet<String>()
    private val windowEpochs = ConcurrentHashMap<String, AtomicInteger>()
    private val windowAuditHistory = CopyOnWriteArrayList<WindowGrantAuditEntry>()
    private val signalQueue = ConcurrentLinkedDeque<UpwardSignalEnvelope>()
    private val droppedSignals = AtomicLong(0L)
    private val suspendedCapabilities = ConcurrentHashMap.newKeySet<String>()

    fun denyOwner(owner: String): Int {
        val norm = V7Capability.normalizeId(owner)
        if (norm.isEmpty()) return 0
        deniedOwners.add(norm)
        kernelHandle.writeWarnLog("OwnerDeny", "Owner '$norm' added to governed bus denylist; revoking active bindings and direct windows.")
        return revokeOwner(norm)
    }

    fun allowOwner(owner: String): Boolean =
        deniedOwners.remove(V7Capability.normalizeId(owner))

    fun isOwnerDenied(owner: String): Boolean =
        V7Capability.normalizeId(owner) in deniedOwners

    fun listWindowAuditHistory(): List<WindowGrantAuditEntry> = windowAuditHistory.toList()

    override fun checkAvailability(domainId: String, requiredMajor: Int?): CapabilityAvailability =
        EpiphyBridgeRegistry.checkCapabilityAvailability(domainId, requiredMajor)

    override fun validateV7(programs: List<V7ProgramManifest>): V7ValidationReport {
        val blocked = programs.filter { isOwnerDenied(it.owner) }
        if (blocked.isNotEmpty()) {
            return V7ValidationReport(
                valid = false,
                errors = blocked.map { "Program '${it.programId}' rejected: owner '${it.owner}' is denied by ControlBus" },
                inferredCapabilities = emptySet(),
                stagedDefines = 0,
                staticStepCount = 0,
                runtimeTemplateCount = 0
            )
        }
        return EpiphyRuntime.v7Runtime.validateBatch(programs)
    }

    override fun submitV7Batch(programs: List<V7ProgramManifest>): V7ValidationReport =
        governAndDispatchV7(programs, mode = V7BatchWriteMode.LOAD)

    override fun upsertV7Batch(programs: List<V7ProgramManifest>): V7ValidationReport =
        governAndDispatchV7(programs, mode = V7BatchWriteMode.UPSERT)

    override fun reloadV7All(programs: List<V7ProgramManifest>): V7ValidationReport =
        governAndDispatchV7(programs, mode = V7BatchWriteMode.RELOAD_ALL)

    private enum class V7BatchWriteMode { LOAD, UPSERT, RELOAD_ALL }

    private fun governAndDispatchV7(programs: List<V7ProgramManifest>, mode: V7BatchWriteMode): V7ValidationReport {
        val preErrors = ArrayList<String>()
        val filteredPrograms = ArrayList<V7ProgramManifest>(programs.size)

        for (prog in programs) {
            if (isOwnerDenied(prog.owner)) {
                preErrors.add("Program '${prog.programId}' rejected: owner '${prog.owner}' is denied by ControlBus")
                continue
            }

            // 按六态消费矩阵过滤双端共用清单在专用服务端遇到的 CLIENT_ONLY_ON_SERVER 步骤（SKIP_SIDE）
            val keptSteps = ArrayList<dev.epiphy.api.v7.V7RunStep>(prog.run.size)
            for ((idx, step) in prog.run.withIndex()) {
                if (step.on.capabilityId in suspendedCapabilities) {
                    preErrors.add(
                        "Program '${prog.programId}' run[$idx]: capability '${step.on.capabilityId}' is temporarily suspended due to upstream circuit-breaker trip"
                    )
                    continue
                }
                val avail = checkAvailability(step.on.capabilityId, step.on.requiredMajor)
                val action = CapabilityAvailabilityPolicy.resolveAction(
                    availability = avail,
                    strictRequired = true,
                    crossDistSharedManifest = true
                )
                when (action) {
                    CapabilityAction.SKIP_SIDE -> {
                        kernelHandle.writeAuditLog(
                            "SkipClientStepOnServer",
                            "Skipped client-only step '${step.on}' (op='${step.op}') in program '${prog.programId}' on Dedicated Server"
                        )
                    }
                    else -> keptSteps.add(step)
                }
            }
            filteredPrograms.add(prog.copy(run = keptSteps))
        }

        if (preErrors.isNotEmpty()) {
            return V7ValidationReport(false, preErrors, emptySet(), 0, 0, 0)
        }

        return when (mode) {
            V7BatchWriteMode.RELOAD_ALL -> EpiphyRuntime.v7Runtime.reloadAll(filteredPrograms)
            V7BatchWriteMode.UPSERT -> EpiphyRuntime.v7Runtime.upsertBatch(filteredPrograms)
            V7BatchWriteMode.LOAD -> EpiphyRuntime.v7Runtime.loadBatch(filteredPrograms)
        }
    }

    override fun revokeV7Program(programId: String): Boolean =
        EpiphyRuntime.v7Runtime.revokeProgram(programId)

    override fun revokeOwner(owner: String): Int {
        val normOwner = V7Capability.normalizeId(owner)
        if (normOwner.isEmpty()) return 0
        val revokedProgs = EpiphyRuntime.v7Runtime.revokeProgramsByOwner(normOwner).size
        val revokedEom = eomBridge?.revokeOwner(normOwner) ?: 0
        textCatalog.revokeOwner(normOwner)
        var revokedWindows = 0
        windowEpochs.forEach { (key, slot) ->
            if (key.startsWith("$normOwner::")) {
                slot.incrementAndGet()
                revokedWindows++
            }
        }
        coordinationBroker.clearSnapshotsByPrefix("$normOwner:")
        kernelHandle.writeAuditLog(
            "RevokeOwner",
            "Revoked owner '$normOwner' (programs=$revokedProgs, eomTargets=$revokedEom, invalidatedWindows=$revokedWindows)"
        )
        return revokedProgs + revokedEom + revokedWindows
    }

    /**
     * 按窗口键精确递增世代号（使指定功能特权窗口立即失效，即使调用方跨帧缓存了窗口对象）。
     */
    fun revokeDirectWindow(ownerModuleId: String, featureId: String): Int {
        val prefix = "${V7Capability.normalizeId(ownerModuleId)}::${featureId.trim()}::"
        var count = 0
        windowEpochs.forEach { (k, slot) ->
            if (k.startsWith(prefix)) {
                slot.incrementAndGet()
                count++
            }
        }
        return count
    }

    override fun triggerV7Runtime(
        programId: String,
        runtimeContext: Map<String, Any?>,
        capabilityFilter: String?
    ): Int = EpiphyRuntime.v7Runtime.triggerRuntimeSteps(programId, runtimeContext, capabilityFilter)

    override fun <F : CoreWindowFacet> requestDirectWindow(request: WindowRequest, expectedType: Class<F>): DirectCoreWindow<F> {
        val normOwner = V7Capability.normalizeId(request.ownerModuleId)
        if (isOwnerDenied(normOwner)) {
            throw SecurityException("DirectCoreWindow denied: owner '$normOwner' is in ControlBus denylist")
        }
        if (request.targetPrimitive.clientOnly && !EpiphyBridgeRegistry.isClientDist()) {
            throw IllegalStateException(
                "DirectCoreWindow for '${request.targetPrimitive.id}' cannot be requested on Dedicated Server"
            )
        }
        val rawFacet = kernelHandle.resolveCoreFacet(request.targetPrimitive)
        if (!expectedType.isInstance(rawFacet)) {
            throw IllegalArgumentException(
                "Expected facet type '${expectedType.name}' does not match '${request.targetPrimitive.id}' (${rawFacet::class.java.name})"
            )
        }

        val cleanFeature = request.featureId.trim()
        val cleanReason = request.reason.trim()
        val slotKey = "$normOwner::$cleanFeature::${request.targetPrimitive.id}"
        val slot = windowEpochs.computeIfAbsent(slotKey) { AtomicInteger(1) }
        val epoch = slot.get()

        val auditEntry = WindowGrantAuditEntry(
            featureId = cleanFeature,
            ownerModuleId = normOwner,
            targetPrimitiveId = request.targetPrimitive.id,
            epoch = epoch,
            reason = cleanReason
        )
        synchronized(windowAuditHistory) {
            while (windowAuditHistory.size >= 256) {
                windowAuditHistory.removeAt(0)
            }
            windowAuditHistory.add(auditEntry)
        }

        // 强制输出特权直连窗口审计日志（架构推荐书 §3.1 准入硬约束）
        kernelHandle.writeAuditLog(
            "DirectWindowGrant",
            "Granted DirectCoreWindow: featureId='$cleanFeature', owner='$normOwner', target='${request.targetPrimitive.id}', epoch=$epoch, reason='$cleanReason'"
        )

        @Suppress("UNCHECKED_CAST")
        return DirectCoreWindow(
            featureId = cleanFeature,
            ownerModuleId = normOwner,
            targetPrimitive = request.targetPrimitive,
            reason = cleanReason,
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
            throw SecurityException("Rejected forged or stale InternalModuleCredential for module '${credential.moduleId}'")
        }
        BusSignalValidator.validateInternalSignalOp(op)
        val normOp = V7Capability.normalizeId(op)
        val normTarget = target?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

        // 若下层上报熔断跳闸 (op = "trip")，可标记挂起对应能力域以防上层继续盲目派发新清单
        if (normOp == "trip" && normTarget != null) {
            val suspendFlag = (params["suspend"] as? Boolean) ?: false
            if (suspendFlag) {
                suspendedCapabilities.add(normTarget)
                kernelHandle.writeWarnLog(
                    "SignalTripSuspend",
                    "Module '${credential.moduleId}' reported circuit-breaker trip on '$normTarget'; capability suspended."
                )
            }
        } else if (normOp == "pipeline" && normTarget != null && params["recovered"] == true) {
            suspendedCapabilities.remove(normTarget)
        }

        BusSignalValidator.enqueueBounded(
            signalQueue,
            droppedSignals,
            UpwardSignalEnvelope(
                sourceModuleId = credential.moduleId,
                op = normOp,
                target = normTarget,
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

    override fun diagnosticsSnapshot(): Map<String, Any> {
        val mixinReport = ForeignMixinAuditor.latestReport
        return linkedMapOf(
            "mode" to mode.name,
            "permissionGovernanceActive" to true,
            "devModeFlagActive" to CoreKernelBridge.isDevModeJvmFlagEnabled(),
            "directEngineAccessAllowed" to isDirectEngineAccessAllowed,
            "deniedOwners" to deniedOwners.sorted(),
            "suspendedCapabilities" to suspendedCapabilities.sorted(),
            "activeWindowSlots" to windowEpochs.size,
            "recentWindowGrants" to windowAuditHistory.takeLast(16).map {
                "${it.ownerModuleId}/${it.featureId} -> ${it.targetPrimitiveId} (epoch=${it.epoch}, reason=${it.reason})"
            },
            "queuedSignals" to signalQueue.size,
            "droppedSignals" to droppedSignals.get(),
            "coordDroppedLoops" to coordinationBroker.droppedLoopEvents,
            "foreignMixinAudit" to linkedMapOf(
                "probeReady" to mixinReport.probeReady,
                "ownBaselineTargetsCount" to mixinReport.ownBaselineTargetsCount,
                "foreignHits" to mixinReport.foreignHits.map {
                    linkedMapOf(
                        "configName" to it.configName,
                        "targets" to it.matchedTargets,
                        "allowedByEscapeHatch" to it.allowedByEscapeHatch
                    )
                },
                "syntheticMethodFindings" to mixinReport.syntheticMethodFindings,
                "errorNote" to (mixinReport.errorNote ?: "")
            ),
            "permissionValve" to permissionValve.getStats(),
            "textCatalog" to textCatalog.diagnosticsSnapshot(),
            "v7" to EpiphyRuntime.v7Runtime.diagnosticsSnapshot(),
            "eomDecisionTrees" to (eomBridge?.exportAllDecisionTrees() ?: emptyMap<String, Map<String, Any>>())
        )
    }
}
