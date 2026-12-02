// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 跨单元结构化共享状态槽布局（冷路径固定分配 {@code 0 .. size-1} 数组下标）。
 */
public final class EomStateSlotLayout {

    private static final int[] EMPTY_INTS = new int[0];

    private final Map<String, Integer> keyToIndex;
    private final Map<String, int[]> ownerSlotIndices;

    public EomStateSlotLayout(Map<String, Integer> keyToIndex, Map<String, int[]> ownerSlotIndices) {
        this.keyToIndex = keyToIndex == null || keyToIndex.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(keyToIndex));
        this.ownerSlotIndices = ownerSlotIndices == null || ownerSlotIndices.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(ownerSlotIndices));
    }

    public Map<String, Integer> keyToIndex() {
        return keyToIndex;
    }

    public int slotCount() {
        return keyToIndex.size();
    }

    public Object[] allocateStateArray() {
        return new Object[keyToIndex.size()];
    }

    public int[] indicesForUnit(String unitId) {
        int[] indices = ownerSlotIndices.get(unitId);
        return indices != null ? indices.clone() : EMPTY_INTS;
    }
}
