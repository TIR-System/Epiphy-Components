// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.v7

import kotlin.math.PI

/**
 * 跨模块纯数据输入边界校验与显式 V7 量纲解算工具（消除各模块门面重复编写深度树检查与单位猜测）。
 *
 * 已知边界：
 * - `assertPureDataTree` 递归上限为 `MAX_TREE_DEPTH = 12`，超出深度的嵌套结构将直接抛出 `IllegalArgumentException` 阻断环形引用或病态嵌套；
 * - 未携带单位后缀的裸数值严格按照调用方传入的 [V7UnitContext] 解释，绝不依据数值大小阈值执行猜测式分支转换。
 */
object PureDataGuard {
    const val MAX_TREE_DEPTH: Int = 12

    @JvmStatic
    fun assertPureDataTree(node: Any?, fieldPath: String = "root", depth: Int = 0) {
        if (depth > MAX_TREE_DEPTH) {
            throw IllegalArgumentException("Pure-data nesting depth exceeded ($MAX_TREE_DEPTH) at '$fieldPath'")
        }
        when (node) {
            null, is String, is Boolean, is V7TypedValue, is Enum<*> -> return
            is Number -> {
                require(node.toDouble().isFinite()) { "Non-finite numeric value ($node) rejected at '$fieldPath'" }
            }
            is Map<*, *> -> {
                for ((k, v) in node) {
                    val keyStr = k?.toString() ?: "null"
                    assertPureDataTree(v, "$fieldPath.$keyStr", depth + 1)
                }
            }
            is Iterable<*> -> {
                var idx = 0
                for (item in node) {
                    assertPureDataTree(item, "$fieldPath[$idx]", depth + 1)
                    idx++
                }
            }
            is Array<*> -> {
                for (i in node.indices) {
                    assertPureDataTree(node[i], "$fieldPath[$i]", depth + 1)
                }
            }
            is DoubleArray, is FloatArray, is IntArray, is LongArray, is BooleanArray -> return
            else -> {
                throw IllegalArgumentException(
                    "Pure-data boundary violation at '$fieldPath': live object or callback '${node.javaClass.name}' is forbidden"
                )
            }
        }
    }

    /**
     * 读取物品局部归一化长度（`[0..1]` 画布单位）：
     * - 若输入为 [V7TypedValue.ItemLength] 或带量纲字面量（如 `"22 px@64"`、`"0.35 unit"`），直接读取其精确 `normalizedUnits`；
     * - 若输入为裸数值，严格按当前 [V7UnitContext.itemLengthUnit] 的 `pixelsPerUnit` 换算（绝不用 `> 1.5` 等魔数猜测）。
     */
    @JvmStatic
    fun readItemLengthNormalized(
        raw: Any?,
        units: V7UnitContext,
        defaultNormalized: Float,
        fieldHint: String = "itemLength"
    ): Float {
        if (raw == null) return defaultNormalized
        when (raw) {
            is V7TypedValue.ItemLength -> return raw.normalizedUnits.toFloat()
            is V7TypedValue.Scalar -> return (raw.value / units.itemLengthUnit.pixelsPerUnit).toFloat()
            is Number -> {
                val d = raw.toDouble()
                return if (d.isFinite()) (d / units.itemLengthUnit.pixelsPerUnit).toFloat() else defaultNormalized
            }
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return defaultNormalized
                val bare = trimmed.toDoubleOrNull()
                if (bare != null && bare.isFinite()) {
                    return (bare / units.itemLengthUnit.pixelsPerUnit).toFloat()
                }
                val parsed = V7Values.parseUntrustedVar(trimmed, fieldHint)
                if (parsed is V7TypedValue.ItemLength) {
                    return parsed.normalizedUnits.toFloat()
                }
            }
            is Map<*, *> -> {
                val parsed = V7Values.parseUntrustedVar(raw, fieldHint)
                if (parsed is V7TypedValue.ItemLength) {
                    return parsed.normalizedUnits.toFloat()
                }
            }
        }
        return defaultNormalized
    }

    @JvmStatic
    fun readWorldBlocks(raw: Any?, defaultBlocks: Float, fieldHint: String = "worldLength"): Float {
        if (raw == null) return defaultBlocks
        when (raw) {
            is V7TypedValue.WorldLength -> return raw.blocks.toFloat()
            is V7TypedValue.Scalar -> return raw.value.toFloat()
            is Number -> {
                val d = raw.toDouble()
                return if (d.isFinite()) d.toFloat() else defaultBlocks
            }
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return defaultBlocks
                trimmed.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return it.toFloat() }
                val parsed = V7Values.parseUntrustedVar(trimmed, fieldHint)
                if (parsed is V7TypedValue.WorldLength) return parsed.blocks.toFloat()
            }
            is Map<*, *> -> {
                val parsed = V7Values.parseUntrustedVar(raw, fieldHint)
                if (parsed is V7TypedValue.WorldLength) return parsed.blocks.toFloat()
            }
        }
        return defaultBlocks
    }

    @JvmStatic
    fun readAngleDegrees(raw: Any?, units: V7UnitContext, defaultDegrees: Float, fieldHint: String = "angle"): Float {
        if (raw == null) return defaultDegrees
        when (raw) {
            is V7TypedValue.Angle -> return raw.toDegrees().toFloat()
            is V7TypedValue.Scalar -> {
                return if (units.angleUnit == V7UnitContext.AngleUnit.RAD) {
                    (raw.value * (180.0 / PI)).toFloat()
                } else {
                    raw.value.toFloat()
                }
            }
            is Number -> {
                val d = raw.toDouble()
                if (!d.isFinite()) return defaultDegrees
                return if (units.angleUnit == V7UnitContext.AngleUnit.RAD) {
                    (d * (180.0 / PI)).toFloat()
                } else {
                    d.toFloat()
                }
            }
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return defaultDegrees
                trimmed.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { d ->
                    return if (units.angleUnit == V7UnitContext.AngleUnit.RAD) (d * (180.0 / PI)).toFloat() else d.toFloat()
                }
                val parsed = V7Values.parseUntrustedVar(trimmed, fieldHint)
                if (parsed is V7TypedValue.Angle) return parsed.toDegrees().toFloat()
            }
            is Map<*, *> -> {
                val parsed = V7Values.parseUntrustedVar(raw, fieldHint)
                if (parsed is V7TypedValue.Angle) return parsed.toDegrees().toFloat()
            }
        }
        return defaultDegrees
    }

    @JvmStatic
    fun readAngularRateDegPerSec(
        raw: Any?,
        units: V7UnitContext,
        defaultDegPerSec: Float,
        fieldHint: String = "angularRate"
    ): Float {
        if (raw == null) return defaultDegPerSec
        when (raw) {
            is V7TypedValue.AngularRate -> return raw.toDegPerSec().toFloat()
            is V7TypedValue.Scalar -> {
                return if (units.angleUnit == V7UnitContext.AngleUnit.RAD) {
                    (raw.value * (180.0 / PI)).toFloat()
                } else {
                    raw.value.toFloat()
                }
            }
            is Number -> {
                val d = raw.toDouble()
                if (!d.isFinite()) return defaultDegPerSec
                return if (units.angleUnit == V7UnitContext.AngleUnit.RAD) {
                    (d * (180.0 / PI)).toFloat()
                } else {
                    d.toFloat()
                }
            }
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return defaultDegPerSec
                trimmed.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { d ->
                    return if (units.angleUnit == V7UnitContext.AngleUnit.RAD) (d * (180.0 / PI)).toFloat() else d.toFloat()
                }
                val parsed = V7Values.parseUntrustedVar(trimmed, fieldHint)
                if (parsed is V7TypedValue.AngularRate) return parsed.toDegPerSec().toFloat()
            }
            is Map<*, *> -> {
                val parsed = V7Values.parseUntrustedVar(raw, fieldHint)
                if (parsed is V7TypedValue.AngularRate) return parsed.toDegPerSec().toFloat()
            }
        }
        return defaultDegPerSec
    }

    @JvmStatic
    fun readDurationMillis(
        raw: Any?,
        units: V7UnitContext,
        defaultMillis: Double,
        fieldHint: String = "duration"
    ): Double {
        if (raw == null) return defaultMillis
        when (raw) {
            is V7TypedValue.Duration -> return raw.millis
            is V7TypedValue.Scalar -> return bareToMillis(raw.value, units.durationUnit)
            is Number -> {
                val d = raw.toDouble()
                return if (d.isFinite() && d >= 0.0) bareToMillis(d, units.durationUnit) else defaultMillis
            }
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return defaultMillis
                trimmed.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let {
                    return bareToMillis(it, units.durationUnit)
                }
                val parsed = V7Values.parseUntrustedVar(trimmed, fieldHint)
                if (parsed is V7TypedValue.Duration) return parsed.millis
            }
            is Map<*, *> -> {
                val parsed = V7Values.parseUntrustedVar(raw, fieldHint)
                if (parsed is V7TypedValue.Duration) return parsed.millis
            }
        }
        return defaultMillis
    }

    @JvmStatic
    fun readColorArgb(raw: Any?, defaultArgb: Int): Int {
        when (raw) {
            null -> return defaultArgb
            is V7TypedValue.Color -> return raw.argb
            is Number -> return raw.toLong().toInt()
            is String -> {
                val clean = raw.trim()
                if (clean.isEmpty()) return defaultArgb
                return try {
                    V7Values.color(clean).argb
                } catch (_: IllegalArgumentException) {
                    defaultArgb
                }
            }
            else -> return defaultArgb
        }
    }

    @JvmStatic
    fun readColorRgb(raw: Any?, defaultRgb: Int): Int =
        readColorArgb(raw, (0xFF shl 24) or (defaultRgb and 0xFFFFFF)) and 0xFFFFFF

    private fun bareToMillis(v: Double, unit: V7UnitContext.DurationUnit): Double = when (unit) {
        V7UnitContext.DurationUnit.MS -> v
        V7UnitContext.DurationUnit.TICK -> v * 50.0
        V7UnitContext.DurationUnit.SECOND -> v * 1000.0
    }
}
