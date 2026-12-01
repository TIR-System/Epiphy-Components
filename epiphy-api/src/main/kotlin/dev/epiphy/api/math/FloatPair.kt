// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.math

/**
 * 基于 64 位 `Long` 打包的零堆分配二元单精度浮点值类型（`@JvmInline value class`）。
 *
 * 设计说明与已知边界：
 * - 用于替代渲染热路径（如锚点解算、局部偏移返回）中的 `Pair<Float, Float>`，消除每次调用产生 1 个 `Pair` + 2 个装箱 `Float` 的堆分配；
 * - 已知边界：若作为泛型参数或可空类型 `FloatPair?` 传递，JVM 仍会按常规值类规则执行单层包装，热路径应保持非空直传签名。
 */
@JvmInline
value class FloatPair(val packed: Long) {
    constructor(first: Float, second: Float) : this(
        (first.toRawBits().toLong() shl 32) or (second.toRawBits().toLong() and 0xFFFF_FFFFL)
    )

    val x: Float
        get() = Float.fromBits((packed ushr 32).toInt())

    val y: Float
        get() = Float.fromBits(packed.toInt())

    val first: Float get() = x
    val second: Float get() = y

    operator fun component1(): Float = x
    operator fun component2(): Float = y

    companion object {
        fun of(first: Float, second: Float): FloatPair = FloatPair(first, second)
    }
}
