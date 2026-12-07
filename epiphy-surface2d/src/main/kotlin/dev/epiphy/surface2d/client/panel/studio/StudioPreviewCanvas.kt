// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.api.panel.StudioPreviewCapability
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.panel.StudioTransform2D
import dev.epiphy.client.util.withPose
import dev.epiphy.surface2d.client.panel.PanelTheme
import dev.epiphy.surface2d.client.panel.ScissorStack
import dev.epiphy.surface2d.client.panel.SmoothVectorRenderer
import dev.epiphy.surface2d.client.panel.tr
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Studio 实时预览画布（支持半透明穿透世界背景的 2D 拖拽画布、9 点锚点吸附、原版 HUD 禁区框、3D 旋转微缩视口及声场衰减曲线）。
 *
 * 架构与已知边界：
 * - 完全面向 `StudioTargetDescriptor` 契约与 [PanelTheme] / [SmoothVectorRenderer] 渲染原语，零横向依赖其他业务模块；
 * - 已知边界：3D 微缩视口与 2D 拖拽画布仅呈现客户端本地构图预览，实景世界循环播放统一触发目标自身的沙盒 `triggerPreview`。
 */
class StudioPreviewCanvas(
    private val viewModel: StudioViewModel,
    private val scissorStack: ScissorStack
) {

    private enum class GizmoDragMode { NONE, MOVE, SCALE, ROTATE, ROTATE_3D }

    private var dragMode: GizmoDragMode = GizmoDragMode.NONE
    private var canvasX = 0
    private var canvasY = 0
    private var canvasW = 200
    private var canvasH = 140
    private var rot3DYaw = 0.55f
    private var rot3DPitch = 0.42f
    private val curveScratch = FloatArray(32)

    private var scaleHandleX = 0
    private var scaleHandleY = 0
    private var rotateHandleX = 0
    private var rotateHandleY = 0
    private var boxX = 0
    private var boxY = 0
    private var boxW = 0
    private var boxH = 0

    fun render(
        g: GuiGraphics,
        font: Font,
        target: StudioTargetDescriptor,
        values: Map<String, Any>,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        mouseX: Int,
        mouseY: Int
    ) {
        val caps = target.previewCapabilities
        val actionBarH = 26
        canvasX = x
        canvasY = y
        canvasW = max(120, w)
        canvasH = max(90, h - actionBarH - 6)

        val bg = if (viewModel.passthroughWorldMode) {
            PanelTheme.STUDIO_CANVAS_PASSTHROUGH_BG
        } else {
            PanelTheme.STUDIO_CANVAS_OPAQUE_BG
        }
        g.fill(canvasX, canvasY, canvasX + canvasW, canvasY + canvasH, bg)
        PanelTheme.drawOutline(g, canvasX, canvasY, canvasW, canvasH, PanelTheme.INK_CONSOLE)

        scissorStack.pushRect(g, canvasX + 1, canvasY + 1, canvasW - 2, canvasH - 2)
        try {
            when {
                StudioPreviewCapability.CANVAS_2D_GIZMO in caps -> render2DGizmoCanvas(g, font, values)
                StudioPreviewCapability.MINI_3D_VIEWPORT in caps -> renderMini3DViewport(g, font, target, values)
                StudioPreviewCapability.CURVE_PLOT in caps -> renderAudioCurvePlot(g, font, values)
                else -> renderGenericParameterSummary(g, font, target, values)
            }
        } finally {
            scissorStack.pop(g)
        }

        // 底部实时预览控制栏
        val barY = canvasY + canvasH + 6
        val canLive = StudioPreviewCapability.WORLD_LIVE_PREVIEW in caps ||
            StudioPreviewCapability.AUDIO_AUDITION in caps
        if (canLive) {
            val btnW = min(130, (w - 8) / 2)
            val trigLabel = tr(
                if (StudioPreviewCapability.AUDIO_AUDITION in caps) {
                    "epiphy_surface2d.studio.preview.auditionBtn"
                } else {
                    "epiphy_surface2d.studio.preview.liveBtn"
                }
            )
            val stopLabel = tr("epiphy_surface2d.studio.preview.stopBtn")
            drawControlBtn(g, font, x, barY, btnW, 20, trigLabel, !viewModel.isReadOnlyLocked, true, mouseX, mouseY)
            drawControlBtn(g, font, x + btnW + 6, barY, btnW, 20, stopLabel, true, false, mouseX, mouseY)
        } else {
            g.drawString(
                font,
                font.plainSubstrByWidth(tr("epiphy_surface2d.studio.preview.staticOnly"), w),
                x + 2,
                barY + 6,
                PanelTheme.TEXT_CAPTION,
                false
            )
        }
    }

    private fun render2DGizmoCanvas(g: GuiGraphics, font: Font, values: Map<String, Any>) {
        val tf = (values["transform"] as? StudioTransform2D) ?: StudioTransform2D()
        val safe = StudioCanvasProjection.computeVanillaHudSafeZone(canvasX, canvasY, canvasW, canvasH)

        // 原版 HUD 禁区与安全框示意
        PanelTheme.drawOutline(g, safe.x, safe.y, safe.w, safe.h, PanelTheme.STUDIO_SAFE_ZONE_LINE)
        g.drawString(font, tr("epiphy_surface2d.studio.canvas.safeZoneHint"), safe.x + 4, safe.y + 3, PanelTheme.STUDIO_SAFE_ZONE_LINE, false)

        // 9 点锚点十字辅助点
        for (a in StudioCanvasProjection.NINE_ANCHORS) {
            val pt = StudioCanvasProjection.toCanvasPixel(a.normX, a.normY, canvasX.toDouble(), canvasY.toDouble(), canvasW.toDouble(), canvasH.toDouble())
            val ax = pt.px.roundToInt()
            val ay = pt.py.roundToInt()
            val hit = a.id == tf.anchor
            val col = if (hit) PanelTheme.ACCENT_ORANGE else PanelTheme.STUDIO_ANCHOR_GUIDE_LINE
            g.fill(ax - 3, ay, ax + 4, ay + 1, col)
            g.fill(ax, ay - 3, ax + 1, ay + 4, col)
        }

        // 元素实时预览框 + 拖角缩放 + 旋转手柄
        val center = StudioCanvasProjection.toCanvasPixel(tf.x, tf.y, canvasX.toDouble(), canvasY.toDouble(), canvasW.toDouble(), canvasH.toDouble())
        val titleTxt = (values["title"] as? String).orEmpty().ifBlank { "EPIPHY HUD" }
        val subTxt = (values["sub"] as? String).orEmpty()
        val scale = tf.scale.toFloat().coerceIn(0.4f, 2.5f)
        val rawW = max(font.width(titleTxt), font.width(subTxt)).coerceAtLeast(52) * scale + 14f
        val rawH = (if (subTxt.isNotEmpty()) 24f else 14f) * scale + 6f
        val halfW = (rawW * 0.5f).roundToInt()
        val halfH = (rawH * 0.5f).roundToInt()
        val cx = center.px.roundToInt()
        val cy = center.py.roundToInt()

        boxX = cx - halfW
        boxY = cy - halfH
        boxW = halfW * 2
        boxH = halfH * 2

        val primaryArgb = PanelTheme.parseHexColor(values["color"] as? String, false, PanelTheme.ACCENT_ORANGE)
        val subArgb = PanelTheme.parseHexColor(values["subColor"] as? String, false, PanelTheme.TEXT_ON_DARK)

        g.pose().withPose {
            translate(cx.toDouble(), cy.toDouble(), 0.0)
            mulPose(com.mojang.math.Axis.ZP.rotationDegrees(tf.angle.toFloat()))
            scale(scale, scale, 1f)
            val tw = font.width(titleTxt)
            val sw = font.width(subTxt)
            g.drawString(font, titleTxt, -tw / 2, if (subTxt.isEmpty()) -4 else -9, primaryArgb, true)
            if (subTxt.isNotEmpty()) {
                g.drawString(font, subTxt, -sw / 2, 2, subArgb, true)
            }
        }

        PanelTheme.drawOutline(g, boxX, boxY, boxW, boxH, PanelTheme.STUDIO_GIZMO_FRAME)
        scaleHandleX = boxX + boxW - 3
        scaleHandleY = boxY + boxH - 3
        g.fill(scaleHandleX, scaleHandleY, scaleHandleX + 7, scaleHandleY + 7, PanelTheme.ACCENT_ORANGE)

        rotateHandleX = cx
        rotateHandleY = boxY - 12
        SmoothVectorRenderer.drawSmoothConnector(
            g,
            cx.toFloat(),
            boxY.toFloat(),
            rotateHandleX.toFloat(),
            rotateHandleY.toFloat(),
            PanelTheme.ACCENT_SKY_BRIGHT,
            1.1f,
            false,
            false
        )
        SmoothVectorRenderer.drawSmoothDisc(g, rotateHandleX.toFloat(), rotateHandleY.toFloat(), 3.6f, PanelTheme.ACCENT_SKY_BRIGHT)

        val infoStr = String.format(
            Locale.ROOT,
            "%s (%.2f, %.2f) · %.2fx · %.0f°",
            tf.anchor,
            tf.x,
            tf.y,
            tf.scale,
            tf.angle
        )
        g.drawString(font, infoStr, canvasX + 6, canvasY + canvasH - 12, PanelTheme.TEXT_ON_DARK_DIM, false)
    }

    private fun renderMini3DViewport(
        g: GuiGraphics,
        font: Font,
        target: StudioTargetDescriptor,
        values: Map<String, Any>
    ) {
        val cx = canvasX + canvasW * 0.5f
        val cy = canvasY + canvasH * 0.52f
        val radiusParam = ((values["radius"] as? Number)?.toFloat() ?: 2.5f).coerceIn(0.4f, 16f)
        val countParam = ((values["count"] as? Number)?.toInt() ?: 8).coerceIn(1, 32)
        val tint = PanelTheme.parseHexColor(values["color"] as? String, true, PanelTheme.ACCENT_SKY_BRIGHT)
        val shape = (values["shape"] as? String).orEmpty().ifBlank { "ring" }.lowercase(Locale.ROOT)
        val pxRadius = (min(canvasW, canvasH) * 0.30f) * (0.55f + 0.45f * (radiusParam / 8f).coerceIn(0f, 1f))
        val phase = ((System.currentTimeMillis() % 6000L) / 6000.0 * 2.0 * PI).toFloat()

        val cosY = cos(rot3DYaw)
        val sinY = sin(rot3DYaw)
        val cosP = cos(rot3DPitch)
        val sinP = sin(rot3DPitch)

        fun projX(px: Float, py: Float, pz: Float): Float {
            val rx = px * cosY - pz * sinY
            return cx + rx * pxRadius
        }

        fun projY(px: Float, py: Float, pz: Float): Float {
            val rz = px * sinY + pz * cosY
            val ry = py * cosP - rz * sinP
            return cy - ry * pxRadius
        }

        // 地面透视网格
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

        when (target.targetId) {
            "fx3d.item" -> {
                val style = ((values["style"] as? String) ?: "ribbon_ring").lowercase(Locale.ROOT)
                val scale = ((values["scale"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0.5f, 3.0f)
                val itemId = (values["target"] as? String).orEmpty().trim()
                val rl = net.minecraft.resources.ResourceLocation.tryParse(itemId)
                val item = rl?.let { net.minecraftforge.registries.ForgeRegistries.ITEMS.getValue(it) }
                val stack = if (item != null && item != net.minecraft.world.item.Items.AIR) {
                    net.minecraft.world.item.ItemStack(item)
                } else {
                    net.minecraft.world.item.ItemStack.EMPTY
                }
                if (!stack.isEmpty) {
                    g.renderItem(stack, cx.roundToInt() - 8, cy.roundToInt() - 8)
                }
                val itemR = (0.72f * (0.7f + 0.3f * scale)).coerceIn(0.5f, 1.15f)
                when (style) {
                    "surface_overlay" -> {
                        val b = 0.45f * (0.7f + 0.3f * scale)
                        val corners = arrayOf(-b to -b, b to -b, b to b, -b to b)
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
                    }
                    "sprite_cluster" -> {
                        val cnt = ((values["count"] as? Number)?.toInt() ?: 6).coerceIn(2, 24)
                        for (i in 0 until cnt) {
                            val ang = phase + (2.0 * PI * i / cnt).toFloat()
                            val px = projX(cos(ang) * itemR, sin(ang * 2f) * 0.28f, sin(ang) * itemR)
                            val py = projY(cos(ang) * itemR, sin(ang * 2f) * 0.28f, sin(ang) * itemR)
                            SmoothVectorRenderer.drawSmoothDisc(g, px, py, 2.7f, tint)
                        }
                    }
                    "ribbon_helix" -> {
                        val segs = 28
                        var prevX = projX(cos(phase) * itemR * 0.7f, -0.55f, sin(phase) * itemR * 0.7f)
                        var prevY = projY(cos(phase) * itemR * 0.7f, -0.55f, sin(phase) * itemR * 0.7f)
                        for (s in 1..segs) {
                            val t = s.toFloat() / segs
                            val ang = phase + t * (4.0 * PI).toFloat()
                            val cx3 = cos(ang) * itemR * 0.7f
                            val cz3 = sin(ang) * itemR * 0.7f
                            val cy3 = -0.55f + t * 1.1f
                            val curX = projX(cx3, cy3, cz3)
                            val curY = projY(cx3, cy3, cz3)
                            SmoothVectorRenderer.drawSmoothConnector(g, prevX, prevY, curX, curY, tint, 1.4f, false, false)
                            prevX = curX
                            prevY = curY
                        }
                    }
                    else -> {
                        val segs = 24
                        var prevX = projX(cos(phase) * itemR, 0f, sin(phase) * itemR)
                        var prevY = projY(cos(phase) * itemR, 0f, sin(phase) * itemR)
                        for (s in 1..segs) {
                            val ang = phase + (2.0 * PI * s / segs).toFloat()
                            val curX = projX(cos(ang) * itemR, sin(ang) * 0.18f, sin(ang) * itemR)
                            val curY = projY(cos(ang) * itemR, sin(ang) * 0.18f, sin(ang) * itemR)
                            SmoothVectorRenderer.drawSmoothConnector(g, prevX, prevY, curX, curY, tint, 1.5f, false, false)
                            prevX = curX
                            prevY = curY
                        }
                    }
                }
            }
            "fx3d.point_instance" -> {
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
            else -> {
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
                                px0 = nx
                                py0 = ny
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
                                px0 = nx
                                py0 = ny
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
                            prevX = curX
                            prevY = curY
                        }
                    }
                }
            }
        }

        g.drawString(font, tr("epiphy_surface2d.studio.preview.drag3dHint"), canvasX + 6, canvasY + 6, PanelTheme.TEXT_ON_DARK_DIM, false)
    }

    private fun renderAudioCurvePlot(g: GuiGraphics, font: Font, values: Map<String, Any>) {
        val falloff = (values["falloff"] as? String) ?: "smooth"
        val range = ((values["range"] as? Number)?.toDouble() ?: 32.0).coerceIn(1.0, 512.0)
        val volume = ((values["volume"] as? Number)?.toDouble() ?: 1.0).coerceIn(0.05, 2.0)

        val n = curveScratch.size
        for (i in 0 until n) {
            val distRatio = i.toDouble() / (n - 1).toDouble()
            val gainFactor = when (falloff) {
                "flat" -> 1.0
                "cutoff" -> if (distRatio >= 1.0) 0.0 else 1.0
                "smooth" -> {
                    val t = (1.0 - distRatio).coerceIn(0.0, 1.0)
                    t * t * (3.0 - 2.0 * t)
                }
                else -> (1.0 - distRatio).coerceIn(0.0, 1.0)
            }
            curveScratch[i] = (volume * gainFactor).toFloat()
        }

        val px = canvasX + 14
        val py = canvasY + 24
        val pw = max(40, canvasW - 28)
        val ph = max(36, canvasH - 46)
        PanelTheme.drawSparklinePlot(g, px, py, pw, ph, curveScratch, n, 2.0f, PanelTheme.ACCENT_ORANGE)
        g.drawString(
            font,
            "${tr("epiphy_surface2d.studio.preview.curveLabel")} [$falloff · ${range.roundToInt()}b · ${String.format(Locale.ROOT, "%.1fx", volume)}]",
            canvasX + 8,
            canvasY + 6,
            PanelTheme.TEXT_ON_DARK,
            false
        )
        g.drawString(font, "0m", px, py + ph + 4, PanelTheme.TEXT_ON_DARK_DIM, false)
        val maxLbl = "${range.roundToInt()}m"
        g.drawString(font, maxLbl, px + pw - font.width(maxLbl), py + ph + 4, PanelTheme.TEXT_ON_DARK_DIM, false)
    }

    private fun renderGenericParameterSummary(
        g: GuiGraphics,
        font: Font,
        target: StudioTargetDescriptor,
        values: Map<String, Any>
    ) {
        g.drawString(font, target.targetId, canvasX + 10, canvasY + 10, PanelTheme.ACCENT_ORANGE, false)
        var py = canvasY + 26
        for ((k, v) in values.entries.take(8)) {
            g.drawString(font, font.plainSubstrByWidth("$k = $v", canvasW - 20), canvasX + 10, py, PanelTheme.TEXT_ON_DARK_DIM, false)
            py += 13
        }
    }

    private fun drawControlBtn(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        label: String,
        enabled: Boolean,
        primary: Boolean,
        mx: Int,
        my: Int
    ) {
        StudioUiPrimitives.drawStudioButton(g, font, x, y, w, h, label, primary, active = false, enabled = enabled, mouseX = mx, mouseY = my)
    }

    fun mouseClicked(target: StudioTargetDescriptor, mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button != 0) return false
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        val caps = target.previewCapabilities

        // 底部实时预览 / 试听按钮命中
        val barY = canvasY + canvasH + 6
        val canLive = StudioPreviewCapability.WORLD_LIVE_PREVIEW in caps ||
            StudioPreviewCapability.AUDIO_AUDITION in caps
        if (canLive) {
            val btnW = min(130, (canvasW - 8) / 2)
            if (mx in canvasX until (canvasX + btnW) && my in barY until (barY + 20)) {
                viewModel.triggerActivePreview()
                return true
            }
            if (mx in (canvasX + btnW + 6) until (canvasX + btnW * 2 + 6) && my in barY until (barY + 20)) {
                viewModel.stopActivePreview()
                return true
            }
        }

        if (mx !in canvasX until (canvasX + canvasW) || my !in canvasY until (canvasY + canvasH)) {
            return false
        }

        if (StudioPreviewCapability.CANVAS_2D_GIZMO in caps) {
            if (hypot((mx - rotateHandleX).toDouble(), (my - rotateHandleY).toDouble()) <= 8.0) {
                dragMode = GizmoDragMode.ROTATE
                return true
            }
            if (mx in (scaleHandleX - 4)..(scaleHandleX + 10) && my in (scaleHandleY - 4)..(scaleHandleY + 10)) {
                dragMode = GizmoDragMode.SCALE
                return true
            }
            dragMode = GizmoDragMode.MOVE
            apply2DGizmoDrag(target, mouseX, mouseY)
            return true
        }
        if (StudioPreviewCapability.MINI_3D_VIEWPORT in caps) {
            dragMode = GizmoDragMode.ROTATE_3D
            return true
        }
        return false
    }

    fun mouseDragged(target: StudioTargetDescriptor, mouseX: Double, mouseY: Double, dragX: Double, dragY: Double): Boolean {
        when (dragMode) {
            GizmoDragMode.MOVE, GizmoDragMode.SCALE, GizmoDragMode.ROTATE -> {
                apply2DGizmoDrag(target, mouseX, mouseY)
                return true
            }
            GizmoDragMode.ROTATE_3D -> {
                rot3DYaw += (dragX * 0.025).toFloat()
                rot3DPitch = (rot3DPitch + (dragY * 0.025).toFloat()).coerceIn(-1.2f, 1.2f)
                return true
            }
            GizmoDragMode.NONE -> return false
        }
    }

    private fun apply2DGizmoDrag(target: StudioTargetDescriptor, mouseX: Double, mouseY: Double) {
        val values = viewModel.snapshotValues(target)
        val cur = (values["transform"] as? StudioTransform2D) ?: StudioTransform2D()
        val updated = when (dragMode) {
            GizmoDragMode.MOVE -> {
                val rawNorm = StudioCanvasProjection.toNormalizedCoord(
                    mouseX,
                    mouseY,
                    canvasX.toDouble(),
                    canvasY.toDouble(),
                    canvasW.toDouble(),
                    canvasH.toDouble()
                )
                val (sx, sy, anchorId) = StudioCanvasProjection.snapToAnchor(rawNorm.x, rawNorm.y)
                cur.copy(x = sx, y = sy, anchor = anchorId)
            }
            GizmoDragMode.SCALE -> {
                val center = StudioCanvasProjection.toCanvasPixel(
                    cur.x, cur.y, canvasX.toDouble(), canvasY.toDouble(), canvasW.toDouble(), canvasH.toDouble()
                )
                val dist = hypot(mouseX - center.px, mouseY - center.py)
                val nextScale = (dist / 40.0).coerceIn(0.4, 2.5)
                cur.copy(scale = (nextScale * 20.0).roundToInt() / 20.0)
            }
            GizmoDragMode.ROTATE -> {
                val center = StudioCanvasProjection.toCanvasPixel(
                    cur.x, cur.y, canvasX.toDouble(), canvasY.toDouble(), canvasW.toDouble(), canvasH.toDouble()
                )
                val ang = Math.toDegrees(atan2(mouseY - center.py, mouseX - center.px)) + 90.0
                val normAng = (((ang + 180.0) % 360.0 + 360.0) % 360.0) - 180.0
                cur.copy(angle = normAng.coerceIn(-45.0, 45.0).roundToInt().toDouble())
            }
            else -> cur
        }
        viewModel.setParamValue(target.targetId, "transform", updated)
    }

    fun mouseReleased() {
        dragMode = GizmoDragMode.NONE
    }
}
