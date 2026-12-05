// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import dev.epiphy.api.track.SceneVarValue
import dev.epiphy.api.track.TrackInterpolator
import dev.epiphy.surface2d.client.scene.Surface2DPrimitiveRenderer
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
import kotlin.math.exp
import kotlin.math.sin

/**
 * 控制面板原生交互级 2D 动效控制器（聚焦于界面切入、横向切页、引导跳转聚焦、按钮悬停/按压与拨片滑动）。
 *
 * 工作机制与已知边界：
 * 1. 直接复用 `:epiphy-api` 的 [TrackInterpolator] 集中管理界面入场（`screenOpen`）、顶栏斜切页签游标位移与宽度形变（`tabX` / `tabW`）、
 *    方向性切页滑入淡出（`pageSlideX` / `pageReveal`）、跨页跳转目标聚焦高亮（`focusFlash`）以及逐控件悬停/按压/拨片/分段滑块通道；
 * 2. 调试视口的 2D 渲染预览台继续由 [Surface2DPrimitiveRenderer] 实时驱动 NASA 朋克遥测卡片预设；
 * 3. 已知边界：所有插值通道均在渲染帧内按单调时钟推进（单帧 `dt` 上限钳制 `100 ms`），逐控件动态通道数量受界面固定控件集合约束（通常少于 64 条）。
 */
class PanelMotionController {

    val tracks: TrackInterpolator = TrackInterpolator()

    private var lastFrameNanos: Long = 0L
    private var accumulatedSeconds: Double = 0.0
    private var focusImpulseSeq: Double = 0.0
    private var sandboxImpulseSeq: Double = 0.0
    private val definedDynamicChannels = HashSet<String>(64)
    private val channelLastSeenSec = HashMap<String, Double>(96)
    private val pressImpulseSeq = HashMap<String, Double>(32)
    private val hoverChannelKeys = HashMap<String, String>(64)
    private val snapChannelKeys = HashMap<String, String>(64)
    private val pressChannelKeys = HashMap<String, String>(32)
    private val toggleChannelKeys = HashMap<String, String>(32)
    private val segChannelKeys = HashMap<String, String>(16)
    private val wipeStates = HashMap<String, PassThroughWipeState>(48)
    private val motionVars = HashMap<String, SceneVarValue>(8)
    private var frameCounter: Int = 0

    private class PassThroughWipeState(
        var left: Float = 0f,
        var right: Float = 0f,
        var lastUpdatedFrame: Int = -1,
        var lastSeenSec: Double = 0.0
    )

    /** 最近一次跨页引导跳转聚焦的目标键（如 sectionId 或拓扑节点 ID），供目标区域绘制聚焦高亮边。 */
    var focusedTargetKey: String? = null
        private set

    /** 是否已进入关闭淡出过渡阶段（避免瞬间硬切销毁）。 */
    var isClosing: Boolean = false
        private set

    var lastFrameDtSeconds: Float = 0.016f
        private set

    init {
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("screenOpen", 340.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("tabCursorX", 270.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("tabCursorW", 270.0, TrackInterpolator.Easing.OUT_CUBIC, 72.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("pageReveal", 320.0, TrackInterpolator.Easing.OUT_CUBIC, 1.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("pageSlideX", 320.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("subViewReveal", 220.0, TrackInterpolator.Easing.OUT_CUBIC, 1.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("subViewSlideX", 220.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("scrollY", 170.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("toastReveal", 240.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("topoDrawerOpen", 240.0, TrackInterpolator.Easing.OUT_CUBIC, 1.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("inspectorHeightPx", 230.0, TrackInterpolator.Easing.OUT_CUBIC, 50.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("inspectorContentReveal", 165.0, TrackInterpolator.Easing.OUT_CUBIC, 1.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.impulse("focusFlash", 820.0, 0.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.impulse("sandboxPulse", 560.0, 0.0))
    }

    val ageSeconds: Double
        get() = accumulatedSeconds

    fun triggerScreenEntrance() {
        isClosing = false
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("screenOpen", 340.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        tracks.updateTarget("screenOpen", 1.0)
    }

    fun triggerScreenExit() {
        if (isClosing) return
        isClosing = true
        val cur = currentScreenOpen().toDouble()
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("screenOpen", 220.0, TrackInterpolator.Easing.OUT_CUBIC, cur))
        tracks.updateTarget("screenOpen", 0.0)
    }

    fun isExitFinished(): Boolean = isClosing && currentScreenOpen() <= 0.03f

    /**
     * 计算列表项或卡片在切页时的错峰落位垂直微偏移（像素，纯浮点零分配）。
     */
    fun cardStaggerOffsetY(index: Int): Float {
        val rev = kotlin.math.min(currentPageReveal(), currentSubViewReveal())
        if (rev >= 0.995f) return 0f
        val delay = (index.coerceIn(0, 6) * 0.075f)
        val localProgress = ((rev - delay) / (1f - delay)).coerceIn(0f, 1f)
        val inv = 1f - localProgress
        return inv * inv * (8f + index.coerceIn(0, 6) * 2.2f)
    }

    fun stepFrame(
        nowNanos: Long,
        targetTabX: Double,
        targetTabW: Double,
        targetScrollY: Double,
        toastVisible: Boolean,
        inspectorVisible: Boolean = false,
        topoDrawerExpanded: Boolean = true,
        targetInspectorHeight: Double = 50.0
    ) {
        val dtSec = if (lastFrameNanos == 0L) {
            0.016
        } else {
            ((nowNanos - lastFrameNanos).coerceAtLeast(0L).toDouble() / 1_000_000_000.0).coerceAtMost(0.10)
        }
        lastFrameNanos = nowNanos
        lastFrameDtSeconds = dtSec.toFloat()
        accumulatedSeconds += dtSec
        frameCounter++

        if (targetTabW > 4.0) {
            if ("tabCursorInit" !in definedDynamicChannels) {
                definedDynamicChannels.add("tabCursorInit")
                tracks.defineChannel(TrackInterpolator.ChannelState.lerp("tabCursorX", 270.0, TrackInterpolator.Easing.OUT_CUBIC, targetTabX))
                tracks.defineChannel(TrackInterpolator.ChannelState.lerp("tabCursorW", 270.0, TrackInterpolator.Easing.OUT_CUBIC, targetTabW))
            } else {
                tracks.updateTarget("tabCursorX", targetTabX)
                tracks.updateTarget("tabCursorW", targetTabW)
            }
        }
        tracks.updateTarget("screenOpen", if (isClosing) 0.0 else 1.0)
        tracks.updateTarget("pageReveal", 1.0)
        tracks.updateTarget("pageSlideX", 0.0)
        tracks.updateTarget("subViewReveal", 1.0)
        tracks.updateTarget("subViewSlideX", 0.0)
        tracks.updateTarget("scrollY", targetScrollY)
        tracks.updateTarget("toastReveal", if (toastVisible && !isClosing) 1.0 else 0.0)
        tracks.updateTarget("topoDrawerOpen", if (topoDrawerExpanded && !isClosing) 1.0 else 0.0)
        tracks.updateTarget("inspectorHeightPx", targetInspectorHeight.coerceAtLeast(46.0))
        tracks.updateTarget("inspectorContentReveal", 1.0)
        tracks.step(accumulatedSeconds * 1000.0)

        if (frameCounter % 120 == 0) {
            pruneIdleDynamicChannels()
        }
    }

    /**
     * 回收超过 2.5 秒未访问且已静止归零的逐节点/逐按钮动态通道，避免切换大量拓扑目标后通道持续累积。
     */
    private fun pruneIdleDynamicChannels() {
        val cutoff = accumulatedSeconds - 2.5
        val it = channelLastSeenSec.entries.iterator()
        while (it.hasNext()) {
            val (ch, seenSec) = it.next()
            if (seenSec < cutoff) {
                val cur = kotlin.math.abs(tracks.getValue(ch, 0.0))
                if (cur <= 0.005) {
                    tracks.removeChannel(ch)
                    definedDynamicChannels.remove(ch)
                    pressImpulseSeq.remove(ch)
                    it.remove()
                }
            }
        }
        hoverChannelKeys.entries.removeIf { it.value !in definedDynamicChannels }
        snapChannelKeys.entries.removeIf { it.value !in definedDynamicChannels }
        pressChannelKeys.entries.removeIf { it.value !in definedDynamicChannels }
        wipeStates.entries.removeIf { (_, st) -> st.lastSeenSec < cutoff && (st.right - st.left) <= 0.005f }
    }

    /**
     * 触发顶层四大主 Tab 的横向切页动效（仅切换主 Tab 时调用）。
     */
    fun triggerTabTransition(direction: Int, snapScrollZero: Boolean = true) {
        val startOffset = if (direction >= 0) 26.0 else -26.0
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("pageReveal", 320.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("pageSlideX", 320.0, TrackInterpolator.Easing.OUT_CUBIC, startOffset))
        tracks.updateTarget("pageReveal", 1.0)
        tracks.updateTarget("pageSlideX", 0.0)
        if (snapScrollZero) {
            tracks.defineChannel(TrackInterpolator.ChannelState.lerp("scrollY", 170.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        }
    }

    /**
     * 触发子窗口内部栏目/子视图的局部微滑切入（不影响外部导航栏、面包屑与左侧抽屉）。
     */
    fun triggerSubViewTransition(direction: Int = 1) {
        val startOffset = if (direction >= 0) 12.0 else -12.0
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("subViewReveal", 220.0, TrackInterpolator.Easing.OUT_CUBIC, 0.0))
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("subViewSlideX", 220.0, TrackInterpolator.Easing.OUT_CUBIC, startOffset))
        tracks.updateTarget("subViewReveal", 1.0)
        tracks.updateTarget("subViewSlideX", 0.0)
    }

    /**
     * 触发跨页引导跳转后的目标区域聚焦脉冲（让用户视线自然落向目标配置块或拓扑节点）。
     */
    fun triggerGuidedFocus(targetKey: String?) {
        focusedTargetKey = targetKey
        focusImpulseSeq += 1.0
        tracks.updateTarget("focusFlash", focusImpulseSeq)
    }

    fun focusHighlightAmount(targetKey: String): Float {
        if (focusedTargetKey == null || !focusedTargetKey.equals(targetKey, ignoreCase = true)) return 0f
        return tracks.getValue("focusFlash", 0.0).toFloat().coerceIn(0f, 1f)
    }

    /**
     * 触发底部检视器选中节点切换时的文字交叉柔和淡入（165ms）。
     */
    fun triggerInspectorContentTransition() {
        tracks.defineChannel(TrackInterpolator.ChannelState.lerp("inspectorContentReveal", 165.0, TrackInterpolator.Easing.OUT_CUBIC, 0.16))
        tracks.updateTarget("inspectorContentReveal", 1.0)
    }

    /**
     * 逐控件机械擦入悬停插值（`0f..1f`，`240ms OUT_CUBIC`，用于页签、拓扑节点与辅助控件）。
     */
    fun widgetHover(widgetId: String, hovered: Boolean): Float {
        val ch = hoverChannelKeys.computeIfAbsent(widgetId) { "hv:$it" }
        channelLastSeenSec[ch] = accumulatedSeconds
        val target = if (hovered) 1.0 else 0.0
        if (definedDynamicChannels.add(ch)) {
            tracks.defineChannel(TrackInterpolator.ChannelState.lerp(ch, 240.0, TrackInterpolator.Easing.OUT_CUBIC, target))
        } else {
            tracks.updateTarget(ch, target)
        }
        return tracks.getValue(ch, target).toFloat().coerceIn(0f, 1f)
    }

    /**
     * 200ms 干脆 Snap 悬停插值（专用于列表行/快捷入口的「色条自顶向下落下 + 整行内容右移」交互）。
     */
    fun widgetSnapHover(widgetId: String, hovered: Boolean): Float {
        val ch = snapChannelKeys.computeIfAbsent(widgetId) { "sn:$it" }
        channelLastSeenSec[ch] = accumulatedSeconds
        val target = if (hovered) 1.0 else 0.0
        if (definedDynamicChannels.add(ch)) {
            tracks.defineChannel(TrackInterpolator.ChannelState.lerp(ch, 195.0, TrackInterpolator.Easing.OUT_CUBIC, target))
        } else {
            tracks.updateTarget(ch, target)
        }
        return tracks.getValue(ch, target).toFloat().coerceIn(0f, 1f)
    }

    /**
     * 计算穿出式按键擦入/退场的双边区间 `[leftRatio, rightRatio]`（零分配写入 `outSpan[0..1]`）：
     * - 移入时从左向右（`0 -> 1`）推进；
     * - 移开时左边界继续向右追赶右边界，把色块顺向推出右侧。
     */
    fun computePassThroughWipe(widgetId: String, hovered: Boolean, outSpan: FloatArray) {
        val st = wipeStates.computeIfAbsent(widgetId) { PassThroughWipeState() }
        st.lastSeenSec = accumulatedSeconds
        if (st.lastUpdatedFrame != frameCounter) {
            st.lastUpdatedFrame = frameCounter
            val dt = lastFrameDtSeconds.coerceIn(0.001f, 0.08f)
            val kEnter = (1.0 - exp((-dt * 15.5).toDouble())).toFloat()
            val kExit = (1.0 - exp((-dt * 17.5).toDouble())).toFloat()
            if (hovered) {
                if (st.left > 0.01f) {
                    if (st.right - st.left < 0.06f) {
                        st.left = 0f
                        st.right = 0f
                    } else {
                        st.left += (0f - st.left) * kExit
                        if (st.left < 0.01f) st.left = 0f
                    }
                }
                st.right += (1f - st.right) * kEnter
                if (st.right > 0.996f) st.right = 1f
            } else {
                if (st.right - st.left <= 0.012f) {
                    st.left = 0f
                    st.right = 0f
                } else {
                    if (st.right > 0.55f && st.right < 1f) {
                        st.right = (st.right + (1f - st.right) * kEnter).coerceAtMost(1f)
                    }
                    st.left += (st.right - st.left) * kExit
                    if (st.right - st.left <= 0.012f) {
                        st.left = 0f
                        st.right = 0f
                    }
                }
            }
        }
        outSpan[0] = st.left
        outSpan[1] = st.right
    }

    /**
     * 触发控件点击瞬间机械按压回弹脉冲（`1f -> 0f`，`180ms` 衰减，驱动工业角标与边框反馈）。
     */
    fun triggerWidgetPress(widgetId: String) {
        val ch = pressChannelKeys.computeIfAbsent(widgetId) { "pr:$it" }
        channelLastSeenSec[ch] = accumulatedSeconds
        if (definedDynamicChannels.add(ch)) {
            tracks.defineChannel(TrackInterpolator.ChannelState.impulse(ch, 180.0, 0.0))
        }
        val nextSeq = (pressImpulseSeq[ch] ?: 0.0) + 1.0
        pressImpulseSeq[ch] = nextSeq
        tracks.updateTarget(ch, nextSeq)
    }

    fun widgetPress(widgetId: String): Float {
        val ch = pressChannelKeys[widgetId] ?: return 0f
        channelLastSeenSec[ch] = accumulatedSeconds
        return tracks.getValue(ch, 0.0).toFloat().coerceIn(0f, 1f)
    }

    /**
     * 矩形双色拨片开关位置插值（`0f` 关 -> `1f` 开）。
     */
    fun toggleProgress(controlId: String, active: Boolean): Float {
        val ch = toggleChannelKeys.computeIfAbsent(controlId) { "tg:$it" }
        val target = if (active) 1.0 else 0.0
        if (definedDynamicChannels.add(ch)) {
            tracks.defineChannel(TrackInterpolator.ChannelState.lerp(ch, 210.0, TrackInterpolator.Easing.OUT_CUBIC, target))
        } else {
            tracks.updateTarget(ch, target)
        }
        return tracks.getValue(ch, target).toFloat().coerceIn(0f, 1f)
    }

    /**
     * 连体分段选择器选中块横向滑动坐标插值。
     */
    fun segmentedSlideX(controlId: String, targetX: Float): Float {
        val ch = segChannelKeys.computeIfAbsent(controlId) { "sg:$it" }
        val t = targetX.toDouble()
        if (definedDynamicChannels.add(ch)) {
            tracks.defineChannel(TrackInterpolator.ChannelState.lerp(ch, 220.0, TrackInterpolator.Easing.OUT_CUBIC, t))
        } else {
            tracks.updateTarget(ch, t)
        }
        return tracks.getValue(ch, t).toFloat()
    }

    fun triggerSandboxImpulse(strength: Double = 1.0) {
        sandboxImpulseSeq += strength.coerceIn(0.25, 2.0)
        tracks.updateTarget("sandboxPulse", sandboxImpulseSeq)
    }

    fun snapScrollTo(targetY: Double) {
        tracks.defineChannel(
            TrackInterpolator.ChannelState.lerp("scrollY", 135.0, TrackInterpolator.Easing.OUT_CUBIC, targetY.coerceAtLeast(0.0))
        )
    }

    fun currentScreenOpen(): Float =
        tracks.getValue("screenOpen", 1.0).toFloat().coerceIn(0f, 1f)

    fun currentTabCursorX(fallback: Float): Float =
        tracks.getValue("tabCursorX", fallback.toDouble()).toFloat()

    fun currentTabCursorW(fallback: Float): Float =
        tracks.getValue("tabCursorW", fallback.toDouble()).toFloat()

    fun currentPageReveal(): Float =
        tracks.getValue("pageReveal", 1.0).toFloat().coerceIn(0f, 1f)

    fun currentPageSlideX(): Float =
        tracks.getValue("pageSlideX", 0.0).toFloat()

    fun currentSubViewReveal(): Float =
        tracks.getValue("subViewReveal", 1.0).toFloat().coerceIn(0f, 1f)

    fun currentSubViewSlideX(): Float =
        tracks.getValue("subViewSlideX", 0.0).toFloat()

    fun currentScrollY(): Double =
        tracks.getValue("scrollY", 0.0).coerceAtLeast(0.0)

    fun currentToastReveal(): Float =
        tracks.getValue("toastReveal", 0.0).toFloat().coerceIn(0f, 1f)

    fun currentTopoDrawerOpen(): Float =
        tracks.getValue("topoDrawerOpen", 1.0).toFloat().coerceIn(0f, 1f)

    fun currentInspectorHeightPx(fallback: Float = 50f): Float =
        tracks.getValue("inspectorHeightPx", fallback.toDouble()).toFloat().coerceAtLeast(46f)

    fun currentInspectorContentReveal(): Float =
        tracks.getValue("inspectorContentReveal", 1.0).toFloat().coerceIn(0f, 1f)

    /**
     * 在调试视口右侧实时绘制 NASA 朋克遥测标牌预设（驱动 [Surface2DPrimitiveRenderer] 的视差条纹、进度裁剪、几何旋转与脉冲震动）。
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
        motionVars["previewRatio"] = SceneVarValue.Num(0.62 + 0.32 * sin(accumulatedSeconds * 1.5))
        val usePulseVib = shakeMode == "pulse" || shakeMode == "constant"
        val groupBind = NodeBindSpec(
            impulseVar = "sandboxPulse",
            shakeX = if (shakeMode == "none") 0f else 4.2f,
            shakeY = if (shakeMode == "none") 0f else 2.4f,
            vibHz = if (usePulseVib) 2.2f else 0f,
            vibX = if (usePulseVib) 1.1f else 0f,
            vibY = if (usePulseVib) 0.7f else 0f,
            seed = 42
        )

        val children = when (presetIndex % 3) {
            0 -> listOf(
                SurfaceNode.Rect(
                    x = 0f,
                    y = 0f,
                    w = 178f,
                    h = 44f,
                    anchor = NodeAnchor.CENTER,
                    fill = FillSpec.Parallax(
                        bgArgb = PanelTheme.INK_CONSOLE,
                        bloomWidth = 22f,
                        bloomArgb = PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, 0.30f),
                        layers = listOf(
                            ParallaxLayer.Stripes(
                                color = PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, 0.18f),
                                stripeWidth = 3.5f,
                                stepPx = 14f,
                                speedX = 14f
                            ),
                            ParallaxLayer.Steps(
                                color = PanelTheme.withAlpha(PanelTheme.RIBBON_SAND_GOLD, 0.38f),
                                altColor = PanelTheme.withAlpha(PanelTheme.RIBBON_DEEP_NAVY, 0.32f),
                                count = 16,
                                stepHz = 3.5f,
                                thickness = 1.4f,
                                risers = true
                            )
                        )
                    )
                ),
                SurfaceNode.Rect(
                    x = -89f,
                    y = -22f,
                    w = 4f,
                    h = 44f,
                    anchor = NodeAnchor.TOP_LEFT,
                    fill = FillSpec.Solid(PanelTheme.ACCENT_ORANGE)
                ),
                SurfaceNode.Rect(
                    x = -89f,
                    y = 19f,
                    w = 178f,
                    h = 3f,
                    anchor = NodeAnchor.TOP_LEFT,
                    fill = FillSpec.Gradient(
                        dir = GradientDir.HORIZONTAL,
                        fromArgb = PanelTheme.ACCENT_ORANGE,
                        toArgb = PanelTheme.RIBBON_SAND_GOLD
                    ),
                    clip = ClipSpec(mode = ClipMode.LOCAL, dir = ClipDir.LEFT, ratio = ScalarOrVar.Var("previewRatio"))
                ),
                SurfaceNode.Text(
                    x = -78f,
                    y = -6f,
                    anchor = NodeAnchor.LEFT,
                    textTemplate = titleText,
                    colorArgb = PanelTheme.TEXT_ON_DARK,
                    shadow = false
                ),
                SurfaceNode.Text(
                    x = -78f,
                    y = 8f,
                    scale = 0.85f,
                    anchor = NodeAnchor.LEFT,
                    textTemplate = subText,
                    colorArgb = PanelTheme.RIBBON_SAND_GOLD,
                    shadow = false
                )
            )

            1 -> listOf(
                SurfaceNode.Rect(
                    x = 0f,
                    y = 0f,
                    w = 176f,
                    h = 44f,
                    anchor = NodeAnchor.CENTER,
                    fill = FillSpec.Solid(PanelTheme.PAPER_CARD)
                ),
                SurfaceNode.Rect(
                    x = 0f,
                    y = 0f,
                    w = 176f,
                    h = 44f,
                    anchor = NodeAnchor.CENTER,
                    fill = FillSpec.Outline(PanelTheme.INK_CONSOLE, 1f)
                ),
                SurfaceNode.Rect(
                    x = -88f,
                    y = -22f,
                    w = 36f,
                    h = 3f,
                    anchor = NodeAnchor.TOP_LEFT,
                    fill = FillSpec.Solid(PanelTheme.INK_CONSOLE)
                ),
                SurfaceNode.Rect(
                    x = 70f,
                    y = 0f,
                    w = 11f,
                    h = 11f,
                    anchor = NodeAnchor.CENTER,
                    angleDeg = 45f,
                    fill = FillSpec.Outline(PanelTheme.ACCENT_ORANGE, 1.4f),
                    bind = NodeBindSpec(rotSpeedDegPerSec = -42f)
                ),
                SurfaceNode.Text(
                    x = -76f,
                    y = -6f,
                    anchor = NodeAnchor.LEFT,
                    textTemplate = titleText,
                    colorArgb = PanelTheme.TEXT_INK,
                    shadow = false
                ),
                SurfaceNode.Text(
                    x = -76f,
                    y = 8f,
                    scale = 0.85f,
                    anchor = NodeAnchor.LEFT,
                    textTemplate = subText,
                    colorArgb = PanelTheme.ACCENT_ORANGE,
                    shadow = false
                )
            )

            else -> listOf(
                SurfaceNode.Rect(
                    x = 0f,
                    y = 0f,
                    w = 176f,
                    h = 42f,
                    anchor = NodeAnchor.CENTER,
                    fill = FillSpec.Parallax(
                        bgArgb = PanelTheme.INK_CONSOLE_HOVER,
                        bloomWidth = 18f,
                        bloomArgb = PanelTheme.withAlpha(PanelTheme.TECH_NAVY, 0.35f),
                        layers = listOf(
                            ParallaxLayer.Ripples(
                                color = PanelTheme.withAlpha(PanelTheme.TECH_NAVY, 0.45f),
                                altColor = PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, 0.35f),
                                rows = 2,
                                segments = 6,
                                speedX = 20f,
                                baseLen = 16f,
                                ampLen = 6f,
                                thickness = 1.2f,
                                rowGap = 24f,
                                offsetY = 9f
                            )
                        )
                    )
                ),
                SurfaceNode.Rect(
                    x = -88f,
                    y = -21f,
                    w = 176f,
                    h = 2f,
                    anchor = NodeAnchor.TOP_LEFT,
                    fill = FillSpec.Gradient(
                        dir = GradientDir.HORIZONTAL,
                        fromArgb = PanelTheme.RIBBON_CRIMSON,
                        toArgb = PanelTheme.RIBBON_DEEP_NAVY
                    )
                ),
                SurfaceNode.Text(
                    x = 0f,
                    y = -5f,
                    anchor = NodeAnchor.CENTER,
                    textTemplate = titleText,
                    colorArgb = PanelTheme.TEXT_ON_DARK,
                    shadow = false
                ),
                SurfaceNode.Text(
                    x = 0f,
                    y = 8f,
                    scale = 0.85f,
                    anchor = NodeAnchor.CENTER,
                    textTemplate = subText,
                    colorArgb = PanelTheme.TEXT_ON_DARK_DIM,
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
