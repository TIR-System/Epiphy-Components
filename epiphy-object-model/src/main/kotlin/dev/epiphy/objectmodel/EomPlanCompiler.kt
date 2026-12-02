// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel

import dev.epiphy.api.objectmodel.CompiledDispatchPlan
import dev.epiphy.api.objectmodel.CompiledObjectGraph
import dev.epiphy.api.objectmodel.CompiledObjectNode
import dev.epiphy.api.objectmodel.EomEngineSpi
import dev.epiphy.api.objectmodel.EomIntrusiveness
import dev.epiphy.api.objectmodel.EomMissingDepPolicy
import dev.epiphy.api.objectmodel.EomPresetRedirect
import dev.epiphy.api.objectmodel.EomRejectionRecord
import dev.epiphy.api.objectmodel.EomRelationOp
import dev.epiphy.api.objectmodel.EomRelationPatch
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
 * 支持从 V7（`object_model@1`）、Map 对象包装或 `@EomNode` 注解字符串解析 [EomUnitSpec] 与冷模型补丁的编解码器。
 */
object EomV7Codec {

    @JvmStatic
    fun parsePresetRedirectSpec(raw: String): EomPresetRedirect {
        val text = raw.trim()
        val arrowIdx = text.indexOf("->")
        require(arrowIdx > 0) {
            "Preset redirect '$raw' must follow format 'domain:fromPresetId->toPresetId'"
        }
        val left = text.substring(0, arrowIdx).trim()
        val toPreset = text.substring(arrowIdx + 2).trim()
        val colonIdx = left.indexOf(':')
        require(colonIdx > 0 && toPreset.isNotEmpty()) {
            "Preset redirect '$raw' must include non-blank domain and target preset (e.g. 'fx3d.material:old->new')"
        }
        val domain = left.substring(0, colonIdx).trim()
        val fromPreset = left.substring(colonIdx + 1).trim()
        return EomPresetRedirect(domain = domain, fromPresetId = fromPreset, toPresetId = toPreset)
    }

    @JvmStatic
    fun parseInjectionRedirectEntry(raw: String): Pair<String, String> {
        val text = raw.trim()
        val arrowIdx = text.indexOf("->")
        require(arrowIdx > 0) {
            "Injection redirect '$raw' must follow format 'fromTargetPoint->toTargetPoint'"
        }
        val fromTarget = text.substring(0, arrowIdx).trim()
        val toTarget = text.substring(arrowIdx + 2).trim()
        require(fromTarget.isNotEmpty() && toTarget.isNotEmpty()) {
            "Injection redirect '$raw' must have non-blank source and target points"
        }
        return fromTarget to toTarget
    }

    @JvmStatic
    fun putInjectionRedirectEntry(raw: String, out: MutableMap<String, String>) {
        val (fromTarget, toTarget) = parseInjectionRedirectEntry(raw)
        out[fromTarget] = toTarget
    }

    @JvmStatic
    fun parseColdFieldEntry(raw: String): Pair<String, Any?> {
        val eqIdx = raw.indexOf('=')
        require(eqIdx > 0) {
            "Cold field entry '$raw' must follow format 'key=value'"
        }
        val key = raw.substring(0, eqIdx).trim()
        val rawVal = raw.substring(eqIdx + 1).trim()
        val parsed: Any? = when {
            rawVal == "null" -> null
            rawVal.equals("true", ignoreCase = true) -> true
            rawVal.equals("false", ignoreCase = true) -> false
            rawVal.toLongOrNull() != null -> {
                val l = rawVal.toLong()
                if (l in Int.MIN_VALUE..Int.MAX_VALUE) l.toInt() else l
            }
            rawVal.toDoubleOrNull() != null -> rawVal.toDouble()
            else -> rawVal
        }
        return key to parsed
    }

    @JvmStatic
    fun putColdFieldEntry(raw: String, out: MutableMap<String, Any?>) {
        val (key, parsed) = parseColdFieldEntry(raw)
        out[key] = parsed
    }

    @JvmStatic
    fun parseRelationPatchSpec(raw: String): EomRelationPatch {
        val text = raw.trim()
        val firstColon = text.indexOf(':')
        require(firstColon > 0) {
            "Relation patch '$raw' must start with '<OP>:<spec>' (OP in ADD_PARENT|REMOVE_PARENT|REPLACE_PARENT|LINK_EDGE|UNLINK_EDGE)"
        }
        val opName = text.substring(0, firstColon).trim().uppercase(Locale.ROOT)
        val op = runCatching { EomRelationOp.valueOf(opName) }.getOrElse {
            throw IllegalArgumentException("Unknown EomRelationOp '$opName' in '$raw'")
        }
        val rest = text.substring(firstColon + 1).trim()
        val arrowIdx = rest.indexOf("->")
        require(arrowIdx > 0) { "Relation patch '$raw' must contain '->'" }

        return when (op) {
            EomRelationOp.ADD_PARENT, EomRelationOp.REMOVE_PARENT -> {
                val targetObj = rest.substring(0, arrowIdx).trim().lowercase(Locale.ROOT)
                val parentRef = rest.substring(arrowIdx + 2).trim().lowercase(Locale.ROOT)
                EomRelationPatch(op = op, targetObjectId = targetObj, primaryRef = parentRef)
            }
            EomRelationOp.REPLACE_PARENT -> {
                val left = rest.substring(0, arrowIdx).trim()
                val newParent = rest.substring(arrowIdx + 2).trim().lowercase(Locale.ROOT)
                val lastSep = left.lastIndexOf(':')
                require(lastSep > 0) {
                    "REPLACE_PARENT patch '$raw' must follow 'REPLACE_PARENT:<targetObj>:<oldParent>-><newParent>'"
                }
                val targetObj = left.substring(0, lastSep).trim().lowercase(Locale.ROOT)
                val oldParent = left.substring(lastSep + 1).trim().lowercase(Locale.ROOT)
                EomRelationPatch(op = op, targetObjectId = targetObj, primaryRef = oldParent, secondaryRef = newParent)
            }
            EomRelationOp.LINK_EDGE, EomRelationOp.UNLINK_EDGE -> {
                val targetObj = rest.substring(0, arrowIdx).trim().lowercase(Locale.ROOT)
                val rhs = rest.substring(arrowIdx + 2).trim()
                val atIdx = rhs.lastIndexOf('@')
                val linkedObj = (if (atIdx > 0) rhs.substring(0, atIdx) else rhs).trim().lowercase(Locale.ROOT)
                val relType = (if (atIdx > 0) rhs.substring(atIdx + 1) else "link").trim().lowercase(Locale.ROOT).ifEmpty { "link" }
                EomRelationPatch(op = op, targetObjectId = targetObj, primaryRef = linkedObj, relationType = relType)
            }
        }
    }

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

        val presetRedirects = ArrayList<EomPresetRedirect>()
        when (val rawPr = raw["presetRedirects"]) {
            is Iterable<*> -> {
                for (item in rawPr) {
                    when (item) {
                        is String -> if (item.isNotBlank()) presetRedirects.add(parsePresetRedirectSpec(item))
                        is Map<*, *> -> {
                            val d = item["domain"]?.toString()?.trim().orEmpty()
                            val f = item["from"]?.toString()?.trim() ?: item["fromPresetId"]?.toString()?.trim().orEmpty()
                            val t = item["to"]?.toString()?.trim() ?: item["toPresetId"]?.toString()?.trim().orEmpty()
                            presetRedirects.add(EomPresetRedirect(d, f, t))
                        }
                    }
                }
            }
            is Map<*, *> -> {
                rawPr.forEach { (k, v) ->
                    val left = k?.toString()?.trim().orEmpty()
                    val to = v?.toString()?.trim().orEmpty()
                    val cIdx = left.indexOf(':')
                    if (cIdx > 0 && to.isNotEmpty()) {
                        presetRedirects.add(EomPresetRedirect(left.substring(0, cIdx), left.substring(cIdx + 1), to))
                    }
                }
            }
        }

        val injectionRedirects = LinkedHashMap<String, String>()
        when (val rawIr = raw["injectionRedirects"]) {
            is Map<*, *> -> {
                rawIr.forEach { (k, v) ->
                    val ks = k?.toString()?.trim().orEmpty()
                    val vs = v?.toString()?.trim().orEmpty()
                    if (ks.isNotEmpty() && vs.isNotEmpty()) injectionRedirects[ks] = vs
                }
            }
            is Iterable<*> -> {
                for (item in rawIr) {
                    if (item is String && item.isNotBlank()) {
                        val (f, t) = parseInjectionRedirectEntry(item)
                        injectionRedirects[f] = t
                    }
                }
            }
        }

        val relationPatches = ArrayList<EomRelationPatch>()
        when (val rawRp = raw["relationPatches"]) {
            is Iterable<*> -> {
                for (item in rawRp) {
                    when (item) {
                        is String -> if (item.isNotBlank()) relationPatches.add(parseRelationPatchSpec(item))
                        is Map<*, *> -> {
                            val opStr = item["op"]?.toString()?.trim()?.uppercase(Locale.ROOT).orEmpty()
                            val op = EomRelationOp.valueOf(opStr)
                            val targetObj = (item["targetObjectId"] ?: item["target"])?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                            val primary = (item["primaryRef"] ?: item["parent"] ?: item["to"])?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                            val secondary = (item["secondaryRef"] ?: item["newParent"])?.toString()?.trim()?.lowercase(Locale.ROOT)
                            val relType = (item["relationType"] ?: item["type"])?.toString()?.trim()?.lowercase(Locale.ROOT) ?: "link"
                            relationPatches.add(EomRelationPatch(op, targetObj, primary, secondary, relType))
                        }
                    }
                }
            }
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
            presetRedirects = presetRedirects,
            injectionRedirects = injectionRedirects,
            relationPatches = relationPatches,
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
 * - 阶段 A 主权由真实宿主归属（`isEffectiveHost`）及协同等级（`HOST_BASELINE > OPT_IN > TARGETED > PEER > GLOBAL`）决定，非宿主模块默认 `COMPOSABLE` 不会越权升格为宿主，亦无法靠注册顺序抢注覆盖宿主或更高主权的槽位；
 * - 冷路径字段多继承（支持跨 `targetPoint` 查找 `globalCatalog`）、类关系改写（`relationPatches`）、预设重定向与非线性 DAG 拓扑（`mergeGroup`）在冷路径求值编译；引用缺失父节点且 `onMissingDep != FAIL` 时显式记录 `[EOM][WARN]`。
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
        tieBreakPolicy: EomTieBreakPolicy = EomTieBreakPolicy.DETERMINISTIC_LEXICAL,
        globalCatalog: Map<String, EomUnitSpec> = emptyMap()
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
        val hostDeniedUnits = HashSet<String>()
        val hostDeniedOwners = HashSet<String>()
        val allOptInTags = HashSet<String>()
        val presentOwners = dedupCandidates.mapTo(HashSet()) { it.owner.lowercase(Locale.ROOT) }

        for (u in dedupCandidates) {
            val uid = u.unitId.lowercase(Locale.ROOT)
            val own = u.owner.lowercase(Locale.ROOT)
            if (own in normRevokedOwners || uid in normRevokedUnits) continue
            allOptInTags.addAll(u.optInTags)
            if (u.isEffectiveHost()) {
                hostDeniedUnits.addAll(u.deniedUnits)
                hostDeniedOwners.addAll(u.deniedOwners)
            }
        }

        data class QualifiedNode(
            val spec: EomUnitSpec,
            val sovereignty: EomSovereigntyTier
        )

        fun resolveSovereignty(u: EomUnitSpec): EomSovereigntyTier? {
            if (u.isEffectiveHost()) {
                return EomSovereigntyTier.HOST_BASELINE
            }
            val isOptedIn = u.exportTag != null && u.exportTag in allOptInTags
            val isTargetedPresent = u.targetModules.any { it in presentOwners }
            return when (u.scope) {
                EomScope.SCOPED -> when {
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
                EomScope.GLOBAL -> {
                    warnings.add(
                        "[EOM][WARN] Unit '${u.unitId}' (owner='${u.owner}') uses GLOBAL scope on '$targetPoint'; " +
                            "SCOPED or COMPOSABLE is recommended for standard cross-module composition."
                    )
                    EomSovereigntyTier.GLOBAL
                }
                EomScope.ISOLATED, EomScope.COMPOSABLE -> when {
                    isOptedIn -> EomSovereigntyTier.OPT_IN
                    isTargetedPresent -> EomSovereigntyTier.TARGETED
                    else -> EomSovereigntyTier.PEER
                }
            }
        }

        val provisionalNodes = ArrayList<QualifiedNode>()
        val isolatedGuardsBySlot = HashMap<String, MutableList<QualifiedNode>>()
        val sealedGuardsBySlot = HashMap<String, MutableList<QualifiedNode>>()

        for (u in dedupCandidates) {
            val uid = u.unitId.lowercase(Locale.ROOT)
            val own = u.owner.lowercase(Locale.ROOT)

            if (own in normRevokedOwners || uid in normRevokedUnits) {
                rejections.add(EomRejectionRecord(u.unitId, u.owner, "STAGE_A_DENY", "REVOKED_BY_BUS", "Revoked by control bus tombstone or owner denylist"))
                continue
            }
            if (!u.isEffectiveHost() && (uid in hostDeniedUnits || own in hostDeniedOwners)) {
                rejections.add(EomRejectionRecord(u.unitId, u.owner, "STAGE_A_DENY", "DENIED_BY_TARGET", "Explicitly denied by target module policy"))
                continue
            }
            val sovereignty = resolveSovereignty(u) ?: continue
            val qNode = QualifiedNode(u, sovereignty)
            provisionalNodes.add(qNode)

            if (u.scope == EomScope.ISOLATED) {
                for (slot in u.isolatedSlots) {
                    isolatedGuardsBySlot.getOrPut(slot) { ArrayList() }.add(qNode)
                }
            }
            if (u.scope == EomScope.COMPOSABLE) {
                for (slot in u.sealedSlots) {
                    sealedGuardsBySlot.getOrPut(slot) { ArrayList() }.add(qNode)
                }
            }
        }

        val stageAPassedGates = ArrayList<QualifiedNode>()
        for (node in provisionalNodes) {
            val u = node.spec
            val own = u.owner.lowercase(Locale.ROOT)

            val hitIsolatedGuard = u.touchedSlots.firstNotNullOfOrNull { slot ->
                isolatedGuardsBySlot[slot]?.firstOrNull { guard ->
                    guard.spec.owner.lowercase(Locale.ROOT) != own && guard.sovereignty.weight >= node.sovereignty.weight
                }?.let { slot to it }
            }
            if (hitIsolatedGuard != null) {
                val (slot, guard) = hitIsolatedGuard
                rejections.add(
                    EomRejectionRecord(
                        u.unitId, u.owner, "STAGE_A_DENY", "ISOLATED_SLOT_PROTECTED",
                        "Touched slot '$slot' is isolated by '${guard.spec.unitId}' (sovereignty=${guard.sovereignty})"
                    )
                )
                continue
            }

            val hitSealedGuard = u.touchedSlots.firstNotNullOfOrNull { slot ->
                sealedGuardsBySlot[slot]?.firstOrNull { guard ->
                    guard.spec.owner.lowercase(Locale.ROOT) != own && guard.sovereignty.weight >= node.sovereignty.weight
                }?.let { slot to it }
            }
            if (hitSealedGuard != null) {
                val (slot, guard) = hitSealedGuard
                rejections.add(
                    EomRejectionRecord(
                        u.unitId, u.owner, "STAGE_A_DENY", "SEALED_SLOT_PROTECTED",
                        "Touched slot '$slot' is sealed by '${guard.spec.unitId}' (sovereignty=${guard.sovereignty})"
                    )
                )
                continue
            }

            stageAPassedGates.add(node)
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

        val dagPredecessors = LinkedHashMap<String, MutableSet<String>>(finalUnits.size)
        val dagSuccessors = LinkedHashMap<String, MutableSet<String>>(finalUnits.size)
        for (u in finalUnits) {
            val uid = u.unitId.lowercase(Locale.ROOT)
            dagPredecessors[uid] = LinkedHashSet()
            dagSuccessors[uid] = LinkedHashSet()
        }
        for ((fromUid, toSet) in adjacency) {
            for (toUid in toSet) {
                dagSuccessors[fromUid]?.add(toUid)
                dagPredecessors[toUid]?.add(fromUid)
            }
        }

        // ==================== Cold Object Model: Cross-target MI, Class Relation Graph & Redirects ====================
        val mergedCatalog = LinkedHashMap<String, EomUnitSpec>(globalCatalog.size + survivingMap.size)
        for ((rawKey, spec) in globalCatalog) {
            val normKey = rawKey.lowercase(Locale.ROOT)
            val normOwn = spec.owner.lowercase(Locale.ROOT)
            if (normOwn in normRevokedOwners || normKey in normRevokedUnits) continue
            mergedCatalog[normKey] = spec
        }
        for ((uid, spec) in survivingMap) {
            mergedCatalog[uid] = spec
        }

        val (objectGraph, flattenedFields) = compileColdObjectGraph(finalUnits, mergedCatalog, warnings)
        val compiledPresetRedirects = compilePresetRedirects(finalUnits, targetPoint)
        val compiledInjectionRedirects = compileInjectionRedirects(finalUnits, targetPoint)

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
            stateLayout = EomStateSlotLayout(globalSlotKeys, ownerIndices),
            dagPredecessors = dagPredecessors,
            dagSuccessors = dagSuccessors,
            objectGraph = objectGraph,
            presetRedirects = compiledPresetRedirects,
            injectionRedirects = compiledInjectionRedirects
        )
    }

    private fun compileColdObjectGraph(
        finalUnits: List<EomUnitSpec>,
        catalog: Map<String, EomUnitSpec>,
        warnings: MutableList<String>
    ): Pair<CompiledObjectGraph, Map<String, Map<String, Any?>>> {
        val parentsMap = LinkedHashMap<String, MutableList<String>>()
        val linksMap = LinkedHashMap<String, MutableMap<String, MutableSet<String>>>()

        for ((uid, spec) in catalog) {
            parentsMap[uid] = spec.coldParents.mapTo(ArrayList()) { it.trim().lowercase(Locale.ROOT) }
            linksMap[uid] = LinkedHashMap()
        }

        for (u in finalUnits) {
            for (patch in u.relationPatches) {
                val objId = patch.targetObjectId.trim().lowercase(Locale.ROOT)
                val parents = parentsMap.getOrPut(objId) { ArrayList() }
                val links = linksMap.getOrPut(objId) { LinkedHashMap() }
                val primary = patch.primaryRef.trim().lowercase(Locale.ROOT)
                when (patch.op) {
                    EomRelationOp.ADD_PARENT -> {
                        val insertIdx = patch.secondaryRef?.toIntOrNull()
                        if (primary !in parents) {
                            if (insertIdx != null && insertIdx in 0..parents.size) {
                                parents.add(insertIdx, primary)
                            } else {
                                parents.add(primary)
                            }
                        }
                    }
                    EomRelationOp.REMOVE_PARENT -> parents.remove(primary)
                    EomRelationOp.REPLACE_PARENT -> {
                        val replacement = patch.secondaryRef!!.trim().lowercase(Locale.ROOT)
                        val idx = parents.indexOf(primary)
                        if (idx >= 0) {
                            parents[idx] = replacement
                        } else if (replacement !in parents) {
                            parents.add(replacement)
                        }
                    }
                    EomRelationOp.LINK_EDGE -> {
                        val relType = patch.relationType.trim().lowercase(Locale.ROOT).ifEmpty { "link" }
                        links.getOrPut(relType) { LinkedHashSet() }.add(primary)
                    }
                    EomRelationOp.UNLINK_EDGE -> {
                        val relType = patch.relationType.trim().lowercase(Locale.ROOT).ifEmpty { "link" }
                        links[relType]?.remove(primary)
                    }
                }
            }
        }

        val resolvedCache = HashMap<String, Pair<List<String>, Map<String, Any?>>>()

        fun resolveNode(
            uid: String,
            childMissingPolicy: EomMissingDepPolicy,
            visiting: MutableSet<String>
        ): Pair<List<String>, Map<String, Any?>> {
            resolvedCache[uid]?.let { return it }
            if (!visiting.add(uid)) {
                throw IllegalStateException("Cyclic cold multiple-inheritance chain detected involving '$uid'")
            }
            try {
                val spec = catalog[uid]
                val declaredParents = parentsMap[uid].orEmpty()
                val ancestors = ArrayList<String>()
                val mergedFields = LinkedHashMap<String, Any?>()

                for (pId in declaredParents) {
                    if (pId !in catalog && pId !in parentsMap) {
                        val msg = "Cold MI unit '$uid' references missing/unadmitted parent '$pId'"
                        if (childMissingPolicy == EomMissingDepPolicy.FAIL) {
                            throw IllegalStateException("$msg (onMissingDep=FAIL)")
                        }
                        warnings.add("[EOM][WARN] $msg")
                        continue
                    }
                    val (pAncestors, pFields) = resolveNode(pId, childMissingPolicy, visiting)
                    for (a in pAncestors) {
                        if (a !in ancestors) ancestors.add(a)
                    }
                    if (pId !in ancestors) ancestors.add(pId)
                    mergedFields.putAll(pFields)
                }

                if (spec != null) {
                    mergedFields.putAll(spec.coldFields)
                }
                val result = ancestors to mergedFields
                resolvedCache[uid] = result
                return result
            } finally {
                visiting.remove(uid)
            }
        }

        val compiledNodes = LinkedHashMap<String, CompiledObjectNode>()
        val targetObjectIds = LinkedHashSet<String>()
        for (u in finalUnits) {
            targetObjectIds.add(u.unitId.lowercase(Locale.ROOT))
            for (patch in u.relationPatches) {
                targetObjectIds.add(patch.targetObjectId.trim().lowercase(Locale.ROOT))
            }
        }
        for (uid in parentsMap.keys) {
            if (uid in targetObjectIds || linksMap[uid]?.values?.any { it.isNotEmpty() } == true) {
                val policy = catalog[uid]?.onMissingDep ?: EomMissingDepPolicy.DEGRADE
                val (ancestors, fields) = resolveNode(uid, policy, LinkedHashSet())
                compiledNodes[uid] = CompiledObjectNode(
                    objectId = uid,
                    resolvedParents = parentsMap[uid].orEmpty().toList(),
                    linearizedAncestors = ancestors,
                    flattenedFields = fields,
                    outgoingLinks = linksMap[uid].orEmpty().mapValues { it.value.toSet() }
                )
            }
        }

        val flattenedFields = LinkedHashMap<String, Map<String, Any?>>(finalUnits.size)
        for (u in finalUnits) {
            val uid = u.unitId.lowercase(Locale.ROOT)
            flattenedFields[u.unitId] = compiledNodes[uid]?.flattenedFields ?: emptyMap()
        }

        return CompiledObjectGraph(compiledNodes) to flattenedFields
    }

    private fun compilePresetRedirects(
        finalUnits: List<EomUnitSpec>,
        targetPoint: String
    ): Map<String, Map<String, String>> {
        val rawByDomain = LinkedHashMap<String, LinkedHashMap<String, String>>()
        for (u in finalUnits) {
            for (r in u.presetRedirects) {
                rawByDomain.getOrPut(r.normalizedDomain) { LinkedHashMap() }[r.cleanFrom] = r.cleanTo
            }
        }
        val resolvedByDomain = LinkedHashMap<String, Map<String, String>>(rawByDomain.size)
        for ((domain, rawMap) in rawByDomain) {
            val flattened = LinkedHashMap<String, String>(rawMap.size)
            for (fromKey in rawMap.keys) {
                var cur = fromKey
                val visited = LinkedHashSet<String>()
                while (rawMap.containsKey(cur)) {
                    if (!visited.add(cur)) {
                        throw IllegalStateException("Cyclic EOM preset redirect in domain '$domain' on '$targetPoint': $visited")
                    }
                    cur = rawMap.getValue(cur)
                }
                flattened[fromKey] = cur
            }
            resolvedByDomain[domain] = flattened
        }
        return resolvedByDomain
    }

    private fun compileInjectionRedirects(
        finalUnits: List<EomUnitSpec>,
        targetPoint: String
    ): Map<String, String> {
        val rawMap = LinkedHashMap<String, String>()
        for (u in finalUnits) {
            for ((fromTp, toTp) in u.injectionRedirects) {
                rawMap[fromTp.trim()] = toTp.trim()
            }
        }
        val flattened = LinkedHashMap<String, String>(rawMap.size)
        for (fromKey in rawMap.keys) {
            var cur = fromKey
            val visited = LinkedHashSet<String>()
            while (rawMap.containsKey(cur)) {
                if (!visited.add(cur)) {
                    throw IllegalStateException("Cyclic EOM injection redirect on '$targetPoint': $visited")
                }
                cur = rawMap.getValue(cur)
            }
            flattened[fromKey] = cur
        }
        return flattened
    }
}

/**
 * [EomEngineSpi] 的默认运行期实现：维护不可变 `volatile` 快照，为功能模块薄 Mixin 跳板提供无锁激活查询与连续异常单节点热摘除。
 *
 * 已知边界：
 * - [isUnitActive] 为无锁读取快照，撤销或异常熔断后在下一次进入跳板时生效，不强行中断正在栈帧中执行的调用；
 * - 预设重定向、注入点重定义与冷对象图会在任意目标点重编译后同步刷新全局只读视图。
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

    @Volatile
    private var globalPresetRedirects: Map<String, Map<String, String>> = emptyMap()

    @Volatile
    private var globalInjectionRedirects: Map<String, String> = emptyMap()

    @Volatile
    private var globalObjectGraph: CompiledObjectGraph = CompiledObjectGraph()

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
        recompileAllAffectedLocked(unit.targetPoint)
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
        for (tp in unitsByTarget.keys.toList()) {
            val plan = recompileTargetLocked(tp)
            if (tp in affected) {
                out[tp] = plan
            }
        }
        rebuildGlobalAggregatesLocked()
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
                affected = true
            }
        }
        if (affected) {
            for (tp in unitsByTarget.keys.toList()) {
                recompileTargetLocked(tp)
            }
            rebuildGlobalAggregatesLocked()
        }
        affected
    }

    override fun revokeOwner(owner: String): Int = synchronized(lock) {
        val own = owner.trim().lowercase(Locale.ROOT)
        if (own.isEmpty()) return 0
        revokedOwners.add(own)
        var recompiledCount = 0
        for ((_, bucket) in unitsByTarget) {
            if (bucket.values.any { it.owner.lowercase(Locale.ROOT) == own }) {
                recompiledCount++
            }
        }
        if (recompiledCount > 0) {
            for (tp in unitsByTarget.keys.toList()) {
                recompileTargetLocked(tp)
            }
            rebuildGlobalAggregatesLocked()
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

    override fun resolvePresetRedirect(domain: String, presetId: String): String {
        val domainMap = globalPresetRedirects[domain.trim().lowercase(Locale.ROOT)] ?: return presetId
        return domainMap[presetId.trim()] ?: presetId
    }

    override fun resolveInjectionRedirect(targetPoint: String): String {
        val clean = targetPoint.trim()
        return globalInjectionRedirects[clean] ?: clean
    }

    override fun getObjectGraph(): CompiledObjectGraph = globalObjectGraph

    private fun buildGlobalCatalogLocked(): Map<String, EomUnitSpec> {
        val catalog = LinkedHashMap<String, EomUnitSpec>()
        for ((_, bucket) in unitsByTarget) {
            for ((uid, spec) in bucket) {
                val own = spec.owner.lowercase(Locale.ROOT)
                if (own !in revokedOwners && uid !in revokedUnits) {
                    catalog[uid] = spec
                }
            }
        }
        return catalog
    }

    private fun recompileAllAffectedLocked(primaryTargetPoint: String): CompiledDispatchPlan {
        var primaryPlan: CompiledDispatchPlan? = null
        for (tp in unitsByTarget.keys.toList()) {
            val plan = recompileTargetLocked(tp)
            if (tp == primaryTargetPoint) {
                primaryPlan = plan
            }
        }
        rebuildGlobalAggregatesLocked()
        return primaryPlan ?: compiledSnapshots.getValue(primaryTargetPoint)
    }

    private fun recompileTargetLocked(targetPoint: String): CompiledDispatchPlan {
        val candidates = unitsByTarget[targetPoint]?.values?.toList().orEmpty()
        val plan = EomPlanCompiler.compile(
            targetPoint = targetPoint,
            candidates = candidates,
            epoch = epochCounter.incrementAndGet(),
            revokedOwners = revokedOwners,
            revokedUnitIds = revokedUnits,
            tieBreakPolicy = tieBreakPolicy,
            globalCatalog = buildGlobalCatalogLocked()
        )
        for (cand in candidates) {
            EomFastGate.syncUnitActiveState(cand.unitId, plan.containsAdmittedUnit(cand.unitId))
        }
        val nextMap = LinkedHashMap(compiledSnapshots)
        nextMap[targetPoint] = plan
        compiledSnapshots = nextMap
        return plan
    }

    private fun rebuildGlobalAggregatesLocked() {
        val mergedPresets = LinkedHashMap<String, LinkedHashMap<String, String>>()
        val mergedInjections = LinkedHashMap<String, String>()
        val mergedNodes = LinkedHashMap<String, CompiledObjectNode>()

        for (plan in compiledSnapshots.values) {
            for ((domain, map) in plan.presetRedirects) {
                mergedPresets.getOrPut(domain) { LinkedHashMap() }.putAll(map)
            }
            mergedInjections.putAll(plan.injectionRedirects)
            mergedNodes.putAll(plan.objectGraph.nodes)
        }
        globalPresetRedirects = mergedPresets.mapValues { it.value.toMap() }
        globalInjectionRedirects = mergedInjections.toMap()
        globalObjectGraph = CompiledObjectGraph(mergedNodes.toMap())
    }
}
