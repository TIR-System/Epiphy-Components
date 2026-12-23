// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.Companion.WorldOpsSchematicSummary
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.Companion.computeItemRingPoint
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.Companion.computePreview3DMetrics
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.Companion.describeWorldOpsPreview
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.InteractiveRegion

import com.mojang.math.Axis
import dev.epiphy.api.panel.StudioPreviewCapability
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.panel.StudioTransform2D
import dev.epiphy.client.util.withPose
import dev.epiphy.surface2d.client.panel.PanelIndustrialWidgets
import dev.epiphy.surface2d.client.panel.PanelMotionController
import dev.epiphy.surface2d.client.panel.PanelTheme
import dev.epiphy.surface2d.client.panel.ScissorStack
import dev.epiphy.surface2d.client.panel.SmoothVectorRenderer
import dev.epiphy.surface2d.client.panel.tr
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraftforge.registries.ForgeRegistries
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin


/**
 * Studio 预览画布 3D 视口渲染扩展（从 [StudioPreviewCanvas] 拆出：涵盖物品特效、点实例、3D 世界形状、空间批处理与方块平面预览）。
 *
 * 已知边界：
 * - 依赖 [StudioPreviewCanvas] 维护的交互旋转/缩放状态与 [ScissorStack] 裁剪；物品环绕层需在 
enderItem 后调用 g.flush() 隔离深度缓冲。
 */
internal fun StudioPreviewCanvas.renderMini3DViewport(
    g: GuiGraphics,
    font: Font,
    target: StudioTargetDescriptor,
    values: Map<String, Any>,
    mouseX: Int,
    mouseY: Int
) {
    val cx = canvasX + canvasW * 0.5f
    val cy = canvasY + canvasH * 0.52f
    val radiusParam = ((values["radius"] as? Number)?.toFloat() ?: 2.5f).coerceIn(0.4f, 64f)
    val rawCountParam = ((values["count"] as? Number)?.toInt() ?: 8).coerceIn(1, 64)
    val metrics = computePreview3DMetrics(target.targetId, radiusParam, rawCountParam)
    val tint = PanelTheme.parseHexColor(values["color"] as? String, true, PanelTheme.ACCENT_SKY_BRIGHT)
    val shape = (values["shape"] as? String).orEmpty().ifBlank { "ring" }.lowercase(Locale.ROOT)
    val pxRadius = (min(canvasW, canvasH) * 0.30f) * zoom3D * metrics.normalizedViewportScale
    val activeMs = if (pause3DAnim) pausedPhaseMs else (System.currentTimeMillis() % 6000L).also { pausedPhaseMs = it }
    val phase = (activeMs / 6000.0 * 2.0 * PI).toFloat()

    val cosY = cos(rot3DYaw)
    val sinY = sin(rot3DYaw)
    val cosP = cos(rot3DPitch)
    val sinP = sin(rot3DPitch)

    fun projX(px: Float, @Suppress("UNUSED_PARAMETER") py: Float, pz: Float): Float {
        val rx = px * cosY - pz * sinY
        return cx + rx * pxRadius
    }

    fun projY(px: Float, py: Float, pz: Float): Float {
        val rz = px * sinY + pz * cosY
        val ry = py * cosP - rz * sinP
        return cy - ry * pxRadius
    }

    fun camDepth(px: Float, pz: Float): Float = px * sinY + pz * cosY

    val wopSummary = if (target.targetId == "world.ops") describeWorldOpsPreview(values) else null

    // 地面透视网格（仅在空间几何模式下绘制，cancel/undo 摘要卡模式不画网格）
    if (wopSummary?.isLifecycleSummaryOnly != true) {
        for (i in -2..2) {
            val f = i * 0.45f
            SmoothVectorRenderer.drawSmoothConnector(
                g, projX(-0.9f, -0.35f, f), projY(-0.9f, -0.35f, f),
                projX(0.9f, -0.35f, f), projY(0.9f, -0.35f, f),
                PanelTheme.STUDIO_ANCHOR_GUIDE_LINE, 0.7f, false, false
            )
            SmoothVectorRenderer.drawSmoothConnector(
                g, projX(f, -0.35f, -0.9f), projY(f, -0.35f, -0.9f),
                projX(f, -0.35f, 0.9f), projY(f, -0.35f, 0.9f),
                PanelTheme.STUDIO_ANCHOR_GUIDE_LINE, 0.7f, false, false
            )
        }
    }

    when (target.targetId) {
        "fx3d.item" -> renderItemFx3D(g, values, cx, cy, phase, tint, ::projX, ::projY, ::camDepth)
        "fx3d.point_instance" -> {
            renderPointInstances3D(g, phase, metrics.renderedCount, shape, tint, ::projX, ::projY)
            val note = if (metrics.simplifiedCount) {
                tr(
                    "epiphy_surface2d.studio.preview.pointSimplifiedNote",
                    metrics.renderedCount,
                    metrics.requestedCount,
                    String.format(Locale.ROOT, "%.1f", radiusParam)
                )
            } else {
                tr(
                    "epiphy_surface2d.studio.preview.pointExactNote",
                    metrics.renderedCount,
                    String.format(Locale.ROOT, "%.1f", radiusParam)
                )
            }
            g.drawString(font, PanelIndustrialWidgets.ellipsize(font, note, canvasW - 12), canvasX + 6, canvasY + canvasH - 13, PanelTheme.TEXT_ON_DARK_DIM, false)
        }
        "world.ops" -> renderWorldOps3D(g, font, values, wopSummary ?: describeWorldOpsPreview(values), ::projX, ::projY)
        "surface2d.block" -> renderBlockPlane3D(g, font, values, tint, ::projX, ::projY)
        else -> {
            renderFx3DWorldShape(g, phase, shape, metrics.renderedCount, tint, ::projX, ::projY)
            val heightParam = ((values["height"] as? Number)?.toFloat() ?: 4.0f).coerceIn(0.5f, 24f)
            val scaleNote = tr(
                "epiphy_surface2d.studio.preview.fx3dScaleNote",
                shape,
                String.format(Locale.ROOT, "%.1f", radiusParam),
                String.format(Locale.ROOT, "%.1f", heightParam)
            )
            g.drawString(font, PanelIndustrialWidgets.ellipsize(font, scaleNote, canvasW - 12), canvasX + 6, canvasY + canvasH - 13, PanelTheme.TEXT_ON_DARK_DIM, false)
        }
    }

    // 右上角 3D 视口动作条：Pause/Resume & Reset View
    val resetLbl = tr("epiphy_surface2d.studio.preview.resetViewBtn")
    val resetW = min(68, font.width(resetLbl) + 10)
    val pauseLbl = tr(if (pause3DAnim) "epiphy_surface2d.studio.preview.resumeBtn" else "epiphy_surface2d.studio.preview.pauseBtn")
    val pauseW = min(56, font.width(pauseLbl) + 10)
    val btnY = canvasY + 4
    val resetX = canvasX + canvasW - resetW - 4
    val pauseX = resetX - pauseW - 4
    PanelIndustrialWidgets.drawChamferButton(
        g, font, motion, wipeScratch, "3d.pause", pauseLbl, pauseX, btnY, pauseW, 14,
        hovered = mouseX in pauseX until (pauseX + pauseW) && mouseY in btnY until (btnY + 14),
        primary = pause3DAnim
    )
    interactiveRegions.add(InteractiveRegion(pauseX, btnY, pauseW, 14) { pause3DAnim = !pause3DAnim })

    PanelIndustrialWidgets.drawChamferButton(
        g, font, motion, wipeScratch, "3d.reset", resetLbl, resetX, btnY, resetW, 14,
        hovered = mouseX in resetX until (resetX + resetW) && mouseY in btnY until (btnY + 14),
        primary = false
    )
    interactiveRegions.add(InteractiveRegion(resetX, btnY, resetW, 14) {
        rot3DYaw = 0.55f
        rot3DPitch = 0.42f
        zoom3D = 1.0f
    })

    g.drawString(font, PanelIndustrialWidgets.ellipsize(font, tr("epiphy_surface2d.studio.preview.drag3dHint"), pauseX - canvasX - 10), canvasX + 6, canvasY + 6, PanelTheme.TEXT_ON_DARK_DIM, false)
}

private fun StudioPreviewCanvas.renderItemFx3D(
    g: GuiGraphics,
    values: Map<String, Any>,
    cx: Float,
    cy: Float,
    phase: Float,
    tint: Int,
    projX: (Float, Float, Float) -> Float,
    projY: (Float, Float, Float) -> Float,
    camDepth: (Float, Float) -> Float
) {
    val style = ((values["style"] as? String) ?: "ribbon_ring").lowercase(Locale.ROOT)
    val scale = ((values["scale"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0.5f, 3.0f)
    val itemId = (values["target"] as? String).orEmpty().trim()
    val rl = ResourceLocation.tryParse(itemId)
    val item = rl?.let { ForgeRegistries.ITEMS.getValue(it) }
    val stack = if (item != null && item != Items.AIR) ItemStack(item) else ItemStack.EMPTY
    val itemR = (0.72f * (0.7f + 0.3f * scale)).coerceIn(0.5f, 1.15f)

    val frontSegments = ArrayList<FloatArray>(32)
    val frontDots = ArrayList<FloatArray>(16)

    when (style) {
        "surface_overlay" -> {
            if (!stack.isEmpty) {
                g.renderItem(stack, cx.roundToInt() - 8, cy.roundToInt() - 8)
                g.flush()
            }
            val b = 0.45f * (0.7f + 0.3f * scale)
            val corners = arrayOf(-b to -b, b to -b, b to b, -b to b)
            g.pose().withPose {
                translate(0.0, 0.0, 200.0)
                for (c in 0 until 4) {
                    val a = corners[c]
                    val n = corners[(c + 1) % 4]
                    SmoothVectorRenderer.drawSmoothConnector(
                        g,
                        projX(a.first, a.second, 0f), projY(a.first, a.second, 0f),
                        projX(n.first, n.second, 0f), projY(n.first, n.second, 0f),
                        tint, 1.8f, false, false
                    )
                }
                g.flush()
            }
        }
        "sprite_cluster" -> {
            val cnt = ((values["count"] as? Number)?.toInt() ?: 6).coerceIn(2, 24)
            for (i in 0 until cnt) {
                val ang = phase + (2.0 * PI * i / cnt).toFloat()
                val x3 = cos(ang) * itemR
                val z3 = sin(ang) * itemR
                val y3 = sin(ang * 2f) * 0.28f
                val px = projX(x3, y3, z3)
                val py = projY(x3, y3, z3)
                if (camDepth(x3, z3) <= 0f) {
                    SmoothVectorRenderer.drawSmoothDisc(g, px, py, 2.7f, tint)
                } else {
                    frontDots.add(floatArrayOf(px, py, 2.9f))
                }
            }
            if (!stack.isEmpty) {
                g.renderItem(stack, cx.roundToInt() - 8, cy.roundToInt() - 8)
                g.flush()
            }
            if (frontDots.isNotEmpty()) {
                g.pose().withPose {
                    translate(0.0, 0.0, 200.0)
                    for (d in frontDots) {
                        SmoothVectorRenderer.drawSmoothDisc(g, d[0], d[1], d[2], tint)
                    }
                    g.flush()
                }
            }
        }
        "ribbon_helix" -> {
            val segs = 28
            var prevX3 = cos(phase) * itemR * 0.7f
            var prevZ3 = sin(phase) * itemR * 0.7f
            var prevY3 = -0.55f
            for (s in 1..segs) {
                val t = s.toFloat() / segs
                val ang = phase + t * (4.0 * PI).toFloat()
                val curX3 = cos(ang) * itemR * 0.7f
                val curZ3 = sin(ang) * itemR * 0.7f
                val curY3 = -0.55f + t * 1.1f
                val pX = projX(prevX3, prevY3, prevZ3)
                val pY = projY(prevX3, prevY3, prevZ3)
                val cX = projX(curX3, curY3, curZ3)
                val cY = projY(curX3, curY3, curZ3)
                val midDepth = camDepth((prevX3 + curX3) * 0.5f, (prevZ3 + curZ3) * 0.5f)
                if (midDepth <= 0f) {
                    SmoothVectorRenderer.drawSmoothConnector(g, pX, pY, cX, cY, tint, 1.4f, false, false)
                } else {
                    frontSegments.add(floatArrayOf(pX, pY, cX, cY, 1.55f))
                }
                prevX3 = curX3; prevY3 = curY3; prevZ3 = curZ3
            }
            if (!stack.isEmpty) {
                g.renderItem(stack, cx.roundToInt() - 8, cy.roundToInt() - 8)
                g.flush()
            }
            if (frontSegments.isNotEmpty()) {
                g.pose().withPose {
                    translate(0.0, 0.0, 200.0)
                    for (seg in frontSegments) {
                        SmoothVectorRenderer.drawSmoothConnector(g, seg[0], seg[1], seg[2], seg[3], tint, seg[4], false, false)
                    }
                    g.flush()
                }
            }
        }
        else -> {
            val segs = 28
            var (prevX3, prevY3, prevZ3) = computeItemRingPoint(phase, 0, segs, itemR)
            for (s in 1..segs) {
                val (curX3, curY3, curZ3) = computeItemRingPoint(phase, s, segs, itemR)
                val pX = projX(prevX3, prevY3, prevZ3)
                val pY = projY(prevX3, prevY3, prevZ3)
                val cX = projX(curX3, curY3, curZ3)
                val cY = projY(curX3, curY3, curZ3)
                val midDepth = camDepth((prevX3 + curX3) * 0.5f, (prevZ3 + curZ3) * 0.5f)
                if (midDepth <= 0f) {
                    SmoothVectorRenderer.drawSmoothConnector(g, pX, pY, cX, cY, tint, 1.45f, false, false)
                } else {
                    frontSegments.add(floatArrayOf(pX, pY, cX, cY, 1.65f))
                }
                prevX3 = curX3; prevY3 = curY3; prevZ3 = curZ3
            }
            if (!stack.isEmpty) {
                g.renderItem(stack, cx.roundToInt() - 8, cy.roundToInt() - 8)
                g.flush()
            }
            if (frontSegments.isNotEmpty()) {
                g.pose().withPose {
                    translate(0.0, 0.0, 200.0)
                    for (seg in frontSegments) {
                        SmoothVectorRenderer.drawSmoothConnector(g, seg[0], seg[1], seg[2], seg[3], tint, seg[4], false, false)
                    }
                    g.flush()
                }
            }
        }
    }
}

private fun StudioPreviewCanvas.renderPointInstances3D(
    g: GuiGraphics,
    phase: Float,
    countParam: Int,
    shape: String,
    tint: Int,
    projX: (Float, Float, Float) -> Float,
    projY: (Float, Float, Float) -> Float
) {
    val nPts = countParam.coerceIn(1, 24)
    for (i in 0 until nPts) {
        val ang = phase * 0.5f + (2.0 * PI * i / nPts).toFloat()
        val ox = cos(ang) * 0.85f
        val oz = sin(ang) * 0.85f
        val oy = sin(ang * 2f) * 0.22f
        val sx = projX(ox, oy, oz)
        val sy = projY(ox, oy, oz)
        when (shape) {
            "octa" -> {
                val r = 4.5f
                SmoothVectorRenderer.drawSmoothConnector(g, sx, sy - r, sx + r, sy, tint, 1.1f, false, false)
                SmoothVectorRenderer.drawSmoothConnector(g, sx + r, sy, sx, sy + r, tint, 1.1f, false, false)
                SmoothVectorRenderer.drawSmoothConnector(g, sx, sy + r, sx - r, sy, tint, 1.1f, false, false)
                SmoothVectorRenderer.drawSmoothConnector(g, sx - r, sy, sx, sy - r, tint, 1.1f, false, false)
            }
            "cross2" -> {
                val r = 4.2f
                SmoothVectorRenderer.drawSmoothConnector(g, sx - r, sy, sx + r, sy, tint, 1.2f, false, false)
                SmoothVectorRenderer.drawSmoothConnector(g, sx, sy - r, sx, sy + r, tint, 1.2f, false, false)
            }
            "quad" -> SmoothVectorRenderer.drawSmoothDisc(g, sx, sy, 3.2f, tint)
            else -> {
                val r = 4.5f
                SmoothVectorRenderer.drawSmoothConnector(g, sx - r, sy, sx + r, sy, tint, 1.1f, false, false)
                SmoothVectorRenderer.drawSmoothConnector(g, sx, sy - r, sx, sy + r, tint, 1.1f, false, false)
                SmoothVectorRenderer.drawSmoothConnector(g, sx - r * 0.6f, sy - r * 0.6f, sx + r * 0.6f, sy + r * 0.6f, tint, 1.0f, false, false)
            }
        }
    }
}

private fun StudioPreviewCanvas.renderFx3DWorldShape(
    g: GuiGraphics,
    phase: Float,
    shape: String,
    countParam: Int,
    tint: Int,
    projX: (Float, Float, Float) -> Float,
    projY: (Float, Float, Float) -> Float
) {
    when (shape) {
        "beam" -> {
            for (i in 0 until 6) {
                val ang = phase * 0.4f + (2.0 * PI * i / 6.0).toFloat()
                val bx = cos(ang) * 0.35f
                val bz = sin(ang) * 0.35f
                SmoothVectorRenderer.drawSmoothConnector(
                    g, projX(bx, -0.5f, bz), projY(bx, -0.5f, bz),
                    projX(bx, 0.75f, bz), projY(bx, 0.75f, bz),
                    tint, 1.4f, false, false
                )
            }
            SmoothVectorRenderer.drawSmoothConnector(g, projX(0f, -0.5f, 0f), projY(0f, -0.5f, 0f), projX(0f, 0.75f, 0f), projY(0f, 0.75f, 0f), tint, 2.2f, false, false)
        }
        "sphere" -> {
            for (lat in -1..1) {
                val yLat = lat * 0.45f
                val rLat = if (lat == 0) 0.9f else 0.74f
                val segs = 20
                var px0 = projX(rLat, yLat, 0f)
                var py0 = projY(rLat, yLat, 0f)
                for (s in 1..segs) {
                    val a = (2.0 * PI * s / segs).toFloat()
                    val nx = projX(cos(a) * rLat, yLat, sin(a) * rLat)
                    val ny = projY(cos(a) * rLat, yLat, sin(a) * rLat)
                    SmoothVectorRenderer.drawSmoothConnector(g, px0, py0, nx, ny, tint, 1.25f, false, false)
                    px0 = nx; py0 = ny
                }
            }
        }
        "shockwave" -> {
            val pulseScale = 0.35f + 0.65f * ((System.currentTimeMillis() % 1800L) / 1800f)
            for (ringScale in floatArrayOf(pulseScale, (pulseScale + 0.5f) % 1.0f)) {
                val r = ringScale.coerceIn(0.15f, 1.05f)
                val segs = 24
                var px0 = projX(r, -0.25f, 0f)
                var py0 = projY(r, -0.25f, 0f)
                for (s in 1..segs) {
                    val a = (2.0 * PI * s / segs).toFloat()
                    val nx = projX(cos(a) * r, -0.25f, sin(a) * r)
                    val ny = projY(cos(a) * r, -0.25f, sin(a) * r)
                    SmoothVectorRenderer.drawSmoothConnector(g, px0, py0, nx, ny, tint, 1.4f, false, false)
                    px0 = nx; py0 = ny
                }
            }
        }
        else -> {
            val isPoly = shape == "poly_ring"
            val isHelix = shape == "helix"
            val segs = if (isPoly) 6 else max(18, countParam)
            var prevX = projX(1f, if (isHelix) -0.5f else 0f, 0f)
            var prevY = projY(1f, if (isHelix) -0.5f else 0f, 0f)
            for (s in 1..segs) {
                val t = s.toFloat() / segs
                val ang = (if (isHelix) 4.0 else 2.0) * PI * t
                val py = if (isHelix) -0.5f + t else 0f
                val x3 = cos(ang.toFloat())
                val z3 = sin(ang.toFloat())
                val curX = projX(x3, py, z3)
                val curY = projY(x3, py, z3)
                SmoothVectorRenderer.drawSmoothConnector(g, prevX, prevY, curX, curY, tint, 1.45f, false, false)
                if (isPoly || isHelix) {
                    SmoothVectorRenderer.drawSmoothDisc(g, curX, curY, 2.3f, tint)
                }
                prevX = curX; prevY = curY
            }
        }
    }
}

private fun StudioPreviewCanvas.drawWireBox3D(
    g: GuiGraphics,
    rx: Float,
    ryMin: Float,
    ryMax: Float,
    rz: Float,
    col: Int,
    stroke: Float,
    projX: (Float, Float, Float) -> Float,
    projY: (Float, Float, Float) -> Float
) {
    val pts = arrayOf(
        floatArrayOf(-rx, ryMin, -rz), floatArrayOf(rx, ryMin, -rz),
        floatArrayOf(rx, ryMin, rz), floatArrayOf(-rx, ryMin, rz),
        floatArrayOf(-rx, ryMax, -rz), floatArrayOf(rx, ryMax, -rz),
        floatArrayOf(rx, ryMax, rz), floatArrayOf(-rx, ryMax, rz)
    )
    val edges = arrayOf(
        0 to 1, 1 to 2, 2 to 3, 3 to 0,
        4 to 5, 5 to 6, 6 to 7, 7 to 4,
        0 to 4, 1 to 5, 2 to 6, 3 to 7
    )
    for ((a, b) in edges) {
        val pa = pts[a]
        val pb = pts[b]
        SmoothVectorRenderer.drawSmoothConnector(
            g, projX(pa[0], pa[1], pa[2]), projY(pa[0], pa[1], pa[2]),
            projX(pb[0], pb[1], pb[2]), projY(pb[0], pb[1], pb[2]),
            col, stroke, false, false
        )
    }
}

private fun StudioPreviewCanvas.renderWorldOps3D(
    g: GuiGraphics,
    font: Font,
    values: Map<String, Any>,
    summary: WorldOpsSchematicSummary,
    projX: (Float, Float, Float) -> Float,
    projY: (Float, Float, Float) -> Float
) {
    val op = summary.op
    val schemTag = tr("epiphy_surface2d.studio.preview.worldOpsSchematicTag")
    g.drawString(
        font,
        PanelIndustrialWidgets.ellipsize(font, schemTag, canvasW - 12),
        canvasX + 6,
        canvasY + 22,
        PanelTheme.ACCENT_SKY_BRIGHT,
        false
    )

    if (summary.isLifecycleSummaryOnly) {
        val cardW = max(120, canvasW - 24)
        val cardH = min(76, max(54, canvasH - 64))
        val cardX = canvasX + (canvasW - cardW) / 2
        val cardY = canvasY + max(36, (canvasH - cardH) / 2)
        val accent = if (op == "cancel") PanelTheme.STATE_DANGER else PanelTheme.ACCENT_ORANGE
        PanelTheme.drawChamferedBox(
            g, cardX, cardY, cardW, cardH,
            chamferBottomRight = 5,
            fillColor = PanelTheme.PAPER_CARD,
            outlineColor = accent
        )
        g.fill(cardX, cardY, cardX + 4, cardY + cardH, accent)
        g.drawString(
            font,
            PanelIndustrialWidgets.ellipsize(font, summary.headline, cardW - 16),
            cardX + 10,
            cardY + 8,
            PanelTheme.TEXT_INK,
            false
        )
        val localizedScope = tr(
            if (op == "cancel") "epiphy_surface2d.studio.preview.worldOpsCancelCard"
            else "epiphy_surface2d.studio.preview.worldOpsUndoCard",
            summary.headline.substringAfter('#', "1").substringBefore(' ')
        )
        val wrapped = font.split(net.minecraft.network.chat.Component.literal(localizedScope), max(80, cardW - 18))
        var ly = cardY + 23
        for (line in wrapped.take(3)) {
            g.drawString(font, line, cardX + 10, ly, PanelTheme.TEXT_CAPTION, false)
            ly += 10
        }
        g.drawString(font, PanelIndustrialWidgets.ellipsize(font, summary.detailLine, canvasW - 12), canvasX + 6, canvasY + canvasH - 13, PanelTheme.TEXT_ON_DARK_DIM, false)
        return
    }

    val r = ((values["radius"] as? Number)?.toFloat() ?: 16f).coerceIn(2f, 64f)
    val pad = ((values["padding"] as? Number)?.toFloat() ?: 8f).coerceIn(0f, 32f)
    val d = ((values["depth"] as? Number)?.toFloat() ?: 8f).coerceIn(1f, 32f)
    val w = ((values["width"] as? Number)?.toFloat() ?: 2f).coerceIn(1f, 32f)
    val t = ((values["thickness"] as? Number)?.toFloat() ?: 3f).coerceIn(1f, 32f)
    val snap = (values["snap"] as? Boolean) ?: true

    fun drawCircleRing(radius3D: Float, y3D: Float, color: Int, stroke: Float, segs: Int = 24) {
        var px0 = projX(radius3D, y3D, 0f)
        var py0 = projY(radius3D, y3D, 0f)
        for (s in 1..segs) {
            val a = (2.0 * PI * s / segs).toFloat()
            val nx = projX(cos(a) * radius3D, y3D, sin(a) * radius3D)
            val ny = projY(cos(a) * radius3D, y3D, sin(a) * radius3D)
            SmoothVectorRenderer.drawSmoothConnector(g, px0, py0, nx, ny, color, stroke, false, false)
            px0 = nx; py0 = ny
        }
    }

    when (op) {
        "place_structure" -> {
            val rotRad = (summary.rotationDeg * PI / 180.0).toFloat()
            val cosR = cos(rotRad)
            val sinR = sin(rotRad)
            fun rotX(lx: Float, lz: Float): Float = lx * cosR - lz * sinR
            fun rotZ(lx: Float, lz: Float): Float = lx * sinR + lz * cosR

            val baseY = if (snap) -0.35f else -0.15f
            val topY = baseY + 0.52f
            // 非对称长方体结构轮廓（直观体现 0 / 90 / 180 / 270 顺时针旋转朝向）
            val hw = 0.62f
            val hd = 0.42f
            val localCorners = arrayOf(0f to 0f, hw * 1.3f to 0f, hw * 1.3f to hd * 1.3f, 0f to hd * 1.3f)
            val shifted = localCorners.map { (lx, lz) -> (lx - hw * 0.45f) to (lz - hd * 0.45f) }
            for (i in 0 until 4) {
                val (ax, az) = shifted[i]
                val (bx, bz) = shifted[(i + 1) % 4]
                val rax = rotX(ax, az); val raz = rotZ(ax, az)
                val rbx = rotX(bx, bz); val rbz = rotZ(bx, bz)
                SmoothVectorRenderer.drawSmoothConnector(g, projX(rax, baseY, raz), projY(rax, baseY, raz), projX(rbx, baseY, rbz), projY(rbx, baseY, rbz), PanelTheme.ACCENT_ORANGE, 1.5f, false, false)
                SmoothVectorRenderer.drawSmoothConnector(g, projX(rax, topY, raz), projY(rax, topY, raz), projX(rbx, topY, rbz), projY(rbx, topY, rbz), PanelTheme.ACCENT_ORANGE, 1.15f, false, false)
                SmoothVectorRenderer.drawSmoothConnector(g, projX(rax, baseY, raz), projY(rax, baseY, raz), projX(rax, topY, raz), projY(rax, topY, raz), PanelTheme.ACCENT_ORANGE, 1.1f, false, false)
            }

            // 结构原点 (0,0,0) 锚点圆点与三轴十字指示
            val (ox, oz) = shifted[0]
            val rox = rotX(ox, oz)
            val roz = rotZ(ox, oz)
            val originSx = projX(rox, baseY, roz)
            val originSy = projY(rox, baseY, roz)
            SmoothVectorRenderer.drawSmoothDisc(g, originSx, originSy, 3.6f, PanelTheme.ACCENT_SKY_BRIGHT)
            g.drawString(font, "(0,0,0)", originSx.roundToInt() + 5, originSy.roundToInt() - 4, PanelTheme.ACCENT_SKY_BRIGHT, false)

            // 旋转正面方向箭头
            val dirEndX = rotX(0f, 0.85f)
            val dirEndZ = rotZ(0f, 0.85f)
            val arrowStartX = projX(0f, baseY + 0.04f, 0f)
            val arrowStartY = projY(0f, baseY + 0.04f, 0f)
            val arrowTipX = projX(dirEndX, baseY + 0.04f, dirEndZ)
            val arrowTipY = projY(dirEndX, baseY + 0.04f, dirEndZ)
            SmoothVectorRenderer.drawSmoothConnector(g, arrowStartX, arrowStartY, arrowTipX, arrowTipY, PanelTheme.ACCENT_SKY_BRIGHT, 1.8f, true, false)
            g.drawString(font, "${summary.rotationDeg}°", arrowTipX.roundToInt() + 4, arrowTipY.roundToInt() - 4, PanelTheme.TEXT_ON_DARK, false)
        }
        "surface_contour" -> {
            val outerR = (0.35f + 0.62f * (r / 64f)).coerceIn(0.35f, 0.97f)
            val innerRatio = ((r - w).coerceAtLeast(0.5f) / r).coerceIn(0.12f, 0.90f)
            val innerR = (outerR * innerRatio).coerceAtLeast(0.10f)
            val ringH = (0.10f + 0.52f * (t / 32f)).coerceIn(0.10f, 0.65f)
            val y0 = -0.35f
            val y1 = y0 + ringH
            drawCircleRing(outerR, y0, PanelTheme.ACCENT_ORANGE, 1.5f)
            drawCircleRing(outerR, y1, PanelTheme.ACCENT_ORANGE, 1.3f)
            drawCircleRing(innerR, y0, PanelTheme.ACCENT_SKY_BRIGHT, 1.3f)
            drawCircleRing(innerR, y1, PanelTheme.ACCENT_SKY_BRIGHT, 1.15f)
            for (q in 0 until 4) {
                val a = (q * PI * 0.5).toFloat()
                val cx3 = cos(a); val cz3 = sin(a)
                SmoothVectorRenderer.drawSmoothConnector(g, projX(cx3 * outerR, y0, cz3 * outerR), projY(cx3 * outerR, y0, cz3 * outerR), projX(cx3 * outerR, y1, cz3 * outerR), projY(cx3 * outerR, y1, cz3 * outerR), PanelTheme.ACCENT_ORANGE, 1.1f, false, false)
                SmoothVectorRenderer.drawSmoothConnector(g, projX(cx3 * innerR, y0, cz3 * innerR), projY(cx3 * innerR, y0, cz3 * innerR), projX(cx3 * outerR, y1, cz3 * outerR), projY(cx3 * outerR, y1, cz3 * outerR), PanelTheme.ACCENT_SKY_BRIGHT, 0.9f, false, false)
            }
        }
        "carve" -> {
            val rimR = (0.34f + 0.60f * (r / 64f)).coerceIn(0.34f, 0.94f)
            val craterDepth = (0.18f + 0.58f * (d / 32f)).coerceIn(0.18f, 0.76f)
            val rimY = 0.05f
            drawCircleRing(rimR, rimY, PanelTheme.ACCENT_ORANGE, 1.55f)
            drawCircleRing(rimR * 0.45f, rimY - craterDepth * 0.72f, PanelTheme.ACCENT_SKY_BRIGHT, 1.0f)
            val arcSegs = 16
            for (axis in 0..1) {
                var px0 = if (axis == 0) projX(-rimR, rimY, 0f) else projX(0f, rimY, -rimR)
                var py0 = if (axis == 0) projY(-rimR, rimY, 0f) else projY(0f, rimY, -rimR)
                for (s in 1..arcSegs) {
                    val u = -1f + 2f * (s.toFloat() / arcSegs)
                    val pos = u * rimR
                    val bowlY = rimY - craterDepth * (1f - u * u)
                    val nx = if (axis == 0) projX(pos, bowlY, 0f) else projX(0f, bowlY, pos)
                    val ny = if (axis == 0) projY(pos, bowlY, 0f) else projY(0f, bowlY, pos)
                    SmoothVectorRenderer.drawSmoothConnector(g, px0, py0, nx, ny, PanelTheme.ACCENT_SKY_BRIGHT, 1.25f, false, false)
                    px0 = nx; py0 = ny
                }
            }
        }
        "replace_blocks" -> {
            val normR = (0.30f + 0.62f * (r / 64f)).coerceIn(0.30f, 0.92f)
            drawWireBox3D(g, normR, -0.35f, -0.35f + normR * 0.85f, normR, PanelTheme.ACCENT_ORANGE, 1.55f, projX, projY)
            drawWireBox3D(g, normR * 0.5f, -0.35f, -0.35f + normR * 0.85f, normR * 0.5f, PanelTheme.ACCENT_SKY_BRIGHT, 0.9f, projX, projY)
        }
        else -> {
            val normR = (0.28f + 0.58f * (r / 64f)).coerceIn(0.28f, 0.88f)
            val normPad = (normR + 0.24f * (pad / 32f)).coerceIn(normR, 1.15f)
            drawCircleRing(normR, 0.0f, PanelTheme.ACCENT_ORANGE, 1.5f)
            drawCircleRing(normR * 0.82f, -0.28f, PanelTheme.ACCENT_ORANGE, 1.1f)
            if (pad > 0.1f) {
                if (op == "sweep_fluid") {
                    drawCircleRing(normPad, 0.0f, PanelTheme.ACCENT_SKY_BRIGHT, 1.35f)
                } else {
                    drawWireBox3D(g, normPad, -0.35f, 0.38f, normPad, PanelTheme.ACCENT_SKY_BRIGHT, 0.95f, projX, projY)
                }
            }
        }
    }

    g.drawString(font, PanelIndustrialWidgets.ellipsize(font, summary.detailLine, canvasW - 12), canvasX + 6, canvasY + canvasH - 13, PanelTheme.TEXT_ON_DARK_DIM, false)
}

private fun StudioPreviewCanvas.renderBlockPlane3D(
    g: GuiGraphics,
    font: Font,
    values: Map<String, Any>,
    tint: Int,
    projX: (Float, Float, Float) -> Float,
    projY: (Float, Float, Float) -> Float
) {
    val face = ((values["face"] as? String) ?: "center").lowercase(Locale.ROOT)
    val scale = ((values["scale"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0.5f, 2.5f)
    val blockId = (values["target"] as? String).orEmpty().ifBlank { "minecraft:stone" }

    // 中心绑定目标方块 3D 线框
    drawWireBox3D(g, 0.35f, -0.35f, 0.35f, 0.35f, PanelTheme.LINE_CARD_BORDER, 1.3f, projX, projY)

    // 悬浮文本平面预览（依 face 与 scale 变化）
    val pw = 0.52f * (0.7f + 0.3f * scale)
    val ph = 0.28f * (0.7f + 0.3f * scale)
    val pyOff = if (face == "vertical") 0.62f else 0.72f
    val pzOff = if (face == "fixed") 0.42f else 0f
    val corners = arrayOf(
        floatArrayOf(-pw, pyOff - ph, pzOff),
        floatArrayOf(pw, pyOff - ph, pzOff),
        floatArrayOf(pw, pyOff + ph, pzOff),
        floatArrayOf(-pw, pyOff + ph, pzOff)
    )
    for (c in 0 until 4) {
        val a = corners[c]
        val n = corners[(c + 1) % 4]
        SmoothVectorRenderer.drawSmoothConnector(
            g, projX(a[0], a[1], a[2]), projY(a[0], a[1], a[2]),
            projX(n[0], n[1], n[2]), projY(n[0], n[1], n[2]),
            tint, 1.7f, false, false
        )
    }
    // 引线连向方块顶面中心
    SmoothVectorRenderer.drawSmoothConnector(
        g, projX(0f, 0.35f, 0f), projY(0f, 0.35f, 0f),
        projX(0f, pyOff - ph, pzOff), projY(0f, pyOff - ph, pzOff),
        PanelTheme.ACCENT_SKY_BRIGHT, 1.0f, false, false
    )

    val info = "$blockId · face=$face · ${String.format(Locale.ROOT, "%.1fx", scale)}"
    g.drawString(font, PanelIndustrialWidgets.ellipsize(font, info, canvasW - 12), canvasX + 6, canvasY + canvasH - 13, PanelTheme.TEXT_ON_DARK_DIM, false)
}

