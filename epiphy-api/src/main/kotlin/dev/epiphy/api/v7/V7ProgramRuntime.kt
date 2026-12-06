// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.v7

import dev.epiphy.api.module.EpiphyModuleRegistry
import java.util.concurrent.ConcurrentHashMap

/**
 * 全局定义表中的已冻结导出条目（记录所有者与来源清单，支持跨所有者防覆写与整批原子撤销）。
 */
data class V7DefinedEntry(
    val id: String,
    val kind: V7DefineKind,
    val owner: String,
    val sourceProgramId: String,
    val body: Map<String, Any?>
)

enum class V7DefineKind {
    SHADER,
    MATERIAL,
    PRESET
}

/**
 * 经过 Phase 2 展开 `$locals.*` / `$vars.*`、解析最终主版本、校验量纲并合并 `defaults` 后的已解析执行指令。
 */
data class V7ResolvedStep(
    val programId: String,
    val owner: String,
    val on: V7CapabilityRef,
    val resolvedMajor: Int,
    val op: String,
    val phase: V7LifecyclePhase,
    val target: String?,
    val common: V7CommonDefaults,
    val runtimeMeta: Map<String, Any?>,
    val params: Map<String, Any?>,
    val stepIndex: Int = 0
)

/**
 * 能力执行器 SPI：各功能模块（`epiphy-fx3d` / `epiphy-surface2d` 等）向 [V7ProgramRuntime] 注册对应能力的执行与撤销回调。
 *
 * 生命周期分流契约（由 [V7ProgramRuntime] 强制保证，无需执行器自行判断）：
 * - [applyStatic]：仅针对 `STATIC_LOAD` 操作，在 `loadBatch` / `reloadAll` 加载期立即执行（在内部状态锁之外调用）；
 * - [registerRuntimeTemplate]：仅针对 `RUNTIME_DISPATCH` 操作，在加载期仅登记触发模板，不会在加载时直接弹 HUD 或播特效；
 * - [triggerRuntime]：仅当外部事件或脚本显式调用 [V7ProgramRuntime.triggerRuntimeSteps] 时执行；
 * - [onProgramRevoked]：卸载、重载或 Phase 2 中途抛异常补偿回滚时调用（在内部状态锁之外调用）。
 */
interface V7CapabilityExecutor {
    fun applyStatic(step: V7ResolvedStep) {}

    /** Names of additional shared resources written by this step, scoped to its capability. */
    fun additionalStaticResources(step: V7ResolvedStep): Set<String> = emptySet()
    fun registerRuntimeTemplate(step: V7ResolvedStep) {}
    fun triggerRuntime(step: V7ResolvedStep, runtimeContext: Map<String, Any?> = emptyMap()) {}
    fun onProgramRevoked(programId: String) {}
}

/**
 * V7 能力提供查询接口（默认绑定 [EpiphyModuleRegistry]，单元测试可注入隔离桩）。
 */
interface V7CapabilityCatalog {
    fun supportedMajors(capabilityId: String): Set<Int>
    fun providerModuleId(capabilityId: String): String?

    object FromModuleRegistry : V7CapabilityCatalog {
        override fun supportedMajors(capabilityId: String): Set<Int> =
            EpiphyModuleRegistry.supportedMajors(capabilityId)

        override fun providerModuleId(capabilityId: String): String? =
            EpiphyModuleRegistry.findProviderModule(capabilityId)?.moduleId
    }
}

data class V7ValidationReport(
    val valid: Boolean,
    val errors: List<String>,
    val inferredCapabilities: Set<V7CapabilityRef>,
    val stagedDefines: Int,
    val staticStepCount: Int,
    val runtimeTemplateCount: Int
) {
    val stepCount: Int get() = staticStepCount + runtimeTemplateCount
}

/**
 * V7 两阶段加载、命名空间隔离、量纲/配额/词表校验、锁外分流派发与异常补偿回滚运行时基座（纯 JVM，零游戏类依赖）。
 *
 * 工作机制与并发边界：
 * 1. **Phase 1（Collect & Define — 锁内影子预演）**：
 *    - 从 `run[].on` 与 `define.presets[].capability` 自动推导能力依赖，查询 [V7CapabilityCatalog] 解析并精确匹配主版本；
 *    - 在 `loadBatch` / `reloadAll` 实际加载路径下，强制交叉校验每条执行步骤对应的 [V7CapabilityExecutor] 已注册，避免能力声明存在却静默丢弃步骤；
 *    - 强制校验 `define` 命名空间隔离、禁止 `$locals.*` 逃逸、`$locals.*` 环检测、`on × op` 矩阵、词表（`tier`/`lifeMode`）与 `cost` 单步/单清单总量配额；
 * 2. **锁外 Phase 2 分流派发与异常补偿**：
 *    - 状态提交在 `synchronized(lock)` 内完成，所有外部 `executor` 回调（`applyStatic` / `registerRuntimeTemplate` / `onProgramRevoked`）一律在释放内部锁后执行，避免与渲染线程或嵌套查询死锁；
 *    - `STATIC_LOAD` 立即调 `applyStatic`，`RUNTIME_DISPATCH` 仅登记为运行期模板（调 `registerRuntimeTemplate`），不在加载瞬间误触发；
 *    - 若 Phase 2 中任意外部执行器抛出异常，自动恢复锁内状态快照并在锁外对受影响程序触发 `onProgramRevoked` 补偿清理，返回 `valid = false` 报告。
 *
 * 已知边界：
 * - 锁外异常补偿依赖各 [V7CapabilityExecutor.onProgramRevoked] 与 `applyStatic` 的幂等清理实现；若外部执行器持有不可逆的外部硬件状态且重播亦失败，运行时会剔除该损坏程序并在返回报告中显式列出错误。
 */
class V7ProgramRuntime(
    private val catalog: V7CapabilityCatalog = V7CapabilityCatalog.FromModuleRegistry
) {
    private val writeTransactionLock = Any()
    private val lock = Any()
    private val shaders = LinkedHashMap<String, V7DefinedEntry>()
    private val materials = LinkedHashMap<String, V7DefinedEntry>()
    private val presets = LinkedHashMap<String, V7DefinedEntry>()
    private val activePrograms = LinkedHashMap<String, V7ProgramManifest>()
    private val activeStaticStepsByProgram = LinkedHashMap<String, List<V7ResolvedStep>>()
    private val runtimeTemplatesByProgram = LinkedHashMap<String, List<V7ResolvedStep>>()
    private val executors = ConcurrentHashMap<String, V7CapabilityExecutor>()

    fun registerExecutor(capability: V7Capability, executor: V7CapabilityExecutor) {
        executors[capability.id] = executor
    }

    fun registerExecutor(capabilityId: String, executor: V7CapabilityExecutor) {
        val norm = V7Capability.normalizeId(capabilityId)
        require(norm.isNotEmpty()) { "capabilityId must not be blank" }
        executors[norm] = executor
    }

    fun unregisterExecutor(capability: V7Capability): Boolean = executors.remove(capability.id) != null

    fun unregisterExecutor(capabilityId: String): Boolean = executors.remove(V7Capability.normalizeId(capabilityId)) != null

    fun hasExecutor(capability: V7Capability): Boolean = executors.containsKey(capability.id)

    fun hasExecutor(capabilityId: String): Boolean {
        val norm = V7Capability.normalizeId(capabilityId)
        return norm.isNotEmpty() && executors.containsKey(norm)
    }

    fun getDefined(kind: V7DefineKind, id: String): V7DefinedEntry? = synchronized(lock) {
        storeFor(kind)[id.trim()]
    }

    fun listDefinedIds(kind: V7DefineKind): List<String> = synchronized(lock) {
        storeFor(kind).keys.sorted()
    }

    fun activeProgramIds(): List<String> = synchronized(lock) {
        activePrograms.keys.sorted()
    }

    fun getRuntimeTemplates(programId: String): List<V7ResolvedStep> = synchronized(lock) {
        runtimeTemplatesByProgram[programId.trim()]?.toList() ?: emptyList()
    }

    /**
     * 仅做两阶段静态预演校验（不修改全局状态、不要求已注册执行器、不执行回调）。
     */
    fun validateBatch(programs: List<V7ProgramManifest>): V7ValidationReport = synchronized(lock) {
        val result = dryRunPhase1And2(programs, replaceExistingPrograms = false, requireRegisteredExecutors = false)
        V7ValidationReport(
            valid = result.errors.isEmpty(),
            errors = result.errors,
            inferredCapabilities = result.inferredCapabilities,
            stagedDefines = result.stagedDefineCount,
            staticStepCount = result.staticSteps.size,
            runtimeTemplateCount = result.runtimeTemplates.size
        )
    }

    /**
     * 执行完整两阶段加载：
     * - 锁内完成影子预演（强制校验执行器已注册）与状态提交；
     * - 锁外分流派发 `STATIC_LOAD` -> `applyStatic` 与 `RUNTIME_DISPATCH` -> `registerRuntimeTemplate`；
     * - 若锁外派发中途抛异常，自动回滚本次提交的状态并对新程序触发 `onProgramRevoked` 补偿。
     */
    fun loadBatch(programs: List<V7ProgramManifest>): V7ValidationReport {
        synchronized(writeTransactionLock) {
            val snapshotBefore: StateSnapshot
            val dryRun: DryRunResult
            synchronized(lock) {
                dryRun = dryRunPhase1And2(programs, replaceExistingPrograms = false, requireRegisteredExecutors = true)
                if (dryRun.errors.isNotEmpty()) {
                    return V7ValidationReport(false, dryRun.errors, dryRun.inferredCapabilities, 0, 0, 0)
                }
                snapshotBefore = captureSnapshotLocked()
                commitStagedStateLocked(dryRun, programs)
            }

            val attempted = ArrayList<V7ResolvedStep>()
            val dispatchErr = dispatchPhase2Unlocked(dryRun, attempted)
            if (dispatchErr != null) {
                synchronized(lock) { restoreSnapshotLocked(snapshotBefore) }
                val failedIds = programs.map { it.programId }
                notifyRevokedUnlocked(failedIds)
                val replayErrors = replaySnapshotUnlocked(snapshotBefore, onlyAffectedBy = attempted)
                return V7ValidationReport(false, listOf(dispatchErr) + replayErrors, dryRun.inferredCapabilities, 0, 0, 0)
            }
            return V7ValidationReport(
                valid = true,
                errors = emptyList(),
                inferredCapabilities = dryRun.inferredCapabilities,
                stagedDefines = dryRun.stagedDefineCount,
                staticStepCount = dryRun.staticSteps.size,
                runtimeTemplateCount = dryRun.runtimeTemplates.size
            )
        }
    }

    /**
     * 幂等覆盖加载：仅替换与本批次同 `programId` 的已激活程序而不影响其他脚本或数据包程序，
     * 供 `/kubejs reload` 与原版数据包热重载使用；派发失败时完整回滚至更新前快照。
     */
    fun upsertBatch(programs: List<V7ProgramManifest>): V7ValidationReport {
        synchronized(writeTransactionLock) {
            val targetIds = programs.map { it.programId }.toSet()
            val snapshotBefore: StateSnapshot
            val replacedIds: List<String>
            val dryRun: DryRunResult
            synchronized(lock) {
                snapshotBefore = captureSnapshotLocked()
                replacedIds = activePrograms.keys.filter { it in targetIds }
                if (replacedIds.isNotEmpty()) {
                    val replacedSet = replacedIds.toSet()
                    shaders.entries.removeIf { it.value.sourceProgramId in replacedSet }
                    materials.entries.removeIf { it.value.sourceProgramId in replacedSet }
                    presets.entries.removeIf { it.value.sourceProgramId in replacedSet }
                    for (pid in replacedIds) {
                        activePrograms.remove(pid)
                        activeStaticStepsByProgram.remove(pid)
                        runtimeTemplatesByProgram.remove(pid)
                    }
                }
                dryRun = dryRunPhase1And2(programs, replaceExistingPrograms = false, requireRegisteredExecutors = true)
                if (dryRun.errors.isNotEmpty()) {
                    restoreSnapshotLocked(snapshotBefore)
                    return V7ValidationReport(false, dryRun.errors, dryRun.inferredCapabilities, 0, 0, 0)
                }
                commitStagedStateLocked(dryRun, programs)
            }

            if (replacedIds.isNotEmpty()) {
                notifyRevokedUnlocked(replacedIds)
            }
            val attempted = ArrayList<V7ResolvedStep>()
            val dispatchErr = dispatchPhase2Unlocked(dryRun, attempted)
            if (dispatchErr != null) {
                synchronized(lock) { restoreSnapshotLocked(snapshotBefore) }
                notifyRevokedUnlocked(programs.map { it.programId })
                val replayErrors = replaySnapshotUnlocked(snapshotBefore)
                return V7ValidationReport(false, listOf(dispatchErr) + replayErrors, dryRun.inferredCapabilities, 0, 0, 0)
            }
            return V7ValidationReport(
                valid = true,
                errors = emptyList(),
                inferredCapabilities = dryRun.inferredCapabilities,
                stagedDefines = dryRun.stagedDefineCount,
                staticStepCount = dryRun.staticSteps.size,
                runtimeTemplateCount = dryRun.runtimeTemplates.size
            )
        }
    }

    /**
     * 原子重载：在写事务锁内串行化状态替换、外部派发与异常补偿回滚；内部数据锁仅包裹快照提交/恢复，避免与读路径死锁。
     */
    fun reloadAll(programs: List<V7ProgramManifest>): V7ValidationReport {
        synchronized(writeTransactionLock) {
            val snapshotBefore: StateSnapshot
            val oldIds: List<String>
            val dryRun: DryRunResult
            synchronized(lock) {
                dryRun = dryRunPhase1And2(programs, replaceExistingPrograms = true, requireRegisteredExecutors = true)
                if (dryRun.errors.isNotEmpty()) {
                    return V7ValidationReport(false, dryRun.errors, dryRun.inferredCapabilities, 0, 0, 0)
                }
                snapshotBefore = captureSnapshotLocked()
                oldIds = activePrograms.keys.toList()
                shaders.clear()
                materials.clear()
                presets.clear()
                activePrograms.clear()
                activeStaticStepsByProgram.clear()
                runtimeTemplatesByProgram.clear()
                commitStagedStateLocked(dryRun, programs)
            }

            notifyRevokedUnlocked(oldIds)
            val dispatchErr = dispatchPhase2Unlocked(dryRun)
            if (dispatchErr != null) {
                synchronized(lock) { restoreSnapshotLocked(snapshotBefore) }
                notifyRevokedUnlocked(programs.map { it.programId })
                val replayErrors = replaySnapshotUnlocked(snapshotBefore)
                val allErrors = ArrayList<String>(1 + replayErrors.size)
                allErrors.add(dispatchErr)
                allErrors.addAll(replayErrors)
                return V7ValidationReport(false, allErrors, dryRun.inferredCapabilities, 0, 0, 0)
            }
            return V7ValidationReport(
                valid = true,
                errors = emptyList(),
                inferredCapabilities = dryRun.inferredCapabilities,
                stagedDefines = dryRun.stagedDefineCount,
                staticStepCount = dryRun.staticSteps.size,
                runtimeTemplateCount = dryRun.runtimeTemplates.size
            )
        }
    }

    /**
     * 显式触发已加载程序的运行期模板步骤（`RUNTIME_DISPATCH`），在内部锁外调用执行器。
     */
    @JvmOverloads
    fun triggerRuntimeSteps(
        programId: String,
        runtimeContext: Map<String, Any?> = emptyMap(),
        capabilityFilter: String? = null
    ): Int = synchronized(writeTransactionLock) {
        val templates = synchronized(lock) {
            runtimeTemplatesByProgram[programId.trim()]?.toList() ?: emptyList()
        }
        var count = 0
        val capNorm = capabilityFilter?.let(V7Capability::normalizeId)?.takeIf { it.isNotEmpty() }
        for (step in templates) {
            if (capNorm != null && step.on.capabilityId != capNorm) continue
            val exec = executors[step.on.capabilityId]
                ?: throw IllegalStateException("Executor for runtime capability '${step.on.capabilityId}' is no longer registered")
            exec.triggerRuntime(step, runtimeContext)
            count++
        }
        count
    }

    /**
     * 按 `programId` 原子撤销某清单注册的全部全局定义与运行期模板，并在锁外通知执行器清理。
     */
    fun revokeProgram(programId: String): Boolean {
        synchronized(writeTransactionLock) {
            val clean = programId.trim()
            val changed = synchronized(lock) {
                val existed = activePrograms.remove(clean) != null
                val removedStatic = activeStaticStepsByProgram.remove(clean) != null
                val removedTemplates = runtimeTemplatesByProgram.remove(clean) != null
                val removedShaders = shaders.entries.removeIf { it.value.sourceProgramId == clean }
                val removedMaterials = materials.entries.removeIf { it.value.sourceProgramId == clean }
                val removedPresets = presets.entries.removeIf { it.value.sourceProgramId == clean }
                existed || removedStatic || removedTemplates || removedShaders || removedMaterials || removedPresets
            }
            if (changed) {
                notifyRevokedUnlocked(listOf(clean))
            }
            return changed
        }
    }

    /**
     * 按所有者 `owner` 原子撤销其名下的全部已加载清单、全局定义与运行期模板。
     */
    fun revokeProgramsByOwner(owner: String): List<String> {
        synchronized(writeTransactionLock) {
            val cleanOwner = owner.trim().lowercase(java.util.Locale.ROOT)
            if (cleanOwner.isEmpty()) return emptyList()
            val matchingIds = synchronized(lock) {
                activePrograms.values
                    .filter { it.owner.lowercase(java.util.Locale.ROOT) == cleanOwner }
                    .map { it.programId }
            }
            val revoked = ArrayList<String>(matchingIds.size)
            for (pid in matchingIds) {
                if (revokeProgram(pid)) {
                    revoked.add(pid)
                }
            }
            return revoked
        }
    }

    fun diagnosticsSnapshot(): Map<String, Any> = synchronized(lock) {
        linkedMapOf(
            "activePrograms" to activePrograms.keys.sorted(),
            "definedShaders" to shaders.keys.sorted(),
            "definedMaterials" to materials.keys.sorted(),
            "definedPresets" to presets.keys.sorted(),
            "staticStepCounts" to activeStaticStepsByProgram.mapValues { it.value.size },
            "runtimeTemplateCounts" to runtimeTemplatesByProgram.mapValues { it.value.size },
            "registeredExecutors" to executors.keys.sorted()
        )
    }

    private class StateSnapshot(
        val shaders: LinkedHashMap<String, V7DefinedEntry>,
        val materials: LinkedHashMap<String, V7DefinedEntry>,
        val presets: LinkedHashMap<String, V7DefinedEntry>,
        val activePrograms: LinkedHashMap<String, V7ProgramManifest>,
        val activeStaticSteps: LinkedHashMap<String, List<V7ResolvedStep>>,
        val runtimeTemplates: LinkedHashMap<String, List<V7ResolvedStep>>
    )

    private fun captureSnapshotLocked(): StateSnapshot = StateSnapshot(
        shaders = LinkedHashMap(shaders),
        materials = LinkedHashMap(materials),
        presets = LinkedHashMap(presets),
        activePrograms = LinkedHashMap(activePrograms),
        activeStaticSteps = LinkedHashMap(activeStaticStepsByProgram),
        runtimeTemplates = LinkedHashMap(runtimeTemplatesByProgram)
    )

    private fun restoreSnapshotLocked(snap: StateSnapshot) {
        shaders.clear(); shaders.putAll(snap.shaders)
        materials.clear(); materials.putAll(snap.materials)
        presets.clear(); presets.putAll(snap.presets)
        activePrograms.clear(); activePrograms.putAll(snap.activePrograms)
        activeStaticStepsByProgram.clear(); activeStaticStepsByProgram.putAll(snap.activeStaticSteps)
        runtimeTemplatesByProgram.clear(); runtimeTemplatesByProgram.putAll(snap.runtimeTemplates)
    }

    /**
     * 回滚后按旧快照重新派发静态绑定。追加加载保留原有的运行期模板登记。
     * 使外部执行器的真实状态与恢复后的内存快照保持一致；若某个旧程序重播也失败，则撤销该损坏程序并显式报错。
     */
    private fun replaySnapshotUnlocked(
        snap: StateSnapshot,
        onlyAffectedBy: List<V7ResolvedStep>? = null
    ): List<String> {
        val replayErrors = ArrayList<String>()
        val affected = onlyAffectedBy?.let { affectedStaticSteps(snap, it) }
        for (pid in snap.activePrograms.keys) {
            val staticSteps = snap.activeStaticSteps[pid].orEmpty()
            val runtimeSteps = if (onlyAffectedBy == null) snap.runtimeTemplates[pid].orEmpty() else emptyList()
            try {
                for (st in staticSteps) {
                    if (affected != null && st !in affected) continue
                    val exec = executors[st.on.capabilityId]
                        ?: throw IllegalStateException("Missing executor for '${st.on.capabilityId}' during rollback replay")
                    exec.applyStatic(st)
                }
                for (rt in runtimeSteps) {
                    val exec = executors[rt.on.capabilityId]
                        ?: throw IllegalStateException("Missing executor for '${rt.on.capabilityId}' during rollback replay")
                    exec.registerRuntimeTemplate(rt)
                }
            } catch (ex: Throwable) {
                revokeProgram(pid)
                replayErrors.add(
                    "Rollback replay failed for previous program '$pid' (program evicted to avoid split-brain): ${ex.message ?: ex::class.java.simpleName}"
                )
            }
        }
        return replayErrors
    }

    private data class StaticResources(val target: String?, val additional: Set<String>) {
        fun intersects(other: StaticResources): Boolean =
            target == null || other.target == null ||
                target == other.target || additional.any { it in other.additional }
    }

    private fun affectedStaticSteps(
        snap: StateSnapshot,
        attempted: List<V7ResolvedStep>
    ): Set<V7ResolvedStep> {
        val effects = attempted.groupBy { it.on.capabilityId }
            .mapValues { (_, steps) -> steps.mapTo(ArrayList(), ::staticResources) }
        val candidates = snap.activeStaticSteps.values.flatten().map { it to staticResources(it) }
        val affected = HashSet<V7ResolvedStep>()
        var added: Boolean
        do {
            added = false
            for ((step, resources) in candidates) {
                val changed = effects[step.on.capabilityId] ?: continue
                if (step !in affected && changed.any(resources::intersects)) {
                    changed.add(resources)
                    affected.add(step)
                    added = true
                }
            }
        } while (added)
        return affected
    }

    private fun staticResources(step: V7ResolvedStep): StaticResources = StaticResources(
        bindingTarget(step),
        executors[step.on.capabilityId]?.additionalStaticResources(step).orEmpty()
    )

    private fun bindingTarget(step: V7ResolvedStep): String? {
        val target = step.target?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val kind = V7OperationMatrix.resolve(step.on.capabilityId, step.op)?.targetKind
        if (kind != V7TargetKind.RESOURCE_LOCATION) return target
        return if (':' !in target) "minecraft:$target" else if (target.startsWith(':')) "minecraft$target" else target
    }

    private class DryRunResult(
        val errors: MutableList<String> = ArrayList(),
        val inferredCapabilities: LinkedHashSet<V7CapabilityRef> = LinkedHashSet(),
        val stagedShaders: LinkedHashMap<String, V7DefinedEntry>,
        val stagedMaterials: LinkedHashMap<String, V7DefinedEntry>,
        val stagedPresets: LinkedHashMap<String, V7DefinedEntry>,
        val staticSteps: MutableList<V7ResolvedStep> = ArrayList(),
        val runtimeTemplates: MutableList<V7ResolvedStep> = ArrayList(),
        var stagedDefineCount: Int = 0
    )

    private fun dryRunPhase1And2(
        programs: List<V7ProgramManifest>,
        replaceExistingPrograms: Boolean,
        requireRegisteredExecutors: Boolean
    ): DryRunResult {
        val stagedShaders = if (replaceExistingPrograms) LinkedHashMap() else LinkedHashMap(shaders)
        val stagedMaterials = if (replaceExistingPrograms) LinkedHashMap() else LinkedHashMap(materials)
        val stagedPresets = if (replaceExistingPrograms) LinkedHashMap() else LinkedHashMap(presets)
        val res = DryRunResult(
            stagedShaders = stagedShaders,
            stagedMaterials = stagedMaterials,
            stagedPresets = stagedPresets
        )

        // 记录每个 (programId, capRef) 解析出的精确主版本
        val resolvedMajors = HashMap<V7CapabilityRef, Int>()

        // ==================== Phase 1: Collect & Define ====================
        val seenProgramIds = HashSet<String>()
        for (prog in programs) {
            if (!V7Format.OWNER_REGEX.matches(prog.owner)) {
                res.errors.add("Program '${prog.programId}' has invalid owner '${prog.owner}'")
                continue
            }
            if (!seenProgramIds.add(prog.programId)) {
                res.errors.add("Duplicate programId '${prog.programId}' in batch")
                continue
            }
            if (!replaceExistingPrograms && activePrograms.containsKey(prog.programId)) {
                res.errors.add("Program '${prog.programId}' is already loaded; call revokeProgram() or reloadAll() first")
                continue
            }
            if (prog.format != V7Format.CURRENT_FORMAT) {
                res.errors.add("Program '${prog.programId}' declares unsupported format ${prog.format}")
                continue
            }

            // 1.0 校验 defaults.runtime 词表与配额边界
            validateRuntimeVocab(prog.defaults.runtime.tier, prog.defaults.runtime.lifeMode, prog.defaults.runtime.cost, "${prog.programId}.defaults.runtime", res.errors)

            // 1.1 自动推导能力依赖，按 catalog 解析唯一主版本或执行显式主版本精确匹配
            val caps = prog.inferRequiredCapabilities()
            res.inferredCapabilities.addAll(caps)
            for (capRef in caps) {
                val resolved = resolveMajorAgainstCatalog(prog.programId, capRef, res.errors)
                if (resolved != null) {
                    resolvedMajors[capRef] = resolved
                }
            }

            // 1.2 收集与校验 define（强制 owner 命名空间、严禁引用 $locals.*、严格冲突检测）
            stageDefineMap(prog, V7DefineKind.SHADER, prog.define.shaders, stagedShaders, res)
            stageDefineMap(prog, V7DefineKind.MATERIAL, prog.define.materials, stagedMaterials, res)
            stageDefineMap(prog, V7DefineKind.PRESET, prog.define.presets, stagedPresets, res)
        }

        if (res.errors.isNotEmpty()) {
            return res
        }

        // ==================== Phase 2: Compile & Validate Steps ====================
        for (prog in programs) {
            var totalProgramRuntimeCost = 0
            for ((idx, step) in prog.run.withIndex()) {
                val rule = V7OperationMatrix.resolve(step.on.capabilityId, step.op)
                if (rule == null) {
                    val allowed = V7OperationMatrix.allowedOpsFor(step.on.capabilityId)
                    res.errors.add(
                        "Program '${prog.programId}' run[$idx]: illegal (on='${step.on.capabilityId}', op='${step.op}'); allowed ops=$allowed"
                    )
                    continue
                }
                if (rule.internalModuleOnly) {
                    res.errors.add(
                        "Program '${prog.programId}' run[$idx]: capability '${step.on.capabilityId}' (op='${step.op}') is restricted to internal native modules (INTERNAL_MODULE_ONLY)"
                    )
                    continue
                }
                if (requireRegisteredExecutors && !executors.containsKey(step.on.capabilityId)) {
                    val provider = catalog.providerModuleId(step.on.capabilityId) ?: "unknown"
                    res.errors.add(
                        "Program '${prog.programId}' run[$idx]: capability '${step.on.capabilityId}' is declared by module '$provider', " +
                            "but no V7CapabilityExecutor is registered (refusing to drop step silently)"
                    )
                    continue
                }
                if (rule.requiresTarget && step.target.isNullOrBlank()) {
                    res.errors.add("Program '${prog.programId}' run[$idx]: op '${step.op}' on '${step.on.capabilityId}' requires 'target'")
                    continue
                }
                if (step.target != null && !rule.targetKind.accepts(step.target)) {
                    res.errors.add(
                        "Program '${prog.programId}' run[$idx]: invalid ResourceLocation target '${step.target}' for '${step.on.capabilityId}' op '${step.op}'"
                    )
                    continue
                }
                if (!rule.usesRuntimeMeta && step.meta.isNotEmpty()) {
                    res.errors.add(
                        "Program '${prog.programId}' run[$idx]: static op '${step.op}' on '${step.on.capabilityId}' does not accept runtime 'meta' overrides"
                    )
                    continue
                }

                // 展开 params 中的 $locals.* 与 $vars.* 引用；带节点展开配额与后展开深度校验防止 DAG 指数爆炸
                val resolvedParams = LinkedHashMap<String, Any?>()
                val expansionBudget = intArrayOf(V7Format.MAX_LOCAL_EXPANSION_NODES)
                for ((pk, pv) in step.params) {
                    val expectedDim = rule.paramDimensions[pk]
                    try {
                        resolvedParams[pk] = resolveValue(
                            pv,
                            prog,
                            expectedDim,
                            "${prog.programId}.run[$idx].params.$pk",
                            LinkedHashSet(),
                            expansionBudget,
                            0
                        )
                    } catch (ex: IllegalArgumentException) {
                        res.errors.add(ex.message ?: ex.toString())
                    }
                }

                if (rule.requiredTextAlternatives.isNotEmpty() &&
                    rule.requiredTextAlternatives.none { (resolvedParams[it] as? String)?.isNotBlank() == true }
                ) {
                    res.errors.add(
                        "Program '${prog.programId}' run[$idx]: op '${step.op}' on '${step.on.capabilityId}' requires one of ${rule.requiredTextAlternatives}"
                    )
                    continue
                }

                // 合并并校验运行期信封词表与单步/累计 cost 配额
                val mergedMeta = LinkedHashMap<String, Any?>()
                if (rule.usesRuntimeMeta) {
                    val rt = prog.defaults.runtime
                    mergedMeta["tier"] = rt.tier
                    mergedMeta["lifeMode"] = rt.lifeMode
                    rt.priority?.let { mergedMeta["priority"] = it }
                    rt.renderPriority?.let { mergedMeta["renderPriority"] = it }
                    mergedMeta["includeOnce"] = rt.includeOnce
                    mergedMeta["restart"] = rt.restart
                    mergedMeta["cost"] = rt.cost
                    mergedMeta.putAll(step.meta)

                    val stepTier = mergedMeta["tier"]?.toString()?.trim().orEmpty()
                    val stepLifeMode = mergedMeta["lifeMode"]?.toString()?.trim().orEmpty()
                    val stepCost = (mergedMeta["cost"] as? Number)?.toInt() ?: -1
                    validateRuntimeVocab(stepTier, stepLifeMode, stepCost, "${prog.programId}.run[$idx].meta", res.errors)
                    if (stepCost >= 0) {
                        totalProgramRuntimeCost += stepCost
                    }
                }

                val resolvedMajor = resolvedMajors[step.on] ?: step.on.requiredMajor ?: 1
                val resolvedStep = V7ResolvedStep(
                    programId = prog.programId,
                    owner = prog.owner,
                    on = step.on,
                    resolvedMajor = resolvedMajor,
                    op = step.op,
                    phase = rule.phase,
                    target = step.target,
                    common = prog.defaults.common,
                    runtimeMeta = mergedMeta,
                    params = resolvedParams,
                    stepIndex = idx
                )
                when (rule.phase) {
                    V7LifecyclePhase.STATIC_LOAD -> res.staticSteps.add(resolvedStep)
                    V7LifecyclePhase.RUNTIME_DISPATCH -> res.runtimeTemplates.add(resolvedStep)
                }
            }

            if (totalProgramRuntimeCost > V7Format.PROGRAM_TOTAL_RUNTIME_MAX_COST) {
                res.errors.add(
                    "Program '${prog.programId}' total runtime cost $totalProgramRuntimeCost exceeds cap ${V7Format.PROGRAM_TOTAL_RUNTIME_MAX_COST}"
                )
            }
        }
        return res
    }

    private fun resolveMajorAgainstCatalog(
        programId: String,
        capRef: V7CapabilityRef,
        errors: MutableList<String>
    ): Int? {
        val supported = catalog.supportedMajors(capRef.capabilityId)
        if (supported.isEmpty()) {
            errors.add(
                "Program '$programId' requires capability '$capRef', but no loaded module provides '${capRef.capabilityId}'"
            )
            return null
        }
        val explicit = capRef.requiredMajor
        if (explicit != null) {
            if (explicit !in supported) {
                val modId = catalog.providerModuleId(capRef.capabilityId) ?: "unknown"
                errors.add(
                    "Program '$programId' requires capability '$capRef', but provider module '$modId' only supports majors $supported"
                )
                return null
            }
            return explicit
        }
        if (supported.size == 1) {
            return supported.first()
        }
        val modId = catalog.providerModuleId(capRef.capabilityId) ?: "unknown"
        errors.add(
            "Program '$programId' references capability '${capRef.capabilityId}' without explicit '@major', " +
                "but provider module '$modId' supports multiple majors ${supported.sorted()}; specify '${capRef.capabilityId}@<major>' explicitly"
        )
        return null
    }

    private fun validateRuntimeVocab(
        tier: String,
        lifeMode: String,
        cost: Int,
        fieldPath: String,
        errors: MutableList<String>
    ) {
        if (tier.lowercase() !in V7Format.VALID_TIERS) {
            errors.add("Invalid runtime tier '$tier' at '$fieldPath' (allowed: ${V7Format.VALID_TIERS})")
        }
        if (lifeMode.lowercase() !in V7Format.VALID_LIFE_MODES) {
            errors.add("Invalid runtime lifeMode '$lifeMode' at '$fieldPath' (allowed: ${V7Format.VALID_LIFE_MODES})")
        }
        if (cost < 0 || cost > V7Format.SINGLE_STEP_MAX_COST) {
            errors.add("Runtime cost $cost out of range [0..${V7Format.SINGLE_STEP_MAX_COST}] at '$fieldPath'")
        }
    }

    private fun stageDefineMap(
        prog: V7ProgramManifest,
        kind: V7DefineKind,
        entries: Map<String, Map<String, Any?>>,
        targetStore: LinkedHashMap<String, V7DefinedEntry>,
        res: DryRunResult
    ) {
        for ((rawId, body) in entries) {
            val match = V7Format.NAMESPACED_ID_REGEX.matchEntire(rawId)
            if (match == null) {
                res.errors.add(
                    "Program '${prog.programId}' define.${kind.name.lowercase()} '$rawId' must be namespaced as '<owner>:<id>' (bare names are forbidden)"
                )
                continue
            }
            val ns = match.groupValues[1]
            if (ns != prog.owner) {
                res.errors.add(
                    "Program '${prog.programId}' (owner='${prog.owner}') cannot define foreign namespace id '$rawId'"
                )
                continue
            }
            if (containsPrivateRef(body)) {
                res.errors.add(
                    "Program '${prog.programId}' define.${kind.name.lowercase()} '$rawId' must not reference private '\$locals.*' or '\$vars.*' entries"
                )
                continue
            }
            val existing = targetStore[rawId]
            if (existing != null) {
                if (existing.owner != prog.owner) {
                    res.errors.add(
                        "Cross-owner conflict on '$rawId': owned by '${existing.owner}', rejected overwrite from '${prog.owner}'"
                    )
                    continue
                }
                if (prog.define.onConflict != V7ConflictPolicy.REPLACE) {
                    res.errors.add(
                        "Duplicate define '$rawId' within owner '${prog.owner}' (set define.onConflict='replace' to allow replacement)"
                    )
                    continue
                }
            }
            targetStore[rawId] = V7DefinedEntry(
                id = rawId,
                kind = kind,
                owner = prog.owner,
                sourceProgramId = prog.programId,
                body = body
            )
            res.stagedDefineCount++
        }
    }

    private fun containsPrivateRef(node: Any?): Boolean = when (node) {
        is String -> {
            val t = node.trim()
            t == "\$locals" || t.startsWith("\$locals.") || t == "\$vars" || t.startsWith("\$vars.")
        }
        is Map<*, *> -> node.values.any { containsPrivateRef(it) }
        is List<*> -> node.any { containsPrivateRef(it) }
        else -> false
    }

    private fun resolveValue(
        raw: Any?,
        prog: V7ProgramManifest,
        expectedDimension: QuantityDimension?,
        fieldPath: String,
        visitingLocals: MutableSet<String>,
        nodeBudget: IntArray,
        depth: Int
    ): Any? {
        if (depth > V7Format.MAX_TREE_DEPTH) {
            throw IllegalArgumentException(
                "V7 resolved nesting depth exceeds ${V7Format.MAX_TREE_DEPTH} at '$fieldPath'"
            )
        }
        if (--nodeBudget[0] < 0) {
            throw IllegalArgumentException(
                "V7 local expansion node budget (${V7Format.MAX_LOCAL_EXPANSION_NODES}) exceeded at '$fieldPath'"
            )
        }
        if (raw is String) {
            val trimmed = raw.trim()
            if (trimmed.startsWith("\$locals.")) {
                val keyPath = trimmed.removePrefix("\$locals.")
                if (!visitingLocals.add(keyPath)) {
                    throw IllegalArgumentException("Cyclic local reference detected on '$trimmed' at '$fieldPath'")
                }
                try {
                    val found = lookupNested(prog.locals, keyPath)
                        ?: throw IllegalArgumentException("Unresolved local reference '$trimmed' at '$fieldPath'")
                    return resolveValue(found, prog, expectedDimension, fieldPath, visitingLocals, nodeBudget, depth + 1)
                } finally {
                    visitingLocals.remove(keyPath)
                }
            }
            if (trimmed.startsWith("\$vars.")) {
                val varName = trimmed.removePrefix("\$vars.")
                val typed = prog.defaults.vars[varName]
                    ?: throw IllegalArgumentException("Unresolved variable reference '$trimmed' at '$fieldPath'")
                if (expectedDimension != null) {
                    V7Values.requireDimension(typed, expectedDimension, fieldPath)
                }
                return typed
            }
            if (expectedDimension == QuantityDimension.STRING) {
                return V7TypedValue.Text(raw)
            }
            if (expectedDimension != null) {
                val parsed = V7Values.parseUntrustedVar(trimmed, fieldPath)
                return V7Values.requireDimension(parsed, expectedDimension, fieldPath)
            }
            return raw
        }
        if (raw is V7TypedValue) {
            if (expectedDimension != null) {
                V7Values.requireDimension(raw, expectedDimension, fieldPath)
            }
            return raw
        }
        if (raw is Number && expectedDimension != null) {
            val d = raw.toDouble()
            val u = prog.defaults.common.units
            return when (expectedDimension) {
                QuantityDimension.ITEM_LENGTH -> V7Values.itemPx(d, u.itemLengthUnit)
                QuantityDimension.WORLD_LENGTH -> V7Values.blocks(d)
                QuantityDimension.ANGLE -> if (u.angleUnit == V7UnitContext.AngleUnit.DEG) V7Values.deg(d) else V7Values.rad(d)
                QuantityDimension.DURATION -> when (u.durationUnit) {
                    V7UnitContext.DurationUnit.MS -> V7Values.ms(d)
                    V7UnitContext.DurationUnit.TICK -> V7Values.ticks(d)
                    V7UnitContext.DurationUnit.SECOND -> V7Values.seconds(d)
                }
                QuantityDimension.ANGULAR_RATE ->
                    if (u.angleUnit == V7UnitContext.AngleUnit.DEG) V7Values.degPerSec(d) else V7Values.radPerSec(d)
                QuantityDimension.SCALAR -> V7Values.scalar(d)
                QuantityDimension.COLOR -> V7Values.colorRgb(raw.toInt())
                else -> throw IllegalArgumentException("Numeric literal cannot satisfy $expectedDimension at '$fieldPath'")
            }
        }
        if (raw is Map<*, *>) {
            val out = LinkedHashMap<String, Any?>(raw.size)
            for ((k, v) in raw) {
                val ks = k?.toString() ?: continue
                out[ks] = resolveValue(v, prog, null, "$fieldPath.$ks", visitingLocals, nodeBudget, depth + 1)
            }
            return out
        }
        if (raw is List<*>) {
            return raw.mapIndexed { idx, elem -> resolveValue(elem, prog, null, "$fieldPath[$idx]", visitingLocals, nodeBudget, depth + 1) }
        }
        return raw
    }

    private fun lookupNested(root: Map<String, Any?>, dottedPath: String): Any? {
        val parts = dottedPath.split('.')
        var cur: Any? = root
        for (p in parts) {
            val m = cur as? Map<*, *> ?: return null
            cur = m[p] ?: return null
        }
        return cur
    }

    private fun commitStagedStateLocked(res: DryRunResult, programs: List<V7ProgramManifest>) {
        shaders.clear(); shaders.putAll(res.stagedShaders)
        materials.clear(); materials.putAll(res.stagedMaterials)
        presets.clear(); presets.putAll(res.stagedPresets)
        for (prog in programs) {
            activePrograms[prog.programId] = prog
        }
        val groupedStatic = res.staticSteps.groupBy { it.programId }
        val groupedRuntime = res.runtimeTemplates.groupBy { it.programId }
        for (prog in programs) {
            val sList = groupedStatic[prog.programId]
            if (!sList.isNullOrEmpty()) {
                activeStaticStepsByProgram[prog.programId] = sList
            }
            val rList = groupedRuntime[prog.programId]
            if (!rList.isNullOrEmpty()) {
                runtimeTemplatesByProgram[prog.programId] = rList
            }
        }
    }

    /**
     * 在释放内部状态锁后按阶段分流派发：
     * - `STATIC_LOAD` 立即执行 `applyStatic`；
     * - `RUNTIME_DISPATCH` 仅登记 `registerRuntimeTemplate`（不在加载期误触发运行期展示/播放）。
     */
    private fun dispatchPhase2Unlocked(res: DryRunResult, attempted: MutableList<V7ResolvedStep>? = null): String? {
        try {
            for (step in res.staticSteps) {
                val exec = executors[step.on.capabilityId]
                    ?: return "Executor for static capability '${step.on.capabilityId}' disappeared during Phase 2 dispatch"
                attempted?.add(step)
                exec.applyStatic(step)
            }
            for (tmpl in res.runtimeTemplates) {
                val exec = executors[tmpl.on.capabilityId]
                    ?: return "Executor for runtime capability '${tmpl.on.capabilityId}' disappeared during Phase 2 template registration"
                exec.registerRuntimeTemplate(tmpl)
            }
            return null
        } catch (ex: Throwable) {
            return "Phase 2 executor failure (rolled back): ${ex.message ?: ex::class.java.simpleName}"
        }
    }

    private fun notifyRevokedUnlocked(programIds: List<String>) {
        if (programIds.isEmpty()) return
        val snapshotExecutors = executors.values.toList()
        for (pid in programIds) {
            for (exec in snapshotExecutors) {
                runCatching { exec.onProgramRevoked(pid) }
            }
        }
    }

    private fun storeFor(kind: V7DefineKind): LinkedHashMap<String, V7DefinedEntry> = when (kind) {
        V7DefineKind.SHADER -> shaders
        V7DefineKind.MATERIAL -> materials
        V7DefineKind.PRESET -> presets
    }
}
