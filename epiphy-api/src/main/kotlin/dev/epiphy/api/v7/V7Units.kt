// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.v7

import kotlin.math.PI

/**
 * V7 声明式协议的物理量纲与值类型枚举。
 *
 * 用于在解析期对 `$vars.*` 变量引用与目标字段执行静态维度校验：
 * 同维度内允许无损换算（例如 `20 tick -> 1000 ms`、`180 deg -> PI rad`），跨维度引用直接拒绝。
 *
 * 已知边界：
 * - `DURATION` 到 `tick` 的静态换算固定按标准 `20 TPS (1 tick = 50 ms)` 计算，不跟随运行期服务端卡顿造成的动态 TPS 波动。
 */
enum class QuantityDimension {
    ITEM_LENGTH,
    WORLD_LENGTH,
    ANGLE,
    DURATION,
    ANGULAR_RATE,
    SCALAR,
    COLOR,
    STRING,
    BOOLEAN
}

/**
 * V7 单位上下文（在 `defaults.common.units` 中显式锁定，速率基准固定为每秒 `/s`）。
 */
data class V7UnitContext(
    val itemLengthUnit: ItemLengthUnit = ItemLengthUnit.PX_64,
    val worldLengthUnit: WorldLengthUnit = WorldLengthUnit.BLOCK,
    val angleUnit: AngleUnit = AngleUnit.DEG,
    val durationUnit: DurationUnit = DurationUnit.MS,
    val rateBase: String = "s"
) {
    init {
        require(rateBase == "s") { "V7 rateBase is fixed to 's' (per second), got '$rateBase'" }
    }

    enum class ItemLengthUnit(val wireName: String, val pixelsPerUnit: Double) {
        PX_16("px@16", 16.0),
        PX_32("px@32", 32.0),
        PX_64("px@64", 64.0),
        UNIT("unit", 1.0);

        companion object {
            fun parse(raw: String): ItemLengthUnit = when (raw.trim().lowercase()) {
                "px@16" -> PX_16
                "px@32" -> PX_32
                "px@64" -> PX_64
                "unit" -> UNIT
                else -> throw IllegalArgumentException("Unknown item length unit: '$raw' (expected px@16 | px@32 | px@64 | unit)")
            }
        }
    }

    enum class WorldLengthUnit(val wireName: String) {
        BLOCK("block");

        companion object {
            fun parse(raw: String): WorldLengthUnit = when (raw.trim().lowercase()) {
                "block", "blocks", "m" -> BLOCK
                else -> throw IllegalArgumentException("Unknown world length unit: '$raw' (expected block)")
            }
        }
    }

    enum class AngleUnit(val wireName: String) {
        DEG("deg"),
        RAD("rad");

        companion object {
            fun parse(raw: String): AngleUnit = when (raw.trim().lowercase()) {
                "deg" -> DEG
                "rad" -> RAD
                else -> throw IllegalArgumentException("Unknown angle unit: '$raw' (expected deg | rad)")
            }
        }
    }

    enum class DurationUnit(val wireName: String) {
        MS("ms"),
        TICK("tick"),
        SECOND("s");

        companion object {
            fun parse(raw: String): DurationUnit = when (raw.trim().lowercase()) {
                "ms" -> MS
                "tick", "ticks" -> TICK
                "s", "sec" -> SECOND
                else -> throw IllegalArgumentException("Unknown duration unit: '$raw' (expected ms | tick | s)")
            }
        }
    }
}

/**
 * 携带量纲维度与规范化数值的 V7 强类型值。
 *
 * 规范化基准约定：
 * - `ITEM_LENGTH`：以物品归一化 `[0..1]` 空间为基准（`px@64` 除以 64.0）；
 * - `WORLD_LENGTH`：以方块米 `block` 为基准；
 * - `ANGLE`：以弧度 `rad` 为基准；
 * - `DURATION`：以毫秒 `ms` 为基准（`1 tick = 50 ms`）；
 * - `ANGULAR_RATE`：以每秒弧度 `rad/s` 为基准；
 * - `COLOR`：以 32 位 ARGB 整数（缺省 Alpha 为 `0xFF`）为基准。
 */
sealed interface V7TypedValue {
    val dimension: QuantityDimension

    data class ItemLength(val normalizedUnits: Double, val originalUnit: V7UnitContext.ItemLengthUnit) : V7TypedValue {
        override val dimension: QuantityDimension = QuantityDimension.ITEM_LENGTH
        init { require(normalizedUnits.isFinite()) { "ItemLength must be finite" } }
        fun toPixels(canvasPixels: Double): Double = normalizedUnits * canvasPixels
    }

    data class WorldLength(val blocks: Double) : V7TypedValue {
        override val dimension: QuantityDimension = QuantityDimension.WORLD_LENGTH
        init { require(blocks.isFinite()) { "WorldLength must be finite" } }
    }

    data class Angle(val radians: Double) : V7TypedValue {
        override val dimension: QuantityDimension = QuantityDimension.ANGLE
        init { require(radians.isFinite()) { "Angle must be finite" } }
        fun toDegrees(): Double = radians * (180.0 / PI)
    }

    data class Duration(val millis: Double) : V7TypedValue {
        override val dimension: QuantityDimension = QuantityDimension.DURATION
        init { require(millis.isFinite() && millis >= 0.0) { "Duration must be finite and >= 0, got $millis" } }
        fun toTicks(): Double = millis / 50.0
        fun toSeconds(): Double = millis / 1000.0
    }

    data class AngularRate(val radPerSec: Double) : V7TypedValue {
        override val dimension: QuantityDimension = QuantityDimension.ANGULAR_RATE
        init { require(radPerSec.isFinite()) { "AngularRate must be finite" } }
        fun toDegPerSec(): Double = radPerSec * (180.0 / PI)
    }

    data class Scalar(val value: Double) : V7TypedValue {
        override val dimension: QuantityDimension = QuantityDimension.SCALAR
        init { require(value.isFinite()) { "Scalar value must be finite" } }
    }

    data class Color(val argb: Int) : V7TypedValue {
        override val dimension: QuantityDimension = QuantityDimension.COLOR
        val rgb: Int get() = argb and 0xFFFFFF
        val alphaByte: Int get() = (argb ushr 24) and 0xFF
        fun toHexString(): String =
            if (alphaByte == 0xFF) String.format("#%06X", rgb) else String.format("#%08X", argb)
    }

    data class Text(val value: String) : V7TypedValue {
        override val dimension: QuantityDimension = QuantityDimension.STRING
    }

    data class Flag(val value: Boolean) : V7TypedValue {
        override val dimension: QuantityDimension = QuantityDimension.BOOLEAN
    }
}

/**
 * 面向 API 与纯数据解析器共享的强类型值工厂与字面量解析器。
 */
object V7Values {
    private val QUANTITY_LITERAL_REGEX = Regex("""^\s*([+-]?(?:\d+(?:\.\d+)?|\.\d+))\s+([A-Za-z0-9@/]+)\s*$""")
    private val HEX_COLOR_REGEX = Regex("""^\s*(?:#|0[xX])([0-9A-Fa-f]{3}|[0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})\s*$""")

    val NAMED_RGB_COLORS: Map<String, Int> = mapOf(
        "red" to 0xFF4444,
        "dark_red" to 0xAA0000,
        "gold" to 0xFFAA00,
        "yellow" to 0xFFFF55,
        "green" to 0x55FF55,
        "dark_green" to 0x00AA00,
        "aqua" to 0x55FFFF,
        "cyan" to 0x4DD0E1,
        "dark_aqua" to 0x00AAAA,
        "blue" to 0x5555FF,
        "dark_blue" to 0x0000AA,
        "light_purple" to 0xFF55FF,
        "purple" to 0xAA00AA,
        "dark_purple" to 0xAA00AA,
        "white" to 0xFFFFFF,
        "gray" to 0xAAAAAA,
        "dark_gray" to 0x555555,
        "black" to 0x000000
    )

    @JvmStatic
    fun itemPx(px: Double, unit: V7UnitContext.ItemLengthUnit = V7UnitContext.ItemLengthUnit.PX_64): V7TypedValue.ItemLength =
        V7TypedValue.ItemLength(px / unit.pixelsPerUnit, unit)

    @JvmStatic
    fun blocks(blocks: Double): V7TypedValue.WorldLength = V7TypedValue.WorldLength(blocks)

    @JvmStatic
    fun deg(degrees: Double): V7TypedValue.Angle = V7TypedValue.Angle(degrees * (PI / 180.0))

    @JvmStatic
    fun rad(radians: Double): V7TypedValue.Angle = V7TypedValue.Angle(radians)

    @JvmStatic
    fun ms(millis: Double): V7TypedValue.Duration = V7TypedValue.Duration(millis)

    @JvmStatic
    fun ticks(ticks: Double): V7TypedValue.Duration = V7TypedValue.Duration(ticks * 50.0)

    @JvmStatic
    fun seconds(sec: Double): V7TypedValue.Duration = V7TypedValue.Duration(sec * 1000.0)

    @JvmStatic
    fun degPerSec(dps: Double): V7TypedValue.AngularRate = V7TypedValue.AngularRate(dps * (PI / 180.0))

    @JvmStatic
    fun radPerSec(rps: Double): V7TypedValue.AngularRate = V7TypedValue.AngularRate(rps)

    @JvmStatic
    fun scalar(v: Double): V7TypedValue.Scalar = V7TypedValue.Scalar(v)

    @JvmStatic
    fun color(hex: String): V7TypedValue.Color {
        val clean = hex.trim()
        NAMED_RGB_COLORS[clean.lowercase()]?.let { return colorRgb(it) }
        val m = HEX_COLOR_REGEX.matchEntire(clean)
            ?: throw IllegalArgumentException("Invalid color string '$hex' (expected #RGB, #RRGGBB, #AARRGGBB, 0x..., or standard color name)")
        val digits = m.groupValues[1]
        val argb = when (digits.length) {
            3 -> {
                val r = digits[0].digitToInt(16)
                val g = digits[1].digitToInt(16)
                val b = digits[2].digitToInt(16)
                (0xFF shl 24) or ((r * 17) shl 16) or ((g * 17) shl 8) or (b * 17)
            }
            6 -> (0xFF000000L or digits.toLong(16)).toInt()
            else -> digits.toLong(16).toInt()
        }
        return V7TypedValue.Color(argb)
    }

    @JvmStatic
    fun colorRgb(rgb: Int): V7TypedValue.Color = V7TypedValue.Color((0xFF shl 24) or (rgb and 0xFFFFFF))

    @JvmStatic
    fun text(value: String): V7TypedValue.Text = V7TypedValue.Text(value)

    @JvmStatic
    fun flag(value: Boolean): V7TypedValue.Flag = V7TypedValue.Flag(value)

    /**
     * 解析不可信纯数据中的带量纲变量定义（支持 `"30 block"` / `"1000 ms"` / `"#E89B24"` / `{value, unit}` / 标量）。
     */
    @JvmStatic
    fun parseUntrustedVar(raw: Any?, fieldHint: String = "var"): V7TypedValue {
        return when (raw) {
            is V7TypedValue -> raw
            is Boolean -> V7TypedValue.Flag(raw)
            is Number -> {
                val d = raw.toDouble()
                require(d.isFinite()) { "Variable '$fieldHint' must be finite, got $raw" }
                V7TypedValue.Scalar(d)
            }
            is String -> parseStringLiteral(raw, fieldHint)
            is Map<*, *> -> {
                val value = (raw["value"] as? Number)?.toDouble()
                    ?: throw IllegalArgumentException("Structured variable '$fieldHint' requires finite numeric 'value'")
                val unit = raw["unit"]?.toString()?.trim()
                    ?: throw IllegalArgumentException("Structured variable '$fieldHint' requires string 'unit'")
                fromNumericWithUnit(value, unit, fieldHint)
            }
            else -> throw IllegalArgumentException("Unsupported variable '$fieldHint' value: $raw")
        }
    }

    private fun parseStringLiteral(raw: String, fieldHint: String): V7TypedValue {
        if (HEX_COLOR_REGEX.matches(raw)) {
            return color(raw)
        }
        val m = QUANTITY_LITERAL_REGEX.matchEntire(raw)
        if (m != null) {
            val num = m.groupValues[1].toDoubleOrNull()
                ?: throw IllegalArgumentException("Invalid numeric literal in '$fieldHint': '$raw'")
            val unit = m.groupValues[2]
            return fromNumericWithUnit(num, unit, fieldHint)
        }
        return V7TypedValue.Text(raw)
    }

    @JvmStatic
    fun fromNumericWithUnit(value: Double, rawUnit: String, fieldHint: String = "value"): V7TypedValue {
        require(value.isFinite()) { "Numeric value for '$fieldHint' must be finite, got $value" }
        return when (rawUnit.trim().lowercase()) {
            "px@16" -> itemPx(value, V7UnitContext.ItemLengthUnit.PX_16)
            "px@32" -> itemPx(value, V7UnitContext.ItemLengthUnit.PX_32)
            "px@64" -> itemPx(value, V7UnitContext.ItemLengthUnit.PX_64)
            "unit" -> itemPx(value, V7UnitContext.ItemLengthUnit.UNIT)
            "block", "blocks", "m" -> blocks(value)
            "deg" -> deg(value)
            "rad" -> rad(value)
            "ms" -> ms(value)
            "tick", "ticks" -> ticks(value)
            "s", "sec" -> seconds(value)
            "deg/s" -> degPerSec(value)
            "rad/s" -> radPerSec(value)
            else -> throw IllegalArgumentException(
                "Unknown unit '$rawUnit' in '$fieldHint' (supported: px@16, px@32, px@64, unit, block, deg, rad, ms, tick, s, deg/s, rad/s)"
            )
        }
    }

    /**
     * 校验值是否符合预期物理量纲；跨维度时抛出清晰异常，避免单位在引用处静默丢失。
     */
    @JvmStatic
    fun requireDimension(value: V7TypedValue, expected: QuantityDimension, fieldPath: String): V7TypedValue {
        if (value.dimension != expected) {
            throw IllegalArgumentException(
                "Dimension mismatch at '$fieldPath': expected $expected, got ${value.dimension} ($value)"
            )
        }
        return value
    }
}
