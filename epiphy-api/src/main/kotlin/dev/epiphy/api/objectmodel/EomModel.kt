// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.objectmodel

import java.util.Locale

/**
 * Epiphyllum oxypetalum [昙]（Epiphy Object Model / EOM，受管对象模型与冲突仲裁拓扑层）薄声明契约（Thin Contract）。
 *
 * 生态定位与已知边界：
 * - `epiphy-api` 仅承载纯声明数据结构、只读编译结果快照与 [EomEngineSpi] 薄接口，不包含五级仲裁器与 Kahn DAG 拓扑编译器实现（编译器独立位于纯 JVM 模块 `epiphy-object-model`），确保只依赖 V7 或总线契约的第三方无需拖入编译器代码；
 * - 预设重定向、字段多继承、类间连接/继承关系改写与非线性 DAG 拓扑归约在加载或重载冷路径求值展平，运行期热调用路径不直接动态改写 Java 类继承结构。
 */
enum class EomScope {
    /** 显式隔离域：仅在声明方自身隔离槽位内生效，排斥外部模块修改叠加（必须显式声明非空最小 [EomUnitSpec.isolatedSlots]）。 */
    ISOLATED,

    /** 默认可组合域：允许外部受管单元向内叠加组合，同时可通过 [EomUnitSpec.sealedSlots] 封存关键不可变槽位。 */
    COMPOSABLE,

    /** 同级显式协同域：通过 [EomUnitSpec.exportTag] 供其他模块主动拉取（Opt-In），或通过 [EomUnitSpec.targetModules] 定向推送。 */
    SCOPED,

    /** 受管全局域：无需配置界面手动开启，对非 `ISOLATED` 的兼容目标生效，编译采纳时自动记录 `WARN` 审计条目。 */
    GLOBAL;

    companion object {
        @JvmStatic
        fun parse(raw: String?): EomScope = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            null, "", "COMPOSABLE", "EXPORTED" -> COMPOSABLE
            "ISOLATED" -> ISOLATED
            "SCOPED" -> SCOPED
            "GLOBAL" -> GLOBAL
            else -> throw IllegalArgumentException(
                "Unknown EOM scope '$raw' (expected ISOLATED | COMPOSABLE | SCOPED | GLOBAL)"
            )
        }
    }
}

/**
 * 行为侵入性分级（数值越小代表侵入性越温和，在同级冲突裁决时温和观察/拼入优先于强行覆盖）。
 */
enum class EomIntrusiveness(val rank: Int) {
    OBSERVE(1),
    APPEND(2),
    WRAP(3),
    REPLACE(4),
    REWIRE(5);

    companion object {
        @JvmStatic
        fun parse(raw: String?): EomIntrusiveness = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            null, "", "APPEND" -> APPEND
            "OBSERVE" -> OBSERVE
            "WRAP" -> WRAP
            "REPLACE" -> REPLACE
            "REWIRE" -> REWIRE
            else -> throw IllegalArgumentException(
                "Unknown EOM intrusiveness '$raw' (expected OBSERVE | APPEND | WRAP | REPLACE | REWIRE)"
            )
        }
    }
}

/**
 * 当节点在 DAG 中声明依赖的前置/后置目标在阶段 A（准入仲裁）落选或未安装时的处置策略。
 */
enum class EomMissingDepPolicy {
    SKIP,
    DEGRADE,
    FAIL;

    companion object {
        @JvmStatic
        fun parse(raw: String?): EomMissingDepPolicy = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            null, "", "DEGRADE" -> DEGRADE
            "SKIP" -> SKIP
            "FAIL" -> FAIL
            else -> throw IllegalArgumentException(
                "Unknown EOM onMissingDep policy '$raw' (expected SKIP | DEGRADE | FAIL)"
            )
        }
    }
}

/**
 * 阶段 A 前四级规则仍打平时的决胜策略。
 */
enum class EomTieBreakPolicy {
    DETERMINISTIC_LEXICAL,
    FAIL_ON_TIE
}

/**
 * 声明主权等级（用于阶段 A 第二优先级：宿主基线 > 主动拉取 > 定向推送 > 同级单元 > 受管全局）。
 */
enum class EomSovereigntyTier(val weight: Int) {
    HOST_BASELINE(5),
    OPT_IN(4),
    TARGETED(3),
    PEER(2),
    GLOBAL(1)
}

/**
 * 冷路径上游预设重定向声明：将 [domain] 下的 [fromPresetId] 解析重定向至 [toPresetId]。
 */
data class EomPresetRedirect(
    val domain: String,
    val fromPresetId: String,
    val toPresetId: String
) {
    init {
        require(domain.isNotBlank()) { "EomPresetRedirect.domain must not be blank" }
        require(fromPresetId.isNotBlank()) { "EomPresetRedirect.fromPresetId must not be blank" }
        require(toPresetId.isNotBlank()) { "EomPresetRedirect.toPresetId must not be blank" }
    }

    val normalizedDomain: String get() = domain.trim().lowercase(Locale.ROOT)
    val cleanFrom: String get() = fromPresetId.trim()
    val cleanTo: String get() = toPresetId.trim()
}

/**
 * 冷路径类间连接或继承关系改写操作枚举。
 */
enum class EomRelationOp {
    ADD_PARENT,
    REMOVE_PARENT,
    REPLACE_PARENT,
    LINK_EDGE,
    UNLINK_EDGE
}

/**
 * 冷路径类间连接/继承关系补丁指令。
 */
data class EomRelationPatch(
    val op: EomRelationOp,
    val targetObjectId: String,
    val primaryRef: String,
    val secondaryRef: String? = null,
    val relationType: String = "link"
) {
    init {
        require(targetObjectId.isNotBlank()) { "EomRelationPatch.targetObjectId must not be blank" }
        require(primaryRef.isNotBlank()) { "EomRelationPatch.primaryRef must not be blank" }
        if (op == EomRelationOp.REPLACE_PARENT) {
            require(!secondaryRef.isNullOrBlank()) {
                "EomRelationPatch with REPLACE_PARENT must provide non-blank secondaryRef"
            }
        }
    }
}

/**
 * 非线性 DAG 拓扑执行中用于归约同一 `mergeGroup` 多分支结果的函数式汇合器。
 */
fun interface EomMergeCombinator {
    fun merge(groupName: String, branchResults: Map<String, Any?>): Any?
}

/**
 * 冷路径对象关系图编译产出的单节点静态快照。
 */
data class CompiledObjectNode(
    val objectId: String,
    val resolvedParents: List<String>,
    val linearizedAncestors: List<String>,
    val flattenedFields: Map<String, Any?>,
    val outgoingLinks: Map<String, Set<String>>
)

/**
 * 冷路径类间继承与连接关系图编译结果快照。
 */
data class CompiledObjectGraph(
    val nodes: Map<String, CompiledObjectNode> = emptyMap()
) {
    private val normalizedLookup: Map<String, CompiledObjectNode> =
        nodes.entries.associate { (k, v) -> k.trim().lowercase(Locale.ROOT) to v }

    fun nodeOf(objectId: String): CompiledObjectNode? =
        normalizedLookup[objectId.trim().lowercase(Locale.ROOT)]

    fun parentsOf(objectId: String): List<String> =
        nodeOf(objectId)?.resolvedParents.orEmpty()

    fun ancestorsOf(objectId: String): List<String> =
        nodeOf(objectId)?.linearizedAncestors.orEmpty()

    fun fieldsOf(objectId: String): Map<String, Any?> =
        nodeOf(objectId)?.flattenedFields.orEmpty()

    fun linksOf(objectId: String, relationType: String = "link"): Set<String> =
        nodeOf(objectId)?.outgoingLinks?.get(relationType.trim().lowercase(Locale.ROOT)).orEmpty()
}

/**
 * 单个受管对象模型（Epiphy Object Model / EOM）单元规格定义（冷路径纯数据描述 + 可选执行动作句柄）。
 */
data class EomUnitSpec(
    val unitId: String,
    val owner: String,
    val targetPoint: String,
    val scope: EomScope = EomScope.COMPOSABLE,
    val intrusiveness: EomIntrusiveness = EomIntrusiveness.APPEND,
    val arbitrationPriority: Int = 0,
    val isolatedSlots: Set<String> = emptySet(),
    val sealedSlots: Set<String> = emptySet(),
    val touchedSlots: Set<String> = emptySet(),
    val exportTag: String? = null,
    val optInTags: Set<String> = emptySet(),
    val targetModules: Set<String> = emptySet(),
    val deniedUnits: Set<String> = emptySet(),
    val deniedOwners: Set<String> = emptySet(),
    val exclusiveSlot: String? = null,
    val replacesUnits: Set<String> = emptySet(),
    val conflictsWith: Set<String> = emptySet(),
    val before: Set<String> = emptySet(),
    val after: Set<String> = emptySet(),
    val around: Set<String> = emptySet(),
    val mergeGroup: String? = null,
    val onMissingDep: EomMissingDepPolicy = EomMissingDepPolicy.DEGRADE,
    val sharedStateKeys: Set<String> = emptySet(),
    val coldParents: List<String> = emptyList(),
    val coldFields: Map<String, Any?> = emptyMap(),
    val presetRedirects: List<EomPresetRedirect> = emptyList(),
    val injectionRedirects: Map<String, String> = emptyMap(),
    val relationPatches: List<EomRelationPatch> = emptyList(),
    val isHostBaseline: Boolean = false,
    val handler: EomInvocationHandler? = null
) {
    init {
        require(unitId.isNotBlank() && ':' in unitId) {
            "EomUnitSpec.unitId must be namespaced as '<owner>:<name>', got '$unitId'"
        }
        require(owner.isNotBlank()) { "EomUnitSpec.owner must not be blank" }
        require(targetPoint.isNotBlank()) { "EomUnitSpec.targetPoint must not be blank" }
        if (scope == EomScope.ISOLATED) {
            require(isolatedSlots.isNotEmpty()) {
                "EOM unit '$unitId' with ISOLATED scope must declare non-empty minimal isolatedSlots"
            }
        }
    }

    /**
     * 判断当前单元是否属于目标点的有效宿主：显式声明 [isHostBaseline]，或 [targetPoint] 归属于本模块命名空间。
     */
    fun isEffectiveHost(): Boolean {
        if (isHostBaseline) return true
        val normOwner = owner.trim().lowercase(Locale.ROOT)
        val normTarget = targetPoint.trim().lowercase(Locale.ROOT)
        return normTarget.startsWith("$normOwner.") || normTarget.startsWith("$normOwner:")
    }
}

/**
 * 受管对象模型执行上下文（挂载紧凑定长 `Object[]` 跨单元共享状态槽，以及非线性 DAG 分支归约结果表）。
 */
class EomExecutionContext(
    val targetPoint: String,
    private val stateSlots: Array<Any?>,
    private val slotIndexMap: Map<String, Int>,
    val arguments: Map<String, Any?> = emptyMap()
) {
    var result: Any? = null
    val branchResults: MutableMap<String, Any?> = LinkedHashMap()
    val groupResults: MutableMap<String, Any?> = LinkedHashMap()

    fun readState(key: String): Any? {
        val idx = slotIndexMap[key] ?: throw IllegalArgumentException("Unregistered EOM shared state key '$key'")
        return stateSlots[idx]
    }

    fun writeState(key: String, value: Any?) {
        val idx = slotIndexMap[key] ?: throw IllegalArgumentException("Unregistered EOM shared state key '$key'")
        stateSlots[idx] = value
    }

    fun readBranchResult(unitId: String): Any? = branchResults[unitId.trim().lowercase(Locale.ROOT)]

    fun readGroupResult(mergeGroup: String): Any? = groupResults[mergeGroup.trim()]

    fun slotIndexOf(key: String): Int = slotIndexMap[key] ?: -1

    fun clearSlots(indices: IntArray) {
        for (idx in indices) {
            if (idx in stateSlots.indices) {
                stateSlots[idx] = null
            }
        }
    }
}

fun interface EomInvocationHandler {
    fun invoke(ctx: EomExecutionContext, proceed: () -> Any?): Any?
}

/**
 * 被淘汰或跳过的单元审计记录（支撑白盒决策树可观测导出）。
 */
data class EomRejectionRecord(
    val unitId: String,
    val owner: String,
    val stage: String,
    val reasonCode: String,
    val detail: String
)

/**
 * 跨单元结构化共享状态槽布局（冷路径固定分配 `0 .. size-1` 数组下标）。
 */
class EomStateSlotLayout(
    val keyToIndex: Map<String, Int>,
    val ownerSlotIndices: Map<String, IntArray>
) {
    val slotCount: Int get() = keyToIndex.size

    fun allocateStateArray(): Array<Any?> = arrayOfNulls(slotCount)

    fun indicesForUnit(unitId: String): IntArray = ownerSlotIndices[unitId] ?: IntArray(0)
}

/**
 * 冷路径编译产出的不可变扁平执行计划快照。
 */
data class CompiledDispatchPlan(
    val targetPoint: String,
    val epoch: Int,
    val orderedUnits: List<EomUnitSpec>,
    val rejectedUnits: List<EomRejectionRecord>,
    val warnings: List<String>,
    val flattenedColdFields: Map<String, Map<String, Any?>>,
    val stateLayout: EomStateSlotLayout,
    val dagPredecessors: Map<String, Set<String>> = emptyMap(),
    val dagSuccessors: Map<String, Set<String>> = emptyMap(),
    val objectGraph: CompiledObjectGraph = CompiledObjectGraph(),
    val presetRedirects: Map<String, Map<String, String>> = emptyMap(),
    val injectionRedirects: Map<String, String> = emptyMap()
) {
    private val admittedUnitIdSet: Set<String> =
        orderedUnits.mapTo(HashSet(orderedUnits.size * 2 + 1)) { it.unitId.lowercase(Locale.ROOT) }

    val isPassthrough: Boolean get() = orderedUnits.isEmpty()

    fun containsAdmittedUnit(unitId: String): Boolean =
        unitId.lowercase(Locale.ROOT) in admittedUnitIdSet

    fun execute(
        stateArray: Array<Any?>,
        arguments: Map<String, Any?> = emptyMap(),
        baselineCall: () -> Any?
    ): EomExecutionContext {
        require(stateArray.size >= stateLayout.slotCount) {
            "State array length (${stateArray.size}) is smaller than required slotCount (${stateLayout.slotCount})"
        }
        val ctx = EomExecutionContext(targetPoint, stateArray, stateLayout.keyToIndex, arguments)
        if (orderedUnits.isEmpty()) {
            ctx.result = baselineCall()
            return ctx
        }

        fun invokeAt(index: Int): Any? {
            if (index >= orderedUnits.size) {
                val r = baselineCall()
                ctx.result = r
                return r
            }
            val unit = orderedUnits[index]
            val h = unit.handler ?: return invokeAt(index + 1)
            val out = h.invoke(ctx) { invokeAt(index + 1) }
            ctx.branchResults[unit.unitId.lowercase(Locale.ROOT)] = out
            ctx.result = out
            return out
        }

        invokeAt(0)
        return ctx
    }

    /**
     * 按 Kahn 拓扑序执行非线性 DAG 分支，并在同一 `mergeGroup` 全部成员完成后调用对应汇合归约器。
     */
    fun executeTopology(
        stateArray: Array<Any?>,
        arguments: Map<String, Any?> = emptyMap(),
        mergeCombinators: Map<String, EomMergeCombinator> = emptyMap(),
        baselineCall: () -> Any?
    ): EomExecutionContext {
        require(stateArray.size >= stateLayout.slotCount) {
            "State array length (${stateArray.size}) is smaller than required slotCount (${stateLayout.slotCount})"
        }
        val ctx = EomExecutionContext(targetPoint, stateArray, stateLayout.keyToIndex, arguments)
        if (orderedUnits.isEmpty()) {
            ctx.result = baselineCall()
            return ctx
        }

        var baselineEvaluated = false
        var baselineCached: Any? = null
        fun evalBaselineOnce(): Any? {
            if (!baselineEvaluated) {
                baselineEvaluated = true
                baselineCached = baselineCall()
            }
            return baselineCached
        }

        val unitsByGroup = LinkedHashMap<String, MutableList<EomUnitSpec>>()
        val remainingInGroup = HashMap<String, Int>()
        for (u in orderedUnits) {
            val g = u.mergeGroup?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            unitsByGroup.getOrPut(g) { ArrayList() }.add(u)
            remainingInGroup[g] = (remainingInGroup[g] ?: 0) + 1
        }

        for (u in orderedUnits) {
            val uidLower = u.unitId.lowercase(Locale.ROOT)
            val out = u.handler?.invoke(ctx) { evalBaselineOnce() }
            if (u.handler != null) {
                ctx.branchResults[uidLower] = out
                ctx.result = out
            }
            val g = u.mergeGroup?.trim()?.takeIf { it.isNotEmpty() }
            if (g != null) {
                val left = (remainingInGroup[g] ?: 1) - 1
                remainingInGroup[g] = left
                if (left == 0) {
                    val members = unitsByGroup[g].orEmpty()
                    val groupBranchMap = LinkedHashMap<String, Any?>(members.size)
                    for (m in members) {
                        val mid = m.unitId.lowercase(Locale.ROOT)
                        groupBranchMap[m.unitId] = ctx.branchResults[mid]
                    }
                    val combinator = mergeCombinators[g]
                    val merged = combinator?.merge(g, groupBranchMap) ?: groupBranchMap
                    ctx.groupResults[g] = merged
                    ctx.result = merged
                }
            }
        }
        return ctx
    }

    fun toDecisionTreeMap(): Map<String, Any> = linkedMapOf(
        "targetPoint" to targetPoint,
        "epoch" to epoch,
        "admittedOrder" to orderedUnits.map {
            linkedMapOf(
                "unitId" to it.unitId,
                "owner" to it.owner,
                "scope" to it.scope.name,
                "intrusiveness" to it.intrusiveness.name,
                "arbitrationPriority" to it.arbitrationPriority,
                "mergeGroup" to (it.mergeGroup ?: "")
            )
        },
        "rejected" to rejectedUnits.map {
            linkedMapOf(
                "unitId" to it.unitId,
                "owner" to it.owner,
                "stage" to it.stage,
                "reasonCode" to it.reasonCode,
                "detail" to it.detail
            )
        },
        "warnings" to warnings,
        "stateSlotCount" to stateLayout.slotCount,
        "dagPredecessors" to dagPredecessors.mapValues { it.value.toList() },
        "presetRedirects" to presetRedirects,
        "injectionRedirects" to injectionRedirects,
        "objectGraphNodes" to objectGraph.nodes.mapValues { (_, n) ->
            linkedMapOf(
                "parents" to n.resolvedParents,
                "ancestors" to n.linearizedAncestors,
                "links" to n.outgoingLinks.mapValues { e -> e.value.toList() }
            )
        }
    )
}

/**
 * 面向功能模块薄 Mixin 跳板与控制总线暴露的 Epiphy Object Model（EOM）受管引擎薄 SPI 接口（实现位于 `epiphy-object-model`）。
 */
interface EomEngineSpi {
    fun registerUnit(unit: EomUnitSpec): CompiledDispatchPlan
    fun registerUnitsBatch(units: List<EomUnitSpec>): Map<String, CompiledDispatchPlan>
    fun registerUnitFromMap(defaultOwner: String, rawId: String, raw: Map<*, *>): CompiledDispatchPlan
    fun revokeUnit(unitId: String): Boolean
    fun revokeOwner(owner: String): Int
    fun recordUnitRuntimeFault(unitId: String, tripThreshold: Int = 3): Boolean
    fun isUnitActive(targetPoint: String, unitId: String): Boolean
    fun getPlan(targetPoint: String): CompiledDispatchPlan?
    fun exportAllDecisionTrees(): Map<String, Map<String, Any>>

    fun resolvePresetRedirect(domain: String, presetId: String): String = presetId
    fun resolveInjectionRedirect(targetPoint: String): String = targetPoint
    fun getObjectGraph(): CompiledObjectGraph = CompiledObjectGraph()
}
