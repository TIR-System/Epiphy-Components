// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.scene

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.Tesselator
import com.mojang.blaze3d.vertex.VertexFormat
import com.mojang.math.Axis
import dev.epiphy.api.cache.BoundedCache
import dev.epiphy.api.cache.EvictionPolicy
import dev.epiphy.api.track.TrackInterpolator
import dev.epiphy.client.util.withPose
import dev.epiphy.surface2d.client.NativeSurface2DAccelerator
import dev.epiphy.surface2d.common.AffineVarBinding
import dev.epiphy.surface2d.common.ClipSpec
import dev.epiphy.surface2d.common.FillSpec
import dev.epiphy.surface2d.common.NodeAnchor
import dev.epiphy.surface2d.common.NodeBindSpec
import dev.epiphy.surface2d.common.SurfaceNode
import dev.epiphy.surface2d.common.SurfaceVarValue
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.renderer.GameRenderer
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.item.ItemStack
import net.minecraftforge.registries.ForgeRegistries
import org.joml.Matrix4f
import org.joml.Vector4f
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 声明式 2D 图元树求值与硬件批次绘制器（覆盖 `rect`、`sprite`、`nine_slice`、`item`、`text`、`group` 及 6 种 `fill` 策略）。
 *
 * 工作机制：
 * 1. 每帧读取当前面板的 `vars` 字典与 [TrackInterpolator] 通道快照，对 [NodeBindSpec]（仿射变量映射、连续旋转、`stepHz` 数字抖动、脉冲微震）和预编译 `$var` 模板段实时求值；
 * 2. 连续的 `POSITION_COLOR` 图元（`Solid`、`Outline`、`Gradient`、`Parallax`、`Shader` 回退）在整棵节点树内通过 [ColorBatchScope] 合并到同一 `Tesselator` 批次提交，仅在切换纹理、文本、物品或硬件 `scissor` 裁剪边界时 flush；`NineSlice` 在单次 `POSITION_TEX_COLOR` 批次内一次性提交 9 宫格；
 * 3. 支持 `clip.mode = "local"`（局部几何/UV 比例收缩，兼容带旋转角的容器）与 `clip.mode = "scissor"`（轴对齐硬件裁剪），并提供 [estimateNodeTreeBounds] 供离屏 FBO 与世界平面交互热区动态计算紧致包围盒。
 *
 * 已知边界：
 * - 必须在客户端渲染线程调用；`ItemIcon` 节点仅在标准 `GuiGraphics` 正交屏幕/界面上下文中绘制，在三维世界平面（`world_plane`）非屏幕正交上下文中跳过 `renderItem` 以避免污染外层世界光照矩阵。
 */
object Surface2DPrimitiveRenderer {

    private val itemStackCache = BoundedCache<String, ItemStack>(256, EvictionPolicy.LRU)
    private val resourceLocationCache = BoundedCache<String, ResourceLocation>(512, EvictionPolicy.LRU)
    private val textTemplateCache = BoundedCache<String, List<TextSegment>>(512, EvictionPolicy.LRU)
    private val VAR_PLACEHOLDER_REGEX = Regex("""\$([A-Za-z0-9_]+)""")

    private val IDENTITY_TRANSFORM = EvaluatedTransform(0f, 0f, 0f, 0f, 1f, 0f)
    private val scratchVecA = Vector4f()
    private val scratchVecB = Vector4f()
    private val scratchTextSb = StringBuilder(64)

    private sealed interface TextSegment {
        data class Literal(val text: String) : TextSegment
        data class VarRef(val key: String, val rawToken: String) : TextSegment
    }

    data class Bounds2D(
        val minX: Float,
        val minY: Float,
        val maxX: Float,
        val maxY: Float
    ) {
        val width: Float get() = max(0f, maxX - minX)
        val height: Float get() = max(0f, maxY - minY)
    }

    class EvalContext(
        val vars: Map<String, SurfaceVarValue>,
        val tracks: TrackInterpolator,
        val ageSeconds: Double,
        val parentAlpha: Float = 1.0f,
        val inWorldPlane: Boolean = false,
        val hoverActive: Boolean = false
    ) {
        fun readNumeric(varName: String, fallback: Double = 0.0): Double {
            val clean = if (varName.startsWith("$")) varName.substring(1) else varName
            if (clean == "hover") return if (hoverActive) 1.0 else (vars["hover"]?.asDouble(fallback) ?: fallback)
            val fromTrack = tracks.getValue(clean, Double.NaN)
            if (fromTrack.isFinite()) return fromTrack
            return vars[clean]?.asDouble(fallback) ?: fallback
        }

        fun interpolateText(template: String): String {
            if (!template.contains('$')) return template
            val segments = getOrCompileTemplate(template)
            if (segments.size == 1 && segments[0] is TextSegment.Literal) {
                return (segments[0] as TextSegment.Literal).text
            }
            scratchTextSb.setLength(0)
            for (seg in segments) {
                when (seg) {
                    is TextSegment.Literal -> scratchTextSb.append(seg.text)
                    is TextSegment.VarRef -> {
                        if (seg.key == "hover" && hoverActive) {
                            scratchTextSb.append("true")
                        } else {
                            val v = vars[seg.key]
                            if (v != null) {
                                scratchTextSb.append(v.asString())
                            } else {
                                val tr = tracks.getValue(seg.key, Double.NaN)
                                if (tr.isFinite()) {
                                    appendTwoDecimals(scratchTextSb, tr)
                                } else {
                                    scratchTextSb.append(seg.rawToken)
                                }
                            }
                        }
                    }
                }
            }
            return scratchTextSb.toString()
        }
    }

    data class EvaluatedTransform(
        val dx: Float,
        val dy: Float,
        val dw: Float,
        val dh: Float,
        val alphaMul: Float,
        val extraAngleDeg: Float
    )

    /**
     * 帧内连续 `POSITION_COLOR` 图元合批器：避免相邻纯色/渐变/描边/视差节点反复启停 `Tesselator` 与切换着色器。
     */
    private class ColorBatchScope {
        private var active: Boolean = false
        private var builder: BufferBuilder? = null

        fun acquireBuilder(): BufferBuilder? {
            if (!RenderSystem.isOnRenderThread()) return null
            if (!active) {
                RenderSystem.enableBlend()
                RenderSystem.defaultBlendFunc()
                RenderSystem.setShader(GameRenderer::getPositionColorShader)
                val b = Tesselator.getInstance().builder
                b.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR)
                builder = b
                active = true
            }
            return builder
        }

        fun flush() {
            if (!active) return
            active = false
            builder = null
            Tesselator.getInstance().end()
        }
    }

    private fun getOrCompileTemplate(template: String): List<TextSegment> {
        textTemplateCache.get(template)?.let { return it }
        val result = ArrayList<TextSegment>(4)
        var lastIdx = 0
        for (m in VAR_PLACEHOLDER_REGEX.findAll(template)) {
            if (m.range.first > lastIdx) {
                result.add(TextSegment.Literal(template.substring(lastIdx, m.range.first)))
            }
            result.add(TextSegment.VarRef(m.groupValues[1], m.value))
            lastIdx = m.range.last + 1
        }
        if (lastIdx < template.length) {
            result.add(TextSegment.Literal(template.substring(lastIdx)))
        }
        val frozen = if (result.isEmpty()) listOf(TextSegment.Literal(template)) else result
        textTemplateCache.set(template, frozen)
        return frozen
    }

    private fun appendTwoDecimals(sb: StringBuilder, value: Double) {
        val scaled = (value * 100.0).roundToInt()
        val neg = scaled < 0
        val absVal = abs(scaled)
        if (neg) sb.append('-')
        sb.append(absVal / 100)
        sb.append('.')
        val frac = absVal % 100
        if (frac < 10) sb.append('0')
        sb.append(frac)
    }

    private fun resolveResourceLocation(raw: String): ResourceLocation? {
        resourceLocationCache.get(raw)?.let { return it }
        val parsed = ResourceLocation.tryParse(raw) ?: return null
        resourceLocationCache.set(raw, parsed)
        return parsed
    }

    /**
     * 静态估算节点树的局部紧致包围盒，供离屏 FBO 尺寸分配与 `world_plane` 悬停命中盒推导使用。
     */
    fun estimateNodeTreeBounds(nodes: List<SurfaceNode>): Bounds2D {
        if (nodes.isEmpty()) return Bounds2D(-64f, -32f, 64f, 32f)
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY

        fun visit(list: List<SurfaceNode>, offX: Float, offY: Float, parentScale: Float) {
            for (n in list) {
                val nx = offX + n.x * parentScale
                val ny = offY + n.y * parentScale
                val s = parentScale * n.scale.coerceIn(0.1f, 8f)
                when (n) {
                    is SurfaceNode.Group -> visit(n.children, nx, ny, s)
                    is SurfaceNode.Rect -> {
                        val (ox, oy) = resolveAnchoredOrigin(n.anchor, n.w, n.h)
                        minX = min(minX, nx + ox * s)
                        minY = min(minY, ny + oy * s)
                        maxX = max(maxX, nx + (ox + n.w) * s)
                        maxY = max(maxY, ny + (oy + n.h) * s)
                    }
                    is SurfaceNode.Sprite -> {
                        val (ox, oy) = resolveAnchoredOrigin(n.anchor, n.w, n.h)
                        minX = min(minX, nx + ox * s)
                        minY = min(minY, ny + oy * s)
                        maxX = max(maxX, nx + (ox + n.w) * s)
                        maxY = max(maxY, ny + (oy + n.h) * s)
                    }
                    is SurfaceNode.NineSlice -> {
                        val (ox, oy) = resolveAnchoredOrigin(n.anchor, n.w, n.h)
                        minX = min(minX, nx + ox * s)
                        minY = min(minY, ny + oy * s)
                        maxX = max(maxX, nx + (ox + n.w) * s)
                        maxY = max(maxY, ny + (oy + n.h) * s)
                    }
                    is SurfaceNode.ItemIcon -> {
                        val (ox, oy) = resolveAnchoredOrigin(n.anchor, 16f, 16f)
                        minX = min(minX, nx + ox * s)
                        minY = min(minY, ny + oy * s)
                        maxX = max(maxX, nx + (ox + 16f) * s)
                        maxY = max(maxY, ny + (oy + 16f) * s)
                    }
                    is SurfaceNode.Text -> {
                        val estW = (n.textTemplate.length * 7f).coerceIn(16f, 240f)
                        val (ox, oy) = resolveAnchoredOrigin(n.anchor, estW, 10f)
                        minX = min(minX, nx + ox * s)
                        minY = min(minY, ny + oy * s)
                        maxX = max(maxX, nx + (ox + estW) * s)
                        maxY = max(maxY, ny + (oy + 10f) * s)
                    }
                }
            }
        }

        visit(nodes, 0f, 0f, 1f)
        if (!minX.isFinite() || !minY.isFinite() || !maxX.isFinite() || !maxY.isFinite()) {
            return Bounds2D(-64f, -32f, 64f, 32f)
        }
        return Bounds2D(minX, minY, maxX, maxY)
    }

    fun evaluateBind(bind: NodeBindSpec?, ctx: EvalContext): EvaluatedTransform {
        if (bind == null) return IDENTITY_TRANSFORM

        fun evalAff(aff: AffineVarBinding?): Float {
            if (aff == null) return 0f
            val raw = ctx.readNumeric(aff.varName, 0.0).toFloat()
            val clamped = raw.coerceIn(min(aff.min, aff.max), max(aff.min, aff.max))
            return aff.offset + clamped * aff.mult
        }

        var dx = evalAff(bind.x)
        var dy = evalAff(bind.y)
        var dw = evalAff(bind.w)
        var dh = evalAff(bind.h)
        val alphaMul = if (bind.alpha != null) evalAff(bind.alpha).coerceIn(0f, 1f) else 1f
        var extraAngle = evalAff(bind.angle) + (bind.rotSpeedDegPerSec * ctx.ageSeconds.toFloat())

        if (bind.stepHz > 0f) {
            val stepIdx = floor(ctx.ageSeconds * bind.stepHz.toDouble()).toLong()
            if (bind.jitterX != 0f) dx += (hashSigned(stepIdx * 17L + bind.seed) * bind.jitterX)
            if (bind.jitterY != 0f) dy += (hashSigned(stepIdx * 31L + bind.seed + 7L) * bind.jitterY)
            if (bind.jitterW != 0f) dw += (hashSigned(stepIdx * 47L + bind.seed + 13L) * bind.jitterW)
            if (bind.jitterH != 0f) dh += (hashSigned(stepIdx * 61L + bind.seed + 29L) * bind.jitterH)
        }

        if (bind.impulseVar.isNotEmpty() && (bind.shakeX != 0f || bind.shakeY != 0f)) {
            val imp = ctx.readNumeric(bind.impulseVar, 0.0).toFloat().coerceIn(0f, 2f)
            if (imp > 0.005f) {
                val phase = ctx.ageSeconds * 55.0 + bind.seed * 1.7
                dx += (sin(phase).toFloat() * bind.shakeX * imp)
                dy += (cos(phase * 1.31).toFloat() * bind.shakeY * imp)
            }
        }

        if (bind.vibHz > 0f && (bind.vibX != 0f || bind.vibY != 0f)) {
            val w = ctx.ageSeconds * bind.vibHz * 2.0 * PI + bind.seed
            dx += sin(w).toFloat() * bind.vibX
            dy += cos(w * 1.17).toFloat() * bind.vibY
        }

        if (!extraAngle.isFinite()) extraAngle = 0f
        return EvaluatedTransform(dx, dy, dw, dh, alphaMul, extraAngle)
    }

    fun evaluateClipRatio(clip: ClipSpec?, ctx: EvalContext): Float {
        if (clip == null) return 1.0f
        val r = clip.ratioVarOrLiteral.trim()
        val num = if (r.startsWith("$")) {
            ctx.readNumeric(r.substring(1), 1.0).toFloat()
        } else {
            r.toFloatOrNull() ?: ctx.readNumeric(r, 1.0).toFloat()
        }
        return if (num.isFinite()) num.coerceIn(0f, 1f) else 1.0f
    }

    fun renderNodeList(
        graphics: GuiGraphics,
        font: Font?,
        nodes: List<SurfaceNode>,
        ctx: EvalContext
    ) {
        if (nodes.isEmpty()) return
        val batch = ColorBatchScope()
        try {
            renderNodeListInternal(graphics, font, nodes, ctx, batch)
        } finally {
            batch.flush()
        }
    }

    private fun renderNodeListInternal(
        graphics: GuiGraphics,
        font: Font?,
        nodes: List<SurfaceNode>,
        ctx: EvalContext,
        batch: ColorBatchScope
    ) {
        for (i in nodes.indices) {
            renderSingleNode(graphics, font, nodes[i], ctx, batch)
        }
    }

    private fun renderSingleNode(
        graphics: GuiGraphics,
        font: Font?,
        node: SurfaceNode,
        ctx: EvalContext,
        batch: ColorBatchScope
    ) {
        val tr = evaluateBind(node.bind, ctx)
        val effAlpha = (ctx.parentAlpha * node.alpha * tr.alphaMul).coerceIn(0f, 1f)
        if (effAlpha <= 0.005f) return

        val pose = graphics.pose()
        val px = node.x + tr.dx
        val py = node.y + tr.dy
        val totalAngle = node.angleDeg + tr.extraAngleDeg

        pose.withPose {
            if (px != 0f || py != 0f) {
                translate(px.toDouble(), py.toDouble(), 0.0)
            }
            if (abs(totalAngle) > 0.01f) {
                mulPose(Axis.ZP.rotationDegrees(totalAngle))
            }
            if (abs(node.scale - 1.0f) > 0.005f) {
                scale(node.scale, node.scale, 1.0f)
            }

            when (node) {
                is SurfaceNode.Group -> {
                    val clip = node.clip
                    val childCtx = if (effAlpha == ctx.parentAlpha) {
                        ctx
                    } else {
                        EvalContext(ctx.vars, ctx.tracks, ctx.ageSeconds, effAlpha, ctx.inWorldPlane, ctx.hoverActive)
                    }
                    val useScissor = clip != null && clip.mode == "scissor" && !ctx.inWorldPlane && abs(totalAngle) < 0.1f
                    if (useScissor && clip != null) {
                        val clipRatio = evaluateClipRatio(clip, childCtx)
                        if (clipRatio <= 0.001f) return@withPose
                        val bounds = estimateNodeTreeBounds(node.children)
                        var bx0 = bounds.minX
                        var by0 = bounds.minY
                        var bx1 = bounds.maxX
                        var by1 = bounds.maxY
                        when (clip.dir) {
                            "right" -> bx0 = bx1 - (bx1 - bx0) * clipRatio
                            "top" -> by1 = by0 + (by1 - by0) * clipRatio
                            "bottom" -> by0 = by1 - (by1 - by0) * clipRatio
                            else -> bx1 = bx0 + (bx1 - bx0) * clipRatio
                        }
                        val mat = last().pose()
                        scratchVecA.set(bx0, by0, 0f, 1f).mul(mat)
                        scratchVecB.set(bx1, by1, 0f, 1f).mul(mat)
                        val sx0 = min(scratchVecA.x, scratchVecB.x).roundToInt()
                        val sy0 = min(scratchVecA.y, scratchVecB.y).roundToInt()
                        val sx1 = max(scratchVecA.x, scratchVecB.x).roundToInt()
                        val sy1 = max(scratchVecA.y, scratchVecB.y).roundToInt()
                        if (sx1 <= sx0 || sy1 <= sy0) return@withPose
                        batch.flush()
                        graphics.enableScissor(sx0, sy0, sx1, sy1)
                        try {
                            renderNodeListInternal(graphics, font, node.children, childCtx, batch)
                            batch.flush()
                        } finally {
                            graphics.disableScissor()
                        }
                    } else {
                        renderNodeListInternal(graphics, font, node.children, childCtx, batch)
                    }
                }
                is SurfaceNode.Rect -> renderRectNode(graphics, node, tr, effAlpha, ctx, batch)
                is SurfaceNode.Sprite -> {
                    batch.flush()
                    renderSpriteNode(graphics, node, tr, effAlpha, ctx)
                }
                is SurfaceNode.NineSlice -> {
                    batch.flush()
                    renderNineSliceNode(graphics, node, tr, effAlpha)
                }
                is SurfaceNode.ItemIcon -> {
                    if (!ctx.inWorldPlane) {
                        batch.flush()
                        renderItemNode(graphics, node)
                    }
                }
                is SurfaceNode.Text -> {
                    batch.flush()
                    renderTextNode(graphics, font, node, effAlpha, ctx)
                }
            }
        }
    }

    private fun resolveAnchoredOrigin(anchor: NodeAnchor, w: Float, h: Float): Pair<Float, Float> = when (anchor) {
        NodeAnchor.CENTER -> (-w * 0.5f) to (-h * 0.5f)
        NodeAnchor.LEFT -> 0f to (-h * 0.5f)
        NodeAnchor.TOP_RIGHT -> (-w) to 0f
        NodeAnchor.RIGHT -> (-w) to (-h * 0.5f)
        NodeAnchor.TOP_LEFT -> 0f to 0f
    }

    private fun renderRectNode(
        graphics: GuiGraphics,
        node: SurfaceNode.Rect,
        tr: EvaluatedTransform,
        effAlpha: Float,
        ctx: EvalContext,
        batch: ColorBatchScope
    ) {
        val fullW = max(0f, node.w + tr.dw)
        val fullH = max(0f, node.h + tr.dh)
        if (fullW <= 0.01f || fullH <= 0.01f) return

        val (ox, oy) = resolveAnchoredOrigin(node.anchor, fullW, fullH)
        val clipRatio = evaluateClipRatio(node.clip, ctx)
        if (clipRatio <= 0.001f) return

        var drawX = ox
        var drawY = oy
        var drawW = fullW
        var drawH = fullH
        if (node.clip != null && clipRatio < 0.999f) {
            when (node.clip.dir) {
                "right" -> {
                    drawW = fullW * clipRatio
                    drawX = ox + (fullW - drawW)
                }
                "top" -> drawH = fullH * clipRatio
                "bottom" -> {
                    drawH = fullH * clipRatio
                    drawY = oy + (fullH - drawH)
                }
                else -> drawW = fullW * clipRatio
            }
        }
        if (drawW <= 0.01f || drawH <= 0.01f) return

        val mat = graphics.pose().last().pose()
        when (val fill = node.fill) {
            is FillSpec.Solid -> {
                val buf = batch.acquireBuilder() ?: return
                putSolidQuad(buf, mat, drawX, drawY, drawX + drawW, drawY + drawH, mulAlpha(fill.argb, effAlpha))
            }
            is FillSpec.Outline -> {
                val buf = batch.acquireBuilder() ?: return
                val col = mulAlpha(fill.argb, effAlpha)
                val t = min(fill.thickness, min(drawW, drawH) * 0.5f)
                putSolidQuad(buf, mat, drawX, drawY, drawX + drawW, drawY + t, col)
                putSolidQuad(buf, mat, drawX, drawY + drawH - t, drawX + drawW, drawY + drawH, col)
                putSolidQuad(buf, mat, drawX, drawY + t, drawX + t, drawY + drawH - t, col)
                putSolidQuad(buf, mat, drawX + drawW - t, drawY + t, drawX + drawW, drawY + drawH - t, col)
            }
            is FillSpec.Gradient -> {
                val buf = batch.acquireBuilder() ?: return
                val cFrom = mulAlpha(fill.fromArgb, effAlpha)
                val cTo = mulAlpha(fill.toArgb, effAlpha)
                if (fill.dir == "v") {
                    if (fill.hasMid) {
                        val cMid = mulAlpha(fill.midArgb, effAlpha)
                        val splitY = drawY + drawH * fill.midPos.coerceIn(0.05f, 0.95f)
                        putGradQuadV(buf, mat, drawX, drawY, drawX + drawW, splitY, cFrom, cMid)
                        putGradQuadV(buf, mat, drawX, splitY, drawX + drawW, drawY + drawH, cMid, cTo)
                    } else {
                        putGradQuadV(buf, mat, drawX, drawY, drawX + drawW, drawY + drawH, cFrom, cTo)
                    }
                } else {
                    if (fill.hasMid) {
                        val cMid = mulAlpha(fill.midArgb, effAlpha)
                        val splitX = drawX + drawW * fill.midPos.coerceIn(0.05f, 0.95f)
                        putGradQuadH(buf, mat, drawX, drawY, splitX, drawY + drawH, cFrom, cMid)
                        putGradQuadH(buf, mat, splitX, drawY, drawX + drawW, drawY + drawH, cMid, cTo)
                    } else {
                        putGradQuadH(buf, mat, drawX, drawY, drawX + drawW, drawY + drawH, cFrom, cTo)
                    }
                }
            }
            is FillSpec.Mask -> {
                batch.flush()
                val c = mulAlpha(fill.tintArgb, effAlpha)
                val uEnd = if (node.clip != null && node.clip.dir == "left") clipRatio else 1f
                NativeSurface2DAccelerator.INSTANCE.drawMaskedGradientRect(
                    mat,
                    fill.baseTexture,
                    fill.maskTexture,
                    drawX, drawY, 0f, drawW, drawH,
                    0f, 0f, uEnd, 1f,
                    0f, 0f, uEnd, 1f,
                    c, c, c, c,
                    fill.threshold,
                    fill.feather
                )
            }
            is FillSpec.Shader -> {
                val buf = batch.acquireBuilder() ?: return
                putSolidQuad(buf, mat, drawX, drawY, drawX + drawW, drawY + drawH, mulAlpha(fill.fallbackArgb, effAlpha))
            }
            is FillSpec.Parallax -> {
                val buf = batch.acquireBuilder() ?: return
                renderParallaxRectIntoBatch(buf, mat, ox, oy, fullW, fullH, drawX, drawY, drawW, drawH, fill, effAlpha, ctx.ageSeconds)
            }
        }
    }

    private fun renderParallaxRectIntoBatch(
        buf: BufferBuilder,
        mat: Matrix4f,
        originX: Float,
        originY: Float,
        fullW: Float,
        fullH: Float,
        clipX: Float,
        clipY: Float,
        clipW: Float,
        clipH: Float,
        fill: FillSpec.Parallax,
        effAlpha: Float,
        ageSec: Double
    ) {
        val clipMaxX = clipX + clipW
        val clipMaxY = clipY + clipH

        if ((fill.bgArgb ushr 24) > 0) {
            putSolidQuad(buf, mat, clipX, clipY, clipMaxX, clipMaxY, mulAlpha(fill.bgArgb, effAlpha))
        }

        for (layer in fill.layers) {
            val lAlpha = (effAlpha * layer.alpha).coerceIn(0f, 1f)
            if (lAlpha <= 0.005f) continue
            when (layer.kind) {
                "gradient" -> {
                    val cFrom = mulAlpha(layer.fromColor, lAlpha)
                    val cMid = mulAlpha(layer.midColor, lAlpha)
                    val cTo = mulAlpha(layer.toColor, lAlpha)
                    val splitX = originX + fullW * layer.midPos.coerceIn(0.05f, 0.95f)
                    val leftEnd = min(splitX, clipMaxX)
                    if (leftEnd > clipX) {
                        putGradQuadH(buf, mat, clipX, clipY, leftEnd, clipMaxY, cFrom, cMid)
                    }
                    if (clipMaxX > splitX) {
                        val rStart = max(clipX, splitX)
                        putGradQuadH(buf, mat, rStart, clipY, clipMaxX, clipMaxY, cMid, cTo)
                    }
                }
                "stripes" -> {
                    val step = layer.stepPx.coerceAtLeast(4f)
                    val scroll = ((ageSec * layer.speedX) % step.toDouble()).toFloat()
                    val col = mulAlpha(layer.color, lAlpha)
                    var sx = originX - step + scroll
                    while (sx < clipMaxX + step) {
                        val x0 = max(clipX, sx)
                        val x1 = min(clipMaxX, sx + layer.stripeWidth)
                        if (x1 > x0) {
                            putSolidQuad(buf, mat, x0, clipY, x1, clipMaxY, col)
                        }
                        sx += step
                    }
                }
                "ripples" -> {
                    val colMain = mulAlpha(layer.color, lAlpha)
                    val colAlt = mulAlpha(layer.altColor, lAlpha)
                    val period = fullW.coerceAtLeast(32f)
                    for (r in 0 until layer.rows) {
                        val ry = originY + layer.offsetY + r * layer.rowGap
                        if (ry + layer.thickness < clipY || ry > clipMaxY) continue
                        val y0 = max(clipY, ry)
                        val y1 = min(clipMaxY, ry + layer.thickness)
                        val segSpan = period / layer.segments.coerceAtLeast(1)
                        for (s in 0 until layer.segments) {
                            val seed = layer.seed + r * 31 + s * 17
                            val breathe = sin(ageSec * 2.1 + seed * 0.7).toFloat()
                            val len = (layer.baseLen + layer.ampLen * breathe).coerceAtLeast(2f)
                            val rawX = ((s * segSpan + ageSec * layer.speedX + hashUnit(seed.toLong()) * segSpan) % period.toDouble()).toFloat()
                            val wrappedX = originX + (if (rawX < 0f) rawX + period else rawX)
                            val x0 = max(clipX, wrappedX)
                            val x1 = min(clipMaxX, wrappedX + len)
                            if (x1 > x0) {
                                putSolidQuad(buf, mat, x0, y0, x1, y1, if (((r + s) and 1) == 0) colMain else colAlt)
                            }
                        }
                    }
                }
                "particles" -> {
                    val colMain = mulAlpha(layer.color, lAlpha)
                    val colAlt = mulAlpha(layer.altColor, lAlpha)
                    val period = (fullW + 24f).coerceAtLeast(32f)
                    for (i in 0 until layer.count) {
                        val seed = (layer.seed * 73 + i * 37).toLong()
                        val py = originY + hashUnit(seed + 11L) * max(1f, fullH - layer.thickness)
                        if (py + layer.thickness < clipY || py > clipMaxY) continue
                        val pw = layer.minW + hashUnit(seed + 23L) * max(0f, layer.maxW - layer.minW)
                        val speed = layer.speedX * (0.7f + 0.6f * hashUnit(seed + 41L))
                        val rawX = ((hashUnit(seed) * period + ageSec * speed) % period.toDouble()).toFloat()
                        val px = originX - 12f + (if (rawX < 0f) rawX + period else rawX)
                        val x0 = max(clipX, px)
                        val x1 = min(clipMaxX, px + pw)
                        if (x1 > x0) {
                            putSolidQuad(buf, mat, x0, max(clipY, py), x1, min(clipMaxY, py + layer.thickness), if ((i and 1) == 0) colMain else colAlt)
                        }
                    }
                }
                "steps" -> {
                    val colMain = mulAlpha(layer.color, lAlpha)
                    val colAlt = mulAlpha(layer.altColor, lAlpha)
                    val cnt = layer.count.coerceAtLeast(1)
                    val segW = fullW / cnt
                    val tickStep = if (layer.stepHz > 0f) floor(ageSec * layer.stepHz).toLong() else 0L
                    var prevY = Float.NaN
                    for (i in 0 until cnt) {
                        val hOff = hashUnit(tickStep * 29L + layer.seed + i * 19L) * max(0f, fullH - layer.thickness)
                        val sy = originY + hOff
                        val sx0 = max(clipX, originX + i * segW)
                        val sx1 = min(clipMaxX, originX + (i + 1) * segW)
                        if (sx1 > sx0 && sy + layer.thickness >= clipY && sy <= clipMaxY) {
                            putSolidQuad(buf, mat, sx0, max(clipY, sy), sx1, min(clipMaxY, sy + layer.thickness), if ((i and 1) == 0) colMain else colAlt)
                            if (layer.risers && prevY.isFinite() && sx0 > clipX) {
                                val ry0 = max(clipY, min(prevY, sy))
                                val ry1 = min(clipMaxY, max(prevY, sy) + layer.thickness)
                                if (ry1 > ry0) {
                                    putSolidQuad(buf, mat, sx0, ry0, min(clipMaxX, sx0 + layer.thickness), ry1, colAlt)
                                }
                            }
                        }
                        prevY = sy
                    }
                }
            }
        }

        if (fill.bloomWidth > 0.5f && clipW > 1f) {
            val bStart = max(clipX, clipMaxX - fill.bloomWidth)
            val hiCol = mulAlpha(fill.bloomArgb, effAlpha)
            val loCol = hiCol and 0x00FFFFFF
            putGradQuadH(buf, mat, bStart, clipY, clipMaxX, clipMaxY, loCol, hiCol)
        }
    }

    private fun renderSpriteNode(
        graphics: GuiGraphics,
        node: SurfaceNode.Sprite,
        tr: EvaluatedTransform,
        effAlpha: Float,
        ctx: EvalContext
    ) {
        val rl = resolveResourceLocation(node.texture) ?: return
        val fullW = max(0f, node.w + tr.dw)
        val fullH = max(0f, node.h + tr.dh)
        if (fullW <= 0.01f || fullH <= 0.01f) return
        val (ox, oy) = resolveAnchoredOrigin(node.anchor, fullW, fullH)
        val ratio = evaluateClipRatio(node.clip, ctx)
        if (ratio <= 0.001f) return

        val drawW = (if (node.clip != null && (node.clip.dir == "left" || node.clip.dir == "right")) fullW * ratio else fullW).roundToInt()
        val drawH = (if (node.clip != null && (node.clip.dir == "top" || node.clip.dir == "bottom")) fullH * ratio else fullH).roundToInt()
        if (drawW <= 0 || drawH <= 0) return

        val c = mulAlpha(node.tintArgb, effAlpha)
        RenderSystem.enableBlend()
        RenderSystem.setShaderColor(
            ((c ushr 16) and 0xFF) / 255f,
            ((c ushr 8) and 0xFF) / 255f,
            (c and 0xFF) / 255f,
            ((c ushr 24) and 0xFF) / 255f
        )
        try {
            graphics.blit(
                rl,
                ox.roundToInt(),
                oy.roundToInt(),
                drawW,
                drawH,
                node.u,
                node.v,
                (node.uw * (drawW.toFloat() / fullW)).roundToInt().coerceAtLeast(1),
                (node.vh * (drawH.toFloat() / fullH)).roundToInt().coerceAtLeast(1),
                node.texW.roundToInt().coerceAtLeast(1),
                node.texH.roundToInt().coerceAtLeast(1)
            )
        } finally {
            RenderSystem.setShaderColor(1f, 1f, 1f, 1f)
        }
    }

    /**
     * 单次 `POSITION_TEX_COLOR` 批次提交 9 宫格（替代 9 次独立 `graphics.blit` DrawCall）。
     */
    private fun renderNineSliceNode(
        graphics: GuiGraphics,
        node: SurfaceNode.NineSlice,
        tr: EvaluatedTransform,
        effAlpha: Float
    ) {
        if (!RenderSystem.isOnRenderThread()) return
        val rl = resolveResourceLocation(node.texture) ?: return
        val w = max(2f, node.w + tr.dw)
        val h = max(2f, node.h + tr.dh)
        val (ox, oy) = resolveAnchoredOrigin(node.anchor, w, h)
        val b = min(node.border.toFloat(), min(w * 0.5f, h * 0.5f)).coerceAtLeast(1f)
        val tw = max(1f, node.texW.toFloat())
        val th = max(1f, node.texH.toFloat())
        val u0 = 0f
        val u1 = (b / tw).coerceIn(0f, 1f)
        val u2 = ((tw - b) / tw).coerceIn(0f, 1f)
        val u3 = 1f
        val v0 = 0f
        val v1 = (b / th).coerceIn(0f, 1f)
        val v2 = ((th - b) / th).coerceIn(0f, 1f)
        val v3 = 1f

        val x0 = ox
        val x1 = ox + b
        val x2 = ox + w - b
        val x3 = ox + w
        val y0 = oy
        val y1 = oy + b
        val y2 = oy + h - b
        val y3 = oy + h

        val c = mulAlpha(node.tintArgb, effAlpha)
        val a = (c ushr 24) and 0xFF
        if (a <= 0) return
        val r = (c ushr 16) and 0xFF
        val g = (c ushr 8) and 0xFF
        val bl = c and 0xFF
        val mat = graphics.pose().last().pose()

        RenderSystem.enableBlend()
        RenderSystem.defaultBlendFunc()
        RenderSystem.setShader(GameRenderer::getPositionTexColorShader)
        RenderSystem.setShaderTexture(0, rl)
        val buf = Tesselator.getInstance().builder
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR)
        // 四角
        putTexColorQuad(buf, mat, x0, y0, x1, y1, u0, v0, u1, v1, r, g, bl, a)
        putTexColorQuad(buf, mat, x2, y0, x3, y1, u2, v0, u3, v1, r, g, bl, a)
        putTexColorQuad(buf, mat, x0, y2, x1, y3, u0, v2, u1, v3, r, g, bl, a)
        putTexColorQuad(buf, mat, x2, y2, x3, y3, u2, v2, u3, v3, r, g, bl, a)
        // 四边与中心
        if (x2 > x1) {
            putTexColorQuad(buf, mat, x1, y0, x2, y1, u1, v0, u2, v1, r, g, bl, a)
            putTexColorQuad(buf, mat, x1, y2, x2, y3, u1, v2, u2, v3, r, g, bl, a)
        }
        if (y2 > y1) {
            putTexColorQuad(buf, mat, x0, y1, x1, y2, u0, v1, u1, v2, r, g, bl, a)
            putTexColorQuad(buf, mat, x2, y1, x3, y2, u2, v1, u3, v2, r, g, bl, a)
        }
        if (x2 > x1 && y2 > y1) {
            putTexColorQuad(buf, mat, x1, y1, x2, y2, u1, v1, u2, v2, r, g, bl, a)
        }
        Tesselator.getInstance().end()
    }

    private fun renderItemNode(graphics: GuiGraphics, node: SurfaceNode.ItemIcon) {
        val stack = resolveCachedItemStack(node.itemId)
        if (stack.isEmpty) return
        val (ox, oy) = resolveAnchoredOrigin(node.anchor, 16f, 16f)
        graphics.renderItem(stack, ox.roundToInt(), oy.roundToInt())
    }

    private fun renderTextNode(
        graphics: GuiGraphics,
        font: Font?,
        node: SurfaceNode.Text,
        effAlpha: Float,
        ctx: EvalContext
    ) {
        val activeFont = font ?: Minecraft.getInstance()?.font ?: return
        val resolved = ctx.interpolateText(node.textTemplate)
        if (resolved.isEmpty()) return
        val w = activeFont.width(resolved).toFloat()
        val (ox, oy) = resolveAnchoredOrigin(node.anchor, w, 9f)
        val col = mulAlpha(node.colorArgb, effAlpha)
        if (((col ushr 24) and 0xFF) < 4) return
        graphics.drawString(activeFont, resolved, ox.roundToInt(), oy.roundToInt(), col, node.shadow)
    }

    private fun resolveCachedItemStack(itemId: String): ItemStack {
        itemStackCache.get(itemId)?.let { return it }
        val rl = resolveResourceLocation(itemId) ?: return ItemStack.EMPTY
        val item = ForgeRegistries.ITEMS.getValue(rl)
        val stack = if (item != null) ItemStack(item) else ItemStack.EMPTY
        itemStackCache.set(itemId, stack)
        return stack
    }

    private fun putSolidQuad(
        buf: BufferBuilder,
        mat: Matrix4f,
        x0: Float, y0: Float, x1: Float, y1: Float,
        argb: Int
    ) {
        val a = (argb ushr 24) and 0xFF
        if (a <= 0) return
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        buf.vertex(mat, x1, y0, 0f).color(r, g, b, a).endVertex()
        buf.vertex(mat, x0, y0, 0f).color(r, g, b, a).endVertex()
        buf.vertex(mat, x0, y1, 0f).color(r, g, b, a).endVertex()
        buf.vertex(mat, x1, y1, 0f).color(r, g, b, a).endVertex()
    }

    private fun putGradQuadH(
        buf: BufferBuilder,
        mat: Matrix4f,
        x0: Float, y0: Float, x1: Float, y1: Float,
        leftArgb: Int, rightArgb: Int
    ) {
        val la = (leftArgb ushr 24) and 0xFF
        val lr = (leftArgb ushr 16) and 0xFF
        val lg = (leftArgb ushr 8) and 0xFF
        val lb = leftArgb and 0xFF
        val ra = (rightArgb ushr 24) and 0xFF
        val rr = (rightArgb ushr 16) and 0xFF
        val rg = (rightArgb ushr 8) and 0xFF
        val rb = rightArgb and 0xFF
        buf.vertex(mat, x1, y0, 0f).color(rr, rg, rb, ra).endVertex()
        buf.vertex(mat, x0, y0, 0f).color(lr, lg, lb, la).endVertex()
        buf.vertex(mat, x0, y1, 0f).color(lr, lg, lb, la).endVertex()
        buf.vertex(mat, x1, y1, 0f).color(rr, rg, rb, ra).endVertex()
    }

    private fun putGradQuadV(
        buf: BufferBuilder,
        mat: Matrix4f,
        x0: Float, y0: Float, x1: Float, y1: Float,
        topArgb: Int, bottomArgb: Int
    ) {
        val ta = (topArgb ushr 24) and 0xFF
        val tr = (topArgb ushr 16) and 0xFF
        val tg = (topArgb ushr 8) and 0xFF
        val tb = topArgb and 0xFF
        val ba = (bottomArgb ushr 24) and 0xFF
        val br = (bottomArgb ushr 16) and 0xFF
        val bg = (bottomArgb ushr 8) and 0xFF
        val bb = bottomArgb and 0xFF
        buf.vertex(mat, x1, y0, 0f).color(tr, tg, tb, ta).endVertex()
        buf.vertex(mat, x0, y0, 0f).color(tr, tg, tb, ta).endVertex()
        buf.vertex(mat, x0, y1, 0f).color(br, bg, bb, ba).endVertex()
        buf.vertex(mat, x1, y1, 0f).color(br, bg, bb, ba).endVertex()
    }

    private fun putTexColorQuad(
        buf: BufferBuilder,
        mat: Matrix4f,
        x0: Float, y0: Float, x1: Float, y1: Float,
        u0: Float, v0: Float, u1: Float, v1: Float,
        r: Int, g: Int, b: Int, a: Int
    ) {
        buf.vertex(mat, x1, y0, 0f).uv(u1, v0).color(r, g, b, a).endVertex()
        buf.vertex(mat, x0, y0, 0f).uv(u0, v0).color(r, g, b, a).endVertex()
        buf.vertex(mat, x0, y1, 0f).uv(u0, v1).color(r, g, b, a).endVertex()
        buf.vertex(mat, x1, y1, 0f).uv(u1, v1).color(r, g, b, a).endVertex()
    }

    private fun mulAlpha(argb: Int, factor: Float): Int {
        val rawA = (argb ushr 24) and 0xFF
        val baseA = if (rawA == 0 && (argb and 0xFFFFFF) != 0) 255 else rawA
        val outA = (baseA * factor).roundToInt().coerceIn(0, 255)
        return (outA shl 24) or (argb and 0xFFFFFF)
    }

    private fun hashUnit(seed: Long): Float {
        var h = seed xor (seed ushr 33)
        h *= -0xae502812aa7333L
        h = h xor (h ushr 33)
        h *= -0x3b314601e57a13adL
        h = h xor (h ushr 33)
        return ((h and 0xFFFFFFL).toFloat()) / 16777216.0f
    }

    private fun hashSigned(seed: Long): Float = hashUnit(seed) * 2.0f - 1.0f
}
