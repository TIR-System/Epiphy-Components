// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.Locale;

/**
 * 行为侵入性分级（数值越小代表侵入性越温和，在同级冲突裁决时温和观察/拼入优先于强行覆盖）。
 */
public enum EomIntrusiveness {
    OBSERVE(1),
    APPEND(2),
    WRAP(3),
    REPLACE(4),
    REWIRE(5);

    private final int rank;

    EomIntrusiveness(int rank) {
        this.rank = rank;
    }

    public int rank() {
        return rank;
    }

    public static EomIntrusiveness parse(String raw) {
        if (raw == null) {
            return APPEND;
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        return switch (norm) {
            case "", "APPEND" -> APPEND;
            case "OBSERVE" -> OBSERVE;
            case "WRAP" -> WRAP;
            case "REPLACE" -> REPLACE;
            case "REWIRE" -> REWIRE;
            default -> throw new IllegalArgumentException(
                    "Unknown EOM intrusiveness '" + raw + "' (expected OBSERVE | APPEND | WRAP | REPLACE | REWIRE)"
            );
        };
    }
}
