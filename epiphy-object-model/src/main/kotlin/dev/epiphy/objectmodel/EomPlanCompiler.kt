// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel

import dev.epiphy.api.objectmodel.CompiledDispatchPlan
import dev.epiphy.api.objectmodel.EomEngineSpi
import dev.epiphy.api.objectmodel.EomIntrusiveness
import dev.epiphy.api.objectmodel.EomMissingDepPolicy
import dev.epiphy.api.objectmodel.EomRejectionRecord
import dev.epiphy.api.objectmodel.EomScope
import dev.epiphy.api.objectmodel.EomSovereigntyTier
import dev.epiphy.api.objectmodel.EomStateSlotLayout
import dev.epiphy.api.objectmodel.EomTieBreakPolicy
import dev.epiphy.api.objectmodel.EomUnitSpec
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.objectmodel.runtime.EomFastGate
import java.util.Locale
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 支持从 V7（`object_model@1`）或 Map 对象包装语法解析 [EomUnitSpec] 的编解码器。
 */
object EomV7Codec {

    @JvmStatic
    fun parseUnitFromMap(defaultOwner: String, rawId: String, raw: Map<*, *>): EomUnitSpec {
        val cleanOwner = V7Capability.normalizeId(raw["owner"]?.toString() ?: defaultOwner)
        require(cleanOwner.isNotEmpty()) { "EOM unit owner must not be blank" }
        val unitId = if (':' in rawId.trim()) rawId.trim().lowercase(Locale.ROOT) else "$cleanOwner:${rawId.trim().lowercase(Locale.ROOT)}"
        val nsPrefix = unitId.substringBefore(':')
        require(nsPrefix == cleanOwner) {
            "EOM unit '$unitId' namespace must match owner '$cleanOwner'"
        }
        val targetPoint = raw["targetPoint"]?.toString()?.trim().orEmpty()
        val scope = EomScope.parse(raw["scope"]?.toString())
        val intrusiveness = EomIntrusiveness.parse(raw["intrusiveness"]?.toString())
        val defaultPrio = if (intrusiveness == EomIntrusiveness.REPLACE || intrusiveness == EomIntrusiveness.REWIRE) 0 else 10
        val prio = (raw["arbitrationPriority"] as? Number)?.toInt() ?: defaultPrio

        fun strSet(key: String): Set<String> =
            (raw[key] as? Iterable<*>)?.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }?.toCollection(LinkedHashSet())
                ?: emptySet()

        val parents = (raw["coldParents"] as? Iterable<*>)
            ?.mapNotNull { it?.toString()?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) }
            ?: emptyList()
        val fieldsMap = LinkedHashMap<String, Any?>()
        (raw["coldFields"] as? Map<*, *>)?.forEach { (k, v) ->
            if (k != null) fieldsMap[k.toString()] = v
        }

        return EomUnitSpec(
            unitId = unitId,
            owner = cleanOwner,
            targetPoint = targetPoint,
            scope = scope,
            intrusiveness = intrusiveness,
            arbitrationPriority = prio,
            isolatedSlots = strSet("isolatedSlots"),
            sealedSlots = strSet("sealedSlots"),
            touchedSlots = strSet("touchedSlots"),
            exportTag = raw["exportTag"]?.toString()?.trim()?.takeIf(String::isNotEmpty),
            optInTags = strSet("optInTags"),
            targetModules = strSet("targetModules").mapTo(LinkedHashSet()) { V7Capability.normalizeId(it) },
            deniedUnits = strSet("deniedUnits").mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            deniedOwners = strSet("deniedOwners").mapTo(LinkedHashSet()) { V7Capability.normalizeId(it) },
            exclusiveSlot = raw["exclusiveSlot"]?.toString()?.trim()?.takeIf(String::isNotEmpty),
            replacesUnits = strSet("replacesUnits").mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            conflictsWith = strSet("conflictsWith").mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            before = strSet("before").mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            after = strSet("after").mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            around = strSet("around").mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            mergeGroup = raw["mergeGroup"]?.toString()?.trim()?.takeIf(String::isNotEmpty),
            onMissingDep = EomMissingDepPolicy.parse(raw["onMissingDep"]?.toString()),
            sharedStateKeys = strSet("sharedStateKeys"),
            coldParents = parents,
            coldFields = fieldsMap,
            isHostBaseline = (raw["isHostBaseline"] as? Boolean) ?: false
        )
    }
}

/**
 * 独立于薄契约层之外的纯 JVM Epiphyllum oxypetalum [昙]（Epiphy Object Model / EOM）正交双阶段编译器
 * （「阶段 A 准入仲裁」与「阶段 B DAG 执行拓扑」严格分离）。
 *
 * 已知边界：
 * - 编译复杂度与同一 `targetPoint` 上的候选单元数及边数呈线性至平方级关系，仅限在加载、重载、权限变更或异常熔断摘除等冷路径调用；
 * - 冷路径字段多继承采用拓扑先序合并（后声明父节点在同名键上覆盖先声明父节点，子单元自身字段优先），若父链存在环路将直接报错拒绝。
 */
object EomPlanCompiler {

    @JvmStatic
    @JvmOverloads
    fun compile(
        targetPoint: String,
        candidates: List<EomUnitSpec>,
        epoch: Int = 1,
        revokedOwners: Set<String> = emptySet(),
        revokedUnitIds: Set<String> = emptySet(),
        tieBreakPolicy: EomTieBreakPolicy = EomTieBreakPolicy.DETERMINISTIC_LEXICAL
    ): CompiledDispatchPlan {
        val normRevokedOwners = revokedOwners.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }
        val normRevokedUnits = revokedUnitIds.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }

        val rejections = ArrayList<EomRejectionRecord>()
        val warnings = ArrayList<String>()

        val registrationIndex = HashMap<String, Int>(candidates.size)
        val dedupCandidates = ArrayList<EomUnitSpec>(candidates.size)
        for (c in candidates) {
            if (c.targetPoint != targetPoint) continue
            val uid = c.unitId.lowercase(Locale.ROOT)
            if (registrationIndex.containsKey(uid)) {
                throw IllegalArgumentException("Duplicate EOM unitId '$uid' registered on targetPoint '$targetPoint'")
            }
            registrationIndex[uid] = dedupCandidates.size
            dedupCandidates.add(c)
        }

        // ==================== Stage A: Admission & Conflict Arbitration ====================
        val hostUnits = dedupCandidates.filter { it.isHostBaseline || it.scope == EomScope.ISOLATED || it.scope == EomScope.COMPOSABLE }
        val isolatedProtectedSlots = HashMap<String, EomUnitSpec>()
        val sealedProtectedSlots = HashMap<String, EomUnitSpec>()
        val hostDeniedUnits = HashSet<String>()
        val hostDeniedOwners = HashSet<String>()
        val allOptInTags = HashSet<String>()
        val presentOwners = dedupCandidates.mapTo(HashSet()) { it.owner.lowercase(Locale.ROOT) }

        for (u in dedupCandidates) {
            if (u.owner.lowercase(Locale.ROOT) !in normRevokedOwners && u.unitId.lowercase(Locale.ROOT) !in normRevokedUnits) {
                allOptInTags.addAll(u.optInTags)
            }
        }
        for (h in hostUnits) {
            val hUid = h.unitId.lowercase(Locale.ROOT)
            if (h.owner.lowercase(Locale.ROOT) in normRevokedOwners || hUid in normRevokedUnits) continue
            if (h.scope == EomScope.ISOLATED) {
                for (slot in h.isolatedSlots) isolatedProtectedSlots.putIfAbsent(slot, h)
            }
            if (h.scope == EomScope.COMPOSABLE) {
                for (slot in h.sealedSlots) sealedProtectedSlots.putIfAbsent(slot, h)
            }
            hostDeniedUnits.addAll(h.deniedUnits)
            hostDeniedOwners.addAll(h.deniedOwners)
        }

        data class QualifiedNode(
            val spec: EomUnitSpec,
            val sovereignty: EomSovereigntyTier
        )

        val stageAPassedGates = ArrayList<QualifiedNode>()
        for (u in dedupCandidates) {
            val uid = u.unitId.lowercase(Locale.ROOT)
            val own = u.owner.lowercase(Locale.ROOT)

            if (own in normRevokedOwners || uid in normRevokedUnits) {
                rejections.add(EomRejectionRecord(u.unitId, u.owner, "STAGE_A_DENY", "REVOKED_BY_BUS", "Revoked by control bus tombstone or owner denylist"))
                continue
            }
            if (!u.isHostBaseline && (uid in hostDeniedUnits || own in hostDeniedOwners)) {
                rejections.add(EomRejectionRecord(u.unitId, u.owner, "STAGE_A_DENY", "DENIED_BY_TARGET", "Explicitly denied by target module policy"))
                continue
            }
            val hitIsolated = u.touchedSlots.firstOrNull { slot ->
                val guardOwner = isolatedProtectedSlots[slot]
                guardOwner != null && guardOwner.owner.lowercase(Locale.ROOT) != own
            }
            if (hitIsolated != null) {
                val guard = isolatedProtectedSlots.getValue(hitIsolated)
                rejections.add(
                    EomRejectionRecord(
                        u.unitId, u.owner, "STAGE_A_DENY", "ISOLATED_SLOT_PROTECTED",
                        "Touched slot '$hitIsolated' is isolated by '${guard.unitId}'"
                    )
                )
                continue
            }
            val hitSealed = u.touchedSlots.firstOrNull { slot ->
                val guardOwner = sealedProtectedSlots[slot]
                guardOwner != null && guardOwner.owner.lowercase(Locale.ROOT) != own
            }
            if (hitSealed != null) {
                val guard = sealedProtectedSlots.getValue(hitSealed)
                rejections.add(
                    EomRejectionRecord(
                        u.unitId, u.owner, "STAGE_A_DENY", "SEALED_SLOT_PROTECTED",
                        "Touched slot '$hitSealed' is sealed by '${guard.unitId}'"
                    )
                )
                continue
            }

            val sovereignty = if (u.isHostBaseline) {
                EomSovereigntyTier.HOST_BASELINE
            } else {
                when (u.scope) {
                    EomScope.ISOLATED, EomScope.COMPOSABLE -> EomSovereigntyTier.HOST_BASELINE
                    EomScope.SCOPED -> {
                        val isOptedIn = u.exportTag != null && u.exportTag in allOptInTags
                        val isTargetedPresent = u.targetModules.any { it in presentOwners }
                        when {
                            isOptedIn -> EomSovereigntyTier.OPT_IN
                            isTargetedPresent -> EomSovereigntyTier.TARGETED
                            else -> {
                                rejections.add(
                                    EomRejectionRecord(
                                        u.unitId, u.owner, "STAGE_A_SCOPE", "SCOPED_NOT_MATCHED",
                                        "SCOPED unit neither opted-in (tag='${u.exportTag}') nor matched any active targetModules (${u.targetModules})"
                                    )
                                )
                                null
                            }
                        }
                    }
                    EomScope.GLOBAL -> {
                        warnings.add(
                            "[EOM][WARN] Unit '${u.unitId}' (owner='${u.owner}') uses GLOBAL scope on '$targetPoint'; " +
                                "SCOPED or COMPOSABLE is recommended for standard cross-module composition."
                        )
                        EomSovereigntyTier.GLOBAL
                    }
                }
            } ?: continue

            stageAPassedGates.add(QualifiedNode(u, sovereignty))
        }

        fun compareContenders(a: QualifiedNode, b: QualifiedNode): Int {
            if (a.sovereignty.weight != b.sovereignty.weight) {
                return a.sovereignty.weight.compareTo(b.sovereignty.weight)
            }
            if (a.spec.intrusiveness.rank != b.spec.intrusiveness.rank) {
                val explicitReplace = (b.spec.unitId.lowercase(Locale.ROOT) in a.spec.replacesUnits) ||
                    (a.spec.unitId.lowercase(Locale.ROOT) in b.spec.replacesUnits)
                if (!explicitReplace) {
                    return b.spec.intrusiveness.rank.compareTo(a.spec.intrusiveness.rank)
                }
            }
            if (a.spec.arbitrationPriority != b.spec.arbitrationPriority) {
                return a.spec.arbitrationPriority.compareTo(b.spec.arbitrationPriority)
            }
            if (tieBreakPolicy == EomTieBreakPolicy.FAIL_ON_TIE) {
                throw IllegalStateException(
                    "Unresolved EOM arbitration tie on '$targetPoint' between '${a.spec.unitId}' and '${b.spec.unitId}'"
                )
            }
            warnings.add(
                "[EOM][TIE-BREAK] Deterministic lexical tie-break on '$targetPoint' between '${a.spec.unitId}' and '${b.spec.unitId}'"
            )
            return b.spec.unitId.compareTo(a.spec.unitId)
        }

        val evictedInContest = HashSet<String>()
        val byUid = stageAPassedGates.associateBy { it.spec.unitId.lowercase(Locale.ROOT) }

        val bySlot = stageAPassedGates.filter { it.spec.exclusiveSlot != null }.groupBy { it.spec.exclusiveSlot!! }
        for ((slotName, group) in bySlot) {
            if (group.size <= 1) continue
            var winner = group[0]
            for (i in 1 until group.size) {
                if (compareContenders(group[i], winner) > 0) {
                    winner = group[i]
                }
            }
            for (cand in group) {
                val cid = cand.spec.unitId.lowercase(Locale.ROOT)
                if (cand !== winner && evictedInContest.add(cid)) {
                    rejections.add(
                        EomRejectionRecord(
                            cand.spec.unitId, cand.spec.owner, "STAGE_A_ARBITRATION", "LOST_EXCLUSIVE_SLOT",
                            "Lost exclusiveSlot '$slotName' arbitration to '${winner.spec.unitId}'"
                        )
                    )
                }
            }
        }

        val remaining = stageAPassedGates.filter { it.spec.unitId.lowercase(Locale.ROOT) !in evictedInContest }
        for (i in remaining.indices) {
            val left = remaining[i]
            val lid = left.spec.unitId.lowercase(Locale.ROOT)
            if (lid in evictedInContest) continue
            for (j in i + 1 until remaining.size) {
                val right = remaining[j]
                val rid = right.spec.unitId.lowercase(Locale.ROOT)
                if (rid in evictedInContest) continue

                val isMutuallyExclusive = (rid in left.spec.conflictsWith) ||
                    (lid in right.spec.conflictsWith) ||
                    (rid in left.spec.replacesUnits) ||
                    (lid in right.spec.replacesUnits)
                if (!isMutuallyExclusive) continue

                val cmp = compareContenders(left, right)
                if (cmp >= 0) {
                    evictedInContest.add(rid)
                    rejections.add(
                        EomRejectionRecord(
                            right.spec.unitId, right.spec.owner, "STAGE_A_ARBITRATION", "LOST_CONFLICT_ARBITRATION",
                            "Evicted in conflict/replacement arbitration against '${left.spec.unitId}'"
                        )
                    )
                } else {
                    evictedInContest.add(lid)
                    rejections.add(
                        EomRejectionRecord(
                            left.spec.unitId, left.spec.owner, "STAGE_A_ARBITRATION", "LOST_CONFLICT_ARBITRATION",
                            "Evicted in conflict/replacement arbitration against '${right.spec.unitId}'"
                        )
                    )
                    break
                }
            }
        }

        val admittedInitial = stageAPassedGates
            .map { it.spec }
            .filter { it.unitId.lowercase(Locale.ROOT) !in evictedInContest }

        // ==================== Stage B: Orthogonal DAG Execution Topology ====================
        val survivingMap = LinkedHashMap<String, EomUnitSpec>()
        for (u in admittedInitial) {
            survivingMap[u.unitId.lowercase(Locale.ROOT)] = u
        }

        var changed = true
        while (changed) {
            changed = false
            val iter = survivingMap.entries.iterator()
            while (iter.hasNext()) {
                val (_, spec) = iter.next()
                val allDeps = LinkedHashSet<String>().apply {
                    addAll(spec.before)
                    addAll(spec.after)
                    addAll(spec.around)
                }
                val missing = allDeps.filter { it !in survivingMap }
                if (missing.isEmpty()) continue

                when (spec.onMissingDep) {
                    EomMissingDepPolicy.FAIL -> {
                        throw IllegalStateException(
                            "EOM Stage B missing required dependency $missing for unit '${spec.unitId}' on '$targetPoint' (onMissingDep=FAIL)"
                        )
                    }
                    EomMissingDepPolicy.SKIP -> {
                        iter.remove()
                        rejections.add(
                            EomRejectionRecord(
                                spec.unitId, spec.owner, "STAGE_B_MISSING_DEP", "SKIPPED_ON_MISSING_DEP",
                                "Skipped because DAG dependency $missing is absent after Stage A"
                            )
                        )
                        changed = true
                    }
                    EomMissingDepPolicy.DEGRADE -> Unit
                }
            }
        }

        for ((_, spec) in survivingMap) {
            if (spec.onMissingDep == EomMissingDepPolicy.DEGRADE) {
                val missing = (spec.before + spec.after + spec.around).filter { it !in survivingMap }
                if (missing.isNotEmpty()) {
                    warnings.add(
                        "[EOM][DEGRADE] Unit '${spec.unitId}' dropped missing DAG edges $missing on '$targetPoint'"
                    )
                }
            }
        }

        val adjacency = HashMap<String, LinkedHashSet<String>>()
        val inDegree = HashMap<String, Int>()
        for (uid in survivingMap.keys) {
            adjacency[uid] = LinkedHashSet()
            inDegree[uid] = 0
        }

        fun addDirectedEdge(fromUid: String, toUid: String) {
            if (fromUid == toUid) {
                throw IllegalStateException("Self-dependency cycle on EOM unit '$fromUid' at '$targetPoint'")
            }
            val targets = adjacency.getValue(fromUid)
            if (targets.add(toUid)) {
                inDegree[toUid] = inDegree.getValue(toUid) + 1
            }
        }

        for ((uid, spec) in survivingMap) {
            for (b in spec.before) {
                if (b in survivingMap) addDirectedEdge(uid, b)
            }
            for (a in spec.after) {
                if (a in survivingMap) addDirectedEdge(a, uid)
            }
            for (ar in spec.around) {
                if (ar in survivingMap) addDirectedEdge(uid, ar)
            }
        }

        val ready = PriorityQueue<String>(compareBy { registrationIndex[it] ?: Int.MAX_VALUE })
        for ((uid, deg) in inDegree) {
            if (deg == 0) ready.add(uid)
        }

        val orderedIds = ArrayList<String>(survivingMap.size)
        while (ready.isNotEmpty()) {
            val cur = ready.poll()
            orderedIds.add(cur)
            for (next in adjacency.getValue(cur)) {
                val newDeg = inDegree.getValue(next) - 1
                inDegree[next] = newDeg
                if (newDeg == 0) {
                    ready.add(next)
                }
            }
        }

        if (orderedIds.size != survivingMap.size) {
            val cycleNodes = survivingMap.keys.filter { it !in orderedIds.toSet() }
            throw IllegalStateException(
                "Cyclic EOM DAG topology detected on '$targetPoint' involving units: $cycleNodes"
            )
        }

        val finalUnits = orderedIds.map { survivingMap.getValue(it) }

        val allKnownSpecsByUid = byUid.mapValues { it.value.spec }
        val flattenedFields = LinkedHashMap<String, Map<String, Any?>>()
        for (u in finalUnits) {
            val uid = u.unitId.lowercase(Locale.ROOT)
            flattenedFields[u.unitId] = flattenColdInheritance(uid, allKnownSpecsByUid, LinkedHashSet())
        }

        val globalSlotKeys = LinkedHashMap<String, Int>()
        val ownerIndices = LinkedHashMap<String, IntArray>()
        for (u in finalUnits) {
            if (u.sharedStateKeys.isEmpty()) continue
            val unitSlots = IntArray(u.sharedStateKeys.size)
            for ((i, key) in u.sharedStateKeys.withIndex()) {
                val idx = globalSlotKeys.computeIfAbsent(key) { globalSlotKeys.size }
                unitSlots[i] = idx
            }
            ownerIndices[u.unitId] = unitSlots
        }

        return CompiledDispatchPlan(
            targetPoint = targetPoint,
            epoch = epoch,
            orderedUnits = finalUnits,
            rejectedUnits = rejections,
            warnings = warnings,
            flattenedColdFields = flattenedFields,
            stateLayout = EomStateSlotLayout(globalSlotKeys, ownerIndices)
        )
    }

    private fun flattenColdInheritance(
        uid: String,
        lookup: Map<String, EomUnitSpec>,
        visiting: MutableSet<String>
    ): Map<String, Any?> {
        if (!visiting.add(uid)) {
            throw IllegalStateException("Cyclic cold multiple-inheritance chain detected involving '$uid'")
        }
        try {
            val spec = lookup[uid] ?: return emptyMap()
            val merged = LinkedHashMap<String, Any?>()
            for (parentId in spec.coldParents) {
                val pFields = flattenColdInheritance(parentId.lowercase(Locale.ROOT), lookup, visiting)
                merged.putAll(pFields)
            }
            merged.putAll(spec.coldFields)
            return merged
        } finally {
            visiting.remove(uid)
        }
    }
}

/**
 * [EomEngineSpi] 的默认运行期实现：维护不可变 `volatile` 快照，为功能模块薄 Mixin 跳板提供无锁激活查询与连续异常单节点热摘除。
 *
 * 已知边界：
 * - [isUnitActive] 为无锁读取快照，撤销或异常熔断后在下一次进入跳板时生效，不强行中断正在栈帧中执行的调用。
 */
class DefaultEomEngine(
    private val tieBreakPolicy: EomTieBreakPolicy = EomTieBreakPolicy.DETERMINISTIC_LEXICAL,
    bindFastGateOnInit: Boolean = true
) : EomEngineSpi {
    private val lock = Any()
    private val epochCounter = AtomicInteger(1)
    private val unitsByTarget = LinkedHashMap<String, LinkedHashMap<String, EomUnitSpec>>()
    private val revokedOwners = LinkedHashSet<String>()
    private val revokedUnits = LinkedHashSet<String>()
    private val faultCounts = ConcurrentHashMap<String, AtomicInteger>()

    @Volatile
    private var compiledSnapshots: Map<String, CompiledDispatchPlan> = emptyMap()

    init {
        if (bindFastGateOnInit) {
            EomFastGate.ensureClasspathDescriptorsLoaded()
            EomFastGate.bindEngine(this)
        }
    }

    override fun registerUnit(unit: EomUnitSpec): CompiledDispatchPlan = synchronized(lock) {
        val uid = unit.unitId.lowercase(Locale.ROOT)
        revokedUnits.remove(uid)
        faultCounts.remove(uid)
        val bucket = unitsByTarget.getOrPut(unit.targetPoint) { LinkedHashMap() }
        bucket[uid] = unit
        recompileTargetLocked(unit.targetPoint)
    }

    override fun registerUnitsBatch(units: List<EomUnitSpec>): Map<String, CompiledDispatchPlan> = synchronized(lock) {
        val affected = LinkedHashSet<String>()
        for (u in units) {
            val uid = u.unitId.lowercase(Locale.ROOT)
            revokedUnits.remove(uid)
            faultCounts.remove(uid)
            val bucket = unitsByTarget.getOrPut(u.targetPoint) { LinkedHashMap() }
            bucket[uid] = u
            affected.add(u.targetPoint)
        }
        val out = LinkedHashMap<String, CompiledDispatchPlan>()
        for (tp in affected) {
            out[tp] = recompileTargetLocked(tp)
        }
        out
    }

    override fun registerUnitFromMap(defaultOwner: String, rawId: String, raw: Map<*, *>): CompiledDispatchPlan {
        val spec = EomV7Codec.parseUnitFromMap(defaultOwner, rawId, raw)
        return registerUnit(spec)
    }

    override fun revokeUnit(unitId: String): Boolean = synchronized(lock) {
        val uid = unitId.trim().lowercase(Locale.ROOT)
        if (uid.isEmpty()) return false
        revokedUnits.add(uid)
        var affected = false
        for ((tp, bucket) in unitsByTarget) {
            if (bucket.containsKey(uid)) {
                recompileTargetLocked(tp)
                affected = true
            }
        }
        affected
    }

    override fun revokeOwner(owner: String): Int = synchronized(lock) {
        val own = owner.trim().lowercase(Locale.ROOT)
        if (own.isEmpty()) return 0
        revokedOwners.add(own)
        var recompiledCount = 0
        for ((tp, bucket) in unitsByTarget) {
            if (bucket.values.any { it.owner.lowercase(Locale.ROOT) == own }) {
                recompileTargetLocked(tp)
                recompiledCount++
            }
        }
        recompiledCount
    }

    override fun recordUnitRuntimeFault(unitId: String, tripThreshold: Int): Boolean {
        val uid = unitId.trim().lowercase(Locale.ROOT)
        val count = faultCounts.computeIfAbsent(uid) { AtomicInteger(0) }.incrementAndGet()
        if (count >= tripThreshold.coerceAtLeast(1)) {
            return revokeUnit(uid)
        }
        return false
    }

    override fun isUnitActive(targetPoint: String, unitId: String): Boolean {
        val plan = compiledSnapshots[targetPoint] ?: return false
        return plan.containsAdmittedUnit(unitId)
    }

    override fun getPlan(targetPoint: String): CompiledDispatchPlan? = compiledSnapshots[targetPoint]

    override fun exportAllDecisionTrees(): Map<String, Map<String, Any>> {
        val snap = compiledSnapshots
        val out = LinkedHashMap<String, Map<String, Any>>(snap.size)
        for ((tp, plan) in snap) {
            out[tp] = plan.toDecisionTreeMap()
        }
        return out
    }

    private fun recompileTargetLocked(targetPoint: String): CompiledDispatchPlan {
        val candidates = unitsByTarget[targetPoint]?.values?.toList().orEmpty()
        val plan = EomPlanCompiler.compile(
            targetPoint = targetPoint,
            candidates = candidates,
            epoch = epochCounter.incrementAndGet(),
            revokedOwners = revokedOwners,
            revokedUnitIds = revokedUnits,
            tieBreakPolicy = tieBreakPolicy
        )
        for (cand in candidates) {
            EomFastGate.syncUnitActiveState(cand.unitId, plan.containsAdmittedUnit(cand.unitId))
        }
        val nextMap = LinkedHashMap(compiledSnapshots)
        nextMap[targetPoint] = plan
        compiledSnapshots = nextMap
        return plan
    }
}
