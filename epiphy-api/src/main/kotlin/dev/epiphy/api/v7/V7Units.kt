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
