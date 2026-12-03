// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.v7;

import java.util.Map;

/**
 * 跨模块纯数据输入边界校验与显式 V7 量纲解算工具（纯 Java 17 实现，消除各模块门面重复编写深度树检查与单位猜测）。
 *
 * 已知边界：
 * - `assertPureDataTree` 递归上限为 `MAX_TREE_DEPTH = 12`，超出深度的嵌套结构将直接抛出 `IllegalArgumentException` 阻断环形引用或病态嵌套；
 * - 未携带单位后缀的裸数值严格按照调用方传入的 {@link V7UnitContext} 解释，绝不依据数值大小阈值执行猜测式分支转换。
 */
public final class PureDataGuard {
    public static final int MAX_TREE_DEPTH = 12;

    private PureDataGuard() {}

    public static void assertPureDataTree(Object node) {
        assertPureDataTree(node, "root", 0);
    }

    public static void assertPureDataTree(Object node, String fieldPath) {
        assertPureDataTree(node, fieldPath, 0);
    }

    public static void assertPureDataTree(Object node, String fieldPath, int depth) {
        if (depth > MAX_TREE_DEPTH) {
            throw new IllegalArgumentException("Pure-data nesting depth exceeded (" + MAX_TREE_DEPTH + ") at '" + fieldPath + "'");
        }
        if (node == null || isPureCharSequence(node) || node instanceof Boolean
            || node instanceof V7TypedValue || node instanceof Enum<?>) {
            return;
        }
        if (node instanceof Number n) {
            if (!Double.isFinite(n.doubleValue())) {
                throw new IllegalArgumentException("Non-finite numeric value (" + node + ") rejected at '" + fieldPath + "'");
            }
            return;
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String keyStr = entry.getKey() != null ? entry.getKey().toString() : "null";
                assertPureDataTree(entry.getValue(), fieldPath + "." + keyStr, depth + 1);
            }
            return;
        }
        if (node instanceof Iterable<?> iter) {
            int idx = 0;
            for (Object item : iter) {
                assertPureDataTree(item, fieldPath + "[" + idx + "]", depth + 1);
                idx++;
            }
            return;
        }
        if (node instanceof Object[] arr) {
            for (int i = 0; i < arr.length; i++) {
                assertPureDataTree(arr[i], fieldPath + "[" + i + "]", depth + 1);
            }
            return;
        }
        if (node instanceof double[] || node instanceof float[] || node instanceof int[]
            || node instanceof long[] || node instanceof boolean[]) {
            return;
        }
        throw new IllegalArgumentException(
            "Pure-data boundary violation at '" + fieldPath + "': live object or callback '" + node.getClass().getName() + "' is forbidden"
        );
    }

    public static float readItemLengthNormalized(Object raw, V7UnitContext units, float defaultNormalized) {
        return readItemLengthNormalized(raw, units, defaultNormalized, "itemLength");
    }

    /**
     * 读取物品局部归一化长度（`[0..1]` 画布单位）。
     */
    public static float readItemLengthNormalized(Object raw, V7UnitContext units, float defaultNormalized, String fieldHint) {
        if (raw == null) return defaultNormalized;
        double ppu = units.getItemLengthUnit().getPixelsPerUnit();
        if (raw instanceof V7TypedValue.ItemLength il) {
            return (float) il.getNormalizedUnits();
        }
        if (raw instanceof V7TypedValue.Scalar sc) {
            return (float) (sc.getValue() / ppu);
        }
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? (float) (d / ppu) : defaultNormalized;
        }
        if (isPureCharSequence(raw)) {
            String trimmed = raw.toString().trim();
            if (trimmed.isEmpty()) return defaultNormalized;
            Double bare = tryParseFiniteDouble(trimmed);
            if (bare != null) {
                return (float) (bare / ppu);
            }
            V7TypedValue parsed = V7Values.parseUntrustedVar(trimmed, fieldHint);
            if (parsed instanceof V7TypedValue.ItemLength il) {
                return (float) il.getNormalizedUnits();
            }
            return defaultNormalized;
        }
        if (raw instanceof Map<?, ?>) {
            V7TypedValue parsed = V7Values.parseUntrustedVar(raw, fieldHint);
            if (parsed instanceof V7TypedValue.ItemLength il) {
                return (float) il.getNormalizedUnits();
            }
        }
        return defaultNormalized;
    }

    public static float readWorldBlocks(Object raw, float defaultBlocks) {
        return readWorldBlocks(raw, defaultBlocks, "worldLength");
    }

    public static float readWorldBlocks(Object raw, float defaultBlocks, String fieldHint) {
        if (raw == null) return defaultBlocks;
        if (raw instanceof V7TypedValue.WorldLength wl) {
            return (float) wl.getBlocks();
        }
        if (raw instanceof V7TypedValue.Scalar sc) {
            return (float) sc.getValue();
        }
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? (float) d : defaultBlocks;
        }
        if (isPureCharSequence(raw)) {
            String trimmed = raw.toString().trim();
            if (trimmed.isEmpty()) return defaultBlocks;
            Double bare = tryParseFiniteDouble(trimmed);
            if (bare != null) return bare.floatValue();
            V7TypedValue parsed = V7Values.parseUntrustedVar(trimmed, fieldHint);
            if (parsed instanceof V7TypedValue.WorldLength wl) {
                return (float) wl.getBlocks();
            }
            return defaultBlocks;
        }
        if (raw instanceof Map<?, ?>) {
            V7TypedValue parsed = V7Values.parseUntrustedVar(raw, fieldHint);
            if (parsed instanceof V7TypedValue.WorldLength wl) {
                return (float) wl.getBlocks();
            }
        }
        return defaultBlocks;
    }

    public static float readAngleDegrees(Object raw, V7UnitContext units, float defaultDegrees) {
        return readAngleDegrees(raw, units, defaultDegrees, "angle");
    }

    public static float readAngleDegrees(Object raw, V7UnitContext units, float defaultDegrees, String fieldHint) {
        if (raw == null) return defaultDegrees;
        boolean isRad = units.getAngleUnit() == V7UnitContext.AngleUnit.RAD;
        if (raw instanceof V7TypedValue.Angle a) {
            return (float) a.toDegrees();
        }
        if (raw instanceof V7TypedValue.Scalar sc) {
            return isRad ? (float) (sc.getValue() * (180.0 / Math.PI)) : (float) sc.getValue();
        }
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d)) return defaultDegrees;
            return isRad ? (float) (d * (180.0 / Math.PI)) : (float) d;
        }
        if (isPureCharSequence(raw)) {
            String trimmed = raw.toString().trim();
            if (trimmed.isEmpty()) return defaultDegrees;
            Double bare = tryParseFiniteDouble(trimmed);
            if (bare != null) {
                return isRad ? (float) (bare * (180.0 / Math.PI)) : bare.floatValue();
            }
            V7TypedValue parsed = V7Values.parseUntrustedVar(trimmed, fieldHint);
            if (parsed instanceof V7TypedValue.Angle a) {
                return (float) a.toDegrees();
            }
            return defaultDegrees;
        }
        if (raw instanceof Map<?, ?>) {
            V7TypedValue parsed = V7Values.parseUntrustedVar(raw, fieldHint);
            if (parsed instanceof V7TypedValue.Angle a) {
                return (float) a.toDegrees();
            }
        }
        return defaultDegrees;
    }

    public static float readAngularRateDegPerSec(Object raw, V7UnitContext units, float defaultDegPerSec) {
        return readAngularRateDegPerSec(raw, units, defaultDegPerSec, "angularRate");
    }

    public static float readAngularRateDegPerSec(Object raw, V7UnitContext units, float defaultDegPerSec, String fieldHint) {
        if (raw == null) return defaultDegPerSec;
        boolean isRad = units.getAngleUnit() == V7UnitContext.AngleUnit.RAD;
        if (raw instanceof V7TypedValue.AngularRate ar) {
            return (float) ar.toDegPerSec();
        }
        if (raw instanceof V7TypedValue.Scalar sc) {
            return isRad ? (float) (sc.getValue() * (180.0 / Math.PI)) : (float) sc.getValue();
        }
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d)) return defaultDegPerSec;
            return isRad ? (float) (d * (180.0 / Math.PI)) : (float) d;
        }
        if (isPureCharSequence(raw)) {
            String trimmed = raw.toString().trim();
            if (trimmed.isEmpty()) return defaultDegPerSec;
            Double bare = tryParseFiniteDouble(trimmed);
            if (bare != null) {
                return isRad ? (float) (bare * (180.0 / Math.PI)) : bare.floatValue();
            }
            V7TypedValue parsed = V7Values.parseUntrustedVar(trimmed, fieldHint);
            if (parsed instanceof V7TypedValue.AngularRate ar) {
                return (float) ar.toDegPerSec();
            }
            return defaultDegPerSec;
        }
        if (raw instanceof Map<?, ?>) {
            V7TypedValue parsed = V7Values.parseUntrustedVar(raw, fieldHint);
            if (parsed instanceof V7TypedValue.AngularRate ar) {
                return (float) ar.toDegPerSec();
            }
        }
        return defaultDegPerSec;
    }

    public static double readDurationMillis(Object raw, V7UnitContext units, double defaultMillis) {
        return readDurationMillis(raw, units, defaultMillis, "duration");
    }

    public static double readDurationMillis(Object raw, V7UnitContext units, double defaultMillis, String fieldHint) {
        if (raw == null) return defaultMillis;
        if (raw instanceof V7TypedValue.Duration dur) {
            return dur.getMillis();
        }
        if (raw instanceof V7TypedValue.Scalar sc) {
            return bareToMillis(sc.getValue(), units.getDurationUnit());
        }
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            return (Double.isFinite(d) && d >= 0.0) ? bareToMillis(d, units.getDurationUnit()) : defaultMillis;
        }
        if (isPureCharSequence(raw)) {
            String trimmed = raw.toString().trim();
            if (trimmed.isEmpty()) return defaultMillis;
            Double bare = tryParseFiniteDouble(trimmed);
            if (bare != null && bare >= 0.0) {
                return bareToMillis(bare, units.getDurationUnit());
            }
            V7TypedValue parsed = V7Values.parseUntrustedVar(trimmed, fieldHint);
            if (parsed instanceof V7TypedValue.Duration dur) {
                return dur.getMillis();
            }
            return defaultMillis;
        }
        if (raw instanceof Map<?, ?>) {
            V7TypedValue parsed = V7Values.parseUntrustedVar(raw, fieldHint);
            if (parsed instanceof V7TypedValue.Duration dur) {
                return dur.getMillis();
            }
        }
        return defaultMillis;
    }

    public static int readColorArgb(Object raw, int defaultArgb) {
        if (raw == null) return defaultArgb;
        if (raw instanceof V7TypedValue.Color c) {
            return c.getArgb();
        }
        if (raw instanceof Number n) {
            return (int) n.longValue();
        }
        if (isPureCharSequence(raw)) {
            String clean = raw.toString().trim();
            if (clean.isEmpty()) return defaultArgb;
            try {
                return V7Values.color(clean).getArgb();
            } catch (IllegalArgumentException ignored) {
                return defaultArgb;
            }
        }
        return defaultArgb;
    }

    /**
     * 判定对象是否为纯文本字符序列（兼容脚本引擎惰性拼接字符串如 Rhino {@code ConsString}，同时排除游戏实体/组件与可执行回调）。
     */
    public static boolean isPureCharSequence(Object node) {
        if (node instanceof String) return true;
        if (!(node instanceof CharSequence)) return false;
        if (node instanceof Runnable || node instanceof AutoCloseable) return false;
        String name = node.getClass().getName();
        return !name.startsWith("net.minecraft.") && !name.startsWith("com.mojang.");
    }

    public static int readColorRgb(Object raw, int defaultRgb) {
        return readColorArgb(raw, (0xFF << 24) | (defaultRgb & 0xFFFFFF)) & 0xFFFFFF;
    }

    private static double bareToMillis(double v, V7UnitContext.DurationUnit unit) {
        return switch (unit) {
            case MS -> v;
            case TICK -> v * 50.0;
            case SECOND -> v * 1000.0;
        };
    }

    private static Double tryParseFiniteDouble(String s) {
        try {
            double d = Double.parseDouble(s);
            return Double.isFinite(d) ? d : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
