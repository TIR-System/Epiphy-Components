// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.track

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * 声明式状态通道插值器（对齐 `PROTO v6` 的 `tracks` 机制：`lerp` / `trail` / `impulse`）。
 *
 * 工作机制：
 * - 接收单调时钟毫秒读数 `nowMs`，将单步时间增量钳制在 `[0.0, 100.0]` ms 范围内，避免游戏窗口失焦或短时卡顿恢复瞬间导致延迟拖影条直接跳变；
 * - 所有状态均保存在紧凑可复用实例内，每帧 `step(nowMs)` 更新不分配新对象。
 *
 * 已知边界：
 * - 非线程安全，单个插值组实例应归属同一逻辑/渲染线程（如客户端主渲染线程）访问。
 */
class TrackInterpolator {

    enum class Mode {
        LERP,
        TRAIL,
        IMPULSE
    }

    enum class Easing {
        LINEAR,
        OUT_QUAD,
        OUT_CUBIC;

        fun apply(t: Double): Double {
            val u = t.coerceIn(0.0, 1.0)
            return when (this) {
                LINEAR -> u
                OUT_QUAD -> 1.0 - (1.0 - u) * (1.0 - u)
                OUT_CUBIC -> {
                    val inv = 1.0 - u
                    1.0 - inv * inv * inv
                }
            }
        }
    }

    class ChannelState(
        val name: String,
        val mode: Mode,
        val durationMs: Double = 220.0,
        val delayMs: Double = 320.0,
        val speedPerSec: Double = 1.35,
        val easing: Easing = Easing.OUT_CUBIC,
        initialValue: Double = 0.0
    ) {
        var target: Double = initialValue
            private set
        var current: Double = initialValue
            private set

        // lerp 内部状态
        private var startVal: Double = initialValue
        private var elapsedMs: Double = durationMs

        // trail 内部状态
        private var holdRemainingMs: Double = 0.0

        // impulse 内部状态
        private var impulseAmplitude: Double = 0.0
        private var impulseElapsedMs: Double = 0.0

        fun setTarget(newTarget: Double) {
            if (!newTarget.isFinite()) return
            val delta = newTarget - target
            if (abs(delta) <= 1e-7) return

            when (mode) {
                Mode.LERP -> {
                    startVal = current
                    target = newTarget
                    elapsedMs = 0.0
                }
                Mode.TRAIL -> {
                    if (newTarget < current) {
                        if (holdRemainingMs <= 0.0 && abs(current - target) <= 1e-4) {
                            holdRemainingMs = max(0.0, delayMs)
                        }
                    } else {
                        // 目标值回升时立即贴合新上界，不产生反向滞后空洞
                        current = newTarget
                        holdRemainingMs = 0.0
                    }
                    target = newTarget
                }
                Mode.IMPULSE -> {
                    target = newTarget
                    impulseAmplitude = min(1.0, impulseAmplitude * 0.35 + min(1.0, abs(delta) * 4.0).coerceAtLeast(0.45))
                    current = impulseAmplitude
                    impulseElapsedMs = 0.0
                }
            }
        }

        internal fun advance(clampedDtMs: Double) {
            if (clampedDtMs <= 0.0) return
            when (mode) {
                Mode.LERP -> {
                    val dur = max(1.0, durationMs)
                    if (elapsedMs < dur) {
                        elapsedMs = min(dur, elapsedMs + clampedDtMs)
                        val k = easing.apply(elapsedMs / dur)
                        current = startVal + (target - startVal) * k
                    } else {
                        current = target
                    }
                }
                Mode.TRAIL -> {
                    if (current > target) {
                        var remDt = clampedDtMs
                        if (holdRemainingMs > 0.0) {
                            val consumed = min(holdRemainingMs, remDt)
                            holdRemainingMs -= consumed
                            remDt -= consumed
                        }
                        if (remDt > 0.0) {
                            val step = max(0.01, speedPerSec) * (remDt * 0.001)
                            current = max(target, current - step)
                        }
                    } else {
                        current = target
                    }
                }
                Mode.IMPULSE -> {
                    if (impulseAmplitude <= 1e-4) {
                        impulseAmplitude = 0.0
                        current = 0.0
                        return
                    }
                    impulseElapsedMs += clampedDtMs
                    val dur = max(40.0, durationMs)
                    if (impulseElapsedMs >= dur) {
                        impulseAmplitude = 0.0
                        current = 0.0
                    } else {
                        val decay = exp(-4.5 * (impulseElapsedMs / dur))
                        val osc = abs(cos(impulseElapsedMs * 0.035))
                        current = impulseAmplitude * decay * (0.65 + 0.35 * osc)
                    }
                }
            }
        }
    }

    private val channels = LinkedHashMap<String, ChannelState>()
    private var lastStepMs: Double = Double.NaN

    fun defineChannel(state: ChannelState) {
        channels[state.name] = state
    }

    fun updateTarget(name: String, newTarget: Double) {
        channels[name]?.setTarget(newTarget)
    }

    fun step(monotonicNowMs: Double) {
        if (!monotonicNowMs.isFinite()) return
        val dtMs = if (lastStepMs.isNaN()) {
            0.0
        } else {
            (monotonicNowMs - lastStepMs).coerceIn(0.0, MAX_FRAME_DT_MS)
        }
        lastStepMs = monotonicNowMs
        if (dtMs <= 0.0) return
        for (ch in channels.values) {
            ch.advance(dtMs)
        }
    }

    fun getValue(name: String, fallback: Double = 0.0): Double =
        channels[name]?.current ?: fallback

    companion object {
        /** 单帧最大时间步长钳制（100ms），防止失焦恢复或长 GC 暂停瞬间跳过平滑过渡。 */
        const val MAX_FRAME_DT_MS: Double = 100.0
    }
}
