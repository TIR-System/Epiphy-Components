// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.Objects;

/**
 * EOM 阶段 A 支配图仲裁的白盒决策追踪条目。
 *
 * <p>已知边界：
 * <ul>
 *   <li>仅记录阶段 A 支配图准入与淘汰因果，阶段 B 依赖缺失导致的跳过或降级仍记于 {@link CompiledDispatchPlan#rejectedUnits()} 与 {@link CompiledDispatchPlan#warnings()}；</li>
 *   <li>当非平凡强连通分量（SCC）内发生确定性破环时，{@link #cycleBroken()} 为 {@code true}。</li>
 * </ul>
 */
public record EomArbitrationRecord(
        String unitId,
        String owner,
        String sovereignty,
        String outcome,
        String reasonCode,
        String dominatedByUnitId,
        boolean cycleBroken,
        String detail
) {
    public EomArbitrationRecord {
        Objects.requireNonNull(unitId, "unitId");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(sovereignty, "sovereignty");
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(reasonCode, "reasonCode");
        Objects.requireNonNull(detail, "detail");
    }
}
