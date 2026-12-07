// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.v7

import java.util.concurrent.ConcurrentHashMap

/**
 * V7 纯数据中间表示（IR）与显式 `on × op` 合法矩阵。
 *
 * 设计定位：
 * - 面向创作者和下游模块时通过 [V7Program] 强类型 API 构建；
 * - 面向引擎校验、跨端传输与未来 DataPack JSON 时统一收敛为不可变纯数据模型 [V7ProgramManifest]。
 * - 模块发行版本号归属于加载器内部，不出现在本 IR 中；清单仅声明能力与契约主版本（主版本精确匹配）。
 *
 * 已知边界：
 * - [V7OperationMatrix] 仅对 `paramDimensions` 中显式登记的参数键执行静态物理量纲校验，扩展自定义参数键需由对应能力执行器在消费侧补充校验。
 */
object V7Format {
    const val CURRENT_FORMAT: Int = 7
    const val MAX_TREE_DEPTH: Int = 16
    const val MAX_RUN_STEPS: Int = 256
    const val MAX_DEFINES_PER_PROGRAM: Int = 128

    const val MAX_LOCAL_EXPANSION_NODES: Int = 16_384

    /** 对齐 V6 协议的静态配额上限（单步运行期操作成本与单清单累计运行期成本）。 */
    const val SINGLE_STEP_MAX_COST: Int = 24
    const val PROGRAM_TOTAL_RUNTIME_MAX_COST: Int = 600

    val VALID_TIERS: Set<String> = setOf("low", "normal", "high", "critical", "system")
    val VALID_LIFE_MODES: Set<String> = setOf("timed", "once", "active", "persistent", "screen_session", "manual", "channel")

    internal val OWNER_REGEX = Regex("""^[a-z0-9_.-]{1,64}$""")
    internal val NAMESPACED_ID_REGEX = Regex("""^([a-z0-9_.-]{1,64}):([a-z0-9_./-]{1,128})$""")
}

enum class V7ConflictPolicy {
    REJECT,
    REPLACE;

    companion object {
        fun parse(raw: String?): V7ConflictPolicy = when (raw?.trim()?.lowercase()) {
            null, "", "reject" -> REJECT
            "replace" -> REPLACE
            else -> throw IllegalArgumentException("Unknown define.onConflict policy '$raw' (expected reject | replace)")
        }
    }
}

enum class V7LifecyclePhase {
    STATIC_LOAD,
    RUNTIME_DISPATCH
}

/**
 * 能力与契约主版本引用。
 *
 * - 当 [requiredMajor] 为 `null`（未显式写 `@major`）时，加载期直接查询 [V7CapabilityCatalog]：
 *   若提供方仅支持唯一主版本则自动绑定该版本；若支持多个主版本则要求显式写 `@major`，消除硬编码表与模块声明的双源漂移。
 */
data class V7CapabilityRef(
    val capabilityId: String,
    val requiredMajor: Int? = null
) {
    init {
        require(capabilityId.isNotBlank()) { "capabilityId must not be blank" }
        require(capabilityId == V7Capability.normalizeId(capabilityId)) {
            "V7CapabilityRef.capabilityId must already be normalized lowercase, got '$capabilityId' (use V7CapabilityRef.parse or V7CapabilityRef.of)"
        }
        require(requiredMajor == null || requiredMajor >= 1) { "requiredMajor must be >= 1, got $requiredMajor" }
    }

    override fun toString(): String = if (requiredMajor != null) "$capabilityId@$requiredMajor" else capabilityId

    companion object {
        @JvmStatic
        fun of(capability: V7Capability, requiredMajor: Int? = null): V7CapabilityRef =
            V7CapabilityRef(capability.id, requiredMajor)

        @JvmStatic
        fun parse(raw: String): V7CapabilityRef {
            val trimmed = raw.trim()
            require(trimmed.isNotEmpty()) { "Capability reference must not be blank" }
            val at = trimmed.indexOf('@')
            if (at < 0) {
                return V7CapabilityRef(V7Capability.normalizeId(trimmed), null)
            }
            val cap = V7Capability.normalizeId(trimmed.substring(0, at))
            val verStr = trimmed.substring(at + 1).trim()
            val ver = verStr.toIntOrNull()
                ?: throw IllegalArgumentException("Invalid capability major version in '$raw' (expected positive integer)")
            require(cap.isNotEmpty() && ver >= 1) { "Invalid capability reference '$raw'" }
            return V7CapabilityRef(cap, ver)
        }
    }
}

/**
 * 显式 `on × op` 合法操作规则。
 */
data class V7OperationRule(
    val capabilityId: String,
    val op: String,
    val phase: V7LifecyclePhase,
    val requiresTarget: Boolean,
    val usesRuntimeMeta: Boolean,
    /** 已知需要静态量纲校验的参数键及其期望维度（例如 `range -> WORLD_LENGTH`、`duration -> DURATION`）。 */
    val paramDimensions: Map<String, QuantityDimension> = emptyMap(),
    /** 标记仅允许持有内部模块凭据的原生子模块调用（外部脚本或 DataPack 清单提交时直接拦截）。 */
    val internalModuleOnly: Boolean = false,
    val targetKind: V7TargetKind = V7TargetKind.TEXT,
    val requiredTextAlternatives: Set<String> = emptySet()
)

enum class V7TargetKind {
    TEXT,
    RESOURCE_LOCATION;

    fun accepts(value: String): Boolean {
        if (this == TEXT) return true
        val id = value.trim()
        val colon = id.indexOf(':')
        return if (colon < 0) PATH.matches(id)
        else (colon == 0 || NAMESPACE.matches(id.substring(0, colon))) && PATH.matches(id.substring(colon + 1))
    }

    private companion object {
        val NAMESPACE = Regex("^[a-z0-9_.-]+$")
        val PATH = Regex("^[a-z0-9_./-]+$")
    }
}

/**
 * 固化并支持模块扩展的 `on × op` 显式合法矩阵，静态校验阶段直接拦截矩阵外的非法组合。
 */
object V7OperationMatrix {
    private val rules = ConcurrentHashMap<String, V7OperationRule>()

    init {
        // fx3d.item（静态加载期）
        register(V7OperationRule(V7Capability.FX3D_ITEM.id, "bind", V7LifecyclePhase.STATIC_LOAD, requiresTarget = true, usesRuntimeMeta = false, targetKind = V7TargetKind.RESOURCE_LOCATION))
        register(V7OperationRule(V7Capability.FX3D_ITEM.id, "unbind", V7LifecyclePhase.STATIC_LOAD, requiresTarget = true, usesRuntimeMeta = false, targetKind = V7TargetKind.RESOURCE_LOCATION))

        // fx3d.world（运行期触发，支持双端空间广播与本地客户端直投）
        register(
            V7OperationRule(
                V7Capability.FX3D_WORLD.id, "emit", V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = false, usesRuntimeMeta = true,
                paramDimensions = mapOf("radius" to QuantityDimension.WORLD_LENGTH, "duration" to QuantityDimension.DURATION)
            )
        )
        register(
            V7OperationRule(
                V7Capability.FX3D_WORLD.id, "push", V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = false, usesRuntimeMeta = true,
                paramDimensions = mapOf("radius" to QuantityDimension.WORLD_LENGTH, "duration" to QuantityDimension.DURATION)
            )
        )
        register(
            V7OperationRule(
                V7Capability.FX3D_WORLD.id, "patch", V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = true, usesRuntimeMeta = true
            )
        )
        register(V7OperationRule(V7Capability.FX3D_WORLD.id, "stop", V7LifecyclePhase.RUNTIME_DISPATCH, requiresTarget = false, usesRuntimeMeta = true))

        // surface2d.hud（运行期触发；由 op 直接承担动作动词，不重复 action；text 显式声明 STRING 防误解析为颜色/时长）
        register(
            V7OperationRule(
                V7Capability.SURFACE2D_HUD.id, "open", V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = true, usesRuntimeMeta = true,
                paramDimensions = mapOf("duration" to QuantityDimension.DURATION, "angle" to QuantityDimension.ANGLE, "text" to QuantityDimension.STRING)
            )
        )
        register(
            V7OperationRule(
                V7Capability.SURFACE2D_HUD.id, "push", V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = false, usesRuntimeMeta = true,
                paramDimensions = mapOf("duration" to QuantityDimension.DURATION, "angle" to QuantityDimension.ANGLE, "text" to QuantityDimension.STRING)
            )
        )
        register(
            V7OperationRule(
                V7Capability.SURFACE2D_HUD.id, "patch", V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = true, usesRuntimeMeta = true,
                paramDimensions = mapOf("angle" to QuantityDimension.ANGLE, "text" to QuantityDimension.STRING)
            )
        )
        register(V7OperationRule(V7Capability.SURFACE2D_HUD.id, "close", V7LifecyclePhase.RUNTIME_DISPATCH, requiresTarget = true, usesRuntimeMeta = true))

        // surface2d.block（静态绑定）
        register(
            V7OperationRule(
                V7Capability.SURFACE2D_BLOCK.id, "bind", V7LifecyclePhase.STATIC_LOAD,
                requiresTarget = true, usesRuntimeMeta = false,
                targetKind = V7TargetKind.RESOURCE_LOCATION,
                paramDimensions = mapOf("radius" to QuantityDimension.WORLD_LENGTH, "interval" to QuantityDimension.DURATION)
            )
        )
        register(V7OperationRule(V7Capability.SURFACE2D_BLOCK.id, "unbind", V7LifecyclePhase.STATIC_LOAD, requiresTarget = true, usesRuntimeMeta = false, targetKind = V7TargetKind.RESOURCE_LOCATION))

        // audio.field（静态绑定或运行期触发）
        register(
            V7OperationRule(
                V7Capability.AUDIO_FIELD.id, "bind", V7LifecyclePhase.STATIC_LOAD,
                requiresTarget = true, usesRuntimeMeta = false,
                targetKind = V7TargetKind.RESOURCE_LOCATION,
                requiredTextAlternatives = setOf("sound", "soundId"),
                paramDimensions = mapOf(
                    "range" to QuantityDimension.WORLD_LENGTH,
                    "fadeIn" to QuantityDimension.DURATION,
                    "fadeOut" to QuantityDimension.DURATION
                )
            )
        )
        register(V7OperationRule(V7Capability.AUDIO_FIELD.id, "unbind", V7LifecyclePhase.STATIC_LOAD, requiresTarget = true, usesRuntimeMeta = false, targetKind = V7TargetKind.RESOURCE_LOCATION))
        register(
            V7OperationRule(
                V7Capability.AUDIO_FIELD.id, "play", V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = false, usesRuntimeMeta = true,
                paramDimensions = mapOf(
                    "range" to QuantityDimension.WORLD_LENGTH,
                    "fadeIn" to QuantityDimension.DURATION,
                    "fadeOut" to QuantityDimension.DURATION
                )
            )
        )
        register(V7OperationRule(V7Capability.AUDIO_FIELD.id, "stop", V7LifecyclePhase.RUNTIME_DISPATCH, requiresTarget = false, usesRuntimeMeta = true))

        // world.ops（纯服务端分帧空间改造与结构放置能力，运行期触发）
        register(
            V7OperationRule(
                V7Capability.WORLD_OPS.id, "purge_fluid", V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = false, usesRuntimeMeta = true,
                paramDimensions = mapOf(
                    "radius" to QuantityDimension.WORLD_LENGTH,
                    "padding" to QuantityDimension.WORLD_LENGTH,
                    "sweepInterval" to QuantityDimension.DURATION,
                    "unloadedTtl" to QuantityDimension.DURATION
                )
            )
        )
        register(
            V7OperationRule(
                V7Capability.WORLD_OPS.id, "sweep_fluid", V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = false, usesRuntimeMeta = true,
                paramDimensions = mapOf(
                    "radius" to QuantityDimension.WORLD_LENGTH,
                    "padding" to QuantityDimension.WORLD_LENGTH
                )
            )
        )
        register(
            V7OperationRule(
                V7Capability.WORLD_OPS.id, "replace_blocks", V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = false, usesRuntimeMeta = true,
                paramDimensions = mapOf(
                    "radius" to QuantityDimension.WORLD_LENGTH,
                    "innerRadius" to QuantityDimension.WORLD_LENGTH
                )
            )
        )
        register(
            V7OperationRule(
                V7Capability.WORLD_OPS.id, "surface_contour", V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = false, usesRuntimeMeta = true,
                paramDimensions = mapOf(
                    "radius" to QuantityDimension.WORLD_LENGTH,
                    "width" to QuantityDimension.WORLD_LENGTH,
                    "thickness" to QuantityDimension.WORLD_LENGTH
                )
            )
        )
        register(
            V7OperationRule(
                V7Capability.WORLD_OPS.id, "carve", V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = false, usesRuntimeMeta = true,
                paramDimensions = mapOf(
                    "radius" to QuantityDimension.WORLD_LENGTH,
                    "depth" to QuantityDimension.WORLD_LENGTH
                )
            )
        )
        register(
            V7OperationRule(
                V7Capability.WORLD_OPS.id, "place_structure", V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = false, usesRuntimeMeta = true,
                requiredTextAlternatives = setOf("structure", "template")
            )
        )
        register(V7OperationRule(V7Capability.WORLD_OPS.id, "cancel", V7LifecyclePhase.RUNTIME_DISPATCH, requiresTarget = false, usesRuntimeMeta = true))
        register(V7OperationRule(V7Capability.WORLD_OPS.id, "undo", V7LifecyclePhase.RUNTIME_DISPATCH, requiresTarget = false, usesRuntimeMeta = true))

        // bus.signal（自下而上反馈通道，复用 V7 语法但强制 INTERNAL_MODULE_ONLY 防外部脚本伪造熔断/环境信号）
        for (sigOp in listOf("pipeline", "trip", "pressure", "telemetry")) {
            register(
                V7OperationRule(
                    capabilityId = V7Capability.BUS_SIGNAL.id,
                    op = sigOp,
                    phase = V7LifecyclePhase.RUNTIME_DISPATCH,
                    requiresTarget = false,
                    usesRuntimeMeta = false,
                    internalModuleOnly = true
                )
            )
        }

        // bus.coord（横向无硬耦合协同槽，支持不可变快照写入与单向信令发布）
        register(
            V7OperationRule(
                capabilityId = V7Capability.BUS_COORD.id,
                op = "snapshot",
                phase = V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = true,
                usesRuntimeMeta = true
            )
        )
        register(
            V7OperationRule(
                capabilityId = V7Capability.BUS_COORD.id,
                op = "publish",
                phase = V7LifecyclePhase.RUNTIME_DISPATCH,
                requiresTarget = true,
                usesRuntimeMeta = true
            )
        )

        // object_model（Epiphyllum oxypetalum [昙] / Epiphy Object Model，冷路径静态受管单元注册与撤销）
        register(
            V7OperationRule(
                capabilityId = V7Capability.OBJECT_MODEL.id,
                op = "register",
                phase = V7LifecyclePhase.STATIC_LOAD,
                requiresTarget = true,
                usesRuntimeMeta = false
            )
        )
        register(
            V7OperationRule(
                capabilityId = V7Capability.OBJECT_MODEL.id,
                op = "revoke",
                phase = V7LifecyclePhase.STATIC_LOAD,
                requiresTarget = true,
                usesRuntimeMeta = false
            )
        )
    }

    private fun key(capabilityId: String, op: String): String =
        "${V7Capability.normalizeId(capabilityId)}::${V7Capability.normalizeId(op)}"

    fun register(rule: V7OperationRule) {
        val normCap = V7Capability.normalizeId(rule.capabilityId)
        val normOp = V7Capability.normalizeId(rule.op)
        rules[key(normCap, normOp)] = rule.copy(capabilityId = normCap, op = normOp)
    }

    fun resolve(capabilityId: String, op: String): V7OperationRule? = rules[key(capabilityId, op)]

    fun allowedOpsFor(capabilityId: String): Set<String> {
        val norm = V7Capability.normalizeId(capabilityId)
        return rules.values.filter { it.capabilityId == norm }
            .mapTo(LinkedHashSet()) { it.op }
    }

    fun snapshotAll(): List<V7OperationRule> =
        rules.values.sortedWith(compareBy({ it.capabilityId }, { it.op }))
}

data class V7CommonDefaults(
    val namespace: String,
    val group: String = "default",
    val units: V7UnitContext = V7UnitContext()
)

/**
 * 仅作用于运行期触发类操作（`RUNTIME_DISPATCH`）的信封治理字段，与静态 `bind` 清晰隔离。
 */
data class V7RuntimeDefaults(
    val tier: String = "normal",
    val lifeMode: String = "timed",
    val priority: Int? = null,
    val renderPriority: Int? = null,
    val includeOnce: Boolean = false,
    val restart: Boolean = false,
    val cost: Int = 1
)

data class V7Defaults(
    val common: V7CommonDefaults,
    val runtime: V7RuntimeDefaults = V7RuntimeDefaults(),
    val vars: Map<String, V7TypedValue> = emptyMap()
)

data class V7DefineBlock(
    val onConflict: V7ConflictPolicy = V7ConflictPolicy.REJECT,
    val shaders: Map<String, Map<String, Any?>> = emptyMap(),
    val materials: Map<String, Map<String, Any?>> = emptyMap(),
    val presets: Map<String, Map<String, Any?>> = emptyMap()
) {
    val totalCount: Int get() = shaders.size + materials.size + presets.size
}

/**
 * 严格同构的 V7 执行指令：`on / op / target? / meta? / params`。
 */
data class V7RunStep(
    val on: V7CapabilityRef,
    val op: String,
    val target: String? = null,
    val meta: Map<String, Any?> = emptyMap(),
    val params: Map<String, Any?> = emptyMap()
) {
    init {
        require(op.isNotBlank()) { "Run step op must not be blank" }
    }
}

/**
 * V7 清单纯数据 IR（不携带任何可执行闭包或脚本对象，所有来源均按不可信边界校验）。
 */
data class V7ProgramManifest(
    val format: Int = V7Format.CURRENT_FORMAT,
    val owner: String,
    val programId: String = owner,
    val locals: Map<String, Any?> = emptyMap(),
    val define: V7DefineBlock = V7DefineBlock(),
    val defaults: V7Defaults = V7Defaults(common = V7CommonDefaults(namespace = owner)),
    val run: List<V7RunStep> = emptyList()
) {
    /**
     * 自动从 `run[].on` 与 `define.presets[].capability` 推导能力依赖集合，消除手抄 `requires` 带来的漂移。
     */
    fun inferRequiredCapabilities(): Set<V7CapabilityRef> {
        val out = LinkedHashSet<V7CapabilityRef>()
        for (step in run) {
            out.add(step.on)
        }
        for (preset in define.presets.values) {
            val rawCap = preset["capability"]?.toString()?.trim()
            if (!rawCap.isNullOrEmpty()) {
                out.add(V7CapabilityRef.parse(rawCap))
            }
        }
        return out
    }
}
