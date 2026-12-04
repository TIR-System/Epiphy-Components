// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.v7

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * V7 强类型参数规范化反向导出器（支持默认值差分提取、物理量纲还原、标准 V7 JSON 与扁平指令导出）。
 *
 * 工作机制与已知边界：
 * 1. 对照给定的默认值表执行差分提取（Delta Extraction），自动省略在容差 `1e-5` 内未发生偏离的冗余字段；
 * 2. 按指定的 [V7UnitContext] 将归一化弧度、毫秒、像素比或 ARGB 整数还原为带显式单位后缀的字面量（如 `"15 deg"`、`"4000 ms"`、`"80 tick"`、`"#4CE0E6"`）；
 * 3. 已知边界：反向导出仅作用于纯数据 [V7TypedValue] 映射表，不还原外部脚本运行期计算的动态闭包逻辑。
 */
object V7CanonicalExporter {

    private const val EPSILON = 1e-5

    fun extractDelta(
        current: Map<String, V7TypedValue>,
        defaults: Map<String, V7TypedValue> = emptyMap(),
        includeDefaults: Boolean = false
    ): Map<String, V7TypedValue> {
        if (includeDefaults || defaults.isEmpty()) {
            return LinkedHashMap(current)
        }
        val out = LinkedHashMap<String, V7TypedValue>()
        for ((k, v) in current) {
            val def = defaults[k]
            if (def == null || !areEquivalent(v, def)) {
                out[k] = v
            }
        }
        return out
    }

    fun areEquivalent(a: V7TypedValue, b: V7TypedValue): Boolean {
        if (a.dimension != b.dimension) return false
        return when (a) {
            is V7TypedValue.ItemLength -> b is V7TypedValue.ItemLength && abs(a.normalizedUnits - b.normalizedUnits) <= EPSILON
            is V7TypedValue.WorldLength -> b is V7TypedValue.WorldLength && abs(a.blocks - b.blocks) <= EPSILON
            is V7TypedValue.Angle -> b is V7TypedValue.Angle && abs(a.radians - b.radians) <= EPSILON
            is V7TypedValue.Duration -> b is V7TypedValue.Duration && abs(a.millis - b.millis) <= EPSILON
            is V7TypedValue.AngularRate -> b is V7TypedValue.AngularRate && abs(a.radPerSec - b.radPerSec) <= EPSILON
            is V7TypedValue.Scalar -> b is V7TypedValue.Scalar && abs(a.value - b.value) <= EPSILON
            is V7TypedValue.Color -> b is V7TypedValue.Color && a.argb == b.argb
            is V7TypedValue.Text -> b is V7TypedValue.Text && a.value == b.value
            is V7TypedValue.Flag -> b is V7TypedValue.Flag && a.value == b.value
        }
    }

    /**
     * 将单个 [V7TypedValue] 格式化为不带 JSON 外层引号的规范词条文本。
     */
    fun formatCanonicalLiteral(value: V7TypedValue, unitCtx: V7UnitContext = V7UnitContext()): String = when (value) {
        is V7TypedValue.ItemLength -> {
            val u = unitCtx.itemLengthUnit
            val num = value.normalizedUnits * u.pixelsPerUnit
            "${formatCleanNumber(num)} ${u.wireName}"
        }
        is V7TypedValue.WorldLength -> "${formatCleanNumber(value.blocks)} ${unitCtx.worldLengthUnit.wireName}"
        is V7TypedValue.Angle -> when (unitCtx.angleUnit) {
            V7UnitContext.AngleUnit.DEG -> "${formatCleanNumber(value.radians * (180.0 / PI))} deg"
            V7UnitContext.AngleUnit.RAD -> "${formatCleanNumber(value.radians)} rad"
        }
        is V7TypedValue.Duration -> when (unitCtx.durationUnit) {
            V7UnitContext.DurationUnit.MS -> "${formatCleanNumber(value.millis)} ms"
            V7UnitContext.DurationUnit.TICK -> "${formatCleanNumber(value.millis / 50.0)} tick"
            V7UnitContext.DurationUnit.SECOND -> "${formatCleanNumber(value.millis / 1000.0)} s"
        }
        is V7TypedValue.AngularRate -> when (unitCtx.angleUnit) {
            V7UnitContext.AngleUnit.DEG -> "${formatCleanNumber(value.radPerSec * (180.0 / PI))} deg/s"
            V7UnitContext.AngleUnit.RAD -> "${formatCleanNumber(value.radPerSec)} rad/s"
        }
        is V7TypedValue.Scalar -> formatCleanNumber(value.value)
        is V7TypedValue.Color -> value.toHexString()
        is V7TypedValue.Text -> value.value
        is V7TypedValue.Flag -> value.value.toString()
    }

    /**
     * 导出标准 V7 单步 JSON 片段（可直接嵌入 `V7ProgramManifest` 或脚本配置）。
     */
    fun exportStepJson(
        capability: String,
        op: String,
        params: Map<String, V7TypedValue>,
        defaults: Map<String, V7TypedValue> = emptyMap(),
        unitCtx: V7UnitContext = V7UnitContext(),
        includeDefaults: Boolean = false
    ): String = exportStepJson(capability, op, null, params, defaults, unitCtx, includeDefaults)

    fun exportStepJson(
        capability: String,
        op: String,
        target: String?,
        params: Map<String, V7TypedValue>,
        defaults: Map<String, V7TypedValue> = emptyMap(),
        unitCtx: V7UnitContext = V7UnitContext(),
        includeDefaults: Boolean = false
    ): String {
        val delta = extractDelta(params, defaults, includeDefaults)
        val sb = StringBuilder(256)
        sb.append("{\n")
        sb.append("  \"on\": ").append(escapeJsonString(capability)).append(",\n")
        sb.append("  \"op\": ").append(escapeJsonString(op)).append(",\n")
        if (target != null) {
            require(target.isNotBlank()) { "V7 step target must not be blank" }
            sb.append("  \"target\": ").append(escapeJsonString(target)).append(",\n")
        }
        sb.append("  \"params\": {")
        if (delta.isNotEmpty()) {
            sb.append('\n')
            val entries = delta.entries.toList()
            for (i in entries.indices) {
                val (k, v) = entries[i]
                sb.append("    ").append(escapeJsonString(k)).append(": ")
                when (v) {
                    is V7TypedValue.Scalar -> sb.append(formatCleanNumber(v.value))
                    is V7TypedValue.Flag -> sb.append(v.value)
                    else -> sb.append(escapeJsonString(formatCanonicalLiteral(v, unitCtx)))
                }
                if (i < entries.lastIndex) sb.append(',')
                sb.append('\n')
            }
            sb.append("  }")
        } else {
            sb.append('}')
        }
        sb.append("\n}")
        return sb.toString()
    }

    /**
     * 导出可直接粘贴执行的无包裹 V7 扁平命令行字符串（兼容 [V7FlatSpecParser]）。
     */
    fun exportFlatCommand(
        commandPrefix: String,
        freeText: String = "",
        params: Map<String, V7TypedValue>,
        defaults: Map<String, V7TypedValue> = emptyMap(),
        unitCtx: V7UnitContext = V7UnitContext()
    ): String {
        val delta = extractDelta(params, defaults, includeDefaults = false)
        val parts = ArrayList<String>(delta.size + 2)
        val cleanPrefix = commandPrefix.trim()
        if (cleanPrefix.isNotEmpty()) {
            parts.add(cleanPrefix)
        }
        val cleanFree = freeText.trim()
        if (cleanFree.isNotEmpty()) {
            parts.add(cleanFree)
        }
        for ((k, v) in delta) {
            val tokenVal = when (v) {
                is V7TypedValue.Duration -> when (unitCtx.durationUnit) {
                    V7UnitContext.DurationUnit.MS -> "${formatCleanNumber(v.millis)}ms"
                    V7UnitContext.DurationUnit.TICK -> "${formatCleanNumber(v.millis / 50.0)}t"
                    V7UnitContext.DurationUnit.SECOND -> "${formatCleanNumber(v.millis / 1000.0)}s"
                }
                is V7TypedValue.Angle -> formatCleanNumber(v.toDegrees())
                is V7TypedValue.Scalar -> formatCleanNumber(v.value)
                is V7TypedValue.Color -> v.toHexString()
                is V7TypedValue.Flag -> v.value.toString()
                is V7TypedValue.Text -> quoteIfNeeded(v.value)
                else -> quoteIfNeeded(formatCanonicalLiteral(v, unitCtx))
            }
            parts.add("$k=$tokenVal")
        }
        return parts.joinToString(" ")
    }

    fun formatCleanNumber(v: Double): String {
        if (!v.isFinite()) return "0"
        val roundedInt = v.roundToLong()
        if (abs(v - roundedInt.toDouble()) <= 1e-6) {
            return roundedInt.toString()
        }
        val formatted = String.format(Locale.ROOT, "%.4f", v)
        return formatted.trimEnd('0').trimEnd('.')
    }

    private fun quoteIfNeeded(raw: String): String {
        if (raw.isEmpty()) return "\"\""
        val needsQuote = raw.any { it.isWhitespace() || it == '"' || it == '\'' || it == '=' }
        if (!needsQuote) return raw
        val escaped = raw.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$escaped\""
    }

    private fun escapeJsonString(raw: String): String {
        val sb = StringBuilder(raw.length + 4)
        sb.append('"')
        for (c in raw) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) {
                    sb.append(String.format(Locale.ROOT, "\\u%04x", c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
