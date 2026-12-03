// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.track.SceneVarValue
import dev.epiphy.api.track.TrackInterpolator
import dev.epiphy.client.util.withPose
import dev.epiphy.surface2d.client.scene.Surface2DPrimitiveRenderer
import dev.epiphy.surface2d.common.AffineVarBinding
import dev.epiphy.surface2d.common.ClipDir
import dev.epiphy.surface2d.common.ClipMode
import dev.epiphy.surface2d.common.ClipSpec
import dev.epiphy.surface2d.common.FillSpec
import dev.epiphy.surface2d.common.GradientDir
import dev.epiphy.surface2d.common.NodeAnchor
import dev.epiphy.surface2d.common.NodeBindSpec
import dev.epiphy.surface2d.common.ParallaxLayer
import dev.epiphy.surface2d.common.ScalarOrVar
import dev.epiphy.surface2d.common.SurfaceNode
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import kotlin.math.abs

/**
 * 控制面板原生 2D 动效与声明式图元编排器。
 *
 * 工作机制与已知边界：
 * 1. 直接复用 `:epiphy-api` 的 [TrackInterpolator]（`LERP` 与 `IMPULSE` 轨迹通道）驱动侧边栏游标滑动、切页渐显、阻尼滚动及按钮脉冲反馈；
 * 2. 直接调用 `epiphy-surface2d` 的 [Surface2DPrimitiveRenderer] 渲染顶部工业视差遥测饰带（条纹、波纹、步进刻度与自转菱形光标）以及调试工作台内嵌的 2D 动效沙盒视口；
 * 3. 已知边界：所有动画按渲染帧单调时钟（单步上限 `100 ms`）推进，不开启后台独立动画线程；静态声明式图元树按运行模式缓存复用，避免每帧重复构造节点列表。
 */
class PanelMotionController {

    val tracks: TrackInterpolator = TrackInterpolator()

    private var lastFrameNanos: Long = 0L
    private var accumulatedSeconds: Double = 0.0
    private var tabImpulseSeq: Double = 0.0
    private var sandboxImpulseSeq: Double = 0.0
    private var cachedHeaderMode: BusOperatingMode? = null
    private var cachedHeaderNodes: List<SurfaceNode> = emptyList()

    private val motionVars = HashMap<String, SceneVarValue>(8)

    init {
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("navCursorY", 150.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("pageReveal", 190.0, TrackInterpolator.Easing.OUT_CUBIC, 1.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("scrollY", 130.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("guideProgress", 210.0, TrackInterpolator.Easing.OUT_CUBIC, 0.25))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("toastReveal", 170.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.impulse("tabPulse", 360.0, 0.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.impulse("sandboxPulse", 480.0, 0.0))
    }

    val ageSeconds: Double
        get() = accumulatedSeconds

    fun stepFrame(
        nowNanos: Long,
        targetNavCursorY: Double,
        targetScrollY: Double,
        targetGuideProgress: Double,
        toastVisible: Boolean
    ) {
        val dtSec = if (lastFrameNanos == 0L) {
            0.016
        } else {
            ((nowNanos - lastFrameNanos).coerceAtLeast(0L).toDouble() / 1_000_000_000.0).coerceAtMost(0.10)
        }
        lastFrameNanos = nowNanos
        accumulatedSeconds += dtSec

        tracks.updateTarget("navCursorY", targetNavCursorY)
        tracks.updateTarget("pageReveal", 1.0)
        tracks.updateTarget("scrollY", targetScrollY)
        tracks.updateTarget("guideProgress", targetGuideProgress.coerceIn(0.0, 1.0))
        tracks.updateTarget("toastReveal", if (toastVisible) 1.0 else 0.0)
        tracks.step(accumulatedSeconds * 1000.0)
    }

    fun triggerTabSwitch(snapScrollZero: Boolean = true) {
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("pageReveal", 190.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        tracks.updateTarget("pageReveal", 1.0)
        tabImpulseSeq += 1.0
        tracks.updateTarget("tabPulse", tabImpulseSeq)
        if (snapScrollZero) {
            tracks.defineChannel(TrackInterpolator.ChannelState.lerp("scrollY", 130.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        }
    }

    fun triggerSandboxImpulse(strength: Double = 1.0) {
        sandboxImpulseSeq += strength.coerceIn(0.25, 2.0)
        tracks.updateTarget("sandboxPulse", sandboxImpulseSeq)
    }

    fun snapScrollTo(targetY: Double) {
        tracks.defineChannel(
            TrackInterpolator.ChannelState.lerp("scrollY", 130.0, TrackInterpolator.Easing.OUT_CUBIC, targetY.coerceAtLeast(0.0))
        )
    }

    fun currentNavCursorY(fallback: Float): Float =
        tracks.getValue("navCursorY", fallback.toDouble()).toFloat()

    fun currentPageReveal(): Float =
        tracks.getValue("pageReveal", 1.0).toFloat().coerceIn(0f, 1f)

    fun currentScrollY(): Double =
        tracks.getValue("scrollY", 0.0).coerceAtLeast(0.0)

    fun currentGuideProgress(): Float =
        tracks.getValue("guideProgress", 0.25).toFloat().coerceIn(0f, 1f)

    fun currentToastReveal(): Float =
        tracks.getValue("toastReveal", 0.0).toFloat().coerceIn(0f, 1f)

    /**
     * 在顶部标题栏右侧渲染由 `Surface2DPrimitiveRenderer` 驱动的工业几何动态视差饰带与旋转菱形信标。
     */
    fun renderHeaderMotionStrip(
        graphics: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        mode: BusOperatingMode
    ) {
        if (width < 48 || height < 12) return
        if (cachedHeaderMode != mode || cachedHeaderNodes.isEmpty()) {
            cachedHeaderMode = mode
            cachedHeaderNodes = buildHeaderNodes(width.toFloat(), height.toFloat(), mode)
        } else {
            val firstRect = cachedHeaderNodes.firstOrNull() as? SurfaceNode.Rect
            if (firstRect == null || abs(firstRect.w - width.toFloat()) > 1f) {
                cachedHeaderNodes = buildHeaderNodes(width.toFloat(), height.toFloat(), mode)
            }
        }

        motionVars["modeCode"] = SceneVarValue.Text(mode.name)
        val ctx = Surface2DPrimitiveRenderer.EvalContext(
            vars = motionVars,
            tracks = tracks,
            ageSeconds = accumulatedSeconds,
            parentAlpha = 1.0f,
            inWorldPlane = false,
            hoverActive = false
        )
        graphics.pose().withPose {
            translate(x.toDouble(), y.toDouble(), 0.0)
            Surface2DPrimitiveRenderer.renderNodeList(graphics, font, cachedHeaderNodes, ctx)
        }
    }

    private fun buildHeaderNodes(w: Float, h: Float, mode: BusOperatingMode): List<SurfaceNode> {
        val accent = PanelTheme.modeAccent(mode)
        val secondary = if (mode == BusOperatingMode.GOVERNED_CORE_BUS) PanelTheme.ACCENT_CORAL else PanelTheme.ACCENT_CYAN
        val parallaxFill = FillSpec.Parallax(
            bgArgb = PanelTheme.BG_BADGE_DARK,
            bloomWidth = 28f,
            bloomArgb = PanelTheme.withAlpha(accent, 0.28f),
            layers = listOf(
                ParallaxLayer.Stripes(
                    color = PanelTheme.withAlpha(accent, 0.16f),
                    alpha = 1f,
                    stripeWidth = 3f,
                    stepPx = 14f,
                    speedX = 11f
                ),
                ParallaxLayer.Ripples(
                    color = PanelTheme.withAlpha(accent, 0.35f),
                    altColor = PanelTheme.withAlpha(secondary, 0.25f),
                    alpha = 1f,
                    rows = 2,
                    segments = 5,
                    speedX = 18f,
                    baseLen = 14f,
                    ampLen = 6f,
                    thickness = 1f,
                    rowGap = (h - 6f).coerceAtLeast(4f),
                    offsetY = 3f,
                    seed = 19
                ),
                ParallaxLayer.Steps(
                    color = PanelTheme.withAlpha(accent, 0.42f),
                    altColor = PanelTheme.withAlpha(PanelTheme.TEXT_SECONDARY, 0.24f),
                    alpha = 1f,
                    count = 14,
                    stepHz = 3.5f,
                    thickness = 1.5f,
                    risers = true,
                    seed = 7
                )
            )
        )

        val stripRect = SurfaceNode.Rect(
            x = 0f,
            y = 0f,
            w = w,
            h = h,
            anchor = NodeAnchor.TOP_LEFT,
            fill = parallaxFill
        )
        val outlineRect = SurfaceNode.Rect(
            x = 0f,
            y = 0f,
            w = w,
            h = h,
            anchor = NodeAnchor.TOP_LEFT,
            fill = FillSpec.Outline(PanelTheme.withAlpha(accent, 0.48f), 1f)
        )
        val rotatingBeacon = SurfaceNode.Rect(
            x = w - 12f,
            y = h * 0.5f,
            w = 6f,
            h = 6f,
            anchor = NodeAnchor.CENTER,
            angleDeg = 45f,
            fill = FillSpec.Outline(accent, 1.2f),
            bind = NodeBindSpec(
                rotSpeedDegPerSec = 36f,
                w = AffineVarBinding("tabPulse", mult = 4f, offset = 0f, min = 0f, max = 1.5f),
                h = AffineVarBinding("tabPulse", mult = 4f, offset = 0f, min = 0f, max = 1.5f)
            )
        )
        return listOf(stripRect, outlineRect, rotatingBeacon)
    }

    /**
     * 在调试工作台右侧视口实时绘制选中的 2D 动效沙盒预设（完整驱动 `Surface2DPrimitiveRenderer` 的渐变、视差、裁剪、旋转与脉冲震动）。
     */
    fun renderSandboxPreview(
        graphics: GuiGraphics,
        font: Font,
        centerX: Float,
        centerY: Float,
        presetIndex: Int,
        scale: Float,
        angleDeg: Float,
        shakeMode: String,
        titleText: String,
        subText: String
    ) {
        motionVars["previewRatio"] = SceneVarValue.Num(0.65 + 0.30 * kotlin.math.sin(accumulatedSeconds * 1.6))
        val usePulseVib = shakeMode == "pulse" || shakeMode == "constant"
        val groupBind = NodeBindSpec(
            impulseVar = "sandboxPulse",
            shakeX = if (shakeMode == "none") 0f else 4.5f,
            shakeY = if (shakeMode == "none") 0f else 2.5f,
            vibHz = if (usePulseVib) 2.2f else 0f,
            vibX = if (usePulseVib) 1.2f else 0f,
            vibY = if (usePulseVib) 0.8f else 0f,
            seed = 42
        )

        val children = when (presetIndex % 3) {
            0 -> listOf(
                SurfaceNode.Rect(
                    x = 0f,
                    y = 0f,
                    w = 176f,
                    h = 44f,
                    anchor = NodeAnchor.CENTER,
                    fill = FillSpec.Parallax(
                        bgArgb = PanelTheme.BG_CARD,
                        bloomWidth = 24f,
                        bloomArgb = PanelTheme.withAlpha(PanelTheme.ACCENT_CYAN, 0.35f),
                        layers = listOf(
                            ParallaxLayer.Stripes(
                                color = PanelTheme.withAlpha(PanelTheme.ACCENT_CYAN, 0.18f),
                                stripeWidth = 4f,
                                stepPx = 16f,
                                speedX = 16f
                            ),
                            ParallaxLayer.Particles(
                                color = PanelTheme.withAlpha(PanelTheme.ACCENT_CYAN_BRIGHT, 0.45f),
                                altColor = PanelTheme.withAlpha(PanelTheme.ACCENT_CORAL, 0.38f),
                                count = 8,
                                speedX = 24f,
                                minW = 4f,
                                maxW = 12f,
                                thickness = 1.5f
                            )
                        )
                    )
                ),
                SurfaceNode.Rect(
                    x = 0f,
                    y = 0f,
                    w = 176f,
                    h = 44f,
                    anchor = NodeAnchor.CENTER,
                    fill = FillSpec.Outline(PanelTheme.ACCENT_CYAN, 1f)
                ),
                SurfaceNode.Rect(
                    x = -88f,
                    y = 19f,
                    w = 176f,
                    h = 3f,
                    anchor = NodeAnchor.TOP_LEFT,
                    fill = FillSpec.Gradient(
                        dir = GradientDir.HORIZONTAL,
                        fromArgb = PanelTheme.ACCENT_CYAN,
                        toArgb = PanelTheme.ACCENT_CORAL
                    ),
                    clip = ClipSpec(mode = ClipMode.LOCAL, dir = ClipDir.LEFT, ratio = ScalarOrVar.Var("previewRatio"))
                ),
                SurfaceNode.Text(
                    x = 0f,
                    y = -6f,
                    anchor = NodeAnchor.CENTER,
                    textTemplate = titleText,
                    colorArgb = PanelTheme.TEXT_PRIMARY,
                    shadow = true
                ),
                SurfaceNode.Text(
                    x = 0f,
                    y = 8f,
                    scale = 0.85f,
                    anchor = NodeAnchor.CENTER,
                    textTemplate = subText,
                    colorArgb = PanelTheme.ACCENT_CYAN_BRIGHT,
                    shadow = false
                )
            )

            1 -> listOf(
                SurfaceNode.Rect(
                    x = 0f,
                    y = 0f,
                    w = 168f,
                    h = 42f,
                    anchor = NodeAnchor.CENTER,
                    fill = FillSpec.Gradient(
                        dir = GradientDir.HORIZONTAL,
                        fromArgb = PanelTheme.withAlpha(PanelTheme.ACCENT_CORAL, 0.34f),
                        toArgb = PanelTheme.BG_CARD_ALT
                    )
                ),
                SurfaceNode.Rect(
                    x = -84f,
                    y = -21f,
                    w = 4f,
                    h = 42f,
                    anchor = NodeAnchor.TOP_LEFT,
                    fill = FillSpec.Solid(PanelTheme.ACCENT_CORAL)
                ),
                SurfaceNode.Rect(
                    x = 70f,
                    y = 0f,
                    w = 10f,
                    h = 10f,
                    anchor = NodeAnchor.CENTER,
                    angleDeg = 45f,
                    fill = FillSpec.Outline(PanelTheme.ACCENT_CORAL, 1.4f),
                    bind = NodeBindSpec(rotSpeedDegPerSec = -48f)
                ),
                SurfaceNode.Text(
                    x = -72f,
                    y = -5f,
                    anchor = NodeAnchor.LEFT,
                    textTemplate = titleText,
                    colorArgb = PanelTheme.TEXT_PRIMARY,
                    shadow = true
                ),
                SurfaceNode.Text(
                    x = -72f,
                    y = 8f,
                    scale = 0.85f,
                    anchor = NodeAnchor.LEFT,
                    textTemplate = subText,
                    colorArgb = PanelTheme.ACCENT_CORAL,
                    shadow = false
                )
            )

            else -> listOf(
                SurfaceNode.Rect(
                    x = 0f,
                    y = 0f,
                    w = 172f,
                    h = 40f,
                    anchor = NodeAnchor.CENTER,
                    fill = FillSpec.Parallax(
                        bgArgb = PanelTheme.BG_BADGE_DARK,
                        bloomWidth = 18f,
                        bloomArgb = PanelTheme.withAlpha(PanelTheme.STATE_MINT, 0.30f),
                        layers = listOf(
                            ParallaxLayer.Steps(
                                color = PanelTheme.withAlpha(PanelTheme.STATE_MINT, 0.45f),
                                altColor = PanelTheme.withAlpha(PanelTheme.ACCENT_CYAN, 0.30f),
                                count = 18,
                                stepHz = 5f,
                                thickness = 1.5f,
                                risers = true
                            )
                        )
                    )
                ),
                SurfaceNode.Rect(
                    x = 0f,
                    y = 0f,
                    w = 172f,
                    h = 40f,
                    anchor = NodeAnchor.CENTER,
                    fill = FillSpec.Outline(PanelTheme.STATE_MINT, 1f)
                ),
                SurfaceNode.Text(
                    x = 0f,
                    y = -5f,
                    anchor = NodeAnchor.CENTER,
                    textTemplate = titleText,
                    colorArgb = PanelTheme.STATE_MINT,
                    shadow = true
                ),
                SurfaceNode.Text(
                    x = 0f,
                    y = 8f,
                    scale = 0.85f,
                    anchor = NodeAnchor.CENTER,
                    textTemplate = subText,
                    colorArgb = PanelTheme.TEXT_SECONDARY,
                    shadow = false
                )
            )
        }

        val rootGroup = SurfaceNode.Group(
            x = centerX,
            y = centerY,
            scale = scale.coerceIn(0.6f, 1.5f),
            angleDeg = angleDeg.coerceIn(-35f, 35f),
            children = children,
            bind = groupBind
        )
        val ctx = Surface2DPrimitiveRenderer.EvalContext(
            vars = motionVars,
            tracks = tracks,
            ageSeconds = accumulatedSeconds,
            parentAlpha = 1.0f,
            inWorldPlane = false,
            hoverActive = false
        )
        Surface2DPrimitiveRenderer.renderNodeList(graphics, font, listOf(rootGroup), ctx)
    }
}
