// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.math;

/**
 * 确定性无状态位混淆哈希原语（纯 Java 17 实现，供渲染扰动、粒子采样与稳定抖动跨模块复用）。
 *
 * <p>已知边界：
 * <ul>
 *   <li>本类采用 Murmur3 32 位雪崩终结器变体，专为视觉确定性伪随机分布设计，不具备密码学抗碰撞属性，不得用于安全令牌生成。</li>
 * </ul>
 */
public final class DeterministicHash {

    private static final float INV_24_BIT = 1.0f / 16777216.0f;

    private DeterministicHash() {}

    public static int mix32(int seed) {
        int h = seed;
        h ^= (h >>> 16);
        h *= 0x85EBCA6B;
        h ^= (h >>> 13);
        h *= 0xC2B2AE35;
        h ^= (h >>> 16);
        return h;
    }

    public static int mix2(int a, int b) {
        return mix32(a ^ (b * 0x9E3779B9));
    }

    public static int mix3(int a, int b, int c) {
        return mix32((a * 0x85EBCA6B) ^ (b * 0xC2B2AE35) ^ (c * 0x9E3779B9));
    }

    /**
     * 将任意 32 位种子映射为 {@code [0.0f, 1.0f)} 半开区间单精度浮点数。
     */
    public static float hashUnitFloat(int seed) {
        return (mix32(seed) >>> 8) * INV_24_BIT;
    }

    /**
     * 将两个整数键组合映射为 {@code [0.0f, 1.0f)} 半开区间单精度浮点数。
     */
    public static float hashUnitFloat(int seed, int salt) {
        return (mix2(seed, salt) >>> 8) * INV_24_BIT;
    }

    /**
     * 将任意 32 位种子映射为 {@code [-1.0f, 1.0f)} 对称区间单精度浮点数。
     */
    public static float hashSignedFloat(int seed) {
        return hashUnitFloat(seed) * 2.0f - 1.0f;
    }

    public static float hashSignedFloat(int seed, int salt) {
        return hashUnitFloat(seed, salt) * 2.0f - 1.0f;
    }

    public static float hashUnitFloat(long seed) {
        int folded = (int) (seed ^ (seed >>> 32));
        return hashUnitFloat(folded);
    }

    public static float hashSignedFloat(long seed) {
        return hashUnitFloat(seed) * 2.0f - 1.0f;
    }
}
