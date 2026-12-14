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
    private val viewModel: StudioViewModel,
    private val scissorStack: ScissorStack
) {

    companion object {
        private const val FALLOFF_SMOOTH = "smooth"
        private const val FALLOFF_LINEAR = "linear"
        private const val FALLOFF_CUTOFF = "cutoff"
        private const val FALLOFF_FLAT = "flat"
        private const val FALLOFF_CUSTOM = "custom"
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

    private enum class GizmoDragMode { NONE, MOVE, SCALE, ROTATE, ROTATE_3D, AUDIO_VOLUME, AUDIO_RANGE, AUDIO_CURVE_POINT }

    private data class InteractiveRegion(val x: Int, val y: Int, val w: Int, val h: Int, val action: () -> Unit)

    private val motion = PanelMotionController()
    private val wipeScratch = FloatArray(2)
    private var dragMode: GizmoDragMode = GizmoDragMode.NONE

    private var canvasX = 0
    private var canvasY = 0
    private var canvasW = 200
    private var canvasH = 140
    private var rot3DYaw = 0.55f
    private var rot3DPitch = 0.42f
    private var zoom3D = 1.0f
    private var pause3DAnim = false
    private var pausedPhaseMs = 0L

    private val curveScratch = FloatArray(48)
    private var audioPlotX = 0
    private var audioPlotY = 0
    private var audioPlotW = 100
    private var audioPlotH = 60
    private var audioVolHandleX = 0
    private var audioVolHandleY = 0
    private var audioRangeHandleX = 0
    private var audioRangeTrackY = 0
    private var activeCurvePointIdx = -1
    private var activeCustomNodes: List<Pair<Float, Float>> = emptyList()

    private var scaleHandleX = 0
    private var scaleHandleY = 0
    private var rotateHandleX = 0
    private var rotateHandleY = 0
    private var boxX = 0
    private var boxY = 0
    private var boxW = 0
    private var boxH = 0

    private val interactiveRegions = ArrayList<InteractiveRegion>(16)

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

    private fun renderMini3DViewport(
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

    private fun renderItemFx3D(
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

    private fun renderPointInstances3D(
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

    private fun renderFx3DWorldShape(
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

    private fun drawWireBox3D(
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

    private fun renderWorldOps3D(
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

    private fun renderBlockPlane3D(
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

    private fun renderAudioCurvePlot(
        g: GuiGraphics,
        font: Font,
        target: StudioTargetDescriptor,
        values: Map<String, Any>,
        mouseX: Int,
        mouseY: Int
    ) {
        val falloff = ((values["falloff"] as? String) ?: FALLOFF_SMOOTH).lowercase(Locale.ROOT)
        val range = ((values["range"] as? Number)?.toFloat() ?: 32.0f).coerceIn(4.0f, 128.0f)
        val volume = ((values["volume"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0.1f, 2.0f)
        val customNodes = if (falloff == FALLOFF_CUSTOM) {
            parseCurvePoints(values["curvePoints"] as? String)
        } else {
            samplePresetToCurvePoints(falloff)
        }
        activeCustomNodes = customNodes

        // 顶部标题与 5 枚直接可点的衰减模式按钮（含 custom）
        g.drawString(
            font,
            "${tr("epiphy_surface2d.studio.preview.curveLabel")} [$falloff · ${range.roundToInt()}b · ${String.format(Locale.ROOT, "%.1fx", volume)}]",
            canvasX + 8,
            canvasY + 6,
            PanelTheme.TEXT_ON_DARK,
            false
        )
        val modes = listOf(FALLOFF_SMOOTH, FALLOFF_LINEAR, FALLOFF_CUTOFF, FALLOFF_FLAT, FALLOFF_CUSTOM)
        var chipX = canvasX + 8
        val chipY = canvasY + 18
        val chipW = max(28, (canvasW - 16 - 12) / 5)
        for (m in modes) {
            val sel = falloff == m
            val hov = mouseX in chipX until (chipX + chipW) && mouseY in chipY until (chipY + 14)
            PanelIndustrialWidgets.drawChamferButton(
                g, font, motion, wipeScratch, "aud.mode.$m", m, chipX, chipY, chipW, 14,
                hovered = hov, primary = sel, accentHighlight = sel
            )
            interactiveRegions.add(InteractiveRegion(chipX, chipY, chipW, 14) {
                viewModel.setParamValue(target.targetId, "falloff", m)
                if (m == FALLOFF_CUSTOM && (values["curvePoints"] as? String).isNullOrBlank()) {
                    viewModel.setParamValue(target.targetId, "curvePoints", DEFAULT_CUSTOM_CURVE)
                }
            })
            chipX += chipW + 3
        }

        audioPlotX = canvasX + 32
        audioPlotY = canvasY + 37
        audioPlotW = max(56, canvasW - 42)
        audioPlotH = max(44, canvasH - 80)

        // 绘制 2.0x / 1.0x / 0.0x Y 轴刻度与比例参考网格（X 轴全程恒为 0m .. range m，绝不画误导性截断竖线）
        fun yForValue(v: Float): Int =
            (audioPlotY + audioPlotH - 1f - (v.coerceIn(0f, 2f) / 2.0f) * (audioPlotH - 3f)).roundToInt()

        val yTop = yForValue(2.0f)
        val yMid = yForValue(1.0f)
        val yBot = yForValue(0.0f)
        g.fill(audioPlotX, yMid, audioPlotX + audioPlotW, yMid + 1, PanelTheme.SPARKLINE_GRID)
        g.fill(audioPlotX, yForValue(0.5f), audioPlotX + audioPlotW, yForValue(0.5f) + 1, PanelTheme.LINE_HAIRLINE)
        g.fill(audioPlotX, yForValue(1.5f), audioPlotX + audioPlotW, yForValue(1.5f) + 1, PanelTheme.LINE_HAIRLINE)
        for (q in 1..3) {
            val gx = audioPlotX + (audioPlotW * q / 4)
            g.fill(gx, audioPlotY + 1, gx + 1, audioPlotY + audioPlotH - 1, PanelTheme.LINE_HAIRLINE)
        }
        g.drawString(font, "2.0x", canvasX + 4, yTop - 3, PanelTheme.TEXT_ON_DARK_DIM, false)
        g.drawString(font, "1.0x", canvasX + 4, yMid - 4, PanelTheme.TEXT_ON_DARK_DIM, false)
        g.drawString(font, "0.0x", canvasX + 4, yBot - 6, PanelTheme.TEXT_ON_DARK_DIM, false)

        // 主包络线始终反映 0m..range 的实际倍率曲线（允许自定义后段高增益）
        val n = curveScratch.size
        for (i in 0 until n) {
            val distRatio = i.toDouble() / (n - 1).toDouble()
            val gainFactor = evaluateAudioGain(falloff, customNodes, distRatio)
            curveScratch[i] = gainFactor.toFloat().coerceIn(0f, 2.0f)
        }
        PanelTheme.drawSparklinePlot(g, audioPlotX, audioPlotY, audioPlotW, audioPlotH, curveScratch, n, 2.0f, PanelTheme.ACCENT_ORANGE)

        // 若基础 volume 偏离 1.0x，额外用天蓝色平滑折线展示 volume * curve 有效听感包络
        if (abs(volume - 1.0f) > 0.05f) {
            var prevEffX = audioPlotX.toFloat()
            var prevEffY = yForValue((curveScratch[0] * volume).coerceIn(0f, 2f)).toFloat()
            for (i in 1 until n) {
                val nx = audioPlotX + (i.toFloat() / (n - 1).toFloat()) * (audioPlotW - 1)
                val ny = yForValue((curveScratch[i] * volume).coerceIn(0f, 2f)).toFloat()
                SmoothVectorRenderer.drawSmoothConnector(g, prevEffX, prevEffY, nx, ny, PanelTheme.ACCENT_SKY_BRIGHT, 1.25f, false, false)
                prevEffX = nx; prevEffY = ny
            }
        }

        // 绘制可拖拽的曲线控制点（custom 模式高亮实心节点，其它模式也直接显示节点以支持拖即转自定义）
        for (idx in customNodes.indices) {
            val (d, gain) = customNodes[idx]
            val nx = audioPlotX + (d.coerceIn(0f, 1f) * (audioPlotW - 1)).roundToInt()
            val ny = yForValue(gain)
            val near = hypot((mouseX - nx).toDouble(), (mouseY - ny).toDouble()) <= 7.0
            val active = idx == activeCurvePointIdx || near
            val nodeCol = when {
                active -> PanelTheme.TEXT_ON_DARK
                falloff == FALLOFF_CUSTOM -> PanelTheme.ACCENT_SKY_BRIGHT
                else -> PanelTheme.ACCENT_ORANGE
            }
            SmoothVectorRenderer.drawSmoothDisc(g, nx.toFloat(), ny.toFloat(), if (active) 4.4f else 3.3f, PanelTheme.INK_CONSOLE)
            SmoothVectorRenderer.drawSmoothDisc(g, nx.toFloat(), ny.toFloat(), if (active) 3.2f else 2.3f, nodeCol)
        }

        // 左侧竖轴基础音量手柄（独立于曲线节点，向左突出标示 BASE VOL）
        audioVolHandleX = audioPlotX - 3
        audioVolHandleY = yForValue(volume).coerceIn(audioPlotY + 2, audioPlotY + audioPlotH - 2)
        g.fill(audioPlotX - 5, audioVolHandleY, audioPlotX + 2, audioVolHandleY + 1, PanelTheme.ACCENT_ORANGE)
        SmoothVectorRenderer.drawSmoothDisc(g, audioVolHandleX.toFloat(), audioVolHandleY.toFloat(), 3.3f, PanelTheme.ACCENT_ORANGE)

        // X 轴距离刻度标签（左 0m / 中 50% / 右 range m — 完整反映衰减边界，绝不截断曲线）
        val axisLabelY = audioPlotY + audioPlotH + 3
        g.drawString(font, "0m", audioPlotX, axisLabelY, PanelTheme.TEXT_ON_DARK_DIM, false)
        val midLbl = "${(range * 0.5f).roundToInt()}m"
        g.drawString(font, midLbl, audioPlotX + (audioPlotW - font.width(midLbl)) / 2, axisLabelY, PanelTheme.TEXT_ON_DARK_DIM, false)
        val maxLbl = "${range.roundToInt()}m"
        g.drawString(font, maxLbl, audioPlotX + audioPlotW - font.width(maxLbl), axisLabelY, PanelTheme.ACCENT_SKY_BRIGHT, false)

        // 独立位于 X 轴下方的最大半径横向缩放轨（只缩整体半径标尺，不穿过上方曲线区域）
        audioRangeTrackY = audioPlotY + audioPlotH + 17
        val maxPrefix = tr("epiphy_surface2d.studio.preview.maxRangeAxis")
        g.drawString(font, maxPrefix, canvasX + 4, audioRangeTrackY - 3, PanelTheme.TEXT_ON_DARK_DIM, false)
        val rangeNorm = ((range - 4.0f) / 124.0f).coerceIn(0f, 1f)
        audioRangeHandleX = (audioPlotX + rangeNorm * audioPlotW).roundToInt().coerceIn(audioPlotX + 3, audioPlotX + audioPlotW - 3)
        g.fill(audioPlotX, audioRangeTrackY, audioPlotX + audioPlotW, audioRangeTrackY + 2, PanelTheme.SPARKLINE_GRID)
        g.fill(audioPlotX, audioRangeTrackY, audioRangeHandleX, audioRangeTrackY + 2, PanelTheme.ACCENT_SKY_BRIGHT)
        SmoothVectorRenderer.drawSmoothDisc(g, audioRangeHandleX.toFloat(), (audioRangeTrackY + 1).toFloat(), 4.0f, PanelTheme.ACCENT_SKY_BRIGHT)

        // 鼠标悬停测距读数探针
        if (mouseX in audioPlotX..(audioPlotX + audioPlotW) && mouseY in audioPlotY..(audioPlotY + audioPlotH)) {
            val relX = ((mouseX - audioPlotX).toFloat() / max(1, audioPlotW).toFloat()).coerceIn(0f, 1f)
            val probeDist = relX * range
            val curveFactor = evaluateAudioGain(falloff, customNodes, relX.toDouble()).toFloat()
            val effGain = (volume * curveFactor).coerceIn(0f, 2f)
            val pyCurve = yForValue(curveFactor).coerceIn(audioPlotY, audioPlotY + audioPlotH)
            g.fill(mouseX, audioPlotY, mouseX + 1, audioPlotY + audioPlotH, PanelTheme.STUDIO_ANCHOR_GUIDE_LINE)
            SmoothVectorRenderer.drawSmoothDisc(g, mouseX.toFloat(), pyCurve.toFloat(), 2.6f, PanelTheme.TEXT_ON_DARK)
            val probeTxt = String.format(Locale.ROOT, "%.1fm -> %.0f%% (x%.2f)", probeDist, curveFactor * 100f, effGain)
            val pw = font.width(probeTxt) + 8
            val px = (mouseX + 6).let { if (it + pw > canvasX + canvasW - 4) max(audioPlotX, mouseX - pw - 6) else it }
            g.fill(px, audioPlotY + 2, px + pw, audioPlotY + 13, PanelTheme.INK_CONSOLE)
            g.drawString(font, probeTxt, px + 4, audioPlotY + 4, PanelTheme.TEXT_ON_DARK, false)
        }

        g.drawString(
            font,
            PanelIndustrialWidgets.ellipsize(font, tr("epiphy_surface2d.studio.preview.curveInteractHint"), canvasW - 12),
            canvasX + 6,
            canvasY + canvasH - 11,
            PanelTheme.TEXT_ON_DARK_DIM,
            false
        )
    }

    private fun evaluateAudioGain(falloff: String, customNodes: List<Pair<Float, Float>>, distRatio: Double): Double = when (falloff) {
        FALLOFF_CUSTOM -> evaluateCurvePoints(customNodes, distRatio)
        FALLOFF_FLAT -> 1.0
        FALLOFF_CUTOFF -> if (distRatio >= 1.0) 0.0 else 1.0
        FALLOFF_SMOOTH -> {
            val t = (1.0 - distRatio).coerceIn(0.0, 1.0)
            t * t * (3.0 - 2.0 * t)
        }
        else -> (1.0 - distRatio).coerceIn(0.0, 1.0)
    }

    private fun renderEomPipelineDiagram(
        g: GuiGraphics,
        font: Font,
        target: StudioTargetDescriptor,
        values: Map<String, Any>,
        mouseX: Int,
        mouseY: Int
    ) {
        g.drawString(font, tr("epiphy_surface2d.studio.preview.eomPipelineTitle"), canvasX + 8, canvasY + 6, PanelTheme.ACCENT_ORANGE, false)
        val boxPadX = canvasX + 10
        val stageW = max(90, canvasW - 20)
        var sy = canvasY + 20

        // Node 1: Target Point
        val pt = (values["targetPoint"] as? String).orEmpty().ifBlank { "minecraft.level_chunk.set_block_state" }
        drawPipelineStageCard(g, font, boxPadX, sy, stageW, 24, tr("epiphy_surface2d.studio.preview.eomStagePoint"), pt, PanelTheme.TECH_NAVY)
        sy += 24
        drawPipelineArrow(g, boxPadX + stageW / 2, sy, sy + 7)
        sy += 7

        // Node 2: Scope interactive pills
        val scope = ((values["scope"] as? String) ?: "SCOPED").uppercase(Locale.ROOT)
        drawPipelineStageChips(
            g, font, target.targetId, "scope", boxPadX, sy, stageW,
            tr("epiphy_surface2d.studio.preview.eomStageScope"),
            listOf("ISOLATED", "COMPOSABLE", "SCOPED", "GLOBAL"),
            scope, mouseX, mouseY
        )
        sy += 29
        drawPipelineArrow(g, boxPadX + stageW / 2, sy, sy + 7)
        sy += 7

        // Node 3: Intrusiveness interactive pills
        val intru = ((values["intrusiveness"] as? String) ?: "APPEND").uppercase(Locale.ROOT)
        drawPipelineStageChips(
            g, font, target.targetId, "intrusiveness", boxPadX, sy, stageW,
            tr("epiphy_surface2d.studio.preview.eomStageIntru"),
            listOf("OBSERVE", "APPEND", "WRAP", "REPLACE", "REWIRE"),
            intru, mouseX, mouseY
        )
        sy += 29
        drawPipelineArrow(g, boxPadX + stageW / 2, sy, sy + 7)
        sy += 7

        // Node 4: Arbitration Priority Weight bar
        val prio = ((values["arbitrationPriority"] as? Number)?.toInt() ?: 100).coerceIn(0, 1000)
        PanelTheme.drawChamferedBox(g, boxPadX, sy, stageW, 24, chamferBottomRight = 4, fillColor = PanelTheme.PAPER_CARD, outlineColor = PanelTheme.LINE_CARD_BORDER)
        g.drawString(font, "${tr("epiphy_surface2d.studio.preview.eomStagePrio")}: $prio / 1000", boxPadX + 6, sy + 4, PanelTheme.TEXT_INK, false)
        val barW = stageW - 12
        g.fill(boxPadX + 6, sy + 15, boxPadX + 6 + barW, sy + 19, PanelTheme.PAPER_SUBPANEL)
        g.fill(boxPadX + 6, sy + 15, boxPadX + 6 + (barW * (prio / 1000f)).roundToInt(), sy + 19, PanelTheme.ACCENT_ORANGE)
        sy += 24
        if (sy + 26 <= canvasY + canvasH - 4) {
            drawPipelineArrow(g, boxPadX + stageW / 2, sy, sy + 6)
            sy += 6
            val redir = (values["presetRedirects"] as? String).orEmpty().ifBlank { "(none)" }
            drawPipelineStageCard(g, font, boxPadX, sy, stageW, 22, tr("epiphy_surface2d.studio.preview.eomStageRedirects"), redir, PanelTheme.INK_CONSOLE)
        }
    }

    private fun drawPipelineStageCard(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        title: String,
        value: String,
        accent: Int
    ) {
        PanelTheme.drawChamferedBox(g, x, y, w, h, chamferBottomRight = 4, fillColor = PanelTheme.PAPER_CARD, outlineColor = PanelTheme.LINE_CARD_BORDER)
        g.fill(x, y, x + 3, y + h, accent)
        g.drawString(font, PanelIndustrialWidgets.ellipsize(font, title, w - 12), x + 7, y + 3, PanelTheme.TEXT_CAPTION, false)
        g.drawString(font, PanelIndustrialWidgets.ellipsize(font, value, w - 12), x + 7, y + 12, PanelTheme.TEXT_INK, false)
    }

    private fun drawPipelineStageChips(
        g: GuiGraphics,
        font: Font,
        targetId: String,
        paramId: String,
        x: Int,
        y: Int,
        w: Int,
        title: String,
        options: List<String>,
        selected: String,
        mouseX: Int,
        mouseY: Int
    ) {
        PanelTheme.drawChamferedBox(g, x, y, w, 29, chamferBottomRight = 4, fillColor = PanelTheme.PAPER_CARD, outlineColor = PanelTheme.LINE_CARD_BORDER)
        g.drawString(font, PanelIndustrialWidgets.ellipsize(font, title, w - 10), x + 6, y + 3, PanelTheme.TEXT_CAPTION, false)
        var cx = x + 6
        val cy = y + 13
        val cw = max(24, (w - 12 - (options.size - 1) * 2) / options.size)
        for (opt in options) {
            val sel = opt == selected
            val hov = mouseX in cx until (cx + cw) && mouseY in cy until (cy + 13)
            val shortLbl = PanelIndustrialWidgets.ellipsize(font, opt.take(4), cw - 4)
            PanelIndustrialWidgets.drawChamferButton(
                g, font, motion, wipeScratch, "eom.$paramId.$opt", shortLbl, cx, cy, cw, 13,
                hovered = hov, primary = sel, accentHighlight = sel
            )
            interactiveRegions.add(InteractiveRegion(cx, cy, cw, 13) {
                viewModel.setParamValue(targetId, paramId, opt)
            })
            cx += cw + 2
        }
    }

    private fun drawPipelineArrow(g: GuiGraphics, cx: Int, y0: Int, y1: Int) {
        SmoothVectorRenderer.drawSmoothConnector(g, cx.toFloat(), y0.toFloat(), cx.toFloat(), y1.toFloat(), PanelTheme.ACCENT_SKY_BRIGHT, 1.3f, true, false)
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
            g.drawString(font, PanelIndustrialWidgets.ellipsize(font, "$k = $v", canvasW - 20), canvasX + 10, py, PanelTheme.TEXT_ON_DARK_DIM, false)
            py += 13
        }
    }

    private fun drawControlBtn(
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
