// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.List;
import java.util.Map;

/**
 * Epiphyllum oxypetalum [昙]（Epiphy Object Model / EOM）受管引擎 SPI 接口（纯 Java 17，无外部上层依赖）。
 *
 * <p>已知边界：
 * <ul>
 *   <li>本接口独立位于 {@code epiphy-object-model}，无需安装 {@code epiphy-core} 或 {@code epiphy-bus} 即可单独编译和运行；</li>
 *   <li>当运行环境存在控制总线或预设中心时，可由外部宿主可选调用 {@code EomFastGate} 钩子接入协同治理。</li>
 * </ul>
 */
public interface EomEngineSpi {

    CompiledDispatchPlan registerUnit(EomUnitSpec unit);

    Map<String, CompiledDispatchPlan> registerUnitsBatch(List<EomUnitSpec> units);

    CompiledDispatchPlan registerUnitFromMap(String defaultOwner, String rawId, Map<?, ?> raw);

    boolean revokeUnit(String unitId);

    default void tripUnit(String unitId) {
        recordUnitRuntimeFault(unitId, 1);
    }

    default boolean resetUnitFault(String unitId) {
        return false;
    }

    int revokeOwner(String owner);

    boolean recordUnitRuntimeFault(String unitId, int tripThreshold);

    default boolean recordUnitRuntimeFault(String unitId) {
        return recordUnitRuntimeFault(unitId, 3);
    }

    boolean isUnitActive(String targetPoint, String unitId);

    CompiledDispatchPlan getPlan(String targetPoint);

    Map<String, Map<String, Object>> exportAllDecisionTrees();

    default Map<String, CompiledDispatchPlan> exportAllPlans() {
        return java.util.Collections.emptyMap();
    }

    default String resolvePresetRedirect(String domain, String presetId) {
        return presetId;
    }

    default String resolveInjectionRedirect(String targetPoint) {
        return targetPoint;
    }

    default CompiledObjectGraph getObjectGraph() {
        return CompiledObjectGraph.EMPTY;
    }
}
