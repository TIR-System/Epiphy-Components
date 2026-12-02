// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.Locale;

/**
 * 当节点在 DAG 中声明依赖的前置/后置目标在阶段 A（准入仲裁）落选或未安装时的处置策略。
 */
public enum EomMissingDepPolicy {
    SKIP,
    DEGRADE,
    FAIL;

    public static EomMissingDepPolicy parse(String raw) {
        if (raw == null) {
            return DEGRADE;
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        return switch (norm) {
            case "", "DEGRADE" -> DEGRADE;
            case "SKIP" -> SKIP;
            case "FAIL" -> FAIL;
            default -> throw new IllegalArgumentException(
                    "Unknown EOM onMissingDep policy '" + raw + "' (expected SKIP | DEGRADE | FAIL)"
            );
        };
    }
}
