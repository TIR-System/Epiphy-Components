// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.track

import dev.epiphy.api.io.BinaryWire
import dev.epiphy.api.v7.V7TypedValue
import java.io.DataInput
import java.io.DataOutput
import java.util.Locale

/**
 * 跨模块共享的声明式状态变量值模型（供 `epiphy-surface2d` 与 `epiphy-fx3d` 统一复用，消除重复定义）。
 *
 * 已知边界：
 * - 数值通道 `Num` 仅接受有限双精度浮点数，非有限输入在构造或解码阶段自动拒绝或回退为 `0.0`；
 * - 文本通道 `Text` 在二进制线路上受 `MAX_VAR_TEXT_CHARS` 长度上限约束。
 */
sealed interface SceneVarValue {
    data class Num(val value: Double) : SceneVarValue {
        init {
            require(value.isFinite()) { "SceneVarValue.Num must be finite, got $value" }
        }
    }

    data class Flag(val value: Boolean) : SceneVarValue

    data class Text(val value: String) : SceneVarValue

    fun asDoubleOr(fallback: Double = 0.0): Double = when (this) {
        is Num -> if (value.isFinite()) value else fallback
        is Flag -> if (value) 1.0 else 0.0
        is Text -> value.toDoubleOrNull()?.takeIf { it.isFinite() } ?: fallback
    }

    fun asText(): String = when (this) {
        is Text -> value
        is Flag -> value.toString()
        is Num -> if (value == value.toLong().toDouble()) value.toLong().toString() else value.toString()
    }

    companion object {
        const val MAX_VAR_KEY_CHARS: Int = 96
        const val MAX_VAR_TEXT_CHARS: Int = 512

        @JvmStatic
        fun fromAnyOrNull(raw: Any?): SceneVarValue? = when (raw) {
            null -> null
            is SceneVarValue -> raw
            is Boolean -> Flag(raw)
            is Number -> {
                val d = raw.toDouble()
                if (d.isFinite()) Num(d) else null
            }
            is V7TypedValue.Scalar -> Num(raw.value)
            is V7TypedValue.WorldLength -> Num(raw.blocks)
            is V7TypedValue.Angle -> Num(raw.toDegrees())
            is V7TypedValue.Duration -> Num(raw.millis)
            is V7TypedValue.AngularRate -> Num(raw.toDegPerSec())
            is V7TypedValue.Color -> Num((raw.argb and 0xFFFFFF).toDouble())
            is V7TypedValue.Flag -> Flag(raw.value)
            is V7TypedValue.Text -> Text(BinaryWire.truncateAtCodePointBoundary(raw.value, MAX_VAR_TEXT_CHARS))
            is CharSequence -> Text(BinaryWire.truncateAtCodePointBoundary(raw.toString(), MAX_VAR_TEXT_CHARS))
            else -> null
        }

        @JvmStatic
        fun parseVarsMap(raw: Any?, maxEntries: Int = 64): Map<String, SceneVarValue> {
            val map = raw as? Map<*, *> ?: return emptyMap()
            if (map.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, SceneVarValue>()
            for ((rk, rv) in map) {
                if (out.size >= maxEntries) break
                val key = rk?.toString()?.trim().orEmpty()
                if (key.isEmpty() || key.length > MAX_VAR_KEY_CHARS) continue
                val parsed = fromAnyOrNull(rv) ?: continue
                out[key] = parsed
            }
            return out
        }

        @JvmStatic
        fun writeVarsMap(out: DataOutput, vars: Map<String, SceneVarValue>, maxEntries: Int = 64) {
            val count = vars.size.coerceAtMost(maxEntries)
            out.writeShort(count)
            var written = 0
            for ((k, v) in vars) {
                if (written >= count) break
                BinaryWire.writeBoundedUtf8(out, k, MAX_VAR_KEY_CHARS)
                when (v) {
                    is Num -> {
                        out.writeByte(0)
                        BinaryWire.writeFiniteDouble(out, v.value, 0.0)
                    }
                    is Flag -> {
                        out.writeByte(1)
                        out.writeBoolean(v.value)
                    }
                    is Text -> {
                        out.writeByte(2)
                        BinaryWire.writeBoundedUtf8(out, v.value, MAX_VAR_TEXT_CHARS)
                    }
                }
                written++
            }
        }

        @JvmStatic
        fun readVarsMap(inp: DataInput, maxEntries: Int = 64): Map<String, SceneVarValue> {
            val count = inp.readUnsignedShort().coerceAtMost(maxEntries)
            if (count == 0) return emptyMap()
            val out = LinkedHashMap<String, SceneVarValue>(count)
            repeat(count) {
                val k = BinaryWire.readBoundedUtf8(inp, MAX_VAR_KEY_CHARS * 4)
                val tag = inp.readUnsignedByte()
                val value = when (tag) {
                    0 -> Num(BinaryWire.readFiniteDouble(inp, 0.0))
                    1 -> Flag(inp.readBoolean())
                    else -> Text(BinaryWire.readBoundedUtf8(inp, MAX_VAR_TEXT_CHARS * 4))
                }
                if (k.isNotEmpty()) {
                    out[k] = value
                }
            }
            return out
        }
    }
}

/**
 * 跨模块共享的平滑状态通道规格（强类型持有 [TrackInterpolator.Mode] 与 [TrackInterpolator.Easing]）。
 */
data class SceneTrackSpec(
    val channelName: String,
    val sourceVar: String,
    val mode: TrackInterpolator.Mode = TrackInterpolator.Mode.LERP,
    val durationMs: Double = 220.0,
    val delayMs: Double = 320.0,
    val speedPerSec: Double = 1.35,
    val easing: TrackInterpolator.Easing = TrackInterpolator.Easing.OUT_CUBIC
) {
    fun toChannelState(initialValue: Double): TrackInterpolator.ChannelState =
        TrackInterpolator.ChannelState(
            channelName,
            mode,
            durationMs,
            delayMs,
            speedPerSec,
            easing,
            if (initialValue.isFinite()) initialValue else 0.0
        )

    companion object {
        @JvmStatic
        fun parseEasing(raw: Any?, fallback: TrackInterpolator.Easing = TrackInterpolator.Easing.OUT_CUBIC): TrackInterpolator.Easing {
            val s = raw?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return when (s) {
                "linear" -> TrackInterpolator.Easing.LINEAR
                "out_quad", "outquad", "quad" -> TrackInterpolator.Easing.OUT_QUAD
                "out_cubic", "outcubic", "cubic", "" -> TrackInterpolator.Easing.OUT_CUBIC
                else -> fallback
            }
        }

        @JvmStatic
        fun parseMode(raw: Any?, fallback: TrackInterpolator.Mode = TrackInterpolator.Mode.LERP): TrackInterpolator.Mode {
            val s = raw?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return when (s) {
                "trail" -> TrackInterpolator.Mode.TRAIL
                "impulse" -> TrackInterpolator.Mode.IMPULSE
                "lerp", "" -> TrackInterpolator.Mode.LERP
                else -> fallback
            }
        }

        @JvmStatic
        fun parseTracksList(raw: Any?, maxTracks: Int = 32): List<SceneTrackSpec> {
            val map = raw as? Map<*, *> ?: return emptyList()
            if (map.isEmpty()) return emptyList()
            val out = ArrayList<SceneTrackSpec>(minOf(map.size, maxTracks))
            for ((rk, rv) in map) {
                if (out.size >= maxTracks) break
                val chName = rk?.toString()?.trim().orEmpty()
                if (chName.isEmpty() || chName.length > 96) continue
                val specMap = rv as? Map<*, *> ?: continue
                val rawFrom = (specMap["from"] ?: specMap["source"] ?: specMap["onChange"])?.toString()?.trim().orEmpty()
                val sourceVar = rawFrom.removePrefix("\$vars.").removePrefix("vars.").removePrefix("\$").trim().ifEmpty { chName }
                val inferredMode = specMap["mode"] ?: when {
                    specMap.containsKey("onChange") || specMap.containsKey("decayMs") -> "impulse"
                    specMap.containsKey("delayMs") && !specMap.containsKey("durationMs") -> "trail"
                    else -> "lerp"
                }
                val durRaw = (specMap["durationMs"] as? Number ?: specMap["decayMs"] as? Number)?.toDouble()
                val dur = durRaw?.let {
                    BinaryWire.clampFiniteDouble(it, 1.0, 60_000.0, 220.0)
                } ?: 220.0
                val delay = (specMap["delayMs"] as? Number)?.toDouble()?.let {
                    BinaryWire.clampFiniteDouble(it, 0.0, 60_000.0, 320.0)
                } ?: 320.0
                val speed = (specMap["speed"] as? Number ?: specMap["speedPerSec"] as? Number)?.toDouble()?.let {
                    BinaryWire.clampFiniteDouble(it, 0.01, 100.0, 1.35)
                } ?: 1.35
                out.add(
                    SceneTrackSpec(
                        channelName = chName,
                        sourceVar = sourceVar,
                        mode = parseMode(inferredMode),
                        durationMs = dur,
                        delayMs = delay,
                        speedPerSec = speed,
                        easing = parseEasing(specMap["easing"])
                    )
                )
            }
            return out
        }

        /**
         * 为活跃实例预构建 `sourceVar -> List<channelName>` 反向索引，使增量 `PATCH` 更新轨道目标降为 `O(1)` 键查找。
         */
        @JvmStatic
        fun buildSourceVarIndex(tracks: List<SceneTrackSpec>): Map<String, List<String>> {
            if (tracks.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, MutableList<String>>()
            for (t in tracks) {
                out.computeIfAbsent(t.sourceVar) { ArrayList(2) }.add(t.channelName)
            }
            return out
        }

        @JvmStatic
        fun writeTracksList(out: DataOutput, tracks: List<SceneTrackSpec>, maxTracks: Int = 32) {
            val count = tracks.size.coerceAtMost(maxTracks)
            out.writeShort(count)
            for (i in 0 until count) {
                val t = tracks[i]
                BinaryWire.writeBoundedUtf8(out, t.channelName, 96)
                BinaryWire.writeBoundedUtf8(out, t.sourceVar, 96)
                out.writeByte(t.mode.ordinal)
                BinaryWire.writeFiniteDouble(out, t.durationMs, 220.0)
                BinaryWire.writeFiniteDouble(out, t.delayMs, 320.0)
                BinaryWire.writeFiniteDouble(out, t.speedPerSec, 1.35)
                out.writeByte(t.easing.ordinal)
            }
        }

        @JvmStatic
        fun readTracksList(inp: DataInput, maxTracks: Int = 32): List<SceneTrackSpec> {
            val count = inp.readUnsignedShort().coerceAtMost(maxTracks)
            if (count == 0) return emptyList()
            val modes = TrackInterpolator.Mode.entries
            val easings = TrackInterpolator.Easing.entries
            val out = ArrayList<SceneTrackSpec>(count)
            repeat(count) {
                val chName = BinaryWire.readBoundedUtf8(inp, 384)
                val srcVar = BinaryWire.readBoundedUtf8(inp, 384)
                val modeOrd = inp.readUnsignedByte()
                val dur = BinaryWire.readClampedDouble(inp, 1.0, 60_000.0, 220.0)
                val delay = BinaryWire.readClampedDouble(inp, 0.0, 60_000.0, 320.0)
                val speed = BinaryWire.readClampedDouble(inp, 0.01, 100.0, 1.35)
                val easeOrd = inp.readUnsignedByte()
                if (chName.isNotEmpty() && srcVar.isNotEmpty()) {
                    out.add(
                        SceneTrackSpec(
                            channelName = chName,
                            sourceVar = srcVar,
                            mode = modes.getOrElse(modeOrd) { TrackInterpolator.Mode.LERP },
                            durationMs = dur,
                            delayMs = delay,
                            speedPerSec = speed,
                            easing = easings.getOrElse(easeOrd) { TrackInterpolator.Easing.OUT_CUBIC }
                        )
                    )
                }
            }
            return out
        }
    }
}

/**
 * 面向客户端活跃场景实例（`Surface2DClientEngine` 与 `Fx3DWorldClientEngine`）共享的状态变量表与平滑轨道联动容器。
 *
 * 工作机制与已知边界：
 * - 维护 `vars` 当前快照与 `sourceVar -> List<SceneTrackSpec>` 反向索引，使增量 `PATCH` 更新为 `O(1)` 键查找；
 * - 同时支持数值通道平滑过渡（`LERP` / `TRAIL`）以及监听 `SceneVarValue.Text` 文本变迁触发的脉冲累加（`IMPULSE`）；
 * - 已知边界：非线程安全，随宿主场景实例归属客户端主渲染线程读写。
 */
class SceneVarTrackState(
    initialVars: Map<String, SceneVarValue> = emptyMap(),
    initialSpecs: List<SceneTrackSpec> = emptyList()
) {
    val vars: LinkedHashMap<String, SceneVarValue> = LinkedHashMap(initialVars)
    val tracks: TrackInterpolator = TrackInterpolator()
    private var specsBySourceVar: Map<String, List<SceneTrackSpec>> = emptyMap()
    private var textImpulseSeq: Double = 0.0

    init {
        rebuildTracks(initialSpecs)
    }

    fun rebuildTracks(specs: List<SceneTrackSpec>) {
        if (specs.isEmpty()) {
            specsBySourceVar = emptyMap()
            return
        }
        val grouped = LinkedHashMap<String, MutableList<SceneTrackSpec>>()
        for (spec in specs) {
            grouped.getOrPut(spec.sourceVar) { ArrayList(2) }.add(spec)
            val initVal = if (spec.mode == TrackInterpolator.Mode.IMPULSE) {
                0.0
            } else {
                vars[spec.sourceVar]?.asDoubleOr(0.0) ?: 0.0
            }
            tracks.defineChannel(spec.toChannelState(initVal))
        }
        specsBySourceVar = grouped
    }

    fun applyVarPatch(incomingVars: Map<String, SceneVarValue>): Boolean {
        if (incomingVars.isEmpty()) return false
        var mutated = false
        for ((k, v) in incomingVars) {
            val prev = vars.put(k, v)
            if (prev == v) continue
            mutated = true
            val linked = specsBySourceVar[k] ?: continue
            for (spec in linked) {
                if (spec.mode == TrackInterpolator.Mode.IMPULSE && v is SceneVarValue.Text) {
                    textImpulseSeq += 1.0
                    tracks.updateTarget(spec.channelName, textImpulseSeq)
                } else {
                    tracks.updateTarget(spec.channelName, v.asDoubleOr(0.0))
                }
            }
        }
        return mutated
    }

    fun readFloatOr(name: String, fallback: Float): Float {
        if (name.isEmpty()) return fallback
        val trVal = tracks.getValue(name, Double.NaN)
        if (trVal.isFinite()) return trVal.toFloat()
        return vars[name]?.asDoubleOr(fallback.toDouble())?.toFloat() ?: fallback
    }
}
