// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.v7;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 面向 API 与纯数据解析器共享的强类型值工厂与字面量解析器（纯 Java 17 实现）。
 *
 * 已知边界：
 * - 字符串量纲字面量仅支持空白分隔的「有限数值 + 标准单位」格式（如 `"30 block"`、`"20 tick"`、`"90 deg/s"`），不执行复合表达式求值；
 * - 颜色解析支持 `#RGB` / `#RRGGBB` / `#AARRGGBB` / `0x...` 以及内建命名色表，不接受 CSS 函数式颜色（如 `rgba(...)`）。
 */
public final class V7Values {
    private static final Pattern QUANTITY_LITERAL_PATTERN =
        Pattern.compile("^\\s*([+-]?(?:\\d+(?:\\.\\d+)?|\\.\\d+))\\s+([A-Za-z0-9@/]+)\\s*$");
    private static final Pattern HEX_COLOR_PATTERN =
        Pattern.compile("^\\s*(?:#|0[xX])([0-9A-Fa-f]{3}|[0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})\\s*$");

    public static final Map<String, Integer> NAMED_RGB_COLORS;

    static {
        Map<String, Integer> map = new LinkedHashMap<>();
        map.put("red", 0xFF4444);
        map.put("dark_red", 0xAA0000);
        map.put("gold", 0xFFAA00);
        map.put("yellow", 0xFFFF55);
        map.put("green", 0x55FF55);
        map.put("dark_green", 0x00AA00);
        map.put("aqua", 0x55FFFF);
        map.put("cyan", 0x4DD0E1);
        map.put("dark_aqua", 0x00AAAA);
        map.put("blue", 0x5555FF);
        map.put("dark_blue", 0x0000AA);
        map.put("light_purple", 0xFF55FF);
        map.put("purple", 0xAA00AA);
        map.put("dark_purple", 0xAA00AA);
        map.put("white", 0xFFFFFF);
        map.put("gray", 0xAAAAAA);
        map.put("dark_gray", 0x555555);
        map.put("black", 0x000000);
        NAMED_RGB_COLORS = Collections.unmodifiableMap(map);
    }

    private V7Values() {}

    public static V7TypedValue.ItemLength itemPx(double px) {
        return itemPx(px, V7UnitContext.ItemLengthUnit.PX_64);
    }

    public static V7TypedValue.ItemLength itemPx(double px, V7UnitContext.ItemLengthUnit unit) {
        return new V7TypedValue.ItemLength(px / unit.getPixelsPerUnit(), unit);
    }

    public static V7TypedValue.WorldLength blocks(double blocks) {
        return new V7TypedValue.WorldLength(blocks);
    }

    public static V7TypedValue.Angle deg(double degrees) {
        return new V7TypedValue.Angle(degrees * (Math.PI / 180.0));
    }

    public static V7TypedValue.Angle rad(double radians) {
        return new V7TypedValue.Angle(radians);
    }

    public static V7TypedValue.Duration ms(double millis) {
        return new V7TypedValue.Duration(millis);
    }

    public static V7TypedValue.Duration ticks(double ticks) {
        return new V7TypedValue.Duration(ticks * 50.0);
    }

    public static V7TypedValue.Duration seconds(double sec) {
        return new V7TypedValue.Duration(sec * 1000.0);
    }

    public static V7TypedValue.AngularRate degPerSec(double dps) {
        return new V7TypedValue.AngularRate(dps * (Math.PI / 180.0));
    }

    public static V7TypedValue.AngularRate radPerSec(double rps) {
        return new V7TypedValue.AngularRate(rps);
    }

    public static V7TypedValue.Scalar scalar(double v) {
        return new V7TypedValue.Scalar(v);
    }

    public static V7TypedValue.Color color(String hex) {
        String clean = hex.trim();
        Integer named = NAMED_RGB_COLORS.get(clean.toLowerCase(Locale.ROOT));
        if (named != null) {
            return colorRgb(named);
        }
        Matcher m = HEX_COLOR_PATTERN.matcher(clean);
        if (!m.matches()) {
            throw new IllegalArgumentException(
                "Invalid color string '" + hex + "' (expected #RGB, #RRGGBB, #AARRGGBB, 0x..., or standard color name)"
            );
        }
        String digits = m.group(1);
        int argb;
        if (digits.length() == 3) {
            int r = Character.digit(digits.charAt(0), 16);
            int g = Character.digit(digits.charAt(1), 16);
            int b = Character.digit(digits.charAt(2), 16);
            argb = (0xFF << 24) | ((r * 17) << 16) | ((g * 17) << 8) | (b * 17);
        } else if (digits.length() == 6) {
            argb = (int) (0xFF000000L | Long.parseLong(digits, 16));
        } else {
            argb = (int) Long.parseLong(digits, 16);
        }
        return new V7TypedValue.Color(argb);
    }

    public static V7TypedValue.Color colorRgb(int rgb) {
        return new V7TypedValue.Color((0xFF << 24) | (rgb & 0xFFFFFF));
    }

    public static V7TypedValue.Text text(String value) {
        return new V7TypedValue.Text(value);
    }

    public static V7TypedValue.Flag flag(boolean value) {
        return new V7TypedValue.Flag(value);
    }

    public static V7TypedValue parseUntrustedVar(Object raw) {
        return parseUntrustedVar(raw, "var");
    }

    /**
     * 解析不可信纯数据中的带量纲变量定义（支持 `"30 block"` / `"1000 ms"` / `"#E89B24"` / `{value, unit}` / 标量）。
     */
    public static V7TypedValue parseUntrustedVar(Object raw, String fieldHint) {
        if (raw instanceof V7TypedValue typed) {
            return typed;
        }
        if (raw instanceof Boolean b) {
            return new V7TypedValue.Flag(b);
        }
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d)) {
                throw new IllegalArgumentException("Variable '" + fieldHint + "' must be finite, got " + raw);
            }
            return new V7TypedValue.Scalar(d);
        }
        if (PureDataGuard.isPureCharSequence(raw)) {
            return parseStringLiteral(raw.toString(), fieldHint);
        }
        if (raw instanceof Map<?, ?> map) {
            Object rawVal = map.get("value");
            if (!(rawVal instanceof Number n)) {
                throw new IllegalArgumentException("Structured variable '" + fieldHint + "' requires finite numeric 'value'");
            }
            Object rawUnit = map.get("unit");
            if (rawUnit == null) {
                throw new IllegalArgumentException("Structured variable '" + fieldHint + "' requires string 'unit'");
            }
            return fromNumericWithUnit(n.doubleValue(), rawUnit.toString().trim(), fieldHint);
        }
        throw new IllegalArgumentException("Unsupported variable '" + fieldHint + "' value: " + raw);
    }

    private static V7TypedValue parseStringLiteral(String raw, String fieldHint) {
        if (HEX_COLOR_PATTERN.matcher(raw).matches()) {
            return color(raw);
        }
        Matcher m = QUANTITY_LITERAL_PATTERN.matcher(raw);
        if (m.matches()) {
            double num;
            try {
                num = Double.parseDouble(m.group(1));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Invalid numeric literal in '" + fieldHint + "': '" + raw + "'", ex);
            }
            return fromNumericWithUnit(num, m.group(2), fieldHint);
        }
        return new V7TypedValue.Text(raw);
    }

    public static V7TypedValue fromNumericWithUnit(double value, String rawUnit) {
        return fromNumericWithUnit(value, rawUnit, "value");
    }

    public static V7TypedValue fromNumericWithUnit(double value, String rawUnit, String fieldHint) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("Numeric value for '" + fieldHint + "' must be finite, got " + value);
        }
        return switch (rawUnit.trim().toLowerCase(Locale.ROOT)) {
            case "px@16" -> itemPx(value, V7UnitContext.ItemLengthUnit.PX_16);
            case "px@32" -> itemPx(value, V7UnitContext.ItemLengthUnit.PX_32);
            case "px@64" -> itemPx(value, V7UnitContext.ItemLengthUnit.PX_64);
            case "unit" -> itemPx(value, V7UnitContext.ItemLengthUnit.UNIT);
            case "block", "blocks", "m" -> blocks(value);
            case "deg" -> deg(value);
            case "rad" -> rad(value);
            case "ms" -> ms(value);
            case "tick", "ticks" -> ticks(value);
            case "s", "sec" -> seconds(value);
            case "deg/s" -> degPerSec(value);
            case "rad/s" -> radPerSec(value);
            default -> throw new IllegalArgumentException(
                "Unknown unit '" + rawUnit + "' in '" + fieldHint
                    + "' (supported: px@16, px@32, px@64, unit, block, deg, rad, ms, tick, s, deg/s, rad/s)"
            );
        };
    }

    /**
     * 校验值是否符合预期物理量纲；跨维度时抛出清晰异常，避免单位在引用处静默丢失。
     */
    public static V7TypedValue requireDimension(V7TypedValue value, QuantityDimension expected, String fieldPath) {
        if (value.getDimension() != expected) {
            throw new IllegalArgumentException(
                "Dimension mismatch at '" + fieldPath + "': expected " + expected + ", got " + value.getDimension() + " (" + value + ")"
            );
        }
        return value;
    }
}
