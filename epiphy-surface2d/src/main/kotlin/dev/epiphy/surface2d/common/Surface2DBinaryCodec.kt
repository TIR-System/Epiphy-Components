// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.common

import dev.epiphy.api.io.BinaryWire
import dev.epiphy.api.math.PlaneRayProjector
import dev.epiphy.api.track.SceneTrackSpec
import dev.epiphy.api.track.SceneVarValue
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * `epiphy-surface2d` 紧凑二进制帧编解码器（协议版本 `CODEC_VERSION = 2`，复用 `:epiphy-api` 的 [BinaryWire]、[SceneVarValue] 与 [SceneTrackSpec]）。
 *
 * 工作机制：
 * - 对 `PATCH`、`DEACTIVATE`、`CLEAR` 动作采用按动作裁剪的短帧格式，仅传输目标定位字段与变更的 `vars`；
 * - 对完整 `PUSH` 帧按强类型枚举序号与紧凑 [ParallaxLayer] 分支字段编码，解码端强制校验魔数、协议版本、UTF-8 长度上界、有限浮点数与节点递归深度。
 *
 * 已知边界：
 * - 单个字符串字段在编码端按 UTF-8 码点边界安全截断，解码端超出上界或魔数/版本不匹配时直接抛出 `IllegalArgumentException` 由收包器丢弃。
 */
object Surface2DBinaryCodec {
    private const val FRAME_MAGIC: Int = 0x45505332 // "EPS2"
    const val CODEC_VERSION: Int = 2
    private const val MAX_UTF8_FIELD_BYTES: Int = 16_384

    fun encodeFrame(env: Surface2DFrameEnvelope): ByteArray {
        val bos = ByteArrayOutputStream(if (env.action == SurfaceAction.PATCH) 160 else 512)
        DataOutputStream(bos).use { out ->
            out.writeInt(FRAME_MAGIC)
            out.writeByte(CODEC_VERSION)
            out.writeByte(env.action.ordinal)
            out.writeByte(env.surface.ordinal)
            writeStr(out, env.tier, 32)
            writeStr(out, env.namespace, Surface2DConstants.MAX_ID_CHARS)
            writeStr(out, env.group, Surface2DConstants.MAX_ID_CHARS)
            writeStr(out, env.slotId, Surface2DConstants.MAX_ID_CHARS)
            writeStr(out, env.key, Surface2DConstants.MAX_ID_CHARS)
            out.writeInt(env.priority)
            out.writeInt(env.fadeMs)

            if (env.action == SurfaceAction.CLEAR || env.action == SurfaceAction.DEACTIVATE) {
                return bos.toByteArray()
            }

            SceneVarValue.writeVarsMap(out, env.vars, Surface2DConstants.MAX_VARS_PER_FRAME)
            if (env.action == SurfaceAction.PATCH) {
                out.writeInt(env.activeHoldMs)
                return bos.toByteArray()
            }

            out.writeByte(env.lifeMode.ordinal)
            out.writeInt(env.renderPriority)
            out.writeByte(env.cachePolicy.ordinal)
            writeStr(out, env.posPreset, 64)
            out.writeBoolean(env.hasExplicitPos)
            BinaryWire.writeFiniteFloat(out, env.rx, 0.5f)
            BinaryWire.writeFiniteFloat(out, env.ry, 0.32f)
            BinaryWire.writeFiniteFloat(out, env.ox, 0f)
            BinaryWire.writeFiniteFloat(out, env.oy, 0f)
            BinaryWire.writeFiniteFloat(out, env.scale, 1f)
            BinaryWire.writeFiniteFloat(out, env.angleDeg, 0f)
            writeStr(out, env.title, Surface2DConstants.MAX_TITLE_CHARS)
            writeStr(out, env.sub, Surface2DConstants.MAX_SUB_CHARS)
            out.writeInt(env.colorRgb)
            out.writeInt(env.subColorRgb)
            out.writeBoolean(env.typewriter)
            out.writeInt(env.charMs)
            writeStr(out, env.cursor, 16)
            out.writeInt(env.stayMs)
            out.writeInt(env.activeHoldMs)
            writeStr(out, env.fadeStyle, 32)
            writeStr(out, env.shakeMode, 32)
            BinaryWire.writeFiniteFloat(out, env.shakeAmp, 2.5f)
            writeStr(out, env.charShakeStyle, 32)
            BinaryWire.writeFiniteFloat(out, env.charShakePeriodMs, 800f)
            BinaryWire.writeFiniteFloat(out, env.charShakeShiftX, 0.32f)
            BinaryWire.writeFiniteFloat(out, env.charShakeShiftY, 0.24f)
            BinaryWire.writeFiniteFloat(out, env.charShakeSwayX, 0.88f)
            BinaryWire.writeFiniteFloat(out, env.charShakeSwayY, 0f)
            BinaryWire.writeFiniteFloat(out, env.charShakeRotDeg, 0f)
            BinaryWire.writeFiniteFloat(out, env.charShakeWin, 0.38f)
            out.writeBoolean(env.charShakeSnap)
            BinaryWire.writeFiniteFloat(out, env.charShakeTransWin, 0.16f)
            out.writeByte(env.outlineMode.ordinal)
            out.writeInt(env.outlineColor)
            BinaryWire.writeFiniteFloat(out, env.outlineWidth, 0.75f)
            out.writeBoolean(env.shadow)
            BinaryWire.writeFiniteFloat(out, env.letterSpacing, 0f)
            out.writeBoolean(env.relativeLetterSpacing)
            out.writeInt(env.maxWidth)
            out.writeBoolean(env.wrap)
            out.writeBoolean(env.clampToScreen)
            out.writeBoolean(env.showInGui)
            out.writeBoolean(env.avoidHud)
            out.writeBoolean(env.avoidOverlap)
            BinaryWire.writeFiniteFloat(out, env.minSepX, 0.26f)
            BinaryWire.writeFiniteFloat(out, env.minSepY, 0.18f)
            out.writeInt(env.maxGroup)
            out.writeBoolean(env.movable)
            out.writeBoolean(env.restart)
            out.writeBoolean(env.normalizeKey)

            writeStr(out, env.targetScreenMatch, Surface2DConstants.MAX_ID_CHARS)
            out.writeInt(env.slotIndex)
            writeStr(out, env.targetItemId, Surface2DConstants.MAX_ID_CHARS)

            writeStr(out, env.worldDimension, Surface2DConstants.MAX_ID_CHARS)
            BinaryWire.writeFiniteDouble(out, env.worldX, 0.0)
            BinaryWire.writeFiniteDouble(out, env.worldY, 0.0)
            BinaryWire.writeFiniteDouble(out, env.worldZ, 0.0)
            out.writeByte(env.billboard.ordinal)
            BinaryWire.writeFiniteFloat(out, env.yawDeg, 0f)
            BinaryWire.writeFiniteFloat(out, env.pitchDeg, 0f)
            BinaryWire.writeFiniteFloat(out, env.rollDeg, 0f)
            BinaryWire.writeFiniteFloat(out, env.blocksPerPixel, 0.015625f)
            BinaryWire.writeFiniteFloat(out, env.maxDistance, 64f)
            out.writeBoolean(env.seeThrough)
            out.writeBoolean(env.doubleSided)
            out.writeBoolean(env.interactive)
            out.writeInt(env.estimatedCost)

            SceneTrackSpec.writeTracksList(out, env.tracks, Surface2DConstants.MAX_TRACKS_PER_FRAME)
            writeNodeList(out, env.nodes, 0)
            writeNodeList(out, env.bgNodes, 0)
            writeNodeList(out, env.fgNodes, 0)

            val remaps = env.replaceTextures.entries.take(Surface2DConstants.MAX_TEXTURE_REMAPS)
            out.writeShort(remaps.size)
            for ((orig, rep) in remaps) {
                writeStr(out, orig, 256)
                writeStr(out, rep, 256)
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

            val vars = SceneVarValue.readVarsMap(inp, Surface2DConstants.MAX_VARS_PER_FRAME)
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
            val rx = BinaryWire.readFiniteFloat(inp, 0.5f)
            val ry = BinaryWire.readFiniteFloat(inp, 0.32f)
            val ox = BinaryWire.readFiniteFloat(inp, 0f)
            val oy = BinaryWire.readFiniteFloat(inp, 0f)
            val scale = BinaryWire.readClampedFloat(inp, 0.15f, 8f, 1f)
            val angleDeg = BinaryWire.readClampedFloat(inp, -360f, 360f, 0f)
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
            val shakeAmp = BinaryWire.readClampedFloat(inp, 0f, 16f, 2.5f)
            val charShakeStyle = readStr(inp)
            val charShakePeriodMs = BinaryWire.readClampedFloat(inp, 60f, 10_000f, 800f)
            val charShakeShiftX = BinaryWire.readFiniteFloat(inp, 0.32f)
            val charShakeShiftY = BinaryWire.readFiniteFloat(inp, 0.24f)
            val charShakeSwayX = BinaryWire.readFiniteFloat(inp, 0.88f)
            val charShakeSwayY = BinaryWire.readFiniteFloat(inp, 0f)
            val charShakeRotDeg = BinaryWire.readFiniteFloat(inp, 0f)
            val charShakeWin = BinaryWire.readClampedFloat(inp, 0.05f, 1f, 0.38f)
            val charShakeSnap = inp.readBoolean()
            val charShakeTransWin = BinaryWire.readClampedFloat(inp, 0.05f, 1f, 0.16f)
            val outlineMode = TextOutlineMode.entries.getOrElse(inp.readUnsignedByte()) { TextOutlineMode.NONE }
            val outlineColor = inp.readInt()
            val outlineWidth = BinaryWire.readClampedFloat(inp, 0f, 6f, 0.75f)
            val shadow = inp.readBoolean()
            val letterSpacing = BinaryWire.readClampedFloat(inp, -2f, 24f, 0f)
            val relativeLetterSpacing = inp.readBoolean()
            val maxWidth = inp.readInt().coerceIn(0, 4096)
            val wrap = inp.readBoolean()
            val clampToScreen = inp.readBoolean()
            val showInGui = inp.readBoolean()
            val avoidHud = inp.readBoolean()
            val avoidOverlap = inp.readBoolean()
            val minSepX = BinaryWire.readFiniteFloat(inp, 0.26f)
            val minSepY = BinaryWire.readFiniteFloat(inp, 0.18f)
            val maxGroup = inp.readInt().coerceIn(0, 120)
            val movable = inp.readBoolean()
            val restart = inp.readBoolean()
            val normalizeKey = inp.readBoolean()

            val targetScreenMatch = readStr(inp)
            val slotIndex = inp.readInt().coerceIn(-1, 512)
            val targetItemId = readStr(inp)

            val worldDimension = readStr(inp)
            val worldX = BinaryWire.readFiniteDouble(inp, 0.0)
            val worldY = BinaryWire.readFiniteDouble(inp, 0.0)
            val worldZ = BinaryWire.readFiniteDouble(inp, 0.0)
            val billboard = PlaneRayProjector.BillboardMode.entries.getOrElse(inp.readUnsignedByte()) { PlaneRayProjector.BillboardMode.FIXED }
            val yawDeg = BinaryWire.readFiniteFloat(inp, 0f)
            val pitchDeg = BinaryWire.readFiniteFloat(inp, 0f)
            val rollDeg = BinaryWire.readFiniteFloat(inp, 0f)
            val blocksPerPixel = BinaryWire.readClampedFloat(inp, 0.001f, 1f, 0.015625f)
            val maxDistance = BinaryWire.readClampedFloat(inp, 1f, 256f, 64f)
            val seeThrough = inp.readBoolean()
            val doubleSided = inp.readBoolean()
            val interactive = inp.readBoolean()
            val estimatedCost = inp.readInt().coerceIn(1, 600)

            val tracks = SceneTrackSpec.readTracksList(inp, Surface2DConstants.MAX_TRACKS_PER_FRAME)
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
            writeStr(out, click.namespace, Surface2DConstants.MAX_ID_CHARS)
            writeStr(out, click.slotId, Surface2DConstants.MAX_ID_CHARS)
            BinaryWire.writeFiniteFloat(out, click.localX, 0f)
            BinaryWire.writeFiniteFloat(out, click.localY, 0f)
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
            val lx = BinaryWire.readFiniteFloat(inp, 0f)
            val ly = BinaryWire.readFiniteFloat(inp, 0f)
            val btn = inp.readInt()
            return WorldPlaneClickPayload(ns, slot, lx, ly, btn)
        }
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
        writeStr(out, n.id, Surface2DConstants.MAX_ID_CHARS)
        BinaryWire.writeFiniteFloat(out, n.x, 0f)
        BinaryWire.writeFiniteFloat(out, n.y, 0f)
        out.writeByte(n.anchor.ordinal)
        BinaryWire.writeFiniteFloat(out, n.angleDeg, 0f)
        BinaryWire.writeFiniteFloat(out, n.scale, 1f)
        BinaryWire.writeFiniteFloat(out, n.alpha, 1f)
        writeBind(out, n.bind)
        writeClip(out, n.clip)

        when (n) {
            is SurfaceNode.Rect -> {
                BinaryWire.writeFiniteFloat(out, n.w, 16f)
                BinaryWire.writeFiniteFloat(out, n.h, 16f)
                writeFill(out, n.fill)
            }
            is SurfaceNode.Sprite -> {
                BinaryWire.writeFiniteFloat(out, n.w, 16f)
                BinaryWire.writeFiniteFloat(out, n.h, 16f)
                writeStr(out, n.texture, 256)
                BinaryWire.writeFiniteFloat(out, n.u, 0f)
                BinaryWire.writeFiniteFloat(out, n.v, 0f)
                BinaryWire.writeFiniteFloat(out, n.uw, 16f)
                BinaryWire.writeFiniteFloat(out, n.vh, 16f)
                BinaryWire.writeFiniteFloat(out, n.texW, 16f)
                BinaryWire.writeFiniteFloat(out, n.texH, 16f)
                out.writeInt(n.tintArgb)
            }
            is SurfaceNode.NineSlice -> {
                BinaryWire.writeFiniteFloat(out, n.w, 32f)
                BinaryWire.writeFiniteFloat(out, n.h, 32f)
                writeStr(out, n.texture, 256)
                out.writeInt(n.border)
                out.writeInt(n.texW)
                out.writeInt(n.texH)
                out.writeInt(n.tintArgb)
            }
            is SurfaceNode.ItemIcon -> {
                writeStr(out, n.itemId, 256)
            }
            is SurfaceNode.Text -> {
                writeStr(out, n.textTemplate, Surface2DConstants.MAX_TITLE_CHARS)
                out.writeInt(n.colorArgb)
                out.writeBoolean(n.shadow)
                out.writeByte(n.outlineMode.ordinal)
                out.writeInt(n.outlineColor)
                BinaryWire.writeFiniteFloat(out, n.outlineWidth, 0.75f)
            }
            is SurfaceNode.Group -> {
                writeNodeList(out, n.children, depth + 1)
            }
        }
    }

    private fun readSingleNode(inp: DataInputStream, depth: Int, budget: IntArray): SurfaceNode? {
        val kind = inp.readUnsignedByte()
        val id = readStr(inp)
        val x = BinaryWire.readFiniteFloat(inp, 0f)
        val y = BinaryWire.readFiniteFloat(inp, 0f)
        val anchor = NodeAnchor.entries.getOrElse(inp.readUnsignedByte()) { NodeAnchor.TOP_LEFT }
        val angleDeg = BinaryWire.readFiniteFloat(inp, 0f)
        val scale = BinaryWire.readFiniteFloat(inp, 1f)
        val alpha = BinaryWire.readFiniteFloat(inp, 1f)
        val bind = readBind(inp)
        val clip = readClip(inp)

        val allowKeep = budget[0] > 0
        if (allowKeep) budget[0]--

        val parsed: SurfaceNode = when (kind) {
            1 -> SurfaceNode.Sprite(
                id = id, x = x, y = y,
                w = BinaryWire.readFiniteFloat(inp, 16f),
                h = BinaryWire.readFiniteFloat(inp, 16f),
                texture = readStr(inp),
                u = BinaryWire.readFiniteFloat(inp, 0f),
                v = BinaryWire.readFiniteFloat(inp, 0f),
                uw = BinaryWire.readFiniteFloat(inp, 16f),
                vh = BinaryWire.readFiniteFloat(inp, 16f),
                texW = BinaryWire.readFiniteFloat(inp, 16f).coerceAtLeast(1f),
                texH = BinaryWire.readFiniteFloat(inp, 16f).coerceAtLeast(1f),
                tintArgb = inp.readInt(),
                anchor = anchor, angleDeg = angleDeg, scale = scale, alpha = alpha, bind = bind, clip = clip
            )
            2 -> SurfaceNode.NineSlice(
                id = id, x = x, y = y,
                w = BinaryWire.readFiniteFloat(inp, 32f),
                h = BinaryWire.readFiniteFloat(inp, 32f),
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
                outlineMode = TextOutlineMode.entries.getOrElse(inp.readUnsignedByte()) { TextOutlineMode.NONE },
                outlineColor = inp.readInt(),
                outlineWidth = BinaryWire.readFiniteFloat(inp, 0.75f),
                anchor = anchor, angleDeg = angleDeg, scale = scale, alpha = alpha, bind = bind, clip = clip
            )
            5 -> SurfaceNode.Group(
                id = id, x = x, y = y,
                children = readNodeList(inp, depth + 1, budget),
                anchor = anchor, angleDeg = angleDeg, scale = scale, alpha = alpha, bind = bind, clip = clip
            )
            else -> SurfaceNode.Rect(
                id = id, x = x, y = y,
                w = BinaryWire.readFiniteFloat(inp, 16f),
                h = BinaryWire.readFiniteFloat(inp, 16f),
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
                BinaryWire.writeFiniteFloat(out, fill.thickness, 1f)
            }
            is FillSpec.Gradient -> {
                out.writeByte(2)
                out.writeByte(fill.dir.ordinal)
                out.writeInt(fill.fromArgb)
                out.writeInt(fill.toArgb)
                out.writeBoolean(fill.hasMid)
                out.writeInt(fill.midArgb)
                BinaryWire.writeFiniteFloat(out, fill.midPos, 0.5f)
            }
            is FillSpec.Parallax -> {
                out.writeByte(3)
                out.writeInt(fill.bgArgb)
                BinaryWire.writeFiniteFloat(out, fill.bloomWidth, 0f)
                out.writeInt(fill.bloomArgb)
                val ls = fill.layers.take(16)
                out.writeByte(ls.size)
                for (l in ls) {
                    writeParallaxLayer(out, l)
                }
            }
            is FillSpec.Shader -> {
                out.writeByte(4)
                writeStr(out, fill.shaderId, 128)
                out.writeInt(fill.fallbackArgb)
                writeStr(out, fill.texture, 256)
                val uEntries = fill.uniforms.entries.take(Surface2DConstants.MAX_SHADER_UNIFORMS)
                out.writeByte(uEntries.size)
                for ((uName, uVec) in uEntries) {
                    writeStr(out, uName, 64)
                    val vCount = uVec.size.coerceIn(1, 4)
                    out.writeByte(vCount)
                    for (i in 0 until vCount) {
                        BinaryWire.writeFiniteFloat(out, uVec[i], 0f)
                    }
                }
            }
            is FillSpec.Mask -> {
                out.writeByte(5)
                writeStr(out, fill.baseTexture, 256)
                writeStr(out, fill.maskTexture, 256)
                out.writeInt(fill.tintArgb)
                BinaryWire.writeFiniteFloat(out, fill.threshold, 0.5f)
                BinaryWire.writeFiniteFloat(out, fill.feather, 0.025f)
            }
        }
    }

    private fun readFill(inp: DataInputStream): FillSpec = when (inp.readUnsignedByte()) {
        1 -> FillSpec.Outline(inp.readInt(), BinaryWire.readFiniteFloat(inp, 1f))
        2 -> FillSpec.Gradient(
            dir = GradientDir.entries.getOrElse(inp.readUnsignedByte()) { GradientDir.HORIZONTAL },
            fromArgb = inp.readInt(),
            toArgb = inp.readInt(),
            hasMid = inp.readBoolean(),
            midArgb = inp.readInt(),
            midPos = BinaryWire.readClampedFloat(inp, 0.05f, 0.95f, 0.5f)
        )
        3 -> {
            val bg = inp.readInt()
            val bw = BinaryWire.readFiniteFloat(inp, 0f)
            val bc = inp.readInt()
            val cnt = inp.readUnsignedByte().coerceAtMost(16)
            val layers = ArrayList<ParallaxLayer>(cnt)
            repeat(cnt) {
                layers.add(readParallaxLayer(inp))
            }
            FillSpec.Parallax(bg, bw, bc, layers)
        }
        4 -> {
            val shaderId = readStr(inp)
            val fallbackArgb = inp.readInt()
            val tex = readStr(inp)
            val uCount = inp.readUnsignedByte().coerceAtMost(Surface2DConstants.MAX_SHADER_UNIFORMS)
            val uniforms = if (uCount == 0) emptyMap() else LinkedHashMap<String, List<Float>>(uCount)
            if (uniforms is LinkedHashMap) {
                repeat(uCount) {
                    val uName = readStr(inp)
                    val vLen = inp.readUnsignedByte().coerceIn(1, 4)
                    val vec = ArrayList<Float>(vLen)
                    repeat(vLen) {
                        vec.add(BinaryWire.readFiniteFloat(inp, 0f))
                    }
                    if (uName.isNotEmpty()) {
                        uniforms[uName] = vec
                    }
                }
            }
            FillSpec.Shader(shaderId, fallbackArgb, tex, uniforms)
        }
        5 -> FillSpec.Mask(
            baseTexture = readStr(inp),
            maskTexture = readStr(inp),
            tintArgb = inp.readInt(),
            threshold = BinaryWire.readClampedFloat(inp, 0f, 1f, 0.5f),
            feather = BinaryWire.readClampedFloat(inp, 0.0005f, 0.5f, 0.025f)
        )
        else -> FillSpec.Solid(inp.readInt())
    }

    private fun writeParallaxLayer(out: DataOutputStream, l: ParallaxLayer) {
        when (l) {
            is ParallaxLayer.Texture -> {
                out.writeByte(0)
                writeStr(out, l.texture, 256)
                BinaryWire.writeFiniteFloat(out, l.u, 0f)
                BinaryWire.writeFiniteFloat(out, l.v, 0f)
                BinaryWire.writeFiniteFloat(out, l.uw, 64f)
                BinaryWire.writeFiniteFloat(out, l.vh, 64f)
                BinaryWire.writeFiniteFloat(out, l.scale, 1f)
                BinaryWire.writeFiniteFloat(out, l.speedX, 0f)
                BinaryWire.writeFiniteFloat(out, l.speedY, 0f)
                BinaryWire.writeFiniteFloat(out, l.alpha, 1f)
                out.writeInt(l.color)
            }
            is ParallaxLayer.Gradient -> {
                out.writeByte(1)
                out.writeInt(l.fromColor)
                out.writeInt(l.midColor)
                out.writeInt(l.toColor)
                BinaryWire.writeFiniteFloat(out, l.midPos, 0.5f)
                BinaryWire.writeFiniteFloat(out, l.alpha, 1f)
            }
            is ParallaxLayer.Stripes -> {
                out.writeByte(2)
                BinaryWire.writeFiniteFloat(out, l.stepPx, 18f)
                BinaryWire.writeFiniteFloat(out, l.stripeWidth, 6f)
                BinaryWire.writeFiniteFloat(out, l.speedX, 0f)
                out.writeInt(l.color)
                BinaryWire.writeFiniteFloat(out, l.alpha, 1f)
            }
            is ParallaxLayer.Ripples -> {
                out.writeByte(3)
                out.writeInt(l.rows)
                BinaryWire.writeFiniteFloat(out, l.rowGap, 4f)
                BinaryWire.writeFiniteFloat(out, l.offsetY, 1f)
                out.writeInt(l.segments)
                BinaryWire.writeFiniteFloat(out, l.baseLen, 24f)
                BinaryWire.writeFiniteFloat(out, l.ampLen, 12f)
                BinaryWire.writeFiniteFloat(out, l.speedX, 0f)
                BinaryWire.writeFiniteFloat(out, l.thickness, 1f)
                out.writeInt(l.seed)
                out.writeInt(l.color)
                out.writeInt(l.altColor)
                BinaryWire.writeFiniteFloat(out, l.alpha, 1f)
            }
            is ParallaxLayer.Particles -> {
                out.writeByte(4)
                out.writeInt(l.count)
                BinaryWire.writeFiniteFloat(out, l.minW, 1f)
                BinaryWire.writeFiniteFloat(out, l.maxW, 4f)
                BinaryWire.writeFiniteFloat(out, l.speedX, 0f)
                BinaryWire.writeFiniteFloat(out, l.thickness, 1f)
                out.writeInt(l.seed)
                out.writeInt(l.color)
                out.writeInt(l.altColor)
                BinaryWire.writeFiniteFloat(out, l.alpha, 1f)
            }
            is ParallaxLayer.Steps -> {
                out.writeByte(5)
                out.writeInt(l.count)
                BinaryWire.writeFiniteFloat(out, l.stepHz, 0f)
                out.writeBoolean(l.risers)
                BinaryWire.writeFiniteFloat(out, l.thickness, 1f)
                out.writeInt(l.seed)
                out.writeInt(l.color)
                out.writeInt(l.altColor)
                BinaryWire.writeFiniteFloat(out, l.alpha, 1f)
            }
        }
    }

    private fun readParallaxLayer(inp: DataInputStream): ParallaxLayer = when (inp.readUnsignedByte()) {
        0 -> ParallaxLayer.Texture(
            texture = readStr(inp),
            u = BinaryWire.readFiniteFloat(inp, 0f),
            v = BinaryWire.readFiniteFloat(inp, 0f),
            uw = BinaryWire.readFiniteFloat(inp, 64f),
            vh = BinaryWire.readFiniteFloat(inp, 64f),
            scale = BinaryWire.readClampedFloat(inp, 0.1f, 16f, 1f),
            speedX = BinaryWire.readFiniteFloat(inp, 0f),
            speedY = BinaryWire.readFiniteFloat(inp, 0f),
            alpha = BinaryWire.readClampedFloat(inp, 0f, 1f, 1f),
            color = inp.readInt()
        )
        1 -> ParallaxLayer.Gradient(
            fromColor = inp.readInt(),
            midColor = inp.readInt(),
            toColor = inp.readInt(),
            midPos = BinaryWire.readClampedFloat(inp, 0.05f, 0.95f, 0.5f),
            alpha = BinaryWire.readClampedFloat(inp, 0f, 1f, 1f)
        )
        2 -> ParallaxLayer.Stripes(
            stepPx = BinaryWire.readClampedFloat(inp, 2f, 256f, 18f),
            stripeWidth = BinaryWire.readClampedFloat(inp, 0.5f, 128f, 6f),
            speedX = BinaryWire.readFiniteFloat(inp, 0f),
            color = inp.readInt(),
            alpha = BinaryWire.readClampedFloat(inp, 0f, 1f, 1f)
        )
        4 -> ParallaxLayer.Particles(
            count = inp.readInt().coerceIn(1, 64),
            minW = BinaryWire.readFiniteFloat(inp, 1f),
            maxW = BinaryWire.readFiniteFloat(inp, 4f),
            speedX = BinaryWire.readFiniteFloat(inp, 0f),
            thickness = BinaryWire.readClampedFloat(inp, 0.5f, 16f, 1f),
            seed = inp.readInt(),
            color = inp.readInt(),
            altColor = inp.readInt(),
            alpha = BinaryWire.readClampedFloat(inp, 0f, 1f, 1f)
        )
        5 -> ParallaxLayer.Steps(
            count = inp.readInt().coerceIn(1, 64),
            stepHz = BinaryWire.readClampedFloat(inp, 0f, 60f, 0f),
            risers = inp.readBoolean(),
            thickness = BinaryWire.readClampedFloat(inp, 0.5f, 16f, 1f),
            seed = inp.readInt(),
            color = inp.readInt(),
            altColor = inp.readInt(),
            alpha = BinaryWire.readClampedFloat(inp, 0f, 1f, 1f)
        )
        else -> ParallaxLayer.Ripples(
            rows = inp.readInt().coerceIn(1, 16),
            rowGap = BinaryWire.readClampedFloat(inp, 0.5f, 64f, 4f),
            offsetY = BinaryWire.readFiniteFloat(inp, 1f),
            segments = inp.readInt().coerceIn(1, 32),
            baseLen = BinaryWire.readFiniteFloat(inp, 24f),
            ampLen = BinaryWire.readFiniteFloat(inp, 12f),
            speedX = BinaryWire.readFiniteFloat(inp, 0f),
            thickness = BinaryWire.readClampedFloat(inp, 0.5f, 16f, 1f),
            seed = inp.readInt(),
            color = inp.readInt(),
            altColor = inp.readInt(),
            alpha = BinaryWire.readClampedFloat(inp, 0f, 1f, 1f)
        )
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
        BinaryWire.writeFiniteFloat(out, bind.rotSpeedDegPerSec, 0f)
        BinaryWire.writeFiniteFloat(out, bind.stepHz, 0f)
        out.writeInt(bind.seed)
        BinaryWire.writeFiniteFloat(out, bind.jitterX, 0f)
        BinaryWire.writeFiniteFloat(out, bind.jitterY, 0f)
        BinaryWire.writeFiniteFloat(out, bind.jitterW, 0f)
        BinaryWire.writeFiniteFloat(out, bind.jitterH, 0f)
        writeStr(out, bind.impulseVar, 96)
        BinaryWire.writeFiniteFloat(out, bind.shakeX, 0f)
        BinaryWire.writeFiniteFloat(out, bind.shakeY, 0f)
        BinaryWire.writeFiniteFloat(out, bind.vibHz, 0f)
        BinaryWire.writeFiniteFloat(out, bind.vibX, 0f)
        BinaryWire.writeFiniteFloat(out, bind.vibY, 0f)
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
            rotSpeedDegPerSec = BinaryWire.readFiniteFloat(inp, 0f),
            stepHz = BinaryWire.readFiniteFloat(inp, 0f),
            seed = inp.readInt(),
            jitterX = BinaryWire.readFiniteFloat(inp, 0f),
            jitterY = BinaryWire.readFiniteFloat(inp, 0f),
            jitterW = BinaryWire.readFiniteFloat(inp, 0f),
            jitterH = BinaryWire.readFiniteFloat(inp, 0f),
            impulseVar = readStr(inp),
            shakeX = BinaryWire.readFiniteFloat(inp, 0f),
            shakeY = BinaryWire.readFiniteFloat(inp, 0f),
            vibHz = BinaryWire.readFiniteFloat(inp, 0f),
            vibX = BinaryWire.readFiniteFloat(inp, 0f),
            vibY = BinaryWire.readFiniteFloat(inp, 0f)
        )
    }

    private fun writeAffine(out: DataOutputStream, aff: AffineVarBinding?) {
        if (aff == null) {
            out.writeBoolean(false)
            return
        }
        out.writeBoolean(true)
        writeStr(out, aff.varName, 96)
        BinaryWire.writeFiniteFloat(out, aff.mult, 1f)
        BinaryWire.writeFiniteFloat(out, aff.offset, 0f)
        BinaryWire.writeFiniteFloat(out, aff.min, 0f)
        BinaryWire.writeFiniteFloat(out, aff.max, 1f)
    }

    private fun readAffine(inp: DataInputStream): AffineVarBinding? {
        if (!inp.readBoolean()) return null
        return AffineVarBinding(
            varName = readStr(inp),
            mult = BinaryWire.readFiniteFloat(inp, 1f),
            offset = BinaryWire.readFiniteFloat(inp, 0f),
            min = BinaryWire.readFiniteFloat(inp, 0f),
            max = BinaryWire.readFiniteFloat(inp, 1f)
        )
    }

    private fun writeClip(out: DataOutputStream, clip: ClipSpec?) {
        if (clip == null) {
            out.writeBoolean(false)
            return
        }
        out.writeBoolean(true)
        out.writeByte(clip.dir.ordinal)
        when (val r = clip.ratio) {
            is ScalarOrVar.Const -> {
                out.writeByte(0)
                BinaryWire.writeFiniteFloat(out, r.value, 1f)
            }
            is ScalarOrVar.Var -> {
                out.writeByte(1)
                writeStr(out, r.varName, 96)
            }
        }
        out.writeByte(clip.mode.ordinal)
    }

    private fun readClip(inp: DataInputStream): ClipSpec? {
        if (!inp.readBoolean()) return null
        val dir = ClipDir.entries.getOrElse(inp.readUnsignedByte()) { ClipDir.LEFT }
        val ratio = when (inp.readUnsignedByte()) {
            1 -> ScalarOrVar.Var(readStr(inp))
            else -> ScalarOrVar.Const(BinaryWire.readClampedFloat(inp, 0f, 1f, 1f))
        }
        val mode = ClipMode.entries.getOrElse(inp.readUnsignedByte()) { ClipMode.LOCAL }
        return ClipSpec(dir, ratio, mode)
    }

    private fun writeStr(out: DataOutputStream, s: String, maxChars: Int) {
        BinaryWire.writeBoundedUtf8(out, s, maxChars)
    }

    private fun readStr(inp: DataInputStream): String =
        BinaryWire.readBoundedUtf8(inp, MAX_UTF8_FIELD_BYTES)
}
