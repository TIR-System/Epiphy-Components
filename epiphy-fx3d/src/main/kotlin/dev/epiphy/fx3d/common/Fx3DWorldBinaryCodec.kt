// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.common

import dev.epiphy.api.io.BinaryWire
import dev.epiphy.api.track.SceneTrackSpec
import dev.epiphy.api.track.SceneVarValue
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * `epiphy-fx3d` 世界 3D 空间特效紧凑二进制帧编解码器（运行于 `epiphy:main` 子通道 `fx3d/s2c_world`）。
 *
 * 原生化安全改进：
 * 1. 所有字符串与浮点数全部经由 [BinaryWire] 读写，避免 `writeUTF` 超过 65535 字节抛异常以及 `Float.NaN.coerceIn` 原样透传 `NaN` 的问题；
 * 2. 变量与插值轨道复用 [SceneVarValue] 与 [SceneTrackSpec] 二进制协议；[Fx3DBlendMode] 与 [PointInstanceShape] 以单字节枚举编码传输。
 *
 * 已知边界：
 * - 单字段字符串 UTF-8 字节上限受 `BinaryWire.readBoundedUtf8` 有界检查保护，超限报文立即抛错丢弃。
 */
object Fx3DWorldBinaryCodec {

    fun encodeFrame(env: Fx3DWorldEnvelope): ByteArray {
        val baos = ByteArrayOutputStream(if (env.action == Fx3DWorldAction.PUSH) 384 else 96)
        DataOutputStream(baos).use { out ->
            out.writeInt(Fx3DWorldConstants.BINARY_MAGIC)
            out.writeByte(Fx3DWorldConstants.BINARY_VERSION)
            out.writeByte(env.action.code.toInt())
            BinaryWire.writeBoundedUtf8(out, env.namespace, 96)
            BinaryWire.writeBoundedUtf8(out, env.group, 96)
            BinaryWire.writeBoundedUtf8(out, env.slotId, 96)
            BinaryWire.writeBoundedUtf8(out, env.key, 96)
            out.writeByte(env.priority)

            when (env.action) {
                Fx3DWorldAction.CLEAR -> Unit
                Fx3DWorldAction.DEACTIVATE -> {
                    out.writeInt(env.fadeOutMs)
                    out.writeBoolean(env.includeOnce)
                }
                Fx3DWorldAction.PATCH -> {
                    out.writeInt(env.activeHoldMs)
                    out.writeBoolean(env.hasWorldPos)
                    if (env.hasWorldPos) {
                        BinaryWire.writeFiniteDouble(out, env.worldX, 0.0)
                        BinaryWire.writeFiniteDouble(out, env.worldY, 0.0)
                        BinaryWire.writeFiniteDouble(out, env.worldZ, 0.0)
                    }
                    SceneVarValue.writeVarsMap(out, env.vars, Fx3DWorldConstants.MAX_VARS_PER_ENVELOPE)
                }
                Fx3DWorldAction.PUSH -> {
                    BinaryWire.writeBoundedUtf8(out, env.tier, 16)
                    BinaryWire.writeBoundedUtf8(out, env.dimension, 128)
                    out.writeBoolean(env.hasWorldPos)
                    if (env.hasWorldPos) {
                        BinaryWire.writeFiniteDouble(out, env.worldX, 0.0)
                        BinaryWire.writeFiniteDouble(out, env.worldY, 0.0)
                        BinaryWire.writeFiniteDouble(out, env.worldZ, 0.0)
                    }
                    BinaryWire.writeBoundedUtf8(out, env.followEntityUuid, 64)
                    BinaryWire.writeFiniteFloat(out, env.offsetX, 0f)
                    BinaryWire.writeFiniteFloat(out, env.offsetY, 0f)
                    BinaryWire.writeFiniteFloat(out, env.offsetZ, 0f)
                    out.writeByte(env.lifeMode.code.toInt())
                    out.writeInt(env.stayMs)
                    out.writeInt(env.activeHoldMs)
                    out.writeInt(env.fadeInMs)
                    out.writeInt(env.fadeOutMs)
                    BinaryWire.writeFiniteFloat(out, env.maxDistance, 96f)
                    out.writeBoolean(env.restart)
                    out.writeInt(env.estimatedCost)
                    SceneVarValue.writeVarsMap(out, env.vars, Fx3DWorldConstants.MAX_VARS_PER_ENVELOPE)
                    SceneTrackSpec.writeTracksList(out, env.tracks, Fx3DWorldConstants.MAX_TRACKS_PER_ENVELOPE)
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
            val namespace = BinaryWire.readBoundedUtf8(inp, 384)
            val group = BinaryWire.readBoundedUtf8(inp, 384)
            val slotId = BinaryWire.readBoundedUtf8(inp, 384)
            val key = BinaryWire.readBoundedUtf8(inp, 384)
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
                    val wx = if (hasPos) BinaryWire.readFiniteDouble(inp, 0.0) else 0.0
                    val wy = if (hasPos) BinaryWire.readFiniteDouble(inp, 0.0) else 0.0
                    val wz = if (hasPos) BinaryWire.readFiniteDouble(inp, 0.0) else 0.0
                    val vars = SceneVarValue.readVarsMap(inp, Fx3DWorldConstants.MAX_VARS_PER_ENVELOPE)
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
                    val tier = BinaryWire.readBoundedUtf8(inp, 64)
                    val dim = BinaryWire.readBoundedUtf8(inp, 512)
                    val hasPos = inp.readBoolean()
                    val wx = if (hasPos) BinaryWire.readFiniteDouble(inp, 0.0) else 0.0
                    val wy = if (hasPos) BinaryWire.readFiniteDouble(inp, 0.0) else 0.0
                    val wz = if (hasPos) BinaryWire.readFiniteDouble(inp, 0.0) else 0.0
                    val followUuid = BinaryWire.readBoundedUtf8(inp, 256)
                    val ox = BinaryWire.readClampedFloat(inp, -128f, 128f, 0f)
                    val oy = BinaryWire.readClampedFloat(inp, -128f, 128f, 0f)
                    val oz = BinaryWire.readClampedFloat(inp, -128f, 128f, 0f)
                    val lifeMode = Fx3DWorldLifeMode.fromCode(inp.readByte())
                    val stayMs = inp.readInt().coerceIn(100, 3_600_000)
                    val holdMs = inp.readInt().coerceIn(100, 3_600_000)
                    val fadeInMs = inp.readInt().coerceIn(0, 60_000)
                    val fadeOutMs = inp.readInt().coerceIn(0, 60_000)
                    val maxDist = BinaryWire.readClampedFloat(inp, 4f, 256f, 96f)
                    val restart = inp.readBoolean()
                    val cost = inp.readInt().coerceAtLeast(1)
                    val vars = SceneVarValue.readVarsMap(inp, Fx3DWorldConstants.MAX_VARS_PER_ENVELOPE)
                    val tracks = SceneTrackSpec.readTracksList(inp, Fx3DWorldConstants.MAX_TRACKS_PER_ENVELOPE)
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

    private fun writeShape(out: DataOutputStream, s: Fx3DWorldShapeSpec) {
        BinaryWire.writeBoundedUtf8(out, s.id, 64)
        out.writeByte(s.kind.code.toInt())
        BinaryWire.writeFiniteFloat(out, s.radius, 1.5f)
        BinaryWire.writeFiniteFloat(out, s.height, 0.25f)
        BinaryWire.writeFiniteFloat(out, s.width, 0.14f)
        out.writeInt(s.colorRgb)
        BinaryWire.writeFiniteFloat(out, s.alpha, 0.85f)
        BinaryWire.writeFiniteFloat(out, s.speed, 1.0f)
        BinaryWire.writeFiniteFloat(out, s.tiltXDeg, 0f)
        BinaryWire.writeFiniteFloat(out, s.tiltYDeg, 0f)
        BinaryWire.writeFiniteFloat(out, s.tiltZDeg, 0f)
        out.writeShort(s.segments)
        BinaryWire.writeFiniteFloat(out, s.turns, 2.0f)
        BinaryWire.writeFiniteFloat(out, s.offsetX, 0f)
        BinaryWire.writeFiniteFloat(out, s.offsetY, 0f)
        BinaryWire.writeFiniteFloat(out, s.offsetZ, 0f)
        BinaryWire.writeBoundedUtf8(out, s.texture, 128)
        out.writeByte(s.blendMode.code.toInt())
        out.writeBoolean(s.seeThrough)
        BinaryWire.writeFiniteFloat(out, s.expandFromRatio, 0.15f)
        out.writeByte(s.polySides)
        out.writeByte(s.starStep)
        out.writeByte(s.pointShape.code.toInt())
        out.writeByte(s.pointCount)
        out.writeInt(s.seed)
        BinaryWire.writeBoundedUtf8(out, s.radiusVar, 64)
        BinaryWire.writeBoundedUtf8(out, s.alphaVar, 64)
        BinaryWire.writeBoundedUtf8(out, s.shaderId, 128)
        var matFlags = 0
        if (s.blur) matFlags = matFlags or 1
        if (s.cull) matFlags = matFlags or 2
        if (s.depthWrite) matFlags = matFlags or 4
        out.writeByte(matFlags)
    }

    private fun readShape(inp: DataInputStream): Fx3DWorldShapeSpec {
        val id = BinaryWire.readBoundedUtf8(inp, 256)
        val kind = Fx3DShapeKind.fromCode(inp.readByte())
        val radius = BinaryWire.readClampedFloat(inp, 0.05f, 128f, 1.5f)
        val height = BinaryWire.readClampedFloat(inp, 0f, 256f, 0.25f)
        val width = BinaryWire.readClampedFloat(inp, 0.02f, 32f, 0.14f)
        val colorRgb = inp.readInt() and 0x00FFFFFF
        val alpha = BinaryWire.readClampedFloat(inp, 0f, 1f, 0.85f)
        val speed = BinaryWire.readClampedFloat(inp, -32f, 32f, 1.0f)
        val tiltXDeg = BinaryWire.readClampedFloat(inp, -180f, 180f, 0f)
        val tiltYDeg = BinaryWire.readClampedFloat(inp, -180f, 180f, 0f)
        val tiltZDeg = BinaryWire.readClampedFloat(inp, -180f, 180f, 0f)
        val segments = inp.readUnsignedShort().coerceIn(4, 64)
        val turns = BinaryWire.readClampedFloat(inp, 0.25f, 16f, 2.0f)
        val offsetX = BinaryWire.readClampedFloat(inp, -64f, 64f, 0f)
        val offsetY = BinaryWire.readClampedFloat(inp, -64f, 64f, 0f)
        val offsetZ = BinaryWire.readClampedFloat(inp, -64f, 64f, 0f)
        val texture = BinaryWire.readBoundedUtf8(inp, 512)
        val blendMode = Fx3DBlendMode.fromCode(inp.readByte())
        val seeThrough = inp.readBoolean()
        val expandFromRatio = BinaryWire.readClampedFloat(inp, 0f, 1f, 0.15f)
        val polySides = inp.readByte().toInt().coerceIn(3, 24)
        val starStep = inp.readByte().toInt().coerceIn(0, 11)
        val pointShape = PointInstanceShape.fromCode(inp.readByte())
        val pointCount = inp.readByte().toInt().coerceIn(1, 64)
        val seed = inp.readInt()
        val radiusVar = BinaryWire.readBoundedUtf8(inp, 256)
        val alphaVar = BinaryWire.readBoundedUtf8(inp, 256)
        val shaderId = BinaryWire.readBoundedUtf8(inp, 256)
        val matFlags = inp.readUnsignedByte()
        return Fx3DWorldShapeSpec(
            id = id,
            kind = kind,
            radius = radius,
            height = height,
            width = width,
            colorRgb = colorRgb,
            alpha = alpha,
            speed = speed,
            tiltXDeg = tiltXDeg,
            tiltYDeg = tiltYDeg,
            tiltZDeg = tiltZDeg,
            segments = segments,
            turns = turns,
            offsetX = offsetX,
            offsetY = offsetY,
            offsetZ = offsetZ,
            texture = texture,
            blendMode = blendMode,
            seeThrough = seeThrough,
            expandFromRatio = expandFromRatio,
            polySides = polySides,
            starStep = starStep,
            pointShape = pointShape,
            pointCount = pointCount,
            seed = seed,
            radiusVar = radiusVar,
            alphaVar = alphaVar,
            shaderId = shaderId,
            blur = (matFlags and 1) != 0,
            cull = (matFlags and 2) != 0,
            depthWrite = (matFlags and 4) != 0
        )
    }
}
