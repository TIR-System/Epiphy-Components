// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.world;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * 纯 Java 17 零游戏依赖的空间几何枚举与采样原语（归属 `:epiphy-api`，供服务端世界批处理引擎与无头单测共用）。
 *
 * <p>工作机制：
 * <ol>
 *   <li>将空间体形状抽象为正交枚举 {@link VolumeShape}，提供无对象分配的体素命中判定 {@link #isPointInsideVolume}；</li>
 *   <li>{@link #enumerateChunkColumns} 基于二维 AABB 最近点平方距离筛选覆盖区块列，并按由近及远顺序输出；</li>
 *   <li>{@link #sampleRingColumns} 对圆环离散采样并以 64 位打包整数去重，输出紧凑交错 {@code int[]}（{@code [x0, z0, x1, z1, ...]}），避免高频热路径字符串键拼接。</li>
 * </ol>
 *
 * <p>已知边界：
 * <ul>
 *   <li>仅执行离散网格上的欧氏几何计算，不访问任何世界方块或区块加载状态；</li>
 *   <li>{@link #sampleRingColumns} 对 {@code radius} 与 {@code width} 执行硬性安全上限钳制，防止异常输入引发超大数组分配。</li>
 * </ul>
 */
public final class WorldOpsGeometry {

    public static final double MAX_ENUMERATE_RADIUS = 256.0;
    public static final int MAX_RING_WIDTH = 32;
    private static final double TWO_PI = Math.PI * 2.0;

    private WorldOpsGeometry() {}

    public enum VolumeShape {
        BOX,
        SPHERE,
        SHELL,
        CYLINDER,
        UPPER_CYLINDER_LOWER_HEMISPHERE,
        CRATER;

        public static VolumeShape parse(String raw, VolumeShape fallback) {
            if (raw == null || raw.isBlank()) {
                return fallback;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "box", "cube", "cuboid" -> BOX;
                case "sphere", "ball" -> SPHERE;
                case "shell", "hollow_sphere" -> SHELL;
                case "cylinder", "cyl" -> CYLINDER;
                case "upper_cylinder_lower_hemisphere", "cylinder_hemisphere", "column_sphere" ->
                        UPPER_CYLINDER_LOWER_HEMISPHERE;
                case "crater", "bowl", "cone" -> CRATER;
                default -> fallback;
            };
        }
    }

    public record ChunkColumnCandidate(int chunkX, int chunkZ, double centerDistSq, boolean isRim) {}

    /**
     * 枚举二维水平半径覆盖到的全部区块列（按中心平方距离由近及远排序）。
     */
    public static List<ChunkColumnCandidate> enumerateChunkColumns(
            double centerX,
            double centerZ,
            double outerRadius,
            double rimInnerRadius,
            boolean rimOnly
    ) {
        if (!Double.isFinite(centerX) || !Double.isFinite(centerZ)
                || !Double.isFinite(outerRadius) || outerRadius <= 0.0) {
            return List.of();
        }
        double clampedR = Math.min(outerRadius, MAX_ENUMERATE_RADIUS);
        double rSq = clampedR * clampedR;
        double safeRimR = Math.max(0.0, Math.min(rimInnerRadius, clampedR));
        double rimRSq = safeRimR * safeRimR;

        int minChunkX = ((int) Math.floor(centerX - clampedR)) >> 4;
        int maxChunkX = ((int) Math.floor(centerX + clampedR)) >> 4;
        int minChunkZ = ((int) Math.floor(centerZ - clampedR)) >> 4;
        int maxChunkZ = ((int) Math.floor(centerZ + clampedR)) >> 4;

        List<ChunkColumnCandidate> out = new ArrayList<>();
        for (int chX = minChunkX; chX <= maxChunkX; chX++) {
            double bx0 = chX << 4;
            double bx1 = bx0 + 15.0;
            double nearX = centerX < bx0 ? (bx0 - centerX) : (centerX > bx1 ? (centerX - bx1) : 0.0);
            double midX = (bx0 + 7.5) - centerX;
            for (int chZ = minChunkZ; chZ <= maxChunkZ; chZ++) {
                double bz0 = chZ << 4;
                double bz1 = bz0 + 15.0;
                double nearZ = centerZ < bz0 ? (bz0 - centerZ) : (centerZ > bz1 ? (centerZ - bz1) : 0.0);
                double nearDist2D = nearX * nearX + nearZ * nearZ;
                if (nearDist2D > rSq) {
                    continue;
                }
                double midZ = (bz0 + 7.5) - centerZ;
                double centerDistSq = midX * midX + midZ * midZ;
                boolean isRim = centerDistSq >= rimRSq || nearDist2D >= rimRSq;
                if (rimOnly && !isRim) {
                    continue;
                }
                out.add(new ChunkColumnCandidate(chX, chZ, centerDistSq, isRim));
            }
        }
        out.sort(Comparator.comparingDouble(ChunkColumnCandidate::centerDistSq));
        return out;
    }

    /**
     * 按离散圆环采样水平坐标列（使用 64 位整数打包去重），返回紧凑交错数组 {@code [x0, z0, x1, z1, ...]}。
     */
    public static int[] sampleRingColumns(int centerX, int centerZ, double radius, int width) {
        if (!Double.isFinite(radius) || radius <= 0.0) {
            return new int[0];
        }
        double clampedR = Math.min(radius, MAX_ENUMERATE_RADIUS);
        int safeWidth = Math.max(1, Math.min(width, MAX_RING_WIDTH));
        int circumference = Math.max(8, (int) Math.ceil(TWO_PI * (clampedR + safeWidth)));
        int est = Math.min(circumference * safeWidth, 131_072);
        HashSet<Long> seen = new HashSet<>(est * 2);
        int[] buf = new int[Math.min(est * 2, 16_384)];
        int len = 0;

        for (int step = 0; step < circumference; step++) {
            double angle = (step / (double) circumference) * TWO_PI;
            double cosA = Math.cos(angle);
            double sinA = Math.sin(angle);
            for (int w = 0; w < safeWidth; w++) {
                double rr = clampedR + w;
                int px = (int) Math.floor(centerX + cosA * rr);
                int pz = (int) Math.floor(centerZ + sinA * rr);
                long packed = packXZ(px, pz);
                if (seen.add(packed)) {
                    if (len + 2 > buf.length) {
                        buf = Arrays.copyOf(buf, buf.length * 2);
                    }
                    buf[len++] = px;
                    buf[len++] = pz;
                }
            }
        }
        return len == buf.length ? buf : Arrays.copyOf(buf, len);
    }

    /**
     * 采样实心圆盘覆盖的水平坐标列，返回紧凑交错数组 {@code [x0, z0, x1, z1, ...]}。
     */
    public static int[] sampleDiscColumns(int centerX, int centerZ, double radius) {
        if (!Double.isFinite(radius) || radius <= 0.0) {
            return new int[0];
        }
        double clampedR = Math.min(radius, MAX_ENUMERATE_RADIUS);
        double rSq = clampedR * clampedR;
        int ri = (int) Math.ceil(clampedR);
        int cap = Math.min((int) (Math.PI * clampedR * clampedR + 32.0) * 2, 262_144);
        int[] buf = new int[Math.max(16, cap)];
        int len = 0;
        for (int dx = -ri; dx <= ri; dx++) {
            double dxSq = (double) dx * dx;
            for (int dz = -ri; dz <= ri; dz++) {
                if (dxSq + (double) dz * dz <= rSq) {
                    if (len + 2 > buf.length) {
                        buf = Arrays.copyOf(buf, buf.length * 2);
                    }
                    buf[len++] = centerX + dx;
                    buf[len++] = centerZ + dz;
                }
            }
        }
        return len == buf.length ? buf : Arrays.copyOf(buf, len);
    }

    /**
     * 无分配空间体体素包含判定。
     *
     * @param shape           空间体形状
     * @param dx              相对中心 X 偏移
     * @param dy              相对中心 Y 偏移
     * @param dz              相对中心 Z 偏移
     * @param radius          外半径（BOX 模式下为水平半边长）
     * @param innerRadius     内半径（SHELL 模式生效）
     * @param halfHeight      半高（BOX / CYLINDER / CRATER 深度生效）
     * @param cylFloorDeltaY  上柱下球模式中柱底相对中心的 Y 偏移（通常 {@code <= 0}）
     */
    public static boolean isPointInsideVolume(
            VolumeShape shape,
            double dx,
            double dy,
            double dz,
            double radius,
            double innerRadius,
            double halfHeight,
            double cylFloorDeltaY
    ) {
        if (radius <= 0.0) {
            return false;
        }
        double rSq = radius * radius;
        double horizSq = dx * dx + dz * dz;
        return switch (shape) {
            case BOX -> Math.abs(dx) <= radius && Math.abs(dz) <= radius && Math.abs(dy) <= halfHeight;
            case SPHERE -> (horizSq + dy * dy) <= rSq;
            case SHELL -> {
                double distSq = horizSq + dy * dy;
                double ir = Math.max(0.0, Math.min(innerRadius, radius));
                yield distSq <= rSq && distSq >= (ir * ir);
            }
            case CYLINDER -> horizSq <= rSq && Math.abs(dy) <= halfHeight;
            case UPPER_CYLINDER_LOWER_HEMISPHERE -> {
                if (dy >= cylFloorDeltaY) {
                    yield horizSq <= rSq;
                }
                double below = dy - cylFloorDeltaY;
                yield (horizSq + below * below) <= rSq;
            }
            case CRATER -> {
                if (horizSq > rSq) {
                    yield false;
                }
                double normR = Math.sqrt(horizSq) / radius;
                double bowlDepth = Math.max(1.0, halfHeight) * (1.0 - normR * normR);
                yield dy >= -bowlDepth && dy <= halfHeight;
            }
        };
    }

    public static long packXZ(int x, int z) {
        return (((long) x) << 32) | (z & 0xFFFFFFFFL);
    }
}
