// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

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
 * Studio 实时预览画布（支持半透明/专属 1:1 2D HUD 预览、深度分离 3D 视口、可拖拽声场衰减曲线、EOM 仲裁管线图及空间线框）。
 *
 * 架构与已知边界：
 * - 完全面向 `StudioTargetDescriptor` 契约与 [PanelTheme] / [SmoothVectorRenderer] / [PanelIndustrialWidgets] 绘制原语；
 * - 已知边界：3D 挂件环绕层通过 `camZ` 分前后段并在 `g.renderItem` 后调用 `g.flush()` 抬升 `Z = +200.0`，防止物品写入的深度缓冲切割前景光环。
 */
class StudioPreviewCanvas(
    internal val viewModel: StudioViewModel,
    internal val scissorStack: ScissorStack
) {

    companion object {
        internal const val FALLOFF_SMOOTH = "smooth"
        internal const val FALLOFF_LINEAR = "linear"
        internal const val FALLOFF_CUTOFF = "cutoff"
        internal const val FALLOFF_FLAT = "flat"
        internal const val FALLOFF_CUSTOM = "custom"
        const val DEFAULT_CUSTOM_CURVE = "0.0:1.0,0.35:0.85,0.7:0.35,1.0:0.0"
        const val MAX_PREVIEW_POINT_INSTANCES: Int = 24

        data class Preview3DMetrics(
            val requestedCount: Int,
            val renderedCount: Int,
            val simplifiedCount: Boolean,
            val radiusBlocks: Float,
            val normalizedViewportScale: Float
        )

        data class WorldOpsSchematicSummary(
            val op: String,
            val isLifecycleSummaryOnly: Boolean,
            val headline: String,
            val detailLine: String,
            val rotationDeg: Int = 0,
            val showOriginAxes: Boolean = false
        )

        fun computePreview3DMetrics(targetId: String, radiusParam: Float, countParam: Int): Preview3DMetrics {
            val safeRadius = radiusParam.coerceIn(0.4f, 64.0f)
            val reqCount = countParam.coerceIn(1, 64)
            val rendered = when (targetId) {
                "fx3d.point_instance" -> min(MAX_PREVIEW_POINT_INSTANCES, reqCount)
                else -> min(36, max(18, reqCount))
            }
            val simplified = targetId == "fx3d.point_instance" && reqCount > rendered
            val normScale = when (targetId) {
                "world.ops", "surface2d.block" -> 0.85f
                else -> {
                    val ratio = (safeRadius.coerceIn(0.5f, 16.0f) / 16.0f).coerceIn(0.0f, 1.0f)
                    0.42f + 0.58f * kotlin.math.sqrt(ratio)
                }
            }
            return Preview3DMetrics(
                requestedCount = reqCount,
                renderedCount = rendered,
                simplifiedCount = simplified,
                radiusBlocks = safeRadius,
                normalizedViewportScale = normScale
            )
        }

        fun describeWorldOpsPreview(values: Map<String, Any>): WorldOpsSchematicSummary {
            val op = ((values["op"] as? String) ?: "purge_fluid").trim().lowercase(Locale.ROOT)
            val r = ((values["radius"] as? Number)?.toFloat() ?: 16f).coerceIn(2f, 64f).roundToInt()
            val pad = ((values["padding"] as? Number)?.toFloat() ?: 8f).coerceIn(0f, 32f).roundToInt()
            val depth = ((values["depth"] as? Number)?.toFloat() ?: 8f).coerceIn(1f, 32f).roundToInt()
            val width = ((values["width"] as? Number)?.toFloat() ?: 2f).coerceIn(1f, 32f).roundToInt()
            val thickness = ((values["thickness"] as? Number)?.toFloat() ?: 3f).coerceIn(1f, 32f).roundToInt()
            val block = (values["block"] as? String).orEmpty().trim().ifEmpty { "minecraft:stone" }
            val template = (values["template"] as? String).orEmpty().trim().ifEmpty { "minecraft:igloo/top" }
            val rotDeg = (values["rotation"]?.toString()?.trim()?.toIntOrNull() ?: 0).let {
                if (it in setOf(0, 90, 180, 270)) it else 0
            }
            val snap = (values["snap"] as? Boolean) ?: true
            val undo = (values["undo"] as? Boolean) ?: true
            val jobIdStr = when (val j = values["jobId"]) {
                is Number -> j.toLong().coerceAtLeast(1L).toString()
                is String -> j.trim().toLongOrNull()?.takeIf { it > 0L }?.toString() ?: "1"
                else -> "1"
            }

            return when (op) {
                "cancel" -> WorldOpsSchematicSummary(
                    op = op,
                    isLifecycleSummaryOnly = true,
                    headline = "CANCEL JOB #$jobIdStr",
                    detailLine = "Abort active job #$jobIdStr and archive recorded undo states"
                )
                "undo" -> {
                    val forceUndo = (values["forceUndo"] as? Boolean) ?: false
                    val policyTag = if (forceUndo) "FORCE_OVERWRITE" else "SKIP_MODIFIED"
                    WorldOpsSchematicSummary(
                        op = op,
                        isLifecycleSummaryOnly = true,
                        headline = "UNDO JOURNAL #$jobIdStr ($policyTag)",
                        detailLine = "Budgeted BlockState rollback · policy=$policyTag (excludes full BlockEntity NBT)"
                    )
                }
                "place_structure" -> WorldOpsSchematicSummary(
                    op = op,
                    isLifecycleSummaryOnly = false,
                    headline = "$template · ROT ${rotDeg}°",
                    detailLine = "Origin (0,0,0) · rot=${rotDeg}° · snap=$snap · undo=$undo",
                    rotationDeg = rotDeg,
                    showOriginAxes = true
                )
                "surface_contour" -> WorldOpsSchematicSummary(
                    op = op,
                    isLifecycleSummaryOnly = false,
                    headline = "surface_contour · R=${r}b · W=${width}b · T=${thickness}b",
                    detailLine = "Schematic ring · R=${r}b W=${width}b T=${thickness}b · $block · undo=$undo"
                )
                "carve" -> WorldOpsSchematicSummary(
                    op = op,
                    isLifecycleSummaryOnly = false,
                    headline = "carve · R=${r}b · -D=${depth}b",
                    detailLine = "Schematic crater · R=${r}b Depth=${depth}b · undo=$undo"
                )
                "replace_blocks" -> WorldOpsSchematicSummary(
                    op = op,
                    isLifecycleSummaryOnly = false,
                    headline = "replace_blocks · R=${r}b · $block",
                    detailLine = "Schematic volume · R=${r}b · $block · undo=$undo"
                )
                "sweep_fluid" -> WorldOpsSchematicSummary(
                    op = op,
                    isLifecycleSummaryOnly = false,
                    headline = "sweep_fluid · R=${r}b (+Pad ${pad}b)",
                    detailLine = "Schematic rim sweep · R=${r}b +${pad}b · undo=$undo"
                )
                else -> WorldOpsSchematicSummary(
                    op = "purge_fluid",
                    isLifecycleSummaryOnly = false,
                    headline = "purge_fluid · R=${r}b (+Pad ${pad}b)",
                    detailLine = "Schematic sphere purge · R=${r}b +${pad}b · undo=$undo"
                )
            }
        }

        /**
         * Parses `"d0:g0,d1:g1,..."` (`d` in `[0,1]`, `g` in `[0,2]`) sorted ascending by `d`.
         */
        @JvmStatic
        fun parseCurvePoints(raw: String?): List<Pair<Float, Float>> {
            if (raw.isNullOrBlank()) return defaultCurvePointList()
            val body = raw.trim().removePrefix("custom:").trim()
            val tokens = body.split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }
            val out = ArrayList<Pair<Float, Float>>(8)
            for (tok in tokens) {
                if (out.size >= 8) break
                val sep = tok.indexOf(':')
                if (sep <= 0 || sep >= tok.length - 1) continue
                val d = tok.substring(0, sep).toFloatOrNull() ?: continue
                val g = tok.substring(sep + 1).toFloatOrNull() ?: continue
                if (!d.isFinite() || !g.isFinite()) continue
                out.add(d.coerceIn(0.0f, 1.0f) to g.coerceIn(0.0f, 2.0f))
            }
            if (out.size < 2) return defaultCurvePointList()
            return out.sortedBy { it.first }
        }

        private fun defaultCurvePointList(): List<Pair<Float, Float>> = listOf(
            0.0f to 1.0f,
            0.35f to 0.85f,
            0.70f to 0.35f,
            1.0f to 0.0f
        )

        /**
         * Formats curve stops back into `"d0:g0,d1:g1,..."`.
         */
        @JvmStatic
        fun formatCurvePoints(pts: List<Pair<Float, Float>>): String {
            return pts.sortedBy { it.first }
                .take(8)
                .joinToString(",") { (d, g) ->
                    String.format(Locale.ROOT, "%.2f:%.2f", d.coerceIn(0f, 1f), g.coerceIn(0f, 2f))
                }
        }

        /**
         * Evaluates piecewise-linear custom curve gain for `distRatio` in `[0,1]` (allows non-monotonic peaks > 1.0x).
         */
        @JvmStatic
        fun evaluateCurvePoints(pts: List<Pair<Float, Float>>, distRatio: Double): Double {
            if (pts.isEmpty()) return 1.0
            if (distRatio >= 1.0) return 0.0
            val t = distRatio.coerceIn(0.0, 1.0).toFloat()
            val sorted = pts.sortedBy { it.first }
            if (t <= sorted.first().first) return sorted.first().second.toDouble().coerceIn(0.0, 2.0)
            if (t >= sorted.last().first) return sorted.last().second.toDouble().coerceIn(0.0, 2.0)
            for (i in 0 until sorted.size - 1) {
                val (d0, g0) = sorted[i]
                val (d1, g1) = sorted[i + 1]
                if (t <= d1) {
                    val span = d1 - d0
                    if (span <= 1.0e-5f) return g1.toDouble().coerceIn(0.0, 2.0)
                    val a = (t - d0) / span
                    return (g0 + (g1 - g0) * a).toDouble().coerceIn(0.0, 2.0)
                }
            }
            return sorted.last().second.toDouble().coerceIn(0.0, 2.0)
        }

        /**
         * Samples a preset falloff curve into editable custom control points.
         */
        @JvmStatic
        fun samplePresetToCurvePoints(falloff: String): List<Pair<Float, Float>> {
            val stops = floatArrayOf(0.0f, 0.25f, 0.50f, 0.75f, 1.0f)
            return stops.map { d ->
                val g = when (falloff) {
                    FALLOFF_FLAT -> 1.0f
                    FALLOFF_CUTOFF -> if (d >= 0.99f) 0.0f else 1.0f
                    FALLOFF_SMOOTH -> {
                        val t = (1.0f - d).coerceIn(0f, 1f)
                        t * t * (3.0f - 2.0f * t)
                    }
                    else -> (1.0f - d).coerceIn(0f, 1f)
                }
                d to g
            }
        }

        /**
         * 计算 `fx3d.item` `ribbon_ring` 的三维闭环采样点（确保 `step = 0` 与 `step = segs` 的 Y 坐标完全重合闭合）。
         */
        @JvmStatic
        fun computeItemRingPoint(phase: Float, step: Int, segs: Int, radius: Float): Triple<Float, Float, Float> {
            val safeSegs = max(1, segs)
            val ang = phase + (2.0 * PI * step / safeSegs).toFloat()
            return Triple(cos(ang) * radius, sin(ang) * 0.18f, sin(ang) * radius)
        }

        /**
         * 计算音频衰减曲线上拖拽手柄时的参数反推结果：返回 `(rangeBlocks, volume)`。
         */
        @JvmStatic
        fun computeAudioDragUpdate(
            relX: Float,
            relY: Float,
            isRangeHandle: Boolean,
            curRange: Float,
            curVol: Float
        ): Pair<Float, Float> {
            return if (isRangeHandle) {
                val rawRange = 4.0f + relX.coerceIn(0f, 1f) * 124.0f
                val snapped = (round(rawRange / 4.0f) * 4.0f).coerceIn(4.0f, 128.0f)
                snapped to curVol.coerceIn(0.1f, 2.0f)
            } else {
                val rawVol = (1.0f - relY.coerceIn(0f, 1f)) * 2.0f
                val snappedVol = (round(rawVol * 10.0f) / 10.0f).coerceIn(0.1f, 2.0f)
                curRange.coerceIn(4.0f, 128.0f) to snappedVol
            }
        }
    }

    internal enum class GizmoDragMode { NONE, MOVE, SCALE, ROTATE, ROTATE_3D, AUDIO_VOLUME, AUDIO_RANGE, AUDIO_CURVE_POINT }

    internal data class InteractiveRegion(val x: Int, val y: Int, val w: Int, val h: Int, val action: () -> Unit)

    internal val motion = PanelMotionController()
    internal val wipeScratch = FloatArray(2)
    internal var dragMode: GizmoDragMode = GizmoDragMode.NONE

    internal var canvasX = 0
    internal var canvasY = 0
    internal var canvasW = 200
    internal var canvasH = 140
    internal var rot3DYaw = 0.55f
    internal var rot3DPitch = 0.42f
    internal var zoom3D = 1.0f
    internal var pause3DAnim = false
    internal var pausedPhaseMs = 0L

    internal val curveScratch = FloatArray(48)
    internal var audioPlotX = 0
    internal var audioPlotY = 0
    internal var audioPlotW = 100
    internal var audioPlotH = 60
    internal var audioVolHandleX = 0
    internal var audioVolHandleY = 0
    internal var audioRangeHandleX = 0
    internal var audioRangeTrackY = 0
    internal var activeCurvePointIdx = -1
    internal var activeCustomNodes: List<Pair<Float, Float>> = emptyList()

    private var scaleHandleX = 0
    private var scaleHandleY = 0
    private var rotateHandleX = 0
    private var rotateHandleY = 0
    private var boxX = 0
    private var boxY = 0
    private var boxW = 0
    private var boxH = 0

    internal val interactiveRegions = ArrayList<InteractiveRegion>(16)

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
        motion.stepFrame(
            nowNanos = System.nanoTime(),
            targetTabX = 0.0,
            targetTabW = 0.0,
            targetScrollY = 0.0,
            toastVisible = false
        )
        interactiveRegions.clear()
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
                StudioPreviewCapability.CANVAS_2D_GIZMO in caps -> {
                    render2DGizmoCanvas(g, font, values, canvasX, canvasY, canvasW, canvasH, showSafeZone = true, drawHudControls = true)
                }
                StudioPreviewCapability.MINI_3D_VIEWPORT in caps -> renderMini3DViewport(g, font, target, values, mouseX, mouseY)
                StudioPreviewCapability.CURVE_PLOT in caps -> renderAudioCurvePlot(g, font, target, values, mouseX, mouseY)
                target.targetId == "object_model" -> renderEomPipelineDiagram(g, font, target, values, mouseX, mouseY)
                else -> renderGenericParameterSummary(g, font, target, values)
            }
        } finally {
            g.flush()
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
            drawControlBtn(g, font, "prev.trig", x, barY, btnW, 20, trigLabel, !viewModel.isReadOnlyLocked, true, mouseX, mouseY)
            drawControlBtn(g, font, "prev.stop", x + btnW + 6, barY, btnW, 20, stopLabel, true, false, mouseX, mouseY)
        } else {
            g.drawString(
                font,
                PanelIndustrialWidgets.ellipsize(font, tr("epiphy_surface2d.studio.preview.staticOnly"), w),
                x + 2,
                barY + 6,
                PanelTheme.TEXT_CAPTION,
                false
            )
        }
    }

    /**
     * 1:1 真实屏幕坐标全屏 2D 预览：忠实呈现 `nodeTemplate`、双色文本、`outlineMode` 及实时拖拽手柄。
     */
    fun renderFullscreen2DPreview(
        g: GuiGraphics,
        font: Font,
        screenW: Int,
        screenH: Int,
        values: Map<String, Any>,
        showSafeZone: Boolean
    ) {
        motion.stepFrame(
            nowNanos = System.nanoTime(),
            targetTabX = 0.0,
            targetTabW = 0.0,
            targetScrollY = 0.0,
            toastVisible = false
        )
        canvasX = 0
        canvasY = 0
        canvasW = max(120, screenW)
        canvasH = max(90, screenH)
        render2DGizmoCanvas(g, font, values, 0, 0, canvasW, canvasH, showSafeZone = showSafeZone, drawHudControls = true)
    }

    private fun render2DGizmoCanvas(
        g: GuiGraphics,
        font: Font,
        values: Map<String, Any>,
        areaX: Int,
        areaY: Int,
        areaW: Int,
        areaH: Int,
        showSafeZone: Boolean,
        drawHudControls: Boolean
    ) {
        val tf = (values["transform"] as? StudioTransform2D) ?: StudioTransform2D()

        if (showSafeZone) {
            val safe = StudioCanvasProjection.computeVanillaHudSafeZone(areaX, areaY, areaW, areaH)
            PanelTheme.drawOutline(g, safe.x, safe.y, safe.w, safe.h, PanelTheme.STUDIO_SAFE_ZONE_LINE)
            g.drawString(font, tr("epiphy_surface2d.studio.canvas.safeZoneHint"), safe.x + 4, safe.y + 3, PanelTheme.STUDIO_SAFE_ZONE_LINE, false)

            for (a in StudioCanvasProjection.NINE_ANCHORS) {
                val pt = StudioCanvasProjection.toCanvasPixel(a.normX, a.normY, areaX.toDouble(), areaY.toDouble(), areaW.toDouble(), areaH.toDouble())
                val ax = pt.px.roundToInt()
                val ay = pt.py.roundToInt()
                val hit = a.id == tf.anchor
                val col = if (hit) PanelTheme.ACCENT_ORANGE else PanelTheme.STUDIO_ANCHOR_GUIDE_LINE
                g.fill(ax - 3, ay, ax + 4, ay + 1, col)
                g.fill(ax, ay - 3, ax + 1, ay + 4, col)
            }
        }

        val center = StudioCanvasProjection.toCanvasPixel(tf.x, tf.y, areaX.toDouble(), areaY.toDouble(), areaW.toDouble(), areaH.toDouble())
        val titleTxt = (values["title"] as? String).orEmpty().ifBlank { "EPIPHY HUD" }
        val subTxt = (values["sub"] as? String).orEmpty()
        val nodeTemplate = ((values["nodeTemplate"] as? String) ?: "none").lowercase(Locale.ROOT)
        val outlineMode = ((values["outlineMode"] as? String) ?: "none").lowercase(Locale.ROOT)
        val scale = tf.scale.toFloat().coerceIn(0.4f, 2.5f)

        val baseTextW = max(font.width(titleTxt), font.width(subTxt)).coerceAtLeast(if (nodeTemplate == "progress_bar") 84 else 52)
        val baseH = when (nodeTemplate) {
            "status_badge" -> if (subTxt.isNotEmpty()) 30f else 20f
            "progress_bar" -> if (subTxt.isNotEmpty()) 32f else 22f
            else -> if (subTxt.isNotEmpty()) 24f else 14f
        }
        val extraPadW = if (nodeTemplate == "status_badge") 22f else 14f
        val rawW = baseTextW * scale + extraPadW
        val rawH = baseH * scale + 6f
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
            mulPose(Axis.ZP.rotationDegrees(tf.angle.toFloat()))
            scale(scale, scale, 1f)

            val padHalfW = baseTextW / 2 + (if (nodeTemplate == "status_badge") 9 else 6)
            when (nodeTemplate) {
                "status_badge" -> {
                    val topY = if (subTxt.isEmpty()) -9 else -13
                    val botY = if (subTxt.isEmpty()) 9 else 13
                    PanelTheme.drawChamferedBox(
                        g,
                        -padHalfW,
                        topY,
                        padHalfW * 2,
                        botY - topY,
                        chamferBottomRight = 4,
                        fillColor = PanelTheme.withAlpha(PanelTheme.INK_CONSOLE, 0.85f),
                        outlineColor = primaryArgb
                    )
                    g.fill(-padHalfW, topY, -padHalfW + 3, botY, primaryArgb)
                }
                "progress_bar" -> {
                    val barW = max(baseTextW, 72)
                    val barY = if (subTxt.isEmpty()) 6 else 10
                    g.fill(-barW / 2, barY, barW / 2, barY + 4, PanelTheme.withAlpha(PanelTheme.INK_CONSOLE, 0.78f))
                    val progRatio = (0.45 + 0.45 * sin((System.currentTimeMillis() % 3000L) / 3000.0 * 2.0 * PI)).toFloat()
                    g.fill(-barW / 2, barY, (-barW / 2 + barW * progRatio).roundToInt(), barY + 4, primaryArgb)
                }
            }

            val tw = font.width(titleTxt)
            val sw = font.width(subTxt)
            val titleY = when {
                nodeTemplate == "progress_bar" && subTxt.isNotEmpty() -> -12
                nodeTemplate == "progress_bar" -> -7
                subTxt.isEmpty() -> -4
                else -> -9
            }
            drawStyledHudString(g, font, titleTxt, -tw / 2, titleY, primaryArgb, outlineMode)
            if (subTxt.isNotEmpty()) {
                drawStyledHudString(g, font, subTxt, -sw / 2, titleY + 11, subArgb, outlineMode)
            }
        }

        if (drawHudControls) {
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
            g.drawString(font, infoStr, areaX + 8, areaY + areaH - 14, PanelTheme.TEXT_ON_DARK_DIM, false)
        }
    }

    private fun drawStyledHudString(
        g: GuiGraphics,
        font: Font,
        text: String,
        x: Int,
        y: Int,
        argb: Int,
        outlineMode: String
    ) {
        when (outlineMode) {
            "stroke", "mui_stroke" -> {
                val strokeCol = PanelTheme.INK_CONSOLE
                g.drawString(font, text, x - 1, y, strokeCol, false)
                g.drawString(font, text, x + 1, y, strokeCol, false)
                g.drawString(font, text, x, y - 1, strokeCol, false)
                g.drawString(font, text, x, y + 1, strokeCol, false)
                g.drawString(font, text, x, y, argb, false)
            }
            "glow" -> {
                val glowCol = PanelTheme.withAlpha(argb, 0.35f)
                g.drawString(font, text, x - 1, y, glowCol, false)
                g.drawString(font, text, x + 1, y, glowCol, false)
                g.drawString(font, text, x, y - 1, glowCol, false)
                g.drawString(font, text, x, y + 1, glowCol, false)
                g.drawString(font, text, x, y, argb, true)
            }
            else -> g.drawString(font, text, x, y, argb, true)
        }
    }

    internal fun drawControlBtn(
        g: GuiGraphics,
        font: Font,
        id: String,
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
        val hov = enabled && mx in x until (x + w) && my in y until (y + h)
        PanelIndustrialWidgets.drawChamferButton(
            g = g,
            font = font,
            motion = motion,
            wipeSpanScratch = wipeScratch,
            id = id,
            label = label,
            x = x,
            y = y,
            w = w,
            h = h,
            hovered = hov,
            primary = primary,
            enabled = enabled
        )
    }

    fun mouseClicked(target: StudioTargetDescriptor, mouseX: Double, mouseY: Double, button: Int): Boolean {
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        val caps = target.previewCapabilities

        // 右键支持删除自定义曲线上的中间控制点
        if (button == 1) {
            if (StudioPreviewCapability.CURVE_PLOT in caps &&
                mx in (audioPlotX - 8)..(audioPlotX + audioPlotW + 8) &&
                my in (audioPlotY - 8)..(audioPlotY + audioPlotH + 8)
            ) {
                val hitIdx = findNearestCurvePoint(mouseX, mouseY, 8.5)
                if (hitIdx >= 0 && activeCustomNodes.size > 2) {
                    val nextList = activeCustomNodes.toMutableList()
                    nextList.removeAt(hitIdx)
                    commitCustomCurveNodes(target.targetId, nextList)
                    return true
                }
            }
            return false
        }
        if (button != 0) return false

        // 画布内部交互控件优先命中（3D 暂停/重置、音频衰减模式、EOM 管线阶段）
        val hitInteractive = interactiveRegions.asReversed().firstOrNull {
            mx in it.x until (it.x + it.w) && my in it.y until (it.y + it.h)
        }
        if (hitInteractive != null) {
            hitInteractive.action()
            return true
        }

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

        if (StudioPreviewCapability.CURVE_PLOT in caps) {
            // 1. 优先命中下方独立 Max Range 滑轨
            if (hypot((mx - audioRangeHandleX).toDouble(), (my - audioRangeTrackY).toDouble()) <= 9.0 ||
                (mx in audioPlotX..(audioPlotX + audioPlotW) && abs(my - audioRangeTrackY) <= 6)
            ) {
                dragMode = GizmoDragMode.AUDIO_RANGE
                applyAudioDrag(target, mouseX, mouseY)
                return true
            }
            // 2. 命中既有曲线控制点 -> 进入自由拖拽（若为预设则转为 custom）
            val hitPtIdx = findNearestCurvePoint(mouseX, mouseY, 8.0)
            if (hitPtIdx >= 0) {
                activeCurvePointIdx = hitPtIdx
                dragMode = GizmoDragMode.AUDIO_CURVE_POINT
                applyCurvePointDrag(target, mouseX, mouseY)
                return true
            }
            // 3. 命中左侧基础音量竖轨
            if (hypot((mx - audioVolHandleX).toDouble(), (my - audioVolHandleY).toDouble()) <= 8.0 ||
                (mx in (canvasX + 2)..(audioPlotX - 1) && my in audioPlotY..(audioPlotY + audioPlotH))
            ) {
                dragMode = GizmoDragMode.AUDIO_VOLUME
                applyAudioDrag(target, mouseX, mouseY)
                return true
            }
            // 4. 点击空白波形绘图区 -> 插入新控制点并进入拖拽（最多 8 个点，支持后段高增益）
            if (mx in audioPlotX..(audioPlotX + audioPlotW) && my in audioPlotY..(audioPlotY + audioPlotH)) {
                val baseList = activeCustomNodes.toMutableList()
                if (baseList.size < 8) {
                    val nd = ((mouseX - audioPlotX).toFloat() / max(1, audioPlotW - 1)).coerceIn(0f, 1f)
                    val ng = (2.0f * (1.0f - (mouseY - audioPlotY).toFloat() / max(1, audioPlotH - 3))).coerceIn(0f, 2f)
                    val snappedPt = ((round(nd * 20f) / 20f).coerceIn(0f, 1f)) to ((round(ng * 20f) / 20f).coerceIn(0f, 2f))
                    baseList.add(snappedPt)
                    val sorted = baseList.sortedBy { it.first }
                    activeCurvePointIdx = sorted.indexOf(snappedPt).coerceAtLeast(0)
                    commitCustomCurveNodes(target.targetId, sorted)
                    dragMode = GizmoDragMode.AUDIO_CURVE_POINT
                    return true
                }
            }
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

    fun fullscreen2DMouseClicked(
        target: StudioTargetDescriptor,
        screenW: Int,
        screenH: Int,
        mouseX: Double,
        mouseY: Double,
        button: Int
    ): Boolean {
        if (button != 0) return false
        canvasX = 0; canvasY = 0; canvasW = screenW; canvasH = screenH
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        if (hypot((mx - rotateHandleX).toDouble(), (my - rotateHandleY).toDouble()) <= 10.0) {
            dragMode = GizmoDragMode.ROTATE
            return true
        }
        if (mx in (scaleHandleX - 6)..(scaleHandleX + 12) && my in (scaleHandleY - 6)..(scaleHandleY + 12)) {
            dragMode = GizmoDragMode.SCALE
            return true
        }
        dragMode = GizmoDragMode.MOVE
        apply2DGizmoDrag(target, mouseX, mouseY)
        return true
    }

    fun mouseDragged(target: StudioTargetDescriptor, mouseX: Double, mouseY: Double, dragX: Double, dragY: Double): Boolean {
        when (dragMode) {
            GizmoDragMode.MOVE, GizmoDragMode.SCALE, GizmoDragMode.ROTATE -> {
                apply2DGizmoDrag(target, mouseX, mouseY)
                return true
            }
            GizmoDragMode.AUDIO_VOLUME, GizmoDragMode.AUDIO_RANGE -> {
                applyAudioDrag(target, mouseX, mouseY)
                return true
            }
            GizmoDragMode.AUDIO_CURVE_POINT -> {
                applyCurvePointDrag(target, mouseX, mouseY)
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

    fun fullscreen2DMouseDragged(target: StudioTargetDescriptor, screenW: Int, screenH: Int, mouseX: Double, mouseY: Double): Boolean {
        canvasX = 0; canvasY = 0; canvasW = screenW; canvasH = screenH
        return when (dragMode) {
            GizmoDragMode.MOVE, GizmoDragMode.SCALE, GizmoDragMode.ROTATE -> {
                apply2DGizmoDrag(target, mouseX, mouseY)
                true
            }
            else -> false
        }
    }

    fun mouseScrolled(target: StudioTargetDescriptor, mouseX: Double, mouseY: Double, delta: Double): Boolean {
        if (StudioPreviewCapability.MINI_3D_VIEWPORT !in target.previewCapabilities) return false
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        if (mx !in canvasX until (canvasX + canvasW) || my !in canvasY until (canvasY + canvasH)) return false
        val step = if (delta > 0.0) 0.10f else -0.10f
        zoom3D = (zoom3D + step).coerceIn(0.55f, 1.85f)
        return true
    }

    private fun applyAudioDrag(target: StudioTargetDescriptor, mouseX: Double, mouseY: Double) {
        val values = viewModel.snapshotValues(target)
        val curRange = ((values["range"] as? Number)?.toFloat() ?: 32.0f)
        val curVol = ((values["volume"] as? Number)?.toFloat() ?: 1.0f)
        val relX = ((mouseX - audioPlotX) / max(1, audioPlotW)).toFloat()
        val relY = ((mouseY - audioPlotY) / max(1, audioPlotH)).toFloat()
        val isRange = dragMode == GizmoDragMode.AUDIO_RANGE
        val (nextRange, nextVol) = computeAudioDragUpdate(relX, relY, isRange, curRange, curVol)
        if (isRange) {
            viewModel.setParamValue(target.targetId, "range", nextRange.toDouble())
        } else {
            viewModel.setParamValue(target.targetId, "volume", nextVol.toDouble())
        }
    }

    private fun findNearestCurvePoint(mouseX: Double, mouseY: Double, maxRadius: Double): Int {
        var bestIdx = -1
        var bestDist = maxRadius
        for (i in activeCustomNodes.indices) {
            val (d, g) = activeCustomNodes[i]
            val px = audioPlotX + d.coerceIn(0f, 1f) * (audioPlotW - 1)
            val py = audioPlotY + audioPlotH - 1f - (g.coerceIn(0f, 2f) / 2.0f) * (audioPlotH - 3f)
            val dist = hypot(mouseX - px, mouseY - py)
            if (dist <= bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun applyCurvePointDrag(target: StudioTargetDescriptor, mouseX: Double, mouseY: Double) {
        if (activeCustomNodes.isEmpty()) return
        val idx = activeCurvePointIdx.coerceIn(0, activeCustomNodes.size - 1)
        val rawD = ((mouseX - audioPlotX) / max(1, audioPlotW - 1)).toFloat().coerceIn(0f, 1f)
        val rawG = (2.0f * (1.0f - ((mouseY - audioPlotY) / max(1, audioPlotH - 3)).toFloat())).coerceIn(0f, 2f)
        val snappedD = (round(rawD * 20f) / 20f).coerceIn(0f, 1f)
        val snappedG = (round(rawG * 20f) / 20f).coerceIn(0f, 2f)
        val updatedPt = snappedD to snappedG
        val nextList = activeCustomNodes.toMutableList()
        nextList[idx] = updatedPt
        val sorted = nextList.sortedBy { it.first }
        activeCurvePointIdx = sorted.indexOf(updatedPt).coerceAtLeast(0)
        commitCustomCurveNodes(target.targetId, sorted)
    }

    private fun commitCustomCurveNodes(targetId: String, nodes: List<Pair<Float, Float>>) {
        activeCustomNodes = nodes
        val encoded = formatCurvePoints(nodes)
        viewModel.setParamValue(targetId, "falloff", FALLOFF_CUSTOM)
        viewModel.setParamValue(targetId, "curvePoints", encoded)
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
        activeCurvePointIdx = -1
    }
}
