// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.Locale;

/**
 * 受管单元生效作用域枚举。
 */
public enum EomScope {
    /** 显式隔离域：仅在声明方自身隔离槽位内生效，排斥外部模块修改叠加（必须声明非空最小 {@code isolatedSlots}）。 */
    ISOLATED,

    /** 默认可组合域：允许外部受管单元向内叠加组合，同时可通过 {@code sealedSlots} 封存关键不可变槽位。 */
    COMPOSABLE,

    /** 同级显式协同域：通过 {@code exportTag} 供其他模块主动拉取（Opt-In），或通过 {@code targetModules} 定向推送。 */
    SCOPED,

    /** 受管全局域：对非 {@code ISOLATED} 的兼容目标生效，编译采纳时自动记录 {@code WARN} 审计条目。 */
    GLOBAL;

    public static EomScope parse(String raw) {
        if (raw == null) {
            return COMPOSABLE;
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        return switch (norm) {
            case "", "COMPOSABLE", "EXPORTED" -> COMPOSABLE;
            case "ISOLATED" -> ISOLATED;
            case "SCOPED" -> SCOPED;
            case "GLOBAL" -> GLOBAL;
            default -> throw new IllegalArgumentException(
                    "Unknown EOM scope '" + raw + "' (expected ISOLATED | COMPOSABLE | SCOPED | GLOBAL)"
            );
        };
    }
}
