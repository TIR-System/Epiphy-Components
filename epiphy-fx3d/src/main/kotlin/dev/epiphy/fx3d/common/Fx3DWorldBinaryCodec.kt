// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.common

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * `epiphy-fx3d` 世界 3D 空间特效紧凑二进制帧编解码器（运行于 `epiphy:main` 子通道 `fx3d/s2c_world`）。
 *
 * 工作机制：
 * 1. 基于纯 JDK 字节流编码 [Fx3DWorldEnvelope]，消除过渡期 NBT 包装与反射访问开销；
 * 2. 对高频控制动作（`PATCH`、`DEACTIVATE`、`CLEAR`）走短帧分支，仅序列化寻址键、增量 `vars` 与可选坐标覆写；
 * 3. 解码侧校验魔数 `0x45504633`、协议版本及集合元素上限。
 *
 * 已知边界：
 * - 单字符串 UTF-8 长度上限为 32 KB，图元数上限受 [Fx3DWorldConstants.MAX_SHAPES_PER_ENVELOPE] 约束。
 */
object Fx3DWorldBinaryCodec {

    @JvmStatic
    fun encodeFrame(env: Fx3DWorldEnvelope): ByteArray {
        val baos = ByteArrayOutputStream(if (env.action == Fx3DWorldAction.PUSH) 384 else 96)
        DataOutputStream(baos).use { out ->
            out.writeInt(Fx3DWorldConstants.BINARY_MAGIC)
            out.writeByte(Fx3DWorldConstants.BINARY_VERSION)
            out.writeByte(env.action.code.toInt())
            out.writeUTF(env.namespace)
            out.writeUTF(env.group)
            out.writeUTF(env.slotId)
            out.writeUTF(env.key)
            out.writeByte(env.priority)

            when (env.action) {
                Fx3DWorldAction.CLEAR -> {
                    // 仅需寻址键与优先级门限
                }
                Fx3DWorldAction.DEACTIVATE -> {
                    out.writeInt(env.fadeOutMs)
                    out.writeBoolean(env.includeOnce)
                }
                Fx3DWorldAction.PATCH -> {
                    out.writeInt(env.activeHoldMs)
                    out.writeBoolean(env.hasWorldPos)
                    if (env.hasWorldPos) {
                        out.writeDouble(env.worldX)
                        out.writeDouble(env.worldY)
                        out.writeDouble(env.worldZ)
                    }
                    writeVars(out, env.vars)
                }
                Fx3DWorldAction.PUSH -> {
                    out.writeUTF(env.tier)
                    out.writeUTF(env.dimension)
                    out.writeBoolean(env.hasWorldPos)
                    if (env.hasWorldPos) {
                        out.writeDouble(env.worldX)
                        out.writeDouble(env.worldY)
                        out.writeDouble(env.worldZ)
                    }
                    out.writeUTF(env.followEntityUuid)
                    out.writeFloat(env.offsetX)
                    out.writeFloat(env.offsetY)
                    out.writeFloat(env.offsetZ)
                    out.writeByte(env.lifeMode.code.toInt())
                    out.writeInt(env.stayMs)
                    out.writeInt(env.activeHoldMs)
                    out.writeInt(env.fadeInMs)
                    out.writeInt(env.fadeOutMs)
                    out.writeFloat(env.maxDistance)
                    out.writeBoolean(env.restart)
                    out.writeInt(env.estimatedCost)
                    writeVars(out, env.vars)
                    writeTracks(out, env.tracks)
                    val shapes = env.shapes.take(Fx3DWorldConstants.MAX_SHAPES_PER_ENVELOPE)
                    out.writeShort(shapes.size)
                    for (s in shapes) {
                        writeShape(out, s)
                    }
                }
            }
        }
        return baos.toByteArray()
    }

    @JvmStatic
    fun decodeFrame(bytes: ByteArray): Fx3DWorldEnvelope {
        DataInputStream(ByteArrayInputStream(bytes)).use { inp ->
            val magic = inp.readInt()
            require(magic == Fx3DWorldConstants.BINARY_MAGIC) {
                "Invalid Fx3DWorld frame magic: 0x${magic.toUInt().toString(16)}"
            }
            val ver = inp.readByte().toInt()
            require(ver == Fx3DWorldConstants.BINARY_VERSION) {
                "Unsupported Fx3DWorld binary version: $ver"
            }
            val action = Fx3DWorldAction.fromCode(inp.readByte())
            val namespace = inp.readUTF()
            val group = inp.readUTF()
            val slotId = inp.readUTF()
            val key = inp.readUTF()
            val priority = inp.readByte().toInt().coerceIn(0, 10)

            return when (action) {
                Fx3DWorldAction.CLEAR -> Fx3DWorldEnvelope(
                    action = action,
                    namespace = namespace,
                    group = group,
                    slotId = slotId,
                    key = key,
                    priority = priority
                )
                Fx3DWorldAction.DEACTIVATE -> Fx3DWorldEnvelope(
                    action = action,
                    namespace = namespace,
                    group = group,
                    slotId = slotId,
                    key = key,
                    priority = priority,
                    fadeOutMs = inp.readInt().coerceIn(0, 60_000),
                    includeOnce = inp.readBoolean()
                )
                Fx3DWorldAction.PATCH -> {
                    val holdMs = inp.readInt().coerceIn(0, 3_600_000)
                    val hasPos = inp.readBoolean()
                    val wx = if (hasPos) inp.readDouble() else 0.0
                    val wy = if (hasPos) inp.readDouble() else 0.0
                    val wz = if (hasPos) inp.readDouble() else 0.0
                    val vars = readVars(inp)
                    Fx3DWorldEnvelope(
                        action = action,
                        namespace = namespace,
                        group = group,
                        slotId = slotId,
                        key = key,
                        priority = priority,
                        activeHoldMs = holdMs,
                        hasWorldPos = hasPos,
                        worldX = wx,
                        worldY = wy,
                        worldZ = wz,
                        vars = vars
                    )
                }
                Fx3DWorldAction.PUSH -> {
                    val tier = inp.readUTF()
                    val dim = inp.readUTF()
                    val hasPos = inp.readBoolean()
                    val wx = if (hasPos) inp.readDouble() else 0.0
                    val wy = if (hasPos) inp.readDouble() else 0.0
                    val wz = if (hasPos) inp.readDouble() else 0.0
                    val followUuid = inp.readUTF()
                    val ox = inp.readFloat()
                    val oy = inp.readFloat()
                    val oz = inp.readFloat()
                    val lifeMode = Fx3DWorldLifeMode.fromCode(inp.readByte())
                    val stayMs = inp.readInt().coerceIn(100, 3_600_000)
                    val holdMs = inp.readInt().coerceIn(100, 3_600_000)
                    val fadeInMs = inp.readInt().coerceIn(0, 60_000)
                    val fadeOutMs = inp.readInt().coerceIn(0, 60_000)
                    val maxDist = inp.readFloat().coerceIn(4f, 256f)
                    val restart = inp.readBoolean()
                    val cost = inp.readInt().coerceAtLeast(1)
                    val vars = readVars(inp)
                    val tracks = readTracks(inp)
                    val shapeCount = inp.readUnsignedShort().coerceIn(0, Fx3DWorldConstants.MAX_SHAPES_PER_ENVELOPE)
                    val shapes = ArrayList<Fx3DWorldShapeSpec>(shapeCount)
                    repeat(shapeCount) {
                        shapes.add(readShape(inp))
                    }
                    Fx3DWorldEnvelope(
                        action = action,
                        tier = tier,
                        namespace = namespace,
                        group = group,
                        slotId = slotId,
                        key = key,
                        dimension = dim,
                        hasWorldPos = hasPos,
                        worldX = wx,
                        worldY = wy,
                        worldZ = wz,
                        followEntityUuid = followUuid,
                        offsetX = ox,
                        offsetY = oy,
                        offsetZ = oz,
                        lifeMode = lifeMode,
                        stayMs = stayMs,
                        activeHoldMs = holdMs,
                        fadeInMs = fadeInMs,
                        fadeOutMs = fadeOutMs,
                        priority = priority,
                        maxDistance = maxDist,
                        restart = restart,
                        estimatedCost = cost,
                        vars = vars,
                        tracks = tracks,
                        shapes = shapes
                    )
                }
            }
        }
    }

    private fun writeVars(out: DataOutputStream, vars: Map<String, Fx3DVarValue>) {
        val entries = vars.entries.take(Fx3DWorldConstants.MAX_VARS_PER_ENVELOPE)
        out.writeShort(entries.size)
        for ((k, v) in entries) {
            out.writeUTF(k)
            when (v) {
                is Fx3DVarValue.Num -> {
                    out.writeByte(1)
                    out.writeDouble(v.value)
                }
                is Fx3DVarValue.Bool -> {
                    out.writeByte(2)
                    out.writeBoolean(v.value)
                }
                is Fx3DVarValue.Str -> {
                    out.writeByte(3)
                    out.writeUTF(v.value)
                }
            }
        }
    }

    private fun readVars(inp: DataInputStream): Map<String, Fx3DVarValue> {
        val count = inp.readUnsignedShort().coerceIn(0, Fx3DWorldConstants.MAX_VARS_PER_ENVELOPE)
        if (count == 0) return emptyMap()
        val out = LinkedHashMap<String, Fx3DVarValue>(count)
        repeat(count) {
            val k = inp.readUTF()
            val tag = inp.readByte().toInt()
            val v: Fx3DVarValue = when (tag) {
                1 -> Fx3DVarValue.Num(inp.readDouble())
                2 -> Fx3DVarValue.Bool(inp.readBoolean())
                else -> Fx3DVarValue.Str(inp.readUTF())
            }
            out[k] = v
        }
        return out
    }

    private fun writeTracks(out: DataOutputStream, tracks: Map<String, Fx3DTrackSpec>) {
        val entries = tracks.entries.take(Fx3DWorldConstants.MAX_TRACKS_PER_ENVELOPE)
        out.writeShort(entries.size)
        for ((k, spec) in entries) {
            out.writeUTF(k)
            when (spec) {
                is Fx3DTrackSpec.Lerp -> {
                    out.writeByte(1)
                    out.writeUTF(spec.sourceVar)
                    out.writeDouble(spec.durationMs)
                    out.writeUTF(spec.easing)
                }
                is Fx3DTrackSpec.Trail -> {
                    out.writeByte(2)
                    out.writeUTF(spec.sourceVar)
                    out.writeDouble(spec.delayMs)
                    out.writeDouble(spec.speedPerSec)
                }
                is Fx3DTrackSpec.Impulse -> {
                    out.writeByte(3)
                    out.writeUTF(spec.sourceVar)
                    out.writeDouble(spec.decayMs)
                }
            }
        }
    }

    private fun readTracks(inp: DataInputStream): Map<String, Fx3DTrackSpec> {
        val count = inp.readUnsignedShort().coerceIn(0, Fx3DWorldConstants.MAX_TRACKS_PER_ENVELOPE)
        if (count == 0) return emptyMap()
        val out = LinkedHashMap<String, Fx3DTrackSpec>(count)
        repeat(count) {
            val k = inp.readUTF()
            val spec: Fx3DTrackSpec = when (inp.readByte().toInt()) {
                2 -> Fx3DTrackSpec.Trail(inp.readUTF(), inp.readDouble(), inp.readDouble())
                3 -> Fx3DTrackSpec.Impulse(inp.readUTF(), inp.readDouble())
                else -> Fx3DTrackSpec.Lerp(inp.readUTF(), inp.readDouble(), inp.readUTF())
            }
            out[k] = spec
        }
        return out
    }

    private fun writeShape(out: DataOutputStream, s: Fx3DWorldShapeSpec) {
        out.writeUTF(s.id)
        out.writeByte(s.kind.code.toInt())
        out.writeFloat(s.radius)
        out.writeFloat(s.height)
        out.writeFloat(s.width)
        out.writeInt(s.colorRgb)
        out.writeFloat(s.alpha)
        out.writeFloat(s.speed)
        out.writeFloat(s.tiltXDeg)
        out.writeFloat(s.tiltYDeg)
        out.writeFloat(s.tiltZDeg)
        out.writeShort(s.segments)
        out.writeFloat(s.turns)
        out.writeFloat(s.offsetX)
        out.writeFloat(s.offsetY)
        out.writeFloat(s.offsetZ)
        out.writeUTF(s.texture)
        out.writeUTF(s.blendMode)
        out.writeBoolean(s.seeThrough)
        out.writeFloat(s.expandFromRatio)
        out.writeByte(s.polySides)
        out.writeByte(s.starStep)
        out.writeUTF(s.pointShape)
        out.writeByte(s.pointCount)
        out.writeInt(s.seed)
        out.writeUTF(s.radiusVar)
        out.writeUTF(s.alphaVar)
    }

    private fun readShape(inp: DataInputStream): Fx3DWorldShapeSpec = Fx3DWorldShapeSpec(
        id = inp.readUTF(),
        kind = Fx3DShapeKind.fromCode(inp.readByte()),
        radius = inp.readFloat(),
        height = inp.readFloat(),
        width = inp.readFloat(),
        colorRgb = inp.readInt(),
        alpha = inp.readFloat(),
        speed = inp.readFloat(),
        tiltXDeg = inp.readFloat(),
        tiltYDeg = inp.readFloat(),
        tiltZDeg = inp.readFloat(),
        segments = inp.readUnsignedShort().coerceIn(4, 64),
        turns = inp.readFloat(),
        offsetX = inp.readFloat(),
        offsetY = inp.readFloat(),
        offsetZ = inp.readFloat(),
        texture = inp.readUTF(),
        blendMode = inp.readUTF(),
        seeThrough = inp.readBoolean(),
        expandFromRatio = inp.readFloat(),
        polySides = inp.readByte().toInt().coerceIn(3, 24),
        starStep = inp.readByte().toInt().coerceIn(0, 11),
        pointShape = inp.readUTF(),
        pointCount = inp.readByte().toInt().coerceIn(1, 64),
        seed = inp.readInt(),
        radiusVar = inp.readUTF(),
        alphaVar = inp.readUTF()
    )
}
