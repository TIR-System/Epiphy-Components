// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.io;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 跨模块二进制网络编解码防畸形原语（纯 Java 17 实现）。
 *
 * <p>解决的核心问题：
 * <ol>
 *   <li>替代 {@code DataOutputStream.writeUTF}（Modified UTF-8 超过 65535 字节会直接抛出 {@code UTFDataFormatException}，且按字符长度截断可能截碎代理对）；
 *       采用显式 32 位正整数 UTF-8 字节长度前缀并在 Unicode 码点边界安全截断；</li>
 *   <li>阻断 {@code Float.NaN.coerceIn(lo, hi)} / {@code Double.NaN} 在 JVM 标准库中原样透传 {@code NaN} 污染客户端矩阵与坐标计算的陷阱。</li>
 * </ol>
 *
 * <p>已知边界：
 * <ul>
 *   <li>{@link #readBoundedUtf8(DataInput, int)} 对单字段声明长度超出 {@code maxBytes} 或负数长度的网络帧立即抛出 {@link IOException} 拒绝分配，防止恶意大包耗尽堆内存。</li>
 * </ul>
 */
public final class BinaryWire {

    public static final int DEFAULT_MAX_STRING_BYTES = 32_768;

    private BinaryWire() {}

    public static void writeBoundedUtf8(DataOutput out, String raw, int maxChars) throws IOException {
        if (raw == null || raw.isEmpty() || maxChars <= 0) {
            out.writeInt(0);
            return;
        }
        String safe = truncateAtCodePointBoundary(raw, maxChars);
        byte[] bytes = safe.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        if (bytes.length > 0) {
            out.write(bytes);
        }
    }

    public static String readBoundedUtf8(DataInput inp, int maxBytes) throws IOException {
        int byteLen = inp.readInt();
        if (byteLen == 0) {
            return "";
        }
        int cap = Math.max(1, maxBytes);
        if (byteLen < 0 || byteLen > cap) {
            throw new IOException("Invalid or oversized UTF-8 field length: " + byteLen + " (maxBytes=" + cap + ")");
        }
        byte[] buf = new byte[byteLen];
        inp.readFully(buf);
        return new String(buf, StandardCharsets.UTF_8);
    }

    public static String truncateAtCodePointBoundary(String value, int maxChars) {
        if (value == null || value.length() <= maxChars) {
            return value == null ? "" : value;
        }
        if (maxChars <= 0) {
            return "";
        }
        int end = maxChars;
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return end <= 0 ? "" : value.substring(0, end);
    }

    public static float sanitizeFiniteFloat(float v, float fallback) {
        return Float.isFinite(v) ? v : fallback;
    }

    public static float clampFiniteFloat(float v, float min, float max, float fallback) {
        if (!Float.isFinite(v)) {
            return fallback;
        }
        if (v < min) return min;
        if (v > max) return max;
        return v;
    }

    public static double sanitizeFiniteDouble(double v, double fallback) {
        return Double.isFinite(v) ? v : fallback;
    }

    public static double clampFiniteDouble(double v, double min, double max, double fallback) {
        if (!Double.isFinite(v)) {
            return fallback;
        }
        if (v < min) return min;
        if (v > max) return max;
        return v;
    }

    public static void writeFiniteFloat(DataOutput out, float v, float fallback) throws IOException {
        out.writeFloat(Float.isFinite(v) ? v : fallback);
    }

    public static float readFiniteFloat(DataInput inp, float fallback) throws IOException {
        float v = inp.readFloat();
        return Float.isFinite(v) ? v : fallback;
    }

    public static float readClampedFloat(DataInput inp, float min, float max, float fallback) throws IOException {
        return clampFiniteFloat(inp.readFloat(), min, max, fallback);
    }

    public static void writeFiniteDouble(DataOutput out, double v, double fallback) throws IOException {
        out.writeDouble(Double.isFinite(v) ? v : fallback);
    }

    public static double readFiniteDouble(DataInput inp, double fallback) throws IOException {
        double v = inp.readDouble();
        return Double.isFinite(v) ? v : fallback;
    }

    public static double readClampedDouble(DataInput inp, double min, double max, double fallback) throws IOException {
        return clampFiniteDouble(inp.readDouble(), min, max, fallback);
    }
}
