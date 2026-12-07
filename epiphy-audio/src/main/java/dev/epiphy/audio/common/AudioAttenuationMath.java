// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.common;

/**
 * 空间声场距离衰减曲线与平滑淡入/淡出纯 Java 17 数学核（无 Minecraft 客户端类依赖，双端与单测可直接调用）。
 *
 * 工作机制：
 * - 支持 `LINEAR`（线性）、`SMOOTH`（三次 Hermite 平滑）、`CUTOFF`（半径内满音量、边界截断）、`FLAT`（2D 贴耳无距离衰减）四类衰减模型；
 * - 所有浮点输入均在入口校验有限性并钳制到安全范围，避免 `NaN` 污染 OpenAL 增益。
 *
 * 已知边界：
 * - 输出增益钳制在 `[0.0f, 2.0f]`，最终硬件响度受客户端 `MASTER * SoundSource` 乘子与 OpenAL 驱动限幅约束。
 */
public final class AudioAttenuationMath {
    public static final int FALLOFF_LINEAR = 0;
    public static final int FALLOFF_SMOOTH = 1;
    public static final int FALLOFF_CUTOFF = 2;
    public static final int FALLOFF_FLAT = 3;
    public static final int FALLOFF_CUSTOM = 4;

    private AudioAttenuationMath() {}

    /**
     * Parses a custom curve string (`"d0:g0,d1:g1,..."`) into `[distStops, gainStops]` sorted by distance.
     */
    public static float[][] parseCustomCurve(String raw) {
        if (raw == null || raw.isBlank()) {
            return defaultCustomCurve();
        }
        String body = raw.trim();
        if (body.startsWith("custom:")) {
            body = body.substring("custom:".length()).trim();
        }
        String[] parts = body.split("[,;\\s]+");
        float[] tmpD = new float[8];
        float[] tmpG = new float[8];
        int count = 0;
        for (String token : parts) {
            if (token == null || token.isEmpty() || count >= 8) continue;
            int sep = token.indexOf(':');
            if (sep <= 0 || sep >= token.length() - 1) continue;
            try {
                float d = Float.parseFloat(token.substring(0, sep));
                float g = Float.parseFloat(token.substring(sep + 1));
                if (!Float.isFinite(d) || !Float.isFinite(g)) continue;
                tmpD[count] = Math.max(0.0f, Math.min(1.0f, d));
                tmpG[count] = Math.max(0.0f, Math.min(2.0f, g));
                count++;
            } catch (NumberFormatException ignored) {
            }
        }
        if (count < 2) {
            return defaultCustomCurve();
        }
        for (int i = 1; i < count; i++) {
            float kd = tmpD[i];
            float kg = tmpG[i];
            int j = i - 1;
            while (j >= 0 && tmpD[j] > kd) {
                tmpD[j + 1] = tmpD[j];
                tmpG[j + 1] = tmpG[j];
                j--;
            }
            tmpD[j + 1] = kd;
            tmpG[j + 1] = kg;
        }
        float[] distStops = new float[count];
        float[] gainStops = new float[count];
        System.arraycopy(tmpD, 0, distStops, 0, count);
        System.arraycopy(tmpG, 0, gainStops, 0, count);
        return new float[][] { distStops, gainStops };
    }

    private static float[][] defaultCustomCurve() {
        return new float[][] {
            new float[] { 0.0f, 0.35f, 0.7f, 1.0f },
            new float[] { 1.0f, 0.85f, 0.35f, 0.0f }
        };
    }

    /**
     * Evaluates a piecewise-linear custom distance curve allowing rear points to exceed front points.
     */
    public static float computeCustomCurveFactor(
        double distance,
        double range,
        float[] distStops,
        float[] gainStops
    ) {
        if (range <= 1.0e-4 || !Double.isFinite(range)) return 0.0f;
        if (!Double.isFinite(distance) || distance >= range) return 0.0f;
        if (distStops == null || gainStops == null || distStops.length == 0 || distStops.length != gainStops.length) {
            return computeDistanceFactor(distance, range, FALLOFF_SMOOTH);
        }
        float t = distance <= 0.0 ? 0.0f : (float) Math.min(1.0, distance / range);
        int last = distStops.length - 1;
        if (t <= distStops[0]) {
            return clampGain(gainStops[0]);
        }
        if (t >= distStops[last]) {
            return clampGain(gainStops[last]);
        }
        for (int i = 0; i < last; i++) {
            float d0 = distStops[i];
            float d1 = distStops[i + 1];
            if (t <= d1) {
                float span = d1 - d0;
                if (span <= 1.0e-5f) {
                    return clampGain(gainStops[i + 1]);
                }
                float alpha = (t - d0) / span;
                return clampGain(gainStops[i] + (gainStops[i + 1] - gainStops[i]) * alpha);
            }
        }
        return clampGain(gainStops[last]);
    }

    private static float clampGain(float g) {
        if (!Float.isFinite(g) || g <= 0.0f) return 0.0f;
        return Math.min(2.0f, g);
    }

    public static float computeDistanceFactor(double distance, double range, int falloffCode) {
        if (falloffCode == FALLOFF_FLAT) {
            return 1.0f;
        }
        if (!Double.isFinite(distance) || !Double.isFinite(range) || range <= 0.0) {
            return 0.0f;
        }
        if (distance <= 0.0) {
            return 1.0f;
        }
        if (distance >= range) {
            return 0.0f;
        }
        if (falloffCode == FALLOFF_CUTOFF) {
            return 1.0f;
        }
        double t = 1.0 - (distance / range);
        if (falloffCode == FALLOFF_SMOOTH) {
            // 3t^2 - 2t^3 Hermite 平滑曲线
            return (float) (t * t * (3.0 - 2.0 * t));
        }
        return (float) t;
    }

    public static float computeFadeFactor(long elapsedMs, int fadeInMs, long fadeOutRemainingMs, int fadeOutTotalMs) {
        float factor = 1.0f;
        if (fadeInMs > 0 && elapsedMs < fadeInMs) {
            float t = Math.max(0.0f, Math.min(1.0f, (float) elapsedMs / (float) fadeInMs));
            factor *= t;
        }
        if (fadeOutTotalMs > 0 && fadeOutRemainingMs >= 0L) {
            float tOut = Math.max(0.0f, Math.min(1.0f, (float) fadeOutRemainingMs / (float) fadeOutTotalMs));
            factor *= tOut;
        }
        return factor;
    }

    public static float computeEffectiveGain(
        float baseVolume,
        double distance,
        double range,
        int falloffCode,
        float fadeFactor
    ) {
        return computeEffectiveGain(baseVolume, distance, range, falloffCode, fadeFactor, null, null);
    }

    public static float computeEffectiveGain(
        float baseVolume,
        double distance,
        double range,
        int falloffCode,
        float fadeFactor,
        float[] customDistStops,
        float[] customGainStops
    ) {
        if (!Float.isFinite(baseVolume) || baseVolume <= 0.0f || !Float.isFinite(fadeFactor) || fadeFactor <= 0.0f) {
            return 0.0f;
        }
        float distFactor = falloffCode == FALLOFF_CUSTOM
            ? computeCustomCurveFactor(distance, range, customDistStops, customGainStops)
            : computeDistanceFactor(distance, range, falloffCode);
        float raw = baseVolume * distFactor * fadeFactor;
        if (!Float.isFinite(raw) || raw <= 0.0f) return 0.0f;
        return Math.min(2.0f, raw);
    }

    public static float smoothApproach(float current, float target, float alpha) {
        if (!Float.isFinite(current)) return Float.isFinite(target) ? target : 0.0f;
        if (!Float.isFinite(target)) return current;
        float a = Math.max(0.0f, Math.min(1.0f, alpha));
        return current + (target - current) * a;
    }
}
