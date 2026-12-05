// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.track;

import java.util.LinkedHashMap;
import java.util.Objects;

/**
 * 声明式状态通道插值器（对齐原生 {@code V7} 场景的 {@code tracks} 机制：{@code lerp} / {@code trail} / {@code impulse}）。
 *
 * <p>工作机制：
 * <ul>
 *   <li>接收单调时钟毫秒读数 {@code monotonicNowMs}，将单帧时间增量钳制在 {@code [0.0, 100.0]} ms 区间内，
 *       避免窗口失焦或短时卡顿恢复瞬间导致延迟拖影直接跳变；</li>
 *   <li>通道状态就地更新，每帧 {@link #step(double)} 不分配临时对象。</li>
 * </ul>
 *
 * <p>已知边界：
 * <ul>
 *   <li>非线程安全，单个插值组实例应归属同一逻辑或渲染线程访问。</li>
 * </ul>
 */
public final class TrackInterpolator {

    /** 单帧最大时间步长钳制（100ms），防止失焦恢复或长暂停瞬间跳过平滑过渡。 */
    public static final double MAX_FRAME_DT_MS = 100.0;

    public enum Mode {
        LERP,
        TRAIL,
        IMPULSE
    }

    public enum Easing {
        LINEAR,
        OUT_QUAD,
        OUT_CUBIC;

        public double apply(double t) {
            double u = Math.max(0.0, Math.min(1.0, t));
            return switch (this) {
                case LINEAR -> u;
                case OUT_QUAD -> {
                    double inv = 1.0 - u;
                    yield 1.0 - inv * inv;
                }
                case OUT_CUBIC -> {
                    double inv = 1.0 - u;
                    yield 1.0 - inv * inv * inv;
                }
            };
        }
    }

    public static final class ChannelState {
        private final String name;
        private final Mode mode;
        private final double durationMs;
        private final double delayMs;
        private final double speedPerSec;
        private final Easing easing;

        private double target;
        private double current;
        private double startVal;
        private double elapsedMs;
        private double holdRemainingMs;
        private double impulseAmplitude;
        private double impulseElapsedMs;

        public ChannelState(
                String name,
                Mode mode,
                double durationMs,
                double delayMs,
                double speedPerSec,
                Easing easing,
                double initialValue
        ) {
            this.name = Objects.requireNonNull(name, "name");
            this.mode = Objects.requireNonNull(mode, "mode");
            this.durationMs = durationMs;
            this.delayMs = delayMs;
            this.speedPerSec = speedPerSec;
            this.easing = easing != null ? easing : Easing.OUT_CUBIC;
            this.target = initialValue;
            this.current = initialValue;
            this.startVal = initialValue;
            this.elapsedMs = durationMs;
        }

        public static ChannelState lerp(String name, double durationMs, Easing easing, double initialValue) {
            return new ChannelState(name, Mode.LERP, durationMs, 320.0, 1.35, easing, initialValue);
        }

        public static ChannelState trail(String name, double delayMs, double speedPerSec, double initialValue) {
            return new ChannelState(name, Mode.TRAIL, 220.0, delayMs, speedPerSec, Easing.OUT_CUBIC, initialValue);
        }

        public static ChannelState impulse(String name, double durationMs, double initialValue) {
            return new ChannelState(name, Mode.IMPULSE, durationMs, 320.0, 1.35, Easing.OUT_CUBIC, initialValue);
        }

        public String getName() {
            return name;
        }

        public Mode getMode() {
            return mode;
        }

        public double getDurationMs() {
            return durationMs;
        }

        public double getDelayMs() {
            return delayMs;
        }

        public double getSpeedPerSec() {
            return speedPerSec;
        }

        public Easing getEasing() {
            return easing;
        }

        public double getTarget() {
            return target;
        }

        public double getCurrent() {
            return current;
        }

        public void setTarget(double newTarget) {
            if (!Double.isFinite(newTarget)) {
                return;
            }
            double delta = newTarget - target;
            if (Math.abs(delta) <= 1e-7) {
                return;
            }
            switch (mode) {
                case LERP -> {
                    startVal = current;
                    target = newTarget;
                    elapsedMs = 0.0;
                }
                case TRAIL -> {
                    if (newTarget < current) {
                        if (holdRemainingMs <= 0.0 && Math.abs(current - target) <= 1e-4) {
                            holdRemainingMs = Math.max(0.0, delayMs);
                        }
                    } else {
                        current = newTarget;
                        holdRemainingMs = 0.0;
                    }
                    target = newTarget;
                }
                case IMPULSE -> {
                    target = newTarget;
                    double boost = Math.max(0.45, Math.min(1.0, Math.abs(delta) * 4.0));
                    impulseAmplitude = Math.min(1.0, impulseAmplitude * 0.35 + boost);
                    current = impulseAmplitude;
                    impulseElapsedMs = 0.0;
                }
            }
        }

        void advance(double clampedDtMs) {
            if (clampedDtMs <= 0.0) {
                return;
            }
            switch (mode) {
                case LERP -> {
                    double dur = Math.max(1.0, durationMs);
                    if (elapsedMs < dur) {
                        elapsedMs = Math.min(dur, elapsedMs + clampedDtMs);
                        double k = easing.apply(elapsedMs / dur);
                        current = startVal + (target - startVal) * k;
                    } else {
                        current = target;
                    }
                }
                case TRAIL -> {
                    if (current > target) {
                        double remDt = clampedDtMs;
                        if (holdRemainingMs > 0.0) {
                            double consumed = Math.min(holdRemainingMs, remDt);
                            holdRemainingMs -= consumed;
                            remDt -= consumed;
                        }
                        if (remDt > 0.0) {
                            double step = Math.max(0.01, speedPerSec) * (remDt * 0.001);
                            current = Math.max(target, current - step);
                        }
                    } else {
                        current = target;
                    }
                }
                case IMPULSE -> {
                    if (impulseAmplitude <= 1e-4) {
                        impulseAmplitude = 0.0;
                        current = 0.0;
                        return;
                    }
                    impulseElapsedMs += clampedDtMs;
                    double dur = Math.max(40.0, durationMs);
                    if (impulseElapsedMs >= dur) {
                        impulseAmplitude = 0.0;
                        current = 0.0;
                    } else {
                        double decay = Math.exp(-4.5 * (impulseElapsedMs / dur));
                        double osc = Math.abs(Math.cos(impulseElapsedMs * 0.035));
                        current = impulseAmplitude * decay * (0.65 + 0.35 * osc);
                    }
                }
            }
        }
    }

    private final LinkedHashMap<String, ChannelState> channels = new LinkedHashMap<>();
    private double lastStepMs = Double.NaN;

    public void defineChannel(ChannelState state) {
        if (state != null) {
            channels.put(state.getName(), state);
        }
    }

    public void updateTarget(String name, double newTarget) {
        ChannelState ch = channels.get(name);
        if (ch != null) {
            ch.setTarget(newTarget);
        }
    }

    public void step(double monotonicNowMs) {
        if (!Double.isFinite(monotonicNowMs)) {
            return;
        }
        double dtMs;
        if (Double.isNaN(lastStepMs)) {
            dtMs = 0.0;
        } else {
            dtMs = Math.max(0.0, Math.min(MAX_FRAME_DT_MS, monotonicNowMs - lastStepMs));
        }
        lastStepMs = monotonicNowMs;
        if (dtMs <= 0.0) {
            return;
        }
        for (ChannelState ch : channels.values()) {
            ch.advance(dtMs);
        }
    }

    public double getValue(String name) {
        return getValue(name, 0.0);
    }

    public double getValue(String name, double fallback) {
        ChannelState ch = channels.get(name);
        return ch != null ? ch.getCurrent() : fallback;
    }

    public boolean removeChannel(String name) {
        return channels.remove(name) != null;
    }

    public int channelCount() {
        return channels.size();
    }
}
