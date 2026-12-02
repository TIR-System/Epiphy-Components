// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.Objects;

/**
 * 被淘汰或跳过的单元审计记录（支撑白盒决策树可观测导出）。
 */
public record EomRejectionRecord(
        String unitId,
        String owner,
        String stage,
        String reasonCode,
        String detail
) {
    public EomRejectionRecord {
        Objects.requireNonNull(unitId, "unitId");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(reasonCode, "reasonCode");
        Objects.requireNonNull(detail, "detail");
    }
}
