// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.spec

/**
 * Epiphy 跨端协议核心常量、配额预算与官方双别名归一化契约（V7 原生版）。
 *
 * 设计说明与已知边界：
 * - 声明式协议唯一真值源为 `dev.epiphy.api.v7.*`；每个兼容入口字段仅保留「1 个主标准名 + 至多 2 个显式官方别名（合计不超过 3 个名称）」，不含任何废弃别名表或旧协议版本转换器；
 * - 所有官方别名均在纯数据入口单点归一化为主标准名，内部强类型编译与渲染管线仅消费主标准名与强类型枚举；
 * - 已知边界：`normalizeNodeMap` 递归深度上限设为 6 层，超出深度的嵌套节点将原样返回以防异常输入导致调用栈溢出。
 */
object EpiphyProtocolSpec {
    const val V7_PROTOCOL_VERSION: Int = 7
    const val MAIN_NETWORK_CHANNEL: String = "epiphy:main"
    const val MAIN_NETWORK_PROTOCOL_VERSION: String = "1"

    // 跨端逻辑信道与扩展桥接通道标识
    const val SURFACE_2D_CHANNEL: String = "epiphy:screen_danmaku"
    const val SPATIAL_FX_CHANNEL: String = "epiphy:spatial_fx"
    const val AUDIO_CHANNEL: String = "epiphy:audio"
    const val RENDER_DEBUG_CHANNEL: String = "epiphy:render_debug"
    const val AUDIO_PROTO_VERSION: Int = 5

    // 绘制开销配额上限（对齐工程宪章与子系统配额预算）
    const val PLAYER_SINGLE_OVERLAY_MAX_COST: Int = 24
    const val PLAYER_SCREEN_TOTAL_MAX_COST: Int = 120
    const val SYSTEM_SINGLE_OVERLAY_MAX_COST: Int = 96
    const val SYSTEM_SCREEN_TOTAL_MAX_COST: Int = 600

    const val FX3D_PLAYER_SINGLE_MAX_COST: Int = 16
    const val FX3D_SYSTEM_SINGLE_MAX_COST: Int = 64
    const val FX3D_PLAYER_MAX_PER_NAMESPACE: Int = 8
    const val FX3D_SYSTEM_MAX_TOTAL: Int = 64

    data class NormalizedRect(
        @JvmField val x: Float,
        @JvmField val y: Float,
        @JvmField val w: Float,
        @JvmField val h: Float
    )

    val PRIORITY_MAP: Map<String, Int> = mapOf(
        "low" to 1,
        "normal" to 2,
        "high" to 3,
        "critical" to 4,
        "active" to 5
    )

    val HUD_FORBIDDEN_PRESETS: Map<String, NormalizedRect> = mapOf(
        "minimap" to NormalizedRect(0.74f, 0.00f, 0.26f, 0.28f),
        "hotbar" to NormalizedRect(0.22f, 0.80f, 0.56f, 0.20f),
        "crosshair" to NormalizedRect(0.40f, 0.38f, 0.20f, 0.22f),
        "bossbar" to NormalizedRect(0.25f, 0.00f, 0.50f, 0.09f)
    )

    /**
     * 顶层信封显式官方别名映射（alias -> canonical，每个主标准名至多绑定 2 个官方别名）。
     */
    val OFFICIAL_ENVELOPE_ALIASES: Map<String, String> = mapOf(
        "act" to "action",
        "carrier" to "surface",
        "layers" to "nodes",
        "texMap" to "replaceTextures",
        "bg" to "bgNodes",
        "fg" to "fgNodes",
        "at" to "worldPos",
        "facing" to "billboard",
        "xray" to "seeThrough",
        "shake" to "shakeMode",
        "zIndex" to "renderPriority",
        "text" to "title",
        "subtitle" to "sub",
        "id" to "slotId",
        "size" to "scale",
        "tilt" to "angle",
        "duration" to "stay",
        "hold" to "activeHold",
        "fade" to "fadeStyle",
        "fadeTicks" to "fadeOut",
        "outline" to "outlineMode",
        "ns" to "namespace"
    )

    /**
     * 2D 图元节点显式官方别名映射（alias -> canonical，每个主标准名至多绑定 2 个官方别名）。
     */
    val OFFICIAL_NODE_ALIASES: Map<String, String> = mapOf(
        "kind" to "type",
        "tint" to "color",
        "tex" to "texture",
        "items" to "children"
    )

    val VALID_ACTIONS: Set<String> = setOf("push", "patch", "deactivate", "clear")
    val VALID_SURFACES: Set<String> = setOf("screen", "gui", "slot", "world_plane")
    val VALID_TIERS: Set<String> = setOf("system", "player")
    val VALID_LIFE_MODES: Set<String> = setOf("once", "active", "screen_session")
    val VALID_NODE_TYPES: Set<String> = setOf("rect", "sprite", "nine_slice", "item", "text", "group")
    val VALID_FILL_MODES: Set<String> = setOf("solid", "outline", "gradient", "parallax", "shader", "mask")
    val VALID_CLIP_MODES: Set<String> = setOf("local", "scissor")
    val VALID_TRACK_MODES: Set<String> = setOf("lerp", "trail", "impulse")

    @JvmStatic
    fun resolvePriorityLevel(raw: Any?, defaultLevel: Int = 2): Int {
        when (raw) {
            null -> return defaultLevel
            is Number -> {
                val d = raw.toDouble()
                return if (d.isFinite()) d.toInt().coerceIn(0, 10) else defaultLevel
            }
            is String -> {
                val key = raw.trim().lowercase()
                if (key.isEmpty()) return defaultLevel
                PRIORITY_MAP[key]?.let { return it }
                return key.toIntOrNull()?.coerceIn(0, 10) ?: defaultLevel
            }
            else -> return defaultLevel
        }
    }

    /**
     * 入口单点归一化：将顶层信封中的官方别名映射为主标准名（主标准名已存在时优先保留主标准名，并剔除别名键实现内部零别名）。
     */
    @JvmStatic
    fun normalizeEnvelopeMap(raw: Map<String, Any?>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(raw.size)
        for ((k, v) in raw) {
            if (!OFFICIAL_ENVELOPE_ALIASES.containsKey(k)) {
                out[k] = v
            }
        }
        for ((alias, canonical) in OFFICIAL_ENVELOPE_ALIASES) {
            if (raw.containsKey(alias) && !out.containsKey(canonical)) {
                val aliasVal = raw[alias]
                if (aliasVal != null) {
                    out[canonical] = aliasVal
                }
            }
        }
        return out
    }

    /**
     * 入口单点归一化：将图元节点中的官方别名递归映射为主标准名（内部零别名）。
     */
    @JvmStatic
    fun normalizeNodeMap(raw: Map<String, Any?>, depth: Int = 0): Map<String, Any?> {
        if (depth > 6) return raw
        val out = LinkedHashMap<String, Any?>(raw.size)
        for ((k, v) in raw) {
            if (!OFFICIAL_NODE_ALIASES.containsKey(k)) {
                out[k] = v
            }
        }
        for ((alias, canonical) in OFFICIAL_NODE_ALIASES) {
            if (raw.containsKey(alias) && !out.containsKey(canonical)) {
                val aliasVal = raw[alias]
                if (aliasVal != null) {
                    out[canonical] = aliasVal
                }
            }
        }
        val rawChildren = out["children"]
        if (rawChildren is List<*>) {
            out["children"] = rawChildren.map { child ->
                if (child is Map<*, *>) {
                    @Suppress("UNCHECKED_CAST")
                    normalizeNodeMap(child as Map<String, Any?>, depth + 1)
                } else {
                    child
                }
            }
        }
        return out
    }
}
