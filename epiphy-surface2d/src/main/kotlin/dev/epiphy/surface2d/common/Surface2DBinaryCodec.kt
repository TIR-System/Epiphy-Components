// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.common

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets

/**
 * `epiphy-surface2d` 紧凑二进制帧编解码器（基于纯 JDK `DataOutputStream` / `DataInputStream`，零客户端与零 Netty 强依赖，可直接无头单测）。
 *
 * 工作机制：
 * - 对 `PATCH`、`DEACTIVATE`、`CLEAR` 动作采用按动作裁剪的短帧格式，仅传输目标定位字段与变更的 `vars`；
 * - 对完整 `PUSH` 动作序列化全部布局、动效、载体属性与图元树节点，在解码侧强制检查魔数、协议版本、集合长度上限与递归深度上限。
 *
 * 已知边界：
 * - 单个 UTF-8 字符串字段编码字节上限为 32767 字节，超长文本会在编码前按 UTF-8 边界安全截断；
 * - 版本号不匹配或帧魔数损坏时直接抛出 `IllegalArgumentException` 由外层收包器丢弃。
 */
object Surface2DBinaryCodec {
    private const val FRAME_MAGIC: Int = 0x45505332 // "EPS2"
    private const val CODEC_VERSION: Int = 1

    fun encodeFrame(env: Surface2DFrameEnvelope): ByteArray {
        val bos = ByteArrayOutputStream(if (env.action == Surface2DShortPath.PATCH_ACTION) 160 else 512)
        DataOutputStream(bos).use { out ->
            out.writeInt(FRAME_MAGIC)
            out.writeByte(CODEC_VERSION)
            out.writeByte(env.action.ordinal)
            out.writeByte(env.surface.ordinal)
            writeStr(out, env.tier)
            writeStr(out, env.namespace)
            writeStr(out, env.group)
            writeStr(out, env.slotId)
            writeStr(out, env.key)
            out.writeInt(env.priority)
            out.writeInt(env.fadeMs)

            if (env.action == SurfaceAction.CLEAR || env.action == SurfaceAction.DEACTIVATE) {
                return bos.toByteArray()
            }

            writeVars(out, env.vars)
            if (env.action == SurfaceAction.PATCH) {
                out.writeInt(env.activeHoldMs)
                return bos.toByteArray()
            }

            // 完整 PUSH 帧
            out.writeByte(env.lifeMode.ordinal)
            out.writeInt(env.renderPriority)
            out.writeByte(env.cachePolicy.ordinal)
            writeStr(out, env.posPreset)
            out.writeBoolean(env.hasExplicitPos)
            out.writeFloat(env.rx)
            out.writeFloat(env.ry)
            out.writeFloat(env.ox)
            out.writeFloat(env.oy)
            out.writeFloat(env.scale)
            out.writeFloat(env.angleDeg)
            writeStr(out, env.title)
            writeStr(out, env.sub)
            out.writeInt(env.colorRgb)
            out.writeInt(env.subColorRgb)
            out.writeBoolean(env.typewriter)
            out.writeInt(env.charMs)
            writeStr(out, env.cursor)
            out.writeInt(env.stayMs)
            out.writeInt(env.activeHoldMs)
            writeStr(out, env.fadeStyle)
            writeStr(out, env.shakeMode)
            out.writeFloat(env.shakeAmp)
            writeStr(out, env.charShakeStyle)
            out.writeFloat(env.charShakePeriodMs)
            out.writeFloat(env.charShakeShiftX)
            out.writeFloat(env.charShakeShiftY)
            out.writeFloat(env.charShakeSwayX)
            out.writeFloat(env.charShakeSwayY)
            out.writeFloat(env.charShakeRotDeg)
            out.writeFloat(env.charShakeWin)
            out.writeBoolean(env.charShakeSnap)
            out.writeFloat(env.charShakeTransWin)
            writeStr(out, env.outlineMode)
            out.writeInt(env.outlineColor)
            out.writeFloat(env.outlineWidth)
            out.writeBoolean(env.shadow)
            out.writeFloat(env.letterSpacing)
            out.writeBoolean(env.relativeLetterSpacing)
            out.writeInt(env.maxWidth)
            out.writeBoolean(env.wrap)
            out.writeBoolean(env.clampToScreen)
            out.writeBoolean(env.showInGui)
            out.writeBoolean(env.avoidHud)
            out.writeBoolean(env.avoidOverlap)
            out.writeFloat(env.minSepX)
            out.writeFloat(env.minSepY)
            out.writeInt(env.maxGroup)
            out.writeBoolean(env.movable)
            out.writeBoolean(env.restart)
            out.writeBoolean(env.normalizeKey)

            writeStr(out, env.targetScreenMatch)
            out.writeInt(env.slotIndex)
            writeStr(out, env.targetItemId)

            writeStr(out, env.worldDimension)
            out.writeDouble(env.worldX)
            out.writeDouble(env.worldY)
            out.writeDouble(env.worldZ)
            writeStr(out, env.billboard)
            out.writeFloat(env.yawDeg)
            out.writeFloat(env.pitchDeg)
            out.writeFloat(env.rollDeg)
            out.writeFloat(env.blocksPerPixel)
            out.writeFloat(env.maxDistance)
            out.writeBoolean(env.seeThrough)
            out.writeBoolean(env.doubleSided)
            out.writeBoolean(env.interactive)
            out.writeInt(env.estimatedCost)

            writeTracks(out, env.tracks)
            writeNodeList(out, env.nodes, 0)
            writeNodeList(out, env.bgNodes, 0)
            writeNodeList(out, env.fgNodes, 0)

            val remaps = env.replaceTextures.entries.take(Surface2DConstants.MAX_TEXTURE_REMAPS)
            out.writeShort(remaps.size)
            for ((orig, rep) in remaps) {
                writeStr(out, orig)
                writeStr(out, rep)
            }
        }
        return bos.toByteArray()
    }

    fun decodeFrame(bytes: ByteArray): Surface2DFrameEnvelope {
        DataInputStream(ByteArrayInputStream(bytes)).use { inp ->
            val magic = inp.readInt()
            require(magic == FRAME_MAGIC) { "Invalid Surface2D frame magic: 0x${Integer.toHexString(magic)}" }
            val ver = inp.readUnsignedByte()
            require(ver == CODEC_VERSION) { "Unsupported Surface2D codec version $ver (expected $CODEC_VERSION)" }

            val action = SurfaceAction.entries.getOrElse(inp.readUnsignedByte()) { SurfaceAction.PUSH }
            val surface = SurfaceCarrier.entries.getOrElse(inp.readUnsignedByte()) { SurfaceCarrier.SCREEN }
            val tier = readStr(inp)
            val namespace = readStr(inp)
            val group = readStr(inp)
            val slotId = readStr(inp)
            val key = readStr(inp)
            val priority = inp.readInt().coerceIn(0, 10)
            val fadeMs = inp.readInt().coerceIn(0, 60_000)

            if (action == SurfaceAction.CLEAR || action == SurfaceAction.DEACTIVATE) {
                return Surface2DFrameEnvelope(
                    action = action,
                    surface = surface,
                    tier = tier,
                    namespace = namespace,
                    group = group,
                    slotId = slotId,
                    key = key,
                    priority = priority,
                    fadeMs = fadeMs
                )
            }

            val vars = readVars(inp)
            if (action == SurfaceAction.PATCH) {
                val holdMs = inp.readInt().coerceIn(100, 600_000)
                return Surface2DFrameEnvelope(
                    action = action,
                    surface = surface,
                    tier = tier,
                    namespace = namespace,
                    group = group,
                    slotId = slotId,
                    key = key,
                    priority = priority,
                    fadeMs = fadeMs,
                    activeHoldMs = holdMs,
                    vars = vars
                )
            }

            val lifeMode = SurfaceLifeMode.entries.getOrElse(inp.readUnsignedByte()) { SurfaceLifeMode.TIMED }
            val renderPriority = inp.readInt().coerceIn(-1000, 2000)
            val cachePolicy = SurfaceCachePolicy.entries.getOrElse(inp.readUnsignedByte()) { SurfaceCachePolicy.NONE }
            val posPreset = readStr(inp)
            val hasExplicitPos = inp.readBoolean()
            val rx = safeFloat(inp.readFloat(), 0.5f)
            val ry = safeFloat(inp.readFloat(), 0.32f)
            val ox = safeFloat(inp.readFloat(), 0f)
            val oy = safeFloat(inp.readFloat(), 0f)
            val scale = safeFloat(inp.readFloat(), 1f).coerceIn(0.15f, 8f)
            val angleDeg = safeFloat(inp.readFloat(), 0f).coerceIn(-360f, 360f)
            val title = readStr(inp)
            val sub = readStr(inp)
            val colorRgb = inp.readInt() and 0xFFFFFF
            val subColorRgb = inp.readInt() and 0xFFFFFF
            val typewriter = inp.readBoolean()
            val charMs = inp.readInt().coerceIn(8, 2000)
            val cursor = readStr(inp)
            val stayMs = inp.readInt().coerceIn(100, 600_000)
            val activeHoldMs = inp.readInt().coerceIn(100, 600_000)
            val fadeStyle = readStr(inp)
            val shakeMode = readStr(inp)
            val shakeAmp = safeFloat(inp.readFloat(), 2.5f).coerceIn(0f, 16f)
            val charShakeStyle = readStr(inp)
            val charShakePeriodMs = safeFloat(inp.readFloat(), 800f).coerceIn(60f, 10_000f)
            val charShakeShiftX = safeFloat(inp.readFloat(), 0.32f)
            val charShakeShiftY = safeFloat(inp.readFloat(), 0.24f)
            val charShakeSwayX = safeFloat(inp.readFloat(), 0.88f)
            val charShakeSwayY = safeFloat(inp.readFloat(), 0f)
            val charShakeRotDeg = safeFloat(inp.readFloat(), 0f)
            val charShakeWin = safeFloat(inp.readFloat(), 0.38f).coerceIn(0.05f, 1f)
            val charShakeSnap = inp.readBoolean()
            val charShakeTransWin = safeFloat(inp.readFloat(), 0.16f).coerceIn(0.05f, 1f)
            val outlineMode = readStr(inp)
            val outlineColor = inp.readInt()
            val outlineWidth = safeFloat(inp.readFloat(), 0.75f).coerceIn(0f, 6f)
            val shadow = inp.readBoolean()
            val letterSpacing = safeFloat(inp.readFloat(), 0f).coerceIn(-2f, 24f)
            val relativeLetterSpacing = inp.readBoolean()
            val maxWidth = inp.readInt().coerceIn(0, 4096)
            val wrap = inp.readBoolean()
            val clampToScreen = inp.readBoolean()
            val showInGui = inp.readBoolean()
            val avoidHud = inp.readBoolean()
            val avoidOverlap = inp.readBoolean()
            val minSepX = safeFloat(inp.readFloat(), 0.26f)
            val minSepY = safeFloat(inp.readFloat(), 0.18f)
            val maxGroup = inp.readInt().coerceIn(0, 120)
            val movable = inp.readBoolean()
            val restart = inp.readBoolean()
            val normalizeKey = inp.readBoolean()

            val targetScreenMatch = readStr(inp)
            val slotIndex = inp.readInt().coerceIn(-1, 512)
            val targetItemId = readStr(inp)

            val worldDimension = readStr(inp)
            val worldX = safeDouble(inp.readDouble(), 0.0)
            val worldY = safeDouble(inp.readDouble(), 0.0)
            val worldZ = safeDouble(inp.readDouble(), 0.0)
            val billboard = readStr(inp)
            val yawDeg = safeFloat(inp.readFloat(), 0f)
            val pitchDeg = safeFloat(inp.readFloat(), 0f)
            val rollDeg = safeFloat(inp.readFloat(), 0f)
            val blocksPerPixel = safeFloat(inp.readFloat(), 0.015625f).coerceIn(0.001f, 1f)
            val maxDistance = safeFloat(inp.readFloat(), 64f).coerceIn(1f, 256f)
            val seeThrough = inp.readBoolean()
            val doubleSided = inp.readBoolean()
            val interactive = inp.readBoolean()
            val estimatedCost = inp.readInt().coerceIn(1, 600)

            val tracks = readTracks(inp)
            val budget = intArrayOf(Surface2DConstants.MAX_TOTAL_NODES_PER_FRAME)
            val nodes = readNodeList(inp, 0, budget)
            val bgNodes = readNodeList(inp, 0, budget)
            val fgNodes = readNodeList(inp, 0, budget)

            val remapCount = inp.readUnsignedShort().coerceAtMost(Surface2DConstants.MAX_TEXTURE_REMAPS)
            val replaceTextures = LinkedHashMap<String, String>(remapCount)
            repeat(remapCount) {
                val orig = readStr(inp)
                val rep = readStr(inp)
                if (orig.isNotEmpty() && rep.isNotEmpty()) {
                    replaceTextures[orig] = rep
                }
            }

            return Surface2DFrameEnvelope(
                action = action,
                surface = surface,
                tier = tier,
                namespace = namespace,
                group = group,
                slotId = slotId,
                key = key,
                lifeMode = lifeMode,
                priority = priority,
                renderPriority = renderPriority,
                cachePolicy = cachePolicy,
                posPreset = posPreset,
                hasExplicitPos = hasExplicitPos,
                rx = rx,
                ry = ry,
                ox = ox,
                oy = oy,
                scale = scale,
                angleDeg = angleDeg,
                title = title,
                sub = sub,
                colorRgb = colorRgb,
                subColorRgb = subColorRgb,
                typewriter = typewriter,
                charMs = charMs,
                cursor = cursor,
                stayMs = stayMs,
                activeHoldMs = activeHoldMs,
                fadeMs = fadeMs,
                fadeStyle = fadeStyle,
                shakeMode = shakeMode,
                shakeAmp = shakeAmp,
                charShakeStyle = charShakeStyle,
                charShakePeriodMs = charShakePeriodMs,
                charShakeShiftX = charShakeShiftX,
                charShakeShiftY = charShakeShiftY,
                charShakeSwayX = charShakeSwayX,
                charShakeSwayY = charShakeSwayY,
                charShakeRotDeg = charShakeRotDeg,
                charShakeWin = charShakeWin,
                charShakeSnap = charShakeSnap,
                charShakeTransWin = charShakeTransWin,
                outlineMode = outlineMode,
                outlineColor = outlineColor,
                outlineWidth = outlineWidth,
                shadow = shadow,
                letterSpacing = letterSpacing,
                relativeLetterSpacing = relativeLetterSpacing,
                maxWidth = maxWidth,
                wrap = wrap,
                clampToScreen = clampToScreen,
                showInGui = showInGui,
                avoidHud = avoidHud,
                avoidOverlap = avoidOverlap,
                minSepX = minSepX,
                minSepY = minSepY,
                maxGroup = maxGroup,
                movable = movable,
                restart = restart,
                normalizeKey = normalizeKey,
                targetScreenMatch = targetScreenMatch,
                slotIndex = slotIndex,
                targetItemId = targetItemId,
                worldDimension = worldDimension,
                worldX = worldX,
                worldY = worldY,
                worldZ = worldZ,
                billboard = billboard,
                yawDeg = yawDeg,
                pitchDeg = pitchDeg,
                rollDeg = rollDeg,
                blocksPerPixel = blocksPerPixel,
                maxDistance = maxDistance,
                seeThrough = seeThrough,
                doubleSided = doubleSided,
                interactive = interactive,
                estimatedCost = estimatedCost,
                vars = vars,
                tracks = tracks,
                nodes = nodes,
                bgNodes = bgNodes,
                fgNodes = fgNodes,
                replaceTextures = replaceTextures
            )
        }
    }

    fun encodeClick(click: WorldPlaneClickPayload): ByteArray {
        val bos = ByteArrayOutputStream(64)
        DataOutputStream(bos).use { out ->
            out.writeInt(FRAME_MAGIC)
            out.writeByte(CODEC_VERSION)
            writeStr(out, click.namespace)
            writeStr(out, click.slotId)
            out.writeFloat(click.localX)
            out.writeFloat(click.localY)
            out.writeInt(click.button)
        }
        return bos.toByteArray()
    }

    fun decodeClick(bytes: ByteArray): WorldPlaneClickPayload {
        DataInputStream(ByteArrayInputStream(bytes)).use { inp ->
            require(inp.readInt() == FRAME_MAGIC) { "Invalid click payload magic" }
            require(inp.readUnsignedByte() == CODEC_VERSION) { "Unsupported click codec version" }
            val ns = readStr(inp)
            val slot = readStr(inp)
            val lx = safeFloat(inp.readFloat(), 0f)
            val ly = safeFloat(inp.readFloat(), 0f)
            val btn = inp.readInt()
            return WorldPlaneClickPayload(ns, slot, lx, ly, btn)
        }
    }

    private object Surface2DShortPath {
        val PATCH_ACTION = SurfaceAction.PATCH
    }

    private fun writeVars(out: DataOutputStream, vars: Map<String, SurfaceVarValue>) {
        val entries = vars.entries.take(Surface2DConstants.MAX_VARS_PER_FRAME)
        out.writeShort(entries.size)
        for ((k, v) in entries) {
            writeStr(out, k)
            when (v) {
                is SurfaceVarValue.Num -> {
                    out.writeByte(0)
                    out.writeDouble(v.value)
                }
                is SurfaceVarValue.Str -> {
                    out.writeByte(1)
                    writeStr(out, v.value)
                }
                is SurfaceVarValue.Bool -> {
                    out.writeByte(2)
                    out.writeBoolean(v.value)
                }
            }
        }
    }

    private fun readVars(inp: DataInputStream): Map<String, SurfaceVarValue> {
        val count = inp.readUnsignedShort().coerceAtMost(Surface2DConstants.MAX_VARS_PER_FRAME)
        if (count == 0) return emptyMap()
        val out = LinkedHashMap<String, SurfaceVarValue>(count)
        repeat(count) {
            val k = readStr(inp)
            val sv = when (inp.readUnsignedByte()) {
                0 -> SurfaceVarValue.Num(safeDouble(inp.readDouble(), 0.0))
                1 -> SurfaceVarValue.Str(readStr(inp))
                else -> SurfaceVarValue.Bool(inp.readBoolean())
            }
            if (k.isNotEmpty()) out[k] = sv
        }
        return out
    }

    private fun writeTracks(out: DataOutputStream, tracks: Map<String, SurfaceTrackSpec>) {
        val entries = tracks.entries.take(Surface2DConstants.MAX_TRACKS_PER_FRAME)
        out.writeShort(entries.size)
        for ((k, t) in entries) {
            writeStr(out, k)
            when (t) {
                is SurfaceTrackSpec.Lerp -> {
                    out.writeByte(0)
                    writeStr(out, t.sourceVar)
                    out.writeDouble(t.durationMs)
                    writeStr(out, t.easing)
                }
                is SurfaceTrackSpec.Trail -> {
                    out.writeByte(1)
                    writeStr(out, t.sourceVar)
                    out.writeDouble(t.delayMs)
                    out.writeDouble(t.speedPerSec)
                }
                is SurfaceTrackSpec.Impulse -> {
                    out.writeByte(2)
                    writeStr(out, t.sourceVar)
                    out.writeDouble(t.initPeak)
                    out.writeDouble(t.decayMs)
                }
            }
        }
    }

    private fun readTracks(inp: DataInputStream): Map<String, SurfaceTrackSpec> {
        val count = inp.readUnsignedShort().coerceAtMost(Surface2DConstants.MAX_TRACKS_PER_FRAME)
        if (count == 0) return emptyMap()
        val out = LinkedHashMap<String, SurfaceTrackSpec>(count)
        repeat(count) {
            val k = readStr(inp)
            val spec = when (inp.readUnsignedByte()) {
                1 -> SurfaceTrackSpec.Trail(
                    sourceVar = readStr(inp),
                    delayMs = safeDouble(inp.readDouble(), 260.0),
                    speedPerSec = safeDouble(inp.readDouble(), 0.85)
                )
                2 -> SurfaceTrackSpec.Impulse(
                    sourceVar = readStr(inp),
                    initPeak = safeDouble(inp.readDouble(), 0.90),
                    decayMs = safeDouble(inp.readDouble(), 400.0)
                )
                else -> SurfaceTrackSpec.Lerp(
                    sourceVar = readStr(inp),
                    durationMs = safeDouble(inp.readDouble(), 220.0),
                    easing = readStr(inp)
                )
            }
            if (k.isNotEmpty()) out[k] = spec
        }
        return out
    }

    private fun writeNodeList(out: DataOutputStream, nodes: List<SurfaceNode>, depth: Int) {
        if (depth >= Surface2DConstants.MAX_NODE_TREE_DEPTH || nodes.isEmpty()) {
            out.writeShort(0)
            return
        }
        val slice = nodes.take(Surface2DConstants.MAX_TOTAL_NODES_PER_FRAME)
        out.writeShort(slice.size)
        for (n in slice) {
            writeSingleNode(out, n, depth)
        }
    }

    private fun readNodeList(inp: DataInputStream, depth: Int, budget: IntArray): List<SurfaceNode> {
        val count = inp.readUnsignedShort().coerceAtMost(Surface2DConstants.MAX_TOTAL_NODES_PER_FRAME)
        if (count == 0 || depth >= Surface2DConstants.MAX_NODE_TREE_DEPTH) return emptyList()
        val out = ArrayList<SurfaceNode>(count.coerceAtMost(budget[0].coerceAtLeast(0)))
        repeat(count) {
            val node = readSingleNode(inp, depth, budget)
            if (node != null) out.add(node)
        }
        return out
    }

    private fun writeSingleNode(out: DataOutputStream, n: SurfaceNode, depth: Int) {
        when (n) {
            is SurfaceNode.Rect -> out.writeByte(0)
            is SurfaceNode.Sprite -> out.writeByte(1)
            is SurfaceNode.NineSlice -> out.writeByte(2)
            is SurfaceNode.ItemIcon -> out.writeByte(3)
            is SurfaceNode.Text -> out.writeByte(4)
            is SurfaceNode.Group -> out.writeByte(5)
        }
        writeStr(out, n.id)
        out.writeFloat(n.x)
        out.writeFloat(n.y)
        out.writeByte(n.anchor.ordinal)
        out.writeFloat(n.angleDeg)
        out.writeFloat(n.scale)
        out.writeFloat(n.alpha)
        writeBind(out, n.bind)
        writeClip(out, n.clip)

        when (n) {
            is SurfaceNode.Rect -> {
                out.writeFloat(n.w)
                out.writeFloat(n.h)
                writeFill(out, n.fill)
            }
            is SurfaceNode.Sprite -> {
                out.writeFloat(n.w)
                out.writeFloat(n.h)
                writeStr(out, n.texture)
                out.writeFloat(n.u)
                out.writeFloat(n.v)
                out.writeFloat(n.uw)
                out.writeFloat(n.vh)
                out.writeFloat(n.texW)
                out.writeFloat(n.texH)
                out.writeInt(n.tintArgb)
            }
            is SurfaceNode.NineSlice -> {
                out.writeFloat(n.w)
                out.writeFloat(n.h)
                writeStr(out, n.texture)
                out.writeInt(n.border)
                out.writeInt(n.texW)
                out.writeInt(n.texH)
                out.writeInt(n.tintArgb)
            }
            is SurfaceNode.ItemIcon -> {
                writeStr(out, n.itemId)
            }
            is SurfaceNode.Text -> {
                writeStr(out, n.textTemplate)
                out.writeInt(n.colorArgb)
                out.writeBoolean(n.shadow)
                writeStr(out, n.outlineMode)
                out.writeInt(n.outlineColor)
                out.writeFloat(n.outlineWidth)
            }
            is SurfaceNode.Group -> {
                writeNodeList(out, n.children, depth + 1)
            }
        }
    }

    private fun readSingleNode(inp: DataInputStream, depth: Int, budget: IntArray): SurfaceNode? {
        val kind = inp.readUnsignedByte()
        val id = readStr(inp)
        val x = safeFloat(inp.readFloat(), 0f)
        val y = safeFloat(inp.readFloat(), 0f)
        val anchor = NodeAnchor.entries.getOrElse(inp.readUnsignedByte()) { NodeAnchor.TOP_LEFT }
        val angleDeg = safeFloat(inp.readFloat(), 0f)
        val scale = safeFloat(inp.readFloat(), 1f)
        val alpha = safeFloat(inp.readFloat(), 1f)
        val bind = readBind(inp)
        val clip = readClip(inp)

        val allowKeep = budget[0] > 0
        if (allowKeep) budget[0]--

        val parsed: SurfaceNode = when (kind) {
            1 -> SurfaceNode.Sprite(
                id = id, x = x, y = y,
                w = safeFloat(inp.readFloat(), 16f),
                h = safeFloat(inp.readFloat(), 16f),
                texture = readStr(inp),
                u = safeFloat(inp.readFloat(), 0f),
                v = safeFloat(inp.readFloat(), 0f),
                uw = safeFloat(inp.readFloat(), 16f),
                vh = safeFloat(inp.readFloat(), 16f),
                texW = safeFloat(inp.readFloat(), 16f).coerceAtLeast(1f),
                texH = safeFloat(inp.readFloat(), 16f).coerceAtLeast(1f),
                tintArgb = inp.readInt(),
                anchor = anchor, angleDeg = angleDeg, scale = scale, alpha = alpha, bind = bind, clip = clip
            )
            2 -> SurfaceNode.NineSlice(
                id = id, x = x, y = y,
                w = safeFloat(inp.readFloat(), 32f),
                h = safeFloat(inp.readFloat(), 32f),
                texture = readStr(inp),
                border = inp.readInt().coerceIn(1, 256),
                texW = inp.readInt().coerceAtLeast(3),
                texH = inp.readInt().coerceAtLeast(3),
                tintArgb = inp.readInt(),
                anchor = anchor, angleDeg = angleDeg, scale = scale, alpha = alpha, bind = bind, clip = clip
            )
            3 -> SurfaceNode.ItemIcon(
                id = id, x = x, y = y,
                itemId = readStr(inp),
                anchor = anchor, angleDeg = angleDeg, scale = scale, alpha = alpha, bind = bind, clip = clip
            )
            4 -> SurfaceNode.Text(
                id = id, x = x, y = y,
                textTemplate = readStr(inp),
                colorArgb = inp.readInt(),
                shadow = inp.readBoolean(),
                outlineMode = readStr(inp),
                outlineColor = inp.readInt(),
                outlineWidth = safeFloat(inp.readFloat(), 0.75f),
                anchor = anchor, angleDeg = angleDeg, scale = scale, alpha = alpha, bind = bind, clip = clip
            )
            5 -> SurfaceNode.Group(
                id = id, x = x, y = y,
                children = readNodeList(inp, depth + 1, budget),
                anchor = anchor, angleDeg = angleDeg, scale = scale, alpha = alpha, bind = bind, clip = clip
            )
            else -> SurfaceNode.Rect(
                id = id, x = x, y = y,
                w = safeFloat(inp.readFloat(), 16f),
                h = safeFloat(inp.readFloat(), 16f),
                anchor = anchor, angleDeg = angleDeg, scale = scale, alpha = alpha,
                fill = readFill(inp),
                bind = bind, clip = clip
            )
        }
        return if (allowKeep) parsed else null
    }

    private fun writeFill(out: DataOutputStream, fill: FillSpec) {
        when (fill) {
            is FillSpec.Solid -> {
                out.writeByte(0)
                out.writeInt(fill.argb)
            }
            is FillSpec.Outline -> {
                out.writeByte(1)
                out.writeInt(fill.argb)
                out.writeFloat(fill.thickness)
            }
            is FillSpec.Gradient -> {
                out.writeByte(2)
                writeStr(out, fill.dir)
                out.writeInt(fill.fromArgb)
                out.writeInt(fill.toArgb)
                out.writeBoolean(fill.hasMid)
                out.writeInt(fill.midArgb)
                out.writeFloat(fill.midPos)
            }
            is FillSpec.Parallax -> {
                out.writeByte(3)
                out.writeInt(fill.bgArgb)
                out.writeFloat(fill.bloomWidth)
                out.writeInt(fill.bloomArgb)
                val ls = fill.layers.take(16)
                out.writeByte(ls.size)
                for (l in ls) {
                    writeStr(out, l.kind)
                    writeStr(out, l.texture)
                    out.writeFloat(l.u); out.writeFloat(l.v); out.writeFloat(l.uw); out.writeFloat(l.vh)
                    out.writeFloat(l.scale); out.writeFloat(l.speedX); out.writeFloat(l.speedY); out.writeFloat(l.alpha)
                    out.writeInt(l.color); out.writeInt(l.altColor)
                    out.writeInt(l.fromColor); out.writeInt(l.midColor); out.writeInt(l.toColor); out.writeFloat(l.midPos)
                    out.writeInt(l.rows); out.writeFloat(l.rowGap); out.writeFloat(l.offsetY)
                    out.writeInt(l.segments); out.writeFloat(l.baseLen); out.writeFloat(l.ampLen)
                    out.writeInt(l.count); out.writeFloat(l.minW); out.writeFloat(l.maxW)
                    out.writeFloat(l.stepPx); out.writeFloat(l.stripeWidth); out.writeFloat(l.skew)
                    out.writeFloat(l.stepHz); out.writeBoolean(l.risers); out.writeFloat(l.thickness); out.writeInt(l.seed)
                }
            }
            is FillSpec.Shader -> {
                out.writeByte(4)
                writeStr(out, fill.shaderId)
                out.writeInt(fill.fallbackArgb)
            }
            is FillSpec.Mask -> {
                out.writeByte(5)
                writeStr(out, fill.baseTexture)
                writeStr(out, fill.maskTexture)
                out.writeInt(fill.tintArgb)
                out.writeFloat(fill.threshold)
                out.writeFloat(fill.feather)
            }
        }
    }

    private fun readFill(inp: DataInputStream): FillSpec = when (inp.readUnsignedByte()) {
        1 -> FillSpec.Outline(inp.readInt(), safeFloat(inp.readFloat(), 1f))
        2 -> FillSpec.Gradient(
            dir = readStr(inp),
            fromArgb = inp.readInt(),
            toArgb = inp.readInt(),
            hasMid = inp.readBoolean(),
            midArgb = inp.readInt(),
            midPos = safeFloat(inp.readFloat(), 0.5f)
        )
        3 -> {
            val bg = inp.readInt()
            val bw = safeFloat(inp.readFloat(), 0f)
            val bc = inp.readInt()
            val cnt = inp.readUnsignedByte().coerceAtMost(16)
            val layers = ArrayList<ParallaxLayerSpec>(cnt)
            repeat(cnt) {
                layers.add(
                    ParallaxLayerSpec(
                        kind = readStr(inp),
                        texture = readStr(inp),
                        u = safeFloat(inp.readFloat(), 0f),
                        v = safeFloat(inp.readFloat(), 0f),
                        uw = safeFloat(inp.readFloat(), 64f),
                        vh = safeFloat(inp.readFloat(), 64f),
                        scale = safeFloat(inp.readFloat(), 1f),
                        speedX = safeFloat(inp.readFloat(), 0f),
                        speedY = safeFloat(inp.readFloat(), 0f),
                        alpha = safeFloat(inp.readFloat(), 1f),
                        color = inp.readInt(),
                        altColor = inp.readInt(),
                        fromColor = inp.readInt(),
                        midColor = inp.readInt(),
                        toColor = inp.readInt(),
                        midPos = safeFloat(inp.readFloat(), 0.5f),
                        rows = inp.readInt().coerceIn(1, 16),
                        rowGap = safeFloat(inp.readFloat(), 4f),
                        offsetY = safeFloat(inp.readFloat(), 1f),
                        segments = inp.readInt().coerceIn(1, 32),
                        baseLen = safeFloat(inp.readFloat(), 24f),
                        ampLen = safeFloat(inp.readFloat(), 12f),
                        count = inp.readInt().coerceIn(1, 64),
                        minW = safeFloat(inp.readFloat(), 1f),
                        maxW = safeFloat(inp.readFloat(), 4f),
                        stepPx = safeFloat(inp.readFloat(), 18f),
                        stripeWidth = safeFloat(inp.readFloat(), 6f),
                        skew = safeFloat(inp.readFloat(), 6f),
                        stepHz = safeFloat(inp.readFloat(), 0f),
                        risers = inp.readBoolean(),
                        thickness = safeFloat(inp.readFloat(), 1f),
                        seed = inp.readInt()
                    )
                )
            }
            FillSpec.Parallax(bg, bw, bc, layers)
        }
        4 -> FillSpec.Shader(readStr(inp), inp.readInt())
        5 -> FillSpec.Mask(
            baseTexture = readStr(inp),
            maskTexture = readStr(inp),
            tintArgb = inp.readInt(),
            threshold = safeFloat(inp.readFloat(), 0.5f),
            feather = safeFloat(inp.readFloat(), 0.025f)
        )
        else -> FillSpec.Solid(inp.readInt())
    }

    private fun writeBind(out: DataOutputStream, bind: NodeBindSpec?) {
        if (bind == null) {
            out.writeBoolean(false)
            return
        }
        out.writeBoolean(true)
        writeAffine(out, bind.x)
        writeAffine(out, bind.y)
        writeAffine(out, bind.w)
        writeAffine(out, bind.h)
        writeAffine(out, bind.alpha)
        writeAffine(out, bind.angle)
        out.writeFloat(bind.rotSpeedDegPerSec)
        out.writeFloat(bind.stepHz)
        out.writeInt(bind.seed)
        out.writeFloat(bind.jitterX)
        out.writeFloat(bind.jitterY)
        out.writeFloat(bind.jitterW)
        out.writeFloat(bind.jitterH)
        writeStr(out, bind.impulseVar)
        out.writeFloat(bind.shakeX)
        out.writeFloat(bind.shakeY)
        out.writeFloat(bind.vibHz)
        out.writeFloat(bind.vibX)
        out.writeFloat(bind.vibY)
    }

    private fun readBind(inp: DataInputStream): NodeBindSpec? {
        if (!inp.readBoolean()) return null
        return NodeBindSpec(
            x = readAffine(inp),
            y = readAffine(inp),
            w = readAffine(inp),
            h = readAffine(inp),
            alpha = readAffine(inp),
            angle = readAffine(inp),
            rotSpeedDegPerSec = safeFloat(inp.readFloat(), 0f),
            stepHz = safeFloat(inp.readFloat(), 0f),
            seed = inp.readInt(),
            jitterX = safeFloat(inp.readFloat(), 0f),
            jitterY = safeFloat(inp.readFloat(), 0f),
            jitterW = safeFloat(inp.readFloat(), 0f),
            jitterH = safeFloat(inp.readFloat(), 0f),
            impulseVar = readStr(inp),
            shakeX = safeFloat(inp.readFloat(), 0f),
            shakeY = safeFloat(inp.readFloat(), 0f),
            vibHz = safeFloat(inp.readFloat(), 0f),
            vibX = safeFloat(inp.readFloat(), 0f),
            vibY = safeFloat(inp.readFloat(), 0f)
        )
    }

    private fun writeAffine(out: DataOutputStream, aff: AffineVarBinding?) {
        if (aff == null) {
            out.writeBoolean(false)
            return
        }
        out.writeBoolean(true)
        writeStr(out, aff.varName)
        out.writeFloat(aff.mult)
        out.writeFloat(aff.offset)
        out.writeFloat(aff.min)
        out.writeFloat(aff.max)
    }

    private fun readAffine(inp: DataInputStream): AffineVarBinding? {
        if (!inp.readBoolean()) return null
        return AffineVarBinding(
            varName = readStr(inp),
            mult = safeFloat(inp.readFloat(), 1f),
            offset = safeFloat(inp.readFloat(), 0f),
            min = safeFloat(inp.readFloat(), 0f),
            max = safeFloat(inp.readFloat(), 1f)
        )
    }

    private fun writeClip(out: DataOutputStream, clip: ClipSpec?) {
        if (clip == null) {
            out.writeBoolean(false)
            return
        }
        out.writeBoolean(true)
        writeStr(out, clip.dir)
        writeStr(out, clip.ratioVarOrLiteral)
        writeStr(out, clip.mode)
    }

    private fun readClip(inp: DataInputStream): ClipSpec? {
        if (!inp.readBoolean()) return null
        return ClipSpec(
            dir = readStr(inp),
            ratioVarOrLiteral = readStr(inp),
            mode = readStr(inp)
        )
    }

    private fun writeStr(out: DataOutputStream, s: String) {
        if (s.isEmpty()) {
            out.writeShort(0)
            return
        }
        var bytes = s.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > 32767) {
            var cut = 32767
            while (cut > 0 && (bytes[cut].toInt() and 0xC0) == 0x80) {
                cut--
            }
            bytes = bytes.copyOf(cut)
        }
        out.writeShort(bytes.size)
        out.write(bytes)
    }

    private fun readStr(inp: DataInputStream): String {
        val len = inp.readUnsignedShort()
        if (len == 0) return ""
        require(len <= 32767) { "String byte length $len exceeds 32767" }
        val buf = ByteArray(len)
        inp.readFully(buf)
        return String(buf, StandardCharsets.UTF_8)
    }

    private fun safeFloat(v: Float, fallback: Float): Float = if (v.isFinite()) v else fallback
    private fun safeDouble(v: Double, fallback: Double): Double = if (v.isFinite()) v else fallback
}
