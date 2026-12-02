// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 受管对象模型执行上下文（挂载紧凑定长 {@code Object[]} 跨单元共享状态槽，以及非线性 DAG 分支归约结果表）。
 */
public final class EomExecutionContext {

    private final String targetPoint;
    private final Object[] stateSlots;
    private final Map<String, Integer> slotIndexMap;
    private final Map<String, Object> arguments;
    private Object result;
    private final Map<String, Object> branchResults = new LinkedHashMap<>();
    private final Map<String, Object> groupResults = new LinkedHashMap<>();

    public EomExecutionContext(
            String targetPoint,
            Object[] stateSlots,
            Map<String, Integer> slotIndexMap,
            Map<String, Object> arguments
    ) {
        this.targetPoint = Objects.requireNonNull(targetPoint, "targetPoint");
        this.stateSlots = Objects.requireNonNull(stateSlots, "stateSlots");
        this.slotIndexMap = Objects.requireNonNull(slotIndexMap, "slotIndexMap");
        this.arguments = arguments == null ? Collections.emptyMap() : arguments;
    }

    public String targetPoint() {
        return targetPoint;
    }

    public Map<String, Object> arguments() {
        return arguments;
    }

    public Object result() {
        return result;
    }

    public void setResult(Object result) {
        this.result = result;
    }

    public Map<String, Object> branchResults() {
        return branchResults;
    }

    public Map<String, Object> groupResults() {
        return groupResults;
    }

    public Object readState(String key) {
        Integer idx = slotIndexMap.get(key);
        if (idx == null) {
            throw new IllegalArgumentException("Unregistered EOM shared state key '" + key + "'");
        }
        return stateSlots[idx];
    }

    public void writeState(String key, Object value) {
        Integer idx = slotIndexMap.get(key);
        if (idx == null) {
            throw new IllegalArgumentException("Unregistered EOM shared state key '" + key + "'");
        }
        stateSlots[idx] = value;
    }

    public Object readBranchResult(String unitId) {
        return branchResults.get(unitId.trim().toLowerCase(Locale.ROOT));
    }

    public Object readGroupResult(String mergeGroup) {
        return groupResults.get(mergeGroup.trim());
    }

    public int slotIndexOf(String key) {
        Integer idx = slotIndexMap.get(key);
        return idx != null ? idx : -1;
    }

    public void clearSlots(int[] indices) {
        if (indices == null) {
            return;
        }
        for (int idx : indices) {
            if (idx >= 0 && idx < stateSlots.length) {
                stateSlots[idx] = null;
            }
        }
    }
}
