// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.math;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 球域连通分量 BFS 聚类合并原语（纯 Java 17 原始数组实现）。
 *
 * <p>工作机制：
 * <ul>
 *   <li>将输入球节点按 {@code seq} 升序排列后提取至连续原始数组（{@code cx, cy, cz, r}），减少内层比较时的指针追逐与装箱；</li>
 *   <li>满足 {@code dx² + dy² + dz² <= (rA + rB)² + 1e-6} 的两球归入同一连通簇，返回每簇最小 {@code seq} 的 {@code leader}、有序成员与紧包围盒。</li>
 * </ul>
 *
 * <p>已知边界：
 * <ul>
 *   <li>时间复杂度在最坏稠密情形下为 {@code O(N²)}，面向中低规模空间球域合并（建议单批 {@code N <= 2048}）；非有限坐标或负半径将被钳制或跳过。</li>
 * </ul>
 */
public final class SphereClusterMerger {

    private static final double EPSILON = 1.0e-6;

    private SphereClusterMerger() {}

    public record SphereNode<T>(
        T payload,
        double cx,
        double cy,
        double cz,
        double r,
        long seq
    ) {}

    public record SphereCluster<T>(
        T leader,
        List<T> members,
        double minX,
        double maxX,
        double minY,
        double maxY,
        double minZ,
        double maxZ
    ) {}

    public static <T> List<SphereCluster<T>> mergeClusters(List<SphereNode<T>> rawNodes) {
        if (rawNodes == null || rawNodes.isEmpty()) {
            return List.of();
        }
        List<SphereNode<T>> sorted = new ArrayList<>(rawNodes.size());
        for (SphereNode<T> node : rawNodes) {
            if (node != null && Double.isFinite(node.cx()) && Double.isFinite(node.cy()) && Double.isFinite(node.cz())) {
                sorted.add(node);
            }
        }
        int n = sorted.size();
        if (n == 0) {
            return List.of();
        }
        sorted.sort(Comparator.comparingLong(SphereNode::seq));

        double[] cxArr = new double[n];
        double[] cyArr = new double[n];
        double[] czArr = new double[n];
        double[] rArr = new double[n];
        for (int i = 0; i < n; i++) {
            SphereNode<T> s = sorted.get(i);
            cxArr[i] = s.cx();
            cyArr[i] = s.cy();
            czArr[i] = s.cz();
            double rv = s.r();
            rArr[i] = (Double.isFinite(rv) && rv > 0.0) ? rv : 0.0;
        }

        boolean[] visited = new boolean[n];
        int[] queue = new int[n];
        int[] memberIndices = new int[n];
        List<SphereCluster<T>> out = new ArrayList<>();

        for (int start = 0; start < n; start++) {
            if (visited[start]) continue;
            visited[start] = true;
            queue[0] = start;
            int qHead = 0;
            int qTail = 1;
            int mCount = 0;

            double minX = Double.POSITIVE_INFINITY;
            double maxX = Double.NEGATIVE_INFINITY;
            double minY = Double.POSITIVE_INFINITY;
            double maxY = Double.NEGATIVE_INFINITY;
            double minZ = Double.POSITIVE_INFINITY;
            double maxZ = Double.NEGATIVE_INFINITY;

            while (qHead < qTail) {
                int idx = queue[qHead++];
                memberIndices[mCount++] = idx;

                double ax = cxArr[idx];
                double ay = cyArr[idx];
                double az = czArr[idx];
                double ar = rArr[idx];

                if (ax - ar < minX) minX = ax - ar;
                if (ax + ar > maxX) maxX = ax + ar;
                if (ay - ar < minY) minY = ay - ar;
                if (ay + ar > maxY) maxY = ay + ar;
                if (az - ar < minZ) minZ = az - ar;
                if (az + ar > maxZ) maxZ = az + ar;

                for (int j = 0; j < n; j++) {
                    if (visited[j]) continue;
                    double sumR = ar + rArr[j];
                    double dx = ax - cxArr[j];
                    if (dx > sumR || dx < -sumR) continue;
                    double dy = ay - cyArr[j];
                    if (dy > sumR || dy < -sumR) continue;
                    double dz = az - czArr[j];
                    if (dz > sumR || dz < -sumR) continue;
                    if ((dx * dx + dy * dy + dz * dz) <= (sumR * sumR + EPSILON)) {
                        visited[j] = true;
                        queue[qTail++] = j;
                    }
                }
            }

            java.util.Arrays.sort(memberIndices, 0, mCount);
            List<T> members = new ArrayList<>(mCount);
            for (int k = 0; k < mCount; k++) {
                members.add(sorted.get(memberIndices[k]).payload());
            }
            out.add(new SphereCluster<>(members.get(0), List.copyOf(members), minX, maxX, minY, maxY, minZ, maxZ));
        }

        return out;
    }

    /**
     * 面向动态脚本/纯数据列表（每项为包含 {@code cx, cy, cz, r, seq} 的 {@link Map}）的便捷合并入口。
     */
    public static List<Map<String, Object>> mergeMapClusters(List<? extends Map<?, ?>> rawMaps) {
        if (rawMaps == null || rawMaps.isEmpty()) {
            return List.of();
        }
        List<SphereNode<Map<?, ?>>> typed = new ArrayList<>(rawMaps.size());
        long fallbackSeq = 0L;
        for (Map<?, ?> item : rawMaps) {
            if (item == null) continue;
            double cx = readDouble(item.get("cx"), Double.NaN);
            double cy = readDouble(item.get("cy"), Double.NaN);
            double cz = readDouble(item.get("cz"), Double.NaN);
            if (!Double.isFinite(cx) || !Double.isFinite(cy) || !Double.isFinite(cz)) continue;
            double r = readDouble(item.get("r"), 0.0);
            long seq = readLong(item.get("seq"), fallbackSeq++);
            typed.add(new SphereNode<>(item, cx, cy, cz, r, seq));
        }
        List<SphereCluster<Map<?, ?>>> merged = mergeClusters(typed);
        List<Map<String, Object>> result = new ArrayList<>(merged.size());
        for (SphereCluster<Map<?, ?>> c : merged) {
            Map<String, Object> m = new LinkedHashMap<>(8);
            m.put("leader", c.leader());
            m.put("members", c.members());
            m.put("minX", c.minX());
            m.put("maxX", c.maxX());
            m.put("minY", c.minY());
            m.put("maxY", c.maxY());
            m.put("minZ", c.minZ());
            m.put("maxZ", c.maxZ());
            result.add(m);
        }
        return result;
    }

    private static double readDouble(Object raw, double fallback) {
        if (raw instanceof Number num) {
            double v = num.doubleValue();
            return Double.isFinite(v) ? v : fallback;
        }
        if (raw instanceof String s) {
            try {
                double v = Double.parseDouble(s.trim());
                return Double.isFinite(v) ? v : fallback;
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    private static long readLong(Object raw, long fallback) {
        if (raw instanceof Number num) {
            double d = num.doubleValue();
            return Double.isFinite(d) ? (long) d : fallback;
        }
        if (raw instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }
}
