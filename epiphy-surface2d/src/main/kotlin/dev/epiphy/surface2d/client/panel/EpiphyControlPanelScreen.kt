// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import com.mojang.blaze3d.platform.InputConstants
import com.mojang.blaze3d.systems.RenderSystem
import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelHealthRow
import dev.epiphy.api.panel.PanelMetricTone
import dev.epiphy.api.panel.PanelTopologyPivotLink
import dev.epiphy.api.panel.PanelTopologyViewMode
import dev.epiphy.api.panel.PanelWorkspaceTab
import dev.epiphy.client.config.EpiphyPanelHostBridge
import dev.epiphy.client.util.RenderFaultCircuitBreaker
import dev.epiphy.client.util.withPose
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.surface2d.client.EpiphySurface2DClientBootstrap
import dev.epiphy.surface2d.client.scene.Surface2DClientEngine
import dev.epiphy.surface2d.common.Surface2DFrameEnvelope
import dev.epiphy.surface2d.common.SurfaceAction
import dev.epiphy.surface2d.common.SurfaceLifeMode
import dev.epiphy.surface2d.common.TextOutlineMode
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.resources.DefaultPlayerSkin
import org.joml.Matrix4f
import org.lwjgl.glfw.GLFW
import java.util.Locale
import java.util.UUID
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Epiphy 通用模块化 GUI 控制台宿主基座（融合「终末地精密工业层次」与「《星空》NASA 朋克」）。
 *
 * 架构边界与已知边界：
 * 1. **纯基座职责隔离**：本类仅消费 `:epiphy-api` 的 `ControlPanelRegistry` 中由各模块自主注册的抽象贡献器（概览指标、模块状态、
 *    配置分区、纯数据拓扑图节点/边及诊断健康行），**不直接耦合任何上游或兄弟模块的内部探针、EOM 织入器或 Mixin 类**；
 * 2. **精密裁剪与抗锯齿材质**：嵌套视口统一经 [ScissorStack.pushRect]（基于精确 `(x, y, width, height)` 矩形交集）配对保护；
 *    全部斜切几何块、卡片高光切面、状态圆点、天体测绘仪背景环与拓扑箭头委托 [SmoothVectorRenderer] 做屏幕亚像素羽化抗锯齿绘制；
 * 3. **已知边界**：`render()` 每帧会推进界面动效插值、刷新羽化缓存、采样帧耗时并重建当前帧命中/滚动区域状态，但对业务配置、持久化草稿及 EOM 治理状态保持只读；关闭界面或再次按下绑定呼出键（默认小键盘 `Num Lock`）时自动清理本地预览图层并还原父界面。
 */
class EpiphyControlPanelScreen @JvmOverloads constructor(
    private val parent: Screen?,
    private val initialFocusSectionId: String? = null,
    private val initialTab: PanelWorkspaceTab? = null
) : Screen(BusMessages.ui("epiphy_surface2d.panel.title")) {

    companion object {
        const val PREVIEW_NAMESPACE: String = "epiphy_panel_preview"

        // 会话级概览模块显隐记忆（重开控制台保持用户上次在圆盘中开关的布局组合）
        private var ovShowMetrics: Boolean = true
        private var ovShowPerf: Boolean = true
        private var ovShowSession: Boolean = true
        private var ovShowEnv: Boolean = true
        private var ovShowHealth: Boolean = false
        private var ovShowDomains: Boolean = false

        /**
         * 计算零 Z 偏移的 2D 连续伪 3D 视差微倾仿射参数 `[sx, sy, kx, ky, tx, ty]`，
         * 严格保持顶点 `z = 0, w = 1` 不触碰 Minecraft GUI 正交近/远裁剪面。
         */
        @JvmStatic
        fun computeOverviewAffineParams(px: Float, py: Float, weight: Float, out6: FloatArray) {
            val w = weight.coerceIn(0f, 1f)
            val cpx = px.coerceIn(-1f, 1f)
            val cpy = py.coerceIn(-1f, 1f)
            out6[0] = 1.0f - kotlin.math.abs(cpx) * 0.008f * w
            out6[1] = 1.0f - kotlin.math.abs(cpy) * 0.008f * w
            out6[2] = -cpy * 0.0085f * w
            out6[3] = cpx * 0.0085f * w
            out6[4] = cpx * 4.2f * w
            out6[5] = cpy * 3.0f * w
        }

        @JvmStatic
        fun inverseProjectOverviewPoint(
            screenX: Double,
            screenY: Double,
            cx: Float,
            cy: Float,
            px: Float,
            py: Float,
            weight: Float,
            outXY: DoubleArray
        ) {
            val p = FloatArray(6)
            computeOverviewAffineParams(px, py, weight, p)
            val sx = p[0].toDouble()
            val sy = p[1].toDouble()
            val kx = p[2].toDouble()
            val ky = p[3].toDouble()
            val ux = screenX - (cx + p[4])
            val uy = screenY - (cy + p[5])
            val det = sx * sy - kx * ky
            if (kotlin.math.abs(det) < 1.0e-5) {
                outXY[0] = screenX
                outXY[1] = screenY
                return
            }
            outXY[0] = cx + (sy * ux - kx * uy) / det
            outXY[1] = cy + (-ky * ux + sx * uy) / det
        }

        /**
         * 计算多深度分层视差的单层 2D 偏移 `[dx, dy]`（无矩阵斜切，消除轴对齐卡片边缘的 1°~2° 阶梯锯齿，
         * 通过远景负深度与近景正深度差产生真实前后景深层次）。
         */
        @JvmStatic
        fun computeOverviewLayerOffset(px: Float, py: Float, weight: Float, depth: Float, outXY: FloatArray) {
            val w = weight.coerceIn(0f, 1f)
            val cpx = px.coerceIn(-1f, 1f)
            val cpy = py.coerceIn(-1f, 1f)
            outXY[0] = cpx * depth * 6.8f * w
            outXY[1] = cpy * depth * 4.8f * w
        }

        /**
         * 计算环形扇区沿圆弧切线方向的文字旋转角（度），并自动翻转下半圈文字以确保始终正向可读、不倒立。
         */
        @JvmStatic
        fun computeSectorLabelAngleDeg(centerDeg: Double): Float {
            var rot = (centerDeg + 90.0) % 360.0
            if (rot > 180.0) rot -= 360.0
            if (rot <= -180.0) rot += 360.0
            if (rot > 90.0) rot -= 180.0
            if (rot < -90.0) rot += 180.0
            return rot.toFloat()
        }

        /**
         * 极坐标环形扇区命中测试：命中返回 `0 until sectorCount` 的扇区索引，未命中返回 `-1`。
         */
        @JvmStatic
        fun hitTestAnnularSector(
            mx: Double,
            my: Double,
            cx: Float,
            cy: Float,
            innerR: Float,
            outerR: Float,
            sectorCount: Int,
            startCenterDeg: Double = -90.0,
            gapDeg: Double = 4.0
        ): Int {
            if (sectorCount <= 0 || outerR <= innerR) return -1
            val dx = mx - cx
            val dy = my - cy
            val dist = kotlin.math.hypot(dx, dy)
            if (dist < innerR - 1.5 || dist > outerR + 3.0) return -1
            val angDeg = Math.toDegrees(kotlin.math.atan2(dy, dx))
            val stepDeg = 360.0 / sectorCount
            val halfSpan = (stepDeg - gapDeg) * 0.5
            for (i in 0 until sectorCount) {
                val center = startCenterDeg + i * stepDeg
                var diff = (angDeg - center) % 360.0
                if (diff > 180.0) diff -= 360.0
                if (diff < -180.0) diff += 360.0
                if (kotlin.math.abs(diff) <= halfSpan) {
                    return i
                }
            }
            return -1
        }
    }

    private class HitRegion(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val widgetId: String? = null,
        val tooltipKey: String? = null,
        val tooltipArgs: List<Any> = emptyList(),
        val rawTooltipText: String? = null,
        val enabled: Boolean = true,
        val onClick: () -> Unit
    ) {
        fun contains(mx: Double, my: Double): Boolean =
            mx >= x && mx < (x + w) && my >= y && my < (y + h)
    }

    private class DragSliderRegion(
        val id: String,
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val enabled: Boolean,
        val onNormalizedChange: (Double) -> Unit
    ) {
        fun contains(mx: Double, my: Double): Boolean =
            mx >= x && mx < (x + w) && my >= y && my < (y + h)

        fun applyMouseX(mx: Double) {
            if (!enabled || w <= 2) return
            val norm = ((mx - x) / w.toDouble()).coerceIn(0.0, 1.0)
            onNormalizedChange(norm)
        }
    }

    private val viewModel = ControlPanelViewModel()
    private val motion = PanelMotionController()
    private val scissorStack = ScissorStack()
    private val graphCamera = GraphCamera2D()

    private val overviewBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Overview", 3)
    private val controlsBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Controls", 3)
    private val topologyBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Topology", 3)
    private val debugBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Telemetry", 3)

    private val hitRegions = ArrayList<HitRegion>(128)
    private val sliderRegions = ArrayList<DragSliderRegion>(12)
    private val clipScratch = IntArray(4)
    private val wipeSpanScratch = FloatArray(2)
    private var activeDragSliderId: String? = null
    private var draggingGraphCanvas: Boolean = false
    private var pendingDragNode: TopologyGraphRenderer.GraphClickTarget? = null
    private var draggingNodeId: String? = null
    private var nodeDragStartX: Double = 0.0
    private var nodeDragStartY: Double = 0.0
    private var nodeDragMoved: Boolean = false
    private val cachedGraphTargets = ArrayList<TopologyGraphRenderer.GraphClickTarget>(32)
    private var cachedGraphCanvasBounds: IntArray = intArrayOf(0, 0, 0, 0)
    private var activeGraphSupportsCamera: Boolean = false
    private var lastClickedNodeId: String? = null
    private var lastClickedNodeMs: Long = 0L
    private var lastClickedDrawerTargetId: String? = null
    private var lastClickedDrawerMs: Long = 0L
    private var searchInputFocused: Boolean = false
    private var searchSelectionAll: Boolean = false
    private var topologyDrawerExpanded: Boolean = true
    private var inspectorDetailExpanded: Boolean = false
    private var inspectorPinnedOpen: Boolean = false
    private var targetInspectorHeightPx: Double = 50.0
    private var inspectorScrollY: Double = 0.0
    private var inspectorMaxScrollY: Double = 0.0
    private val cachedInspectorScrollBounds: IntArray = intArrayOf(0, 0, 0, 0)
    private var lastInspectorSignature: String = ""
    private var hoveredTooltipKeyId: String = ""
    private var hoveredTooltipStartMs: Long = 0L

    private var targetScrollY: Double = 0.0
    private var measuredContentHeight: Int = 0
    private var topologyListScrollY: Double = 0.0
    private var topologyListMaxScroll: Double = 0.0
    private var cachedTopologyListBounds: IntArray = intArrayOf(0, 0, 0, 0)

    private var activeTabTargetX: Double = 0.0
    private var activeTabTargetW: Double = 72.0
    private var currentShellAlpha: Float = 1f
    private var initializedOnce: Boolean = false

    private val mainScrollbar = PanelIndustrialWidgets.PanelScrollbar()
    private var overviewTimeWindowSec: Int = 15
    private val overviewPerfTimesScratch = FloatArray(360)
    private val overviewPerfNormXScratch = FloatArray(360)
    private var studioDockExpanded: Boolean = false
    private var overviewParallaxX: Float = 0f
    private var overviewParallaxY: Float = 0f
    private val overviewAffineScratch = FloatArray(6)
    private val overviewInvMouseScratch = DoubleArray(2)
    private var overviewTiltActive: Boolean = false
    private var overviewViewportBounds = intArrayOf(0, 0, 0, 0)
    private var overviewTiltCx: Float = 0f
    private var overviewTiltCy: Float = 0f
    private var overviewTiltWeight: Float = 0f
    private val overviewPolarHandlers = ArrayList<(Double, Double) -> Boolean>(4)
    private var activeControlDropdown: PanelIndustrialWidgets.PanelDropdownOverlay? = null

    private fun registerHitRegion(region: HitRegion) {
        if (!scissorStack.clipRectToActive(region.x, region.y, region.w, region.h, clipScratch)) {
            return
        }
        hitRegions.add(
            HitRegion(
                x = clipScratch[0],
                y = clipScratch[1],
                w = clipScratch[2],
                h = clipScratch[3],
                widgetId = region.widgetId,
                tooltipKey = region.tooltipKey,
                tooltipArgs = region.tooltipArgs,
                rawTooltipText = region.rawTooltipText,
                enabled = region.enabled,
                onClick = region.onClick
            )
        )
    }

    private fun registerSliderRegion(slider: DragSliderRegion) {
        if (!scissorStack.clipRectToActive(slider.x, slider.y, slider.w, slider.h, clipScratch)) {
            return
        }
        // 保持滑块横向归一化轨道映射使用原始 (slider.x, slider.w)，仅将垂直命中范围裁剪至当前可见视口
        val visY = clipScratch[1]
        val visH = clipScratch[3]
        sliderRegions.add(
            DragSliderRegion(
                id = slider.id,
                x = slider.x,
                y = visY,
                w = slider.w,
                h = visH,
                enabled = slider.enabled,
                onNormalizedChange = slider.onNormalizedChange
            )
        )
    }

    override fun init() {
        super.init()
        if (!initializedOnce) {
            initializedOnce = true
            viewModel.initializeSession(initialFocusSectionId, initialTab)
            motion.triggerScreenEntrance()
            motion.triggerTabTransition(direction = 1, snapScrollZero = true)
        }
    }

    override fun resize(minecraft: Minecraft, width: Int, height: Int) {
        super.resize(minecraft, width, height)
        graphCamera.pendingInitialFit = true
    }

    private fun shellWidth(): Int = (this.width - 20).coerceIn(340, 720)
    private fun shellHeight(): Int = (this.height - 16).coerceIn(228, 448)
    private fun shellX(): Int = max(10, (this.width - shellWidth()) / 2)
    private fun shellY(): Int = max(8, (this.height - shellHeight()) / 2)

    private fun viewportHeight(): Int =
        max(90, shellHeight() - PanelTheme.TOP_BAR_HEIGHT - PanelTheme.RIBBON_HEIGHT - PanelTheme.FOOTER_HEIGHT - 2)

    private fun maxScrollY(): Double = max(0, measuredContentHeight - viewportHeight() + 14).toDouble()

    private fun clampScroll() {
        targetScrollY = targetScrollY.coerceIn(0.0, maxScrollY())
        topologyListScrollY = topologyListScrollY.coerceIn(0.0, topologyListMaxScroll)
    }

    private fun switchWorkspace(tab: PanelWorkspaceTab, focusKey: String? = null) {
        activeControlDropdown = null
        val prevOrd = viewModel.activeTab.ordinal
        val nextOrd = tab.ordinal
        if (viewModel.activeTab != tab) {
            viewModel.switchTab(tab)
            searchInputFocused = false
            targetScrollY = 0.0
            motion.triggerTabTransition(direction = if (nextOrd >= prevOrd) 1 else -1, snapScrollZero = true)
        }
        if (focusKey != null) {
            motion.triggerGuidedFocus(focusKey)
        }
    }

    override fun render(guiGraphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        OverviewRuntimeSampler.recordFrameSample(System.nanoTime())
        SmoothVectorRenderer.refreshFrameFeatherCache()
        viewModel.expireToastIfElapsed()
        hitRegions.clear()
        sliderRegions.clear()
        overviewPolarHandlers.clear()
        overviewTiltActive = false
        cachedTopologyListBounds[0] = 0
        cachedTopologyListBounds[1] = 0
        cachedTopologyListBounds[2] = 0
        cachedTopologyListBounds[3] = 0
        cachedGraphCanvasBounds[0] = 0
        cachedGraphCanvasBounds[1] = 0
        cachedGraphCanvasBounds[2] = 0
        cachedGraphCanvasBounds[3] = 0
        cachedInspectorScrollBounds[0] = 0
        cachedInspectorScrollBounds[1] = 0
        cachedInspectorScrollBounds[2] = 0
        cachedInspectorScrollBounds[3] = 0
        activeGraphSupportsCamera = false

        val sx = shellX()
        val syBase = shellY()
        val sw = shellWidth()
        val sh = shellHeight()

        clampScroll()
        motion.stepFrame(
            nowNanos = System.nanoTime(),
            targetTabX = activeTabTargetX,
            targetTabW = activeTabTargetW,
            targetScrollY = targetScrollY,
            toastVisible = viewModel.activeToast != null,
            inspectorVisible = viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY &&
                viewModel.topologyViewMode != PanelTopologyViewMode.LIST_LEDGER,
            topoDrawerExpanded = topologyDrawerExpanded,
            targetInspectorHeight = targetInspectorHeightPx
        )
        graphCamera.step(motion.lastFrameDtSeconds)

        if (motion.isExitFinished()) {
            finishCloseNow()
            return
        }

        val openProgress = motion.currentScreenOpen()
        val isOverview = viewModel.activeTab == PanelWorkspaceTab.OVERVIEW_GUIDE
        val targetPx = if (isOverview && sw > 0) ((mouseX - (sx + sw * 0.5f)) / (sw * 0.5f)).coerceIn(-1f, 1f) else 0f
        val targetPy = if (isOverview && sh > 0) ((mouseY - (syBase + sh * 0.5f)) / (sh * 0.5f)).coerceIn(-1f, 1f) else 0f
        val smoothK = min(1f, motion.lastFrameDtSeconds * 6f)
        overviewParallaxX += (targetPx - overviewParallaxX) * smoothK
        overviewParallaxY += (targetPy - overviewParallaxY) * smoothK

        val enterOffsetY = ((1f - openProgress) * 6f).roundToInt()
        val sy = syBase + enterOffsetY
        val vx = sx + 2
        val vy = sy + PanelTheme.TOP_BAR_HEIGHT + PanelTheme.RIBBON_HEIGHT
        val vw = max(160, sw - 4)
        val vh = max(90, sh - PanelTheme.TOP_BAR_HEIGHT - PanelTheme.RIBBON_HEIGHT - PanelTheme.FOOTER_HEIGHT - 2)

        // 1. 全屏背景遮罩（仅做遮罩渐变；主壳体改用自检扫描裁剪开合，避免全局透明度重影及头像透底）
        guiGraphics.fill(0, 0, this.width, this.height, PanelTheme.withAlpha(PanelTheme.BG_SCREEN_SCRIM, openProgress))

        currentShellAlpha = 1f
        val revealH = PanelIndustrialWidgets.IndustrialBootTransition.computeScissorHeight(sh + 24, openProgress)
        if (revealH <= 2) {
            return
        }

        scissorStack.pushRect(guiGraphics, sx - 16, sy - 14, sw + 240, revealH)
        try {
            guiGraphics.pose().withPose {
                guiGraphics.fill(sx + 1, sy + 1, sx + sw - 1, sy + sh - 1, PanelTheme.PAPER_CANVAS)
                PanelTheme.drawIndustrialShellFrame(guiGraphics, sx, sy, sw, sh)

                // 2. 顶部深钨钢 CONSOLE 导航栏（含等距遥测脉冲刻度）+ 群星四色扫掠细横带
                renderTopConsoleBar(guiGraphics, sx, sy, sw, mouseX, mouseY)
                PanelTheme.drawConstellationRibbon(
                    guiGraphics,
                    sx + 2,
                    sy + PanelTheme.TOP_BAR_HEIGHT,
                    sw - 4,
                    PanelTheme.RIBBON_HEIGHT,
                    motion.ageSeconds
                )

                // 3. 主工作区视口（精确轴对齐 pushRect 裁剪 + 仅概览页单标量等高线与零 Z 越界 2D 伪 3D 视差）
                overviewViewportBounds[0] = vx
                overviewViewportBounds[1] = vy
                overviewViewportBounds[2] = vw
                overviewViewportBounds[3] = vh
                scissorStack.pushRect(guiGraphics, vx, vy, vw, vh)
                try {
                    if (isOverview) {
                        PanelTheme.drawOverviewControlCenterBackdrop(
                            guiGraphics,
                            this@EpiphyControlPanelScreen.font,
                            vx,
                            vy,
                            vw,
                            vh,
                            motion.ageSeconds,
                            overviewParallaxX,
                            overviewParallaxY
                        )
                    } else {
                        PanelTheme.drawOrbitalBackdrop(guiGraphics, this@EpiphyControlPanelScreen.font, vx, vy, vw, vh, motion.ageSeconds)
                    }

                    val scrollInt = motion.currentScrollY().roundToInt()
                    val slideX = motion.currentPageSlideX().roundToInt()
                    val contentStartX = vx + PanelTheme.OUTER_PAD + slideX
                    val contentStartY = vy + 11 - scrollInt
                    val contentW = max(120, vw - PanelTheme.OUTER_PAD * 2)

                    measuredContentHeight = when (viewModel.activeTab) {
                        PanelWorkspaceTab.OVERVIEW_GUIDE -> renderSubViewGuarded(
                            guiGraphics, overviewBreaker, vx, vy, vw, mouseX, mouseY
                        ) {
                            val tiltW = if (!motion.isClosing && openProgress > 0.35f) {
                                ((openProgress - 0.35f) / 0.65f).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                            overviewTiltCx = vx + vw * 0.5f
                            overviewTiltCy = vy + vh * 0.5f
                            overviewTiltWeight = tiltW
                            // 概览页已切换为 5 层无斜切真深度视差，每层直接按真实屏幕坐标渲染并注册热区，故点击无需二次逆投影
                            overviewTiltActive = false
                            renderOverviewPage(guiGraphics, contentStartX, contentStartY, contentW, vh, mouseX, mouseY, openProgress)
                        }

                        PanelWorkspaceTab.MODULE_CONTROLS -> renderSubViewGuarded(
                            guiGraphics, controlsBreaker, vx, vy, vw, mouseX, mouseY
                        ) {
                            renderModuleSettingsPage(guiGraphics, contentStartX, contentStartY, contentW, mouseX, mouseY)
                        }

                        PanelWorkspaceTab.EOM_TOPOLOGY -> renderSubViewGuarded(
                            guiGraphics, topologyBreaker, vx, vy, vw, mouseX, mouseY
                        ) {
                            renderTopologyPage(guiGraphics, vx + 10 + slideX, vy + 8, vw - 20, vh - 14, mouseX, mouseY)
                        }

                        PanelWorkspaceTab.DEBUG_WORKBENCH -> renderSubViewGuarded(
                            guiGraphics, debugBreaker, vx, vy, vw, mouseX, mouseY
                        ) {
                            renderTelemetryAndStagePage(guiGraphics, contentStartX, contentStartY, contentW, mouseX, mouseY)
                        }
                    }

                    val maxScr = maxScrollY()
                    if (maxScr > 2.0 && viewModel.activeTab != PanelWorkspaceTab.EOM_TOPOLOGY) {
                        mainScrollbar.render(
                            g = guiGraphics,
                            x = vx + vw - 7,
                            y = vy + 4,
                            trackH = vh - 8,
                            viewportH = vh,
                            contentH = max(vh, measuredContentHeight + 14),
                            scrollY = motion.currentScrollY(),
                            mouseX = mouseX,
                            mouseY = mouseY
                        )
                    }
                } finally {
                    guiGraphics.flush()
                    scissorStack.pop(guiGraphics)
                }

                // 4. 底部操作状态栏 + 浮动操作反馈横幅 + 右侧外挂可收起 Studio 创作台底座
                renderFooterBar(guiGraphics, sx + 2, sy + sh - PanelTheme.FOOTER_HEIGHT - 2, sw - 4, PanelTheme.FOOTER_HEIGHT, mouseX, mouseY)
                renderToastBannerIfActive(guiGraphics, sx, sy + sh - PanelTheme.FOOTER_HEIGHT - 28, sw)
                renderRightStudioDock(guiGraphics, sx, sy, sw, sh, mouseX, mouseY)
                PanelIndustrialWidgets.IndustrialBootTransition.drawScanLeadingEdge(guiGraphics, sx, sy, sw, revealH, openProgress)
                guiGraphics.flush()
            }
        } finally {
            scissorStack.pop(guiGraphics)
            RenderSystem.setShaderColor(1f, 1f, 1f, 1f)
        }

        val dd = activeControlDropdown
        if (dd != null) {
            dd.render(guiGraphics, this.font, motion, scissorStack, this.width, this.height, mouseX, mouseY)
        } else if (!motion.isClosing && openProgress > 0.85f) {
            renderHoveredTooltip(guiGraphics, mouseX, mouseY)
        }
    }

    private fun renderTopConsoleBar(
        g: GuiGraphics,
        sx: Int,
        sy: Int,
        sw: Int,
        mouseX: Int,
        mouseY: Int
    ) {
        val screenFont = this.font
        val barX = sx + 2
        val barY = sy + 2
        val barW = sw - 4
        val barH = PanelTheme.TOP_BAR_HEIGHT - 2
        g.fill(barX, barY, barX + barW, barY + barH, PanelTheme.INK_CONSOLE)

        // 左侧亚像素抗锯齿斜切宇航橙徽标 + CONSOLE 铭文
        val logoX = barX + 10
        val logoY = barY + (barH - 20) / 2
        PanelTheme.drawChamferedBox(
            g = g,
            x = logoX,
            y = logoY,
            w = 20,
            h = 20,
            chamferBottomRight = 5,
            fillColor = PanelTheme.ACCENT_ORANGE,
            chamferTopLeft = 2
        )
        g.drawString(screenFont, "E", logoX + 7, logoY + 6, PanelTheme.INK_CONSOLE, false)
        g.drawString(screenFont, "CONSOLE", logoX + 26, barY + (barH - 8) / 2, PanelTheme.TEXT_ON_DARK, false)

        val tabsStartX = logoX + 26 + screenFont.width("CONSOLE") + 16
        val tabs = listOf(
            Triple(PanelWorkspaceTab.OVERVIEW_GUIDE, "epiphy_surface2d.panel.tab.overview", "OVERVIEW"),
            Triple(PanelWorkspaceTab.MODULE_CONTROLS, "epiphy_surface2d.panel.tab.controls", "CONFIG"),
            Triple(PanelWorkspaceTab.EOM_TOPOLOGY, "epiphy_surface2d.panel.tab.eom", "TOPOLOGY"),
            Triple(PanelWorkspaceTab.DEBUG_WORKBENCH, "epiphy_surface2d.panel.tab.debug", "DEBUG")
        )

        data class TabSlot(
            val tab: PanelWorkspaceTab,
            val label: String,
            val subCode: String,
            val tooltipKey: String,
            val x: Int,
            val w: Int
        )
        val slots = ArrayList<TabSlot>(4)
        var cursorX: Int = tabsStartX
        val compactTabs = sw < 500
        for ((tabEnum, key, engSub) in tabs) {
            val label = tr(key)
            val labelW = screenFont.width(label)
            val subW = if (compactTabs) 0 else (screenFont.width(engSub) * 0.68f).roundToInt()
            val slotW = max(labelW, subW) + (if (compactTabs) 18 else 24)
            slots.add(TabSlot(tabEnum, label, engSub, "$key.tooltip", cursorX, slotW))
            if (viewModel.activeTab == tabEnum) {
                activeTabTargetX = cursorX.toDouble()
                activeTabTargetW = slotW.toDouble()
            }
            cursorX += slotW + 2
        }

        // 平滑横移的抗锯齿宇航橙右下 45° 斜切选中块
        val animX = motion.currentTabCursorX(activeTabTargetX.toFloat()).roundToInt()
        val animW = motion.currentTabCursorW(activeTabTargetW.toFloat()).roundToInt().coerceAtLeast(36)
        PanelTheme.drawChamferedBox(
            g = g,
            x = animX,
            y = barY,
            w = animW,
            h = barH,
            chamferBottomRight = 7,
            fillColor = PanelTheme.ACCENT_ORANGE
        )

        for (slot in slots) {
            val isSel = viewModel.activeTab == slot.tab
            val hovered = mouseX >= slot.x && mouseX < slot.x + slot.w && mouseY >= barY && mouseY < barY + barH
            val hv = motion.widgetHover("top.tab.${slot.tab.name}", hovered)

            if (!isSel && hv > 0.02f) {
                val underlineW = ((slot.w - 14) * hv).roundToInt()
                if (underlineW > 2) {
                    g.fill(slot.x + 7, barY + barH - 2, slot.x + 7 + underlineW, barY + barH, PanelTheme.ACCENT_ORANGE)
                }
            }

            val mainColor = if (isSel) {
                PanelTheme.INK_CONSOLE
            } else {
                PanelTheme.lerpArgb(PanelTheme.TEXT_ON_DARK_DIM, PanelTheme.TEXT_ON_DARK, hv)
            }
            if (compactTabs) {
                g.drawString(screenFont, slot.label, slot.x + 9, barY + (barH - 8) / 2, mainColor, false)
            } else {
                g.drawString(screenFont, slot.label, slot.x + 10, barY + 5, mainColor, false)
                val subCol = if (isSel) {
                    PanelTheme.withAlpha(PanelTheme.INK_CONSOLE, 0.80f)
                } else {
                    PanelTheme.lerpArgb(PanelTheme.withAlpha(PanelTheme.TEXT_ON_DARK_DIM, 0.72f), PanelTheme.ACCENT_ORANGE, hv * 0.65f)
                }
                g.pose().withPose {
                    translate((slot.x + 10).toDouble(), (barY + 18).toDouble(), 0.0)
                    scale(0.68f, 0.68f, 1f)
                    g.drawString(screenFont, slot.subCode, 0, 0, subCol, false)
                }
            }

            hitRegions.add(
                HitRegion(
                    x = slot.x,
                    y = barY,
                    w = slot.w,
                    h = barH,
                    widgetId = "top.tab.${slot.tab.name}"
                ) {
                    switchWorkspace(slot.tab)
                }
            )
        }

        // 右侧：抗锯齿斜切关闭按钮 + 运行模式胶囊 + 中间过渡区工业脉冲细竖刻度
        val closeLabel = tr("epiphy_surface2d.panel.closeBtn")
        val closeW = screenFont.width(closeLabel) + 16
        val closeH = 20
        val closeX = barX + barW - closeW - 8
        val closeY = barY + (barH - closeH) / 2
        val closeHovered = mouseX >= closeX && mouseX < closeX + closeW && mouseY >= closeY && mouseY < closeY + closeH
        val closeHv = motion.widgetHover("top.close", closeHovered)
        val closePress = (motion.widgetPress("top.close") * 1f).roundToInt()
        val closeBg = PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.ACCENT_ORANGE, closeHv * 0.85f)
        val closeFg = if (closeHv > 0.5f) PanelTheme.TEXT_ON_DARK else PanelTheme.INK_CONSOLE
        PanelTheme.drawChamferedBox(g, closeX, closeY + closePress, closeW, closeH, chamferBottomRight = 5, fillColor = closeBg)
        g.drawString(screenFont, closeLabel, closeX + 8, closeY + closePress + 6, closeFg, false)
        hitRegions.add(HitRegion(closeX, closeY, closeW, closeH, widgetId = "top.close") { onClose() })

        val mode = viewModel.operatingMode
        val modeShortKey = when (mode) {
            BusOperatingMode.GOVERNED_CORE_BUS -> "epiphy_surface2d.panel.modeShort.governed"
            BusOperatingMode.PASSTHROUGH_CORE_LITE -> "epiphy_surface2d.panel.modeShort.lite"
            BusOperatingMode.FAULT_QUARANTINED -> "epiphy_surface2d.panel.modeShort.quarantined"
        }
        val modeTooltipKey = when (mode) {
            BusOperatingMode.GOVERNED_CORE_BUS -> "epiphy_surface2d.panel.mode.governed"
            BusOperatingMode.PASSTHROUGH_CORE_LITE -> "epiphy_surface2d.panel.mode.lite"
            BusOperatingMode.FAULT_QUARANTINED -> "epiphy_surface2d.panel.mode.quarantined"
        }
        val modeText = tr(modeShortKey)
        val pillW = screenFont.width(modeText) + 22
        val pillX: Int = closeX - pillW - 8
        if (pillX > cursorX + 6) {
            val pillY = barY + (barH - 18) / 2
            PanelTheme.drawChamferedBox(g, pillX, pillY, pillW, 18, chamferBottomRight = 4, fillColor = PanelTheme.INK_CONSOLE_HOVER)
            PanelTheme.drawStatusDot(g, (pillX + 8).toFloat(), (pillY + 9).toFloat(), radius = 2.4f, color = PanelTheme.modeIndicatorColor(mode))
            g.drawString(screenFont, modeText, pillX + 14, pillY + 5, PanelTheme.TEXT_ON_DARK_DIM, false)
            hitRegions.add(HitRegion(pillX, pillY, pillW, 18, tooltipKey = modeTooltipKey) {})

            // 在页签与模式胶囊之间绘制低调克制的工业遥测脉冲竖刻度
            val freeGapW = (pillX - 8) - (cursorX + 6)
            if (freeGapW >= 66) {
                PanelTheme.drawConsoleTelemetryTicks(g, cursorX + 6, barY, freeGapW, barH, motion.ageSeconds)
            }
        }
    }

    // =========================================================================
    // 页签 1：概览（纯基座：动态读取各模块注册的概览读数、健康行与域状态）
    // =========================================================================

    private fun renderOverviewPage(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        viewportH: Int,
        mouseX: Int,
        mouseY: Int,
        openProgress: Float
    ): Int {
        val screenFont = this.font
        val snap = OverviewRuntimeSampler.snapshot()
        val stats = viewModel.overviewStats().take(4)
        val healthRows = viewModel.collectAllHealthRows()
        val failedChecks = healthRows.count { !it.passed }
        val totalChecks = max(1, healthRows.size)
        val passedChecks = totalChecks - failedChecks
        val domains = viewModel.domainStatuses()

        // 1. 顶部精简标题栏（Studio 入口统一归口至右侧外挂 RightStudioDock，避免主区重复按钮）
        val pWeight = overviewTiltWeight
        val layerBuf = FloatArray(2)
        computeOverviewLayerOffset(overviewParallaxX, overviewParallaxY, pWeight, 0.22f, layerBuf)
        val hdrDx = layerBuf[0].roundToInt()
        val hdrDy = layerBuf[1].roundToInt()

        var ly = y
        g.drawString(screenFont, "// SYSTEM ARCHIVE · EPIPHY CONTROL CENTER", x + hdrDx, ly + hdrDy, PanelTheme.TEXT_CAPTION, false)
        ly += 11
        val heroTitle = tr("epiphy_surface2d.panel.overview.heroTitle")
        g.pose().withPose {
            translate((x + hdrDx).toDouble(), (ly + hdrDy).toDouble(), 0.0)
            scale(1.12f, 1.12f, 1f)
            g.drawString(screenFont, ellipsize(heroTitle, (w / 1.12f).roundToInt()), 0, 0, PanelTheme.TEXT_INK, false)
        }
        ly += 14
        val heroSub = tr("epiphy_surface2d.panel.overview.heroSub")
        g.drawString(screenFont, ellipsize(heroSub, w), x + hdrDx, ly + hdrDy, PanelTheme.TEXT_CAPTION, false)
        ly += 10

        // 2. 控制中心大尺寸分块环形扇区圆盘（6 瓣切向排版扇区 + 平滑开关动效 + 五层深度视差）
        val wideFlankLayout = w >= 510
        val rOuter = when {
            w >= 580 -> 80f
            w >= 460 -> 72f
            else -> 60f
        }
        val rInner = rOuter * 0.61f
        val stageMinH = (rOuter * 2f + 22f).roundToInt()

        data class SectorMod(
            val id: String,
            val labelKey: String,
            val engCode: String,
            val active: Boolean,
            val accentCol: Int,
            val hasAlert: Boolean = false,
            val onToggle: () -> Unit
        )

        val sectors = listOf(
            SectorMod("perf", "epiphy_surface2d.panel.overview.mod.perf", "PERF", ovShowPerf, PanelTheme.ACCENT_ORANGE) {
                ovShowPerf = !ovShowPerf
            },
            SectorMod("env", "epiphy_surface2d.panel.overview.mod.env", "ENV", ovShowEnv, PanelTheme.ACCENT_SKY) {
                ovShowEnv = !ovShowEnv
            },
            SectorMod(
                "health",
                "epiphy_surface2d.panel.overview.mod.health",
                "HEALTH",
                ovShowHealth,
                if (failedChecks == 0) PanelTheme.STATE_OK else PanelTheme.STATE_DANGER,
                hasAlert = failedChecks > 0
            ) {
                ovShowHealth = !ovShowHealth
            },
            SectorMod("domains", "epiphy_surface2d.panel.overview.mod.domains", "DOMAINS", ovShowDomains, PanelTheme.TECH_NAVY) {
                ovShowDomains = !ovShowDomains
            },
            SectorMod("session", "epiphy_surface2d.panel.overview.mod.session", "SESSION", ovShowSession, PanelTheme.INK_CONSOLE) {
                ovShowSession = !ovShowSession
            },
            SectorMod("metrics", "epiphy_surface2d.panel.overview.mod.metrics", "METRICS", ovShowMetrics, PanelTheme.ACCENT_SKY) {
                ovShowMetrics = !ovShowMetrics
            }
        )

        // 为 6 个功能块各自采样平滑展开/折叠进度（0f..1f），消除开关时的突兀跳变
        val pMetrics = motion.toggleProgress("ov.card.metrics", ovShowMetrics)
        val pSession = motion.toggleProgress("ov.card.session", ovShowSession)
        val pEnv = motion.toggleProgress("ov.card.env", ovShowEnv)
        val pDomains = motion.toggleProgress("ov.card.domains", ovShowDomains)
        val pPerf = motion.toggleProgress("ov.card.perf", ovShowPerf)
        val pHealth = motion.toggleProgress("ov.card.health", ovShowHealth)

        data class AnimCard(
            val fullH: Int,
            val progress: Float,
            val draw: (Int, Int, Int) -> Unit
        ) {
            val animH: Int get() = (fullH * progress).roundToInt().coerceAtLeast(0)
        }

        val wingGap = 18
        val wingW = if (wideFlankLayout) ((w - (rOuter * 2f).roundToInt() - wingGap * 2) / 2).coerceAtLeast(134) else 0
        val leftWingCards = ArrayList<AnimCard>(2)
        val rightWingCards = ArrayList<AnimCard>(2)
        val bottomCards = ArrayList<AnimCard>(6)

        val domainsFullH = 30 + max(1, domains.size) * 16
        val healthFullH = 44 + max(1, healthRows.size) * 15

        if (wideFlankLayout) {
            if (pMetrics > 0.02f) leftWingCards.add(AnimCard(58, pMetrics) { px, py, pw -> renderOverviewMetricsCard(g, px, py, pw, stats) })
            if (pSession > 0.02f) leftWingCards.add(AnimCard(76, pSession) { px, py, pw -> renderOverviewSessionCard(g, px, py, pw, snap, mouseX, mouseY) })
            if (pEnv > 0.02f) rightWingCards.add(AnimCard(64, pEnv) { px, py, pw -> renderOverviewEnvCard(g, px, py, pw, snap) })
            if (pDomains > 0.02f && domains.size <= 5) {
                rightWingCards.add(AnimCard(domainsFullH, pDomains) { px, py, pw -> renderOverviewDomainsCard(g, px, py, pw, domains) })
            } else if (pDomains > 0.02f) {
                bottomCards.add(AnimCard(domainsFullH, pDomains) { px, py, pw -> renderOverviewDomainsCard(g, px, py, pw, domains) })
            }
            if (pPerf > 0.02f) bottomCards.add(AnimCard(124, pPerf) { px, py, pw -> renderOverviewPerfCard(g, px, py, pw, snap, mouseX, mouseY) })
            if (pHealth > 0.02f) bottomCards.add(AnimCard(healthFullH, pHealth) { px, py, pw -> renderOverviewHealthCard(g, px, py, pw, healthRows, failedChecks, mouseX, mouseY) })
        } else {
            if (pMetrics > 0.02f) bottomCards.add(AnimCard(58, pMetrics) { px, py, pw -> renderOverviewMetricsCard(g, px, py, pw, stats) })
            if (pPerf > 0.02f) bottomCards.add(AnimCard(124, pPerf) { px, py, pw -> renderOverviewPerfCard(g, px, py, pw, snap, mouseX, mouseY) })
            if (pSession > 0.02f) bottomCards.add(AnimCard(76, pSession) { px, py, pw -> renderOverviewSessionCard(g, px, py, pw, snap, mouseX, mouseY) })
            if (pEnv > 0.02f) bottomCards.add(AnimCard(64, pEnv) { px, py, pw -> renderOverviewEnvCard(g, px, py, pw, snap) })
            if (pHealth > 0.02f) bottomCards.add(AnimCard(healthFullH, pHealth) { px, py, pw -> renderOverviewHealthCard(g, px, py, pw, healthRows, failedChecks, mouseX, mouseY) })
            if (pDomains > 0.02f) bottomCards.add(AnimCard(domainsFullH, pDomains) { px, py, pw -> renderOverviewDomainsCard(g, px, py, pw, domains) })
        }

        val leftTotalH = if (leftWingCards.isEmpty()) 0 else (leftWingCards.sumOf { it.animH } + (leftWingCards.size - 1) * 8)
        val rightTotalH = if (rightWingCards.isEmpty()) 0 else (rightWingCards.sumOf { it.animH } + (rightWingCards.size - 1) * 8)
        val stageH = max(stageMinH, max(leftTotalH, rightTotalH) + 6)

        val baseHubCx = x + w * 0.5f
        val baseHubCy = ly + stageH * 0.5f

        // 五层独立深度视差偏移（Layer 1 轨道引线 / Layer 2 侧翼与底卡 / Layer 3 扇区环 / Layer 4 圆心三轨仪表）
        computeOverviewLayerOffset(overviewParallaxX, overviewParallaxY, pWeight, 0.26f, layerBuf)
        val railCx = baseHubCx + layerBuf[0]
        val railCy = baseHubCy + layerBuf[1]

        computeOverviewLayerOffset(overviewParallaxX, overviewParallaxY, pWeight, 0.62f, layerBuf)
        val cardDx = layerBuf[0].roundToInt()
        val cardDy = layerBuf[1].roundToInt()

        computeOverviewLayerOffset(overviewParallaxX, overviewParallaxY, pWeight, 1.12f, layerBuf)
        val dialCx = baseHubCx + layerBuf[0]
        val dialCy = baseHubCy + layerBuf[1]

        computeOverviewLayerOffset(overviewParallaxX, overviewParallaxY, pWeight, 1.68f, layerBuf)
        val coreCx = baseHubCx + layerBuf[0]
        val coreCy = baseHubCy + layerBuf[1]

        // Layer 1：外围精密点状测绘环（深度 +0.26，位于扇区后方）
        val ringReveal = ((openProgress - 0.05f) / 0.45f).coerceIn(0f, 1f)
        if (ringReveal > 0.02f) {
            SmoothVectorRenderer.drawDottedCircle(
                g,
                railCx,
                railCy,
                rOuter + 6.5f,
                90,
                0.80f,
                PanelTheme.withAlpha(PanelTheme.DIAL_SECTOR_BORDER, 0.48f * ringReveal)
            )
        }

        // Layer 2：左右对称翼卡片（平滑展开裁剪 + 动态反向阴影 + 伸缩水平机械引线）
        fun drawAnimatedCardClipped(card: AnimCard, cxCard: Int, cyCard: Int, cwCard: Int) {
            val ah = card.animH
            if (ah < 4) return
            val liftY = ((1f - card.progress) * -7f).roundToInt()
            if (card.progress >= 0.992f) {
                card.draw(cxCard, cyCard, cwCard)
            } else {
                scissorStack.pushRect(g, cxCard - 6, cyCard - 4, cwCard + 12, ah + 8)
                try {
                    card.draw(cxCard, cyCard + liftY, cwCard)
                } finally {
                    g.flush()
                    scissorStack.pop(g)
                }
            }
        }

        if (wideFlankLayout) {
            if (leftWingCards.isNotEmpty()) {
                val lxCard = x + cardDx
                var cyLeft = (baseHubCy - leftTotalH * 0.5f).roundToInt().coerceAtLeast(ly) + cardDy
                val leftOpenMax = leftWingCards.maxOf { it.progress }
                val anchorLineX0 = (lxCard + wingW).toFloat()
                val anchorLineX1 = railCx - rOuter - 7f
                if (anchorLineX1 > anchorLineX0 + 3f && leftOpenMax > 0.05f) {
                    val curX0 = anchorLineX1 - (anchorLineX1 - anchorLineX0) * leftOpenMax
                    SmoothVectorRenderer.drawSmoothConnector(
                        g, curX0, railCy, anchorLineX1, railCy,
                        PanelTheme.withAlpha(PanelTheme.DIAL_SECTOR_BORDER, leftOpenMax),
                        0.85f, false, false
                    )
                    SmoothVectorRenderer.drawSmoothChamferedBox(
                        g, anchorLineX1 - 3f, railCy - 2f, 3f, 4f, 0f, 0f,
                        PanelTheme.withAlpha(PanelTheme.INK_CONSOLE, leftOpenMax)
                    )
                }
                for (card in leftWingCards) {
                    drawAnimatedCardClipped(card, lxCard, cyLeft, wingW)
                    cyLeft += card.animH + 8
                }
            }
            if (rightWingCards.isNotEmpty()) {
                val rxCard = x + w - wingW + cardDx
                var cyRight = (baseHubCy - rightTotalH * 0.5f).roundToInt().coerceAtLeast(ly) + cardDy
                val rightOpenMax = rightWingCards.maxOf { it.progress }
                val anchorLineX0 = railCx + rOuter + 7f
                val anchorLineX1 = rxCard.toFloat()
                if (anchorLineX1 > anchorLineX0 + 3f && rightOpenMax > 0.05f) {
                    val curX1 = anchorLineX0 + (anchorLineX1 - anchorLineX0) * rightOpenMax
                    SmoothVectorRenderer.drawSmoothConnector(
                        g, anchorLineX0, railCy, curX1, railCy,
                        PanelTheme.withAlpha(PanelTheme.DIAL_SECTOR_BORDER, rightOpenMax),
                        0.85f, false, false
                    )
                    SmoothVectorRenderer.drawSmoothChamferedBox(
                        g, anchorLineX0, railCy - 2f, 3f, 4f, 0f, 0f,
                        PanelTheme.withAlpha(PanelTheme.INK_CONSOLE, rightOpenMax)
                    )
                }
                for (card in rightWingCards) {
                    drawAnimatedCardClipped(card, rxCard, cyRight, wingW)
                    cyRight += card.animH + 8
                }
            }
        }

        // Layer 3：前景主控圆盘 6 枚环形扇区（深度 +1.12，带平滑开关插值、机械按压回弹与切向自适应正向文字排版）
        val pointerInsideViewport = scissorStack.containsPoint(mouseX, mouseY)
        val hoveredSectorIdx = if (pointerInsideViewport) {
            hitTestAnnularSector(mouseX.toDouble(), mouseY.toDouble(), dialCx, dialCy, rInner, rOuter + 2.5f, sectors.size, -90.0, 4.0)
        } else {
            -1
        }

        val stepDeg = 360.0 / sectors.size
        val gapDeg = 4.2
        val shadowDx = -overviewParallaxX * 3.0f * pWeight
        val shadowDy = -overviewParallaxY * 2.2f * pWeight + 1.4f

        for ((idx, sec) in sectors.withIndex()) {
            val secReveal = ((openProgress - 0.08f - idx * 0.055f) / 0.48f).coerceIn(0f, 1f)
            if (secReveal <= 0.02f) continue

            val isHov = hoveredSectorIdx == idx
            val hvProg = motion.widgetHover("ov.dial.sec.${sec.id}", isHov)
            val activeProg = motion.toggleProgress("ov.dial.on.${sec.id}", sec.active)
            val pressProg = motion.widgetPress("ov.sec.$idx")

            val radShift = (1f - secReveal) * 7f + hvProg * 2.6f + activeProg * 0.9f - pressProg * 2.2f
            val curInR = rInner + (1f - secReveal) * 3f - pressProg * 0.8f
            val curOutR = rOuter + radShift

            val centerDeg = -90.0 + idx * stepDeg
            val startRad = Math.toRadians(centerDeg - (stepDeg - gapDeg) * 0.5).toFloat()
            val endRad = Math.toRadians(centerDeg + (stepDeg - gapDeg) * 0.5).toFloat()

            // 悬浮立体微阴影（仅在鼠标视差或激活态轻微显现，增强圆盘脱离纸面的立体感）
            SmoothVectorRenderer.drawAnnularSector(
                g,
                dialCx + shadowDx,
                dialCy + shadowDy,
                curInR + 0.5f,
                curOutR,
                startRad,
                endRad,
                PanelTheme.withAlpha(PanelTheme.PAPER_CARD_SHADOW, secReveal * (0.45f + activeProg * 0.35f)),
                0,
                0f
            )

            val inactiveBg = PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.DIAL_SECTOR_HOVER_BG, hvProg)
            val activeBg = PanelTheme.lerpArgb(PanelTheme.INK_CONSOLE, PanelTheme.INK_CONSOLE_HOVER, hvProg * 0.65f)
            val fillBase = PanelTheme.lerpArgb(inactiveBg, activeBg, activeProg)

            val inactiveBorder = PanelTheme.lerpArgb(PanelTheme.DIAL_SECTOR_BORDER, PanelTheme.ACCENT_ORANGE, hvProg)
            val activeBorder = PanelTheme.lerpArgb(PanelTheme.INK_CONSOLE, PanelTheme.ACCENT_ORANGE, hvProg * 0.7f)
            val borderBase = PanelTheme.lerpArgb(inactiveBorder, activeBorder, activeProg)

            SmoothVectorRenderer.drawAnnularSector(
                g,
                dialCx,
                dialCy,
                curInR,
                curOutR,
                startRad,
                endRad,
                PanelTheme.withAlpha(fillBase, secReveal),
                PanelTheme.withAlpha(borderBase, secReveal),
                0.85f + activeProg * 0.15f + hvProg * 0.15f
            )

            // 激活态外弧强调微条（随 activeProg 从中点向两侧平滑展开/收拢，视觉与配置页开关完全统一）
            if (activeProg > 0.03f) {
                val arcSpan = (endRad - startRad) * (0.48f * activeProg)
                val midRad = (startRad + endRad) * 0.5f
                SmoothVectorRenderer.drawAnnularSector(
                    g,
                    dialCx,
                    dialCy,
                    curOutR - 2.6f,
                    curOutR - 0.6f,
                    midRad - arcSpan * 0.5f,
                    midRad + arcSpan * 0.5f,
                    PanelTheme.withAlpha(sec.accentCol, secReveal * activeProg),
                    0,
                    0f
                )
            }
            if (sec.hasAlert && activeProg < 0.5f) {
                val badgeRad = Math.toRadians(centerDeg)
                val bx = dialCx + cos(badgeRad).toFloat() * (curOutR - 5.5f)
                val by = dialCy + sin(badgeRad).toFloat() * (curOutR - 5.5f)
                SmoothVectorRenderer.drawSmoothDisc(g, bx, by, 2.5f, PanelTheme.withAlpha(PanelTheme.STATE_DANGER, secReveal * (1f - activeProg)))
            }

            // 切向自适应正向文字排版：文字顺扇区圆弧切线方向排列，下半圈自动翻转保持正向可读，避免卡到弧线边缘
            val midAngle = Math.toRadians(centerDeg)
            val labelR = (curInR + curOutR) * 0.5f
            val lx = dialCx + cos(midAngle).toFloat() * labelR
            val lyText = dialCy + sin(midAngle).toFloat() * labelR
            val tangentRotDeg = computeSectorLabelAngleDeg(centerDeg)

            val mainFg = PanelTheme.withAlpha(
                PanelTheme.lerpArgb(PanelTheme.TEXT_INK, PanelTheme.TEXT_ON_DARK, activeProg),
                secReveal
            )
            val subFg = PanelTheme.withAlpha(
                PanelTheme.lerpArgb(PanelTheme.TEXT_CAPTION, PanelTheme.TEXT_ON_DARK_DIM, activeProg),
                secReveal
            )
            val mainLbl = tr(sec.labelKey)

            g.pose().withPose {
                translate(lx.toDouble(), lyText.toDouble(), 0.0)
                if (kotlin.math.abs(tangentRotDeg) > 0.1f) {
                    mulPose(com.mojang.math.Axis.ZP.rotationDegrees(tangentRotDeg))
                }
                // 主标题（上行）
                withPose {
                    translate(0.0, -4.6, 0.0)
                    scale(0.82f, 0.82f, 1f)
                    val mw = screenFont.width(mainLbl)
                    g.drawString(screenFont, mainLbl, -mw / 2, 0, mainFg, false)
                }
                // 英文微标（下行）
                withPose {
                    translate(0.0, 3.2, 0.0)
                    scale(0.55f, 0.55f, 1f)
                    val swTxt = screenFont.width(sec.engCode)
                    g.drawString(screenFont, sec.engCode, -swTxt / 2, 0, subFg, false)
                }
            }
        }

        // Layer 4：最前景圆心三轨同心稳态比例弧 + 中央核心徽章（深度 +1.68，与扇区环形成清晰悬浮景深差）
        val healthRatio = (passedChecks.toFloat() / totalChecks.toFloat()).coerceIn(0f, 1f)
        val activeDomCount = domains.count { runCatching { it.statusSupplier().ok }.getOrDefault(true) }
        val domRatio = if (domains.isEmpty()) 1f else (activeDomCount.toFloat() / domains.size.toFloat()).coerceIn(0f, 1f)
        val heapRatio = snap.heapRatio.coerceIn(0.03f, 1f)

        val gaugeStart = Math.toRadians(-90.0).toFloat()
        val gaugeSweep = Math.toRadians(232.0).toFloat()
        val gR1 = rInner * 0.76f
        val gR2 = rInner * 0.60f
        val gR3 = rInner * 0.44f
        val arcThick = max(2.4f, rInner * 0.072f)

        SmoothVectorRenderer.drawGaugeArc(
            g, coreCx, coreCy, gR1, gaugeStart, gaugeSweep, arcThick,
            PanelTheme.DIAL_GAUGE_TRACK,
            if (failedChecks == 0) PanelTheme.INK_CONSOLE else PanelTheme.STATE_DANGER,
            healthRatio * ringReveal
        )
        SmoothVectorRenderer.drawGaugeArc(
            g, coreCx, coreCy, gR2, gaugeStart, gaugeSweep, arcThick,
            PanelTheme.DIAL_GAUGE_TRACK,
            PanelTheme.ACCENT_SKY,
            domRatio * ringReveal
        )
        SmoothVectorRenderer.drawGaugeArc(
            g, coreCx, coreCy, gR3, gaugeStart, gaugeSweep, arcThick,
            PanelTheme.DIAL_GAUGE_TRACK,
            PanelTheme.ACCENT_ORANGE,
            heapRatio * ringReveal
        )

        if (rInner >= 38f && ringReveal > 0.4f) {
            val legLines = arrayOf(
                "CHK $passedChecks/$totalChecks",
                "DOM ${domains.size}",
                "MEM ${(snap.heapRatio * 100f).roundToInt()}%"
            )
            val legRadii = floatArrayOf(gR1, gR2, gR3)
            for (li in legLines.indices) {
                g.pose().withPose {
                    translate((coreCx - 3.5f).toDouble(), (coreCy - legRadii[li] - 2.2f).toDouble(), 0.0)
                    scale(0.50f, 0.50f, 1f)
                    val tw = screenFont.width(legLines[li])
                    g.drawString(screenFont, legLines[li], -tw, 0, PanelTheme.TEXT_CAPTION, false)
                }
            }
        }

        val openCount = sectors.count { it.active }
        val coreHitR = rInner * 0.36f
        val coreHovered = pointerInsideViewport &&
            kotlin.math.hypot((mouseX - coreCx).toDouble(), (mouseY - coreCy).toDouble()) <= coreHitR
        val coreHv = motion.widgetHover("ov.hubCore", coreHovered)
        val badgeW = 30
        val badgeX = (coreCx - badgeW * 0.5f).roundToInt()
        val badgeY = (coreCy - 9f).roundToInt()
        PanelTheme.drawChamferedBox(
            g,
            badgeX,
            badgeY,
            badgeW,
            8,
            chamferBottomRight = 2,
            fillColor = PanelTheme.lerpArgb(PanelTheme.INK_CONSOLE, PanelTheme.ACCENT_ORANGE, coreHv)
        )
        g.pose().withPose {
            translate(coreCx.toDouble(), (badgeY + 2).toDouble(), 0.0)
            scale(0.54f, 0.54f, 1f)
            val tag = "PANELS"
            g.drawString(screenFont, tag, -screenFont.width(tag) / 2, 0, PanelTheme.TEXT_ON_DARK, false)
        }
        val countStr = "$openCount / ${sectors.size}"
        g.pose().withPose {
            translate(coreCx.toDouble(), (coreCy + 2f).toDouble(), 0.0)
            scale(0.95f, 0.95f, 1f)
            g.drawString(screenFont, countStr, -screenFont.width(countStr) / 2, 0, PanelTheme.TEXT_INK, false)
        }

        registerHitRegion(
            HitRegion(
                x = (coreCx - coreHitR).roundToInt(),
                y = (coreCy - coreHitR).roundToInt(),
                w = (coreHitR * 2f).roundToInt(),
                h = (coreHitR * 2f).roundToInt(),
                tooltipKey = "epiphy_surface2d.panel.overview.hubCollapseTip"
            ) {}
        )
        overviewPolarHandlers.add { clickMx, clickMy ->
            val coreDist = kotlin.math.hypot(clickMx - coreCx, clickMy - coreCy)
            if (coreDist <= coreHitR) {
                motion.triggerWidgetPress("ov.hubCenter")
                val allOpen = ovShowMetrics && ovShowPerf && ovShowSession && ovShowEnv && ovShowHealth && ovShowDomains
                if (allOpen) {
                    ovShowMetrics = true
                    ovShowPerf = true
                    ovShowSession = true
                    ovShowEnv = true
                    ovShowHealth = false
                    ovShowDomains = false
                } else {
                    ovShowMetrics = true
                    ovShowPerf = true
                    ovShowSession = true
                    ovShowEnv = true
                    ovShowHealth = true
                    ovShowDomains = true
                }
                true
            } else {
                val hitIdx = hitTestAnnularSector(clickMx, clickMy, dialCx, dialCy, rInner, rOuter + 2.5f, sectors.size, -90.0, 4.0)
                if (hitIdx in sectors.indices) {
                    motion.triggerWidgetPress("ov.sec.$hitIdx")
                    sectors[hitIdx].onToggle()
                    true
                } else {
                    false
                }
            }
        }

        ly += stageH + 8

        // 3. 下方宽幅承接区（Layer 2 视差 + 平滑高度展开/收起过渡）
        var bottomY = ly
        if (bottomCards.size == 1) {
            val only = bottomCards[0]
            drawAnimatedCardClipped(only, x + cardDx, ly + cardDy, w)
            bottomY = ly + only.animH
        } else if (bottomCards.size > 1) {
            if (w < 440) {
                var cy = ly
                for (card in bottomCards) {
                    drawAnimatedCardClipped(card, x + cardDx, cy + cardDy, w)
                    cy += card.animH + 8
                }
                bottomY = cy
            } else {
                val colGap = 10
                val leftW = (w - colGap) / 2
                val rightW = w - colGap - leftW
                val rightX = x + leftW + colGap
                var colY0 = ly
                var colY1 = ly
                for (card in bottomCards) {
                    if (colY0 <= colY1) {
                        drawAnimatedCardClipped(card, x + cardDx, colY0 + cardDy, leftW)
                        colY0 += card.animH + 8
                    } else {
                        drawAnimatedCardClipped(card, rightX + cardDx, colY1 + cardDy, rightW)
                        colY1 += card.animH + 8
                    }
                }
                bottomY = max(colY0, colY1)
            }
        }

        return max(bottomY - y + 10, viewportH - 16)
    }

    private fun renderOverviewMetricsCard(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        stats: List<dev.epiphy.api.panel.PanelOverviewStat>
    ) {
        val screenFont = this.font
        val shX = 1.2f - overviewParallaxX * 3.2f * overviewTiltWeight
        val shY = 1.8f - overviewParallaxY * 2.2f * overviewTiltWeight
        PanelTheme.drawEditorialSheet(
            g = g,
            x = x,
            y = y,
            w = w,
            h = 58,
            bgColor = PanelTheme.PAPER_CARD_TERMINAL,
            hatchOffsetShadow = true,
            shadowOffsetX = shX,
            shadowOffsetY = shY
        )
        g.drawString(screenFont, "// ${tr("epiphy_surface2d.panel.overview.statHeader")}", x + 10, y + 8, PanelTheme.TEXT_CAPTION, false)
        if (stats.isNotEmpty()) {
            val cellW = (w - 20) / stats.size
            for ((idx, st) in stats.withIndex()) {
                val cx = x + 10 + idx * cellW
                if (idx > 0) {
                    g.fill(cx - 4, y + 20, cx - 3, y + 50, PanelTheme.LINE_HAIRLINE)
                }
                val warn = runCatching { st.highlightWarnPredicate() }.getOrDefault(false)
                val valStr = runCatching { st.valueSupplier() }.getOrDefault("-")
                val numCol = if (warn) PanelTheme.ACCENT_ORANGE else PanelTheme.TEXT_INK
                g.pose().withPose {
                    translate(cx.toDouble(), (y + 20).toDouble(), 0.0)
                    scale(1.38f, 1.38f, 1f)
                    g.drawString(screenFont, valStr, 0, 0, numCol, false)
                }
                g.drawString(screenFont, ellipsize(tr(st.labelKey), cellW - 6), cx, y + 40, PanelTheme.TEXT_CAPTION, false)
            }
        }
    }

    private fun renderOverviewPerfCard(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        snap: OverviewRuntimeSampler.OverviewRuntimeSnapshot,
        mouseX: Int,
        mouseY: Int
    ) {
        val screenFont = this.font
        val perfCardH = 124
        val shX = 1.2f - overviewParallaxX * 3.2f * overviewTiltWeight
        val shY = 1.8f - overviewParallaxY * 2.2f * overviewTiltWeight
        PanelTheme.drawEditorialSheet(
            g = g,
            x = x,
            y = y,
            w = w,
            h = perfCardH,
            bgColor = PanelTheme.PAPER_CARD_TERMINAL,
            anchorColor = PanelTheme.ACCENT_SKY,
            shadowOffsetX = shX,
            shadowOffsetY = shY
        )
        g.drawString(screenFont, tr("epiphy_surface2d.panel.overview.perfCardTitle"), x + 10, y + 8, PanelTheme.TEXT_INK, false)

        val fpsText = tr("epiphy_surface2d.panel.overview.perfFps", snap.fps)
        val fpsCol = when {
            snap.fps in 1..24 -> PanelTheme.STATE_DANGER
            snap.fps in 25..44 -> PanelTheme.ACCENT_ORANGE
            else -> PanelTheme.STATE_OK
        }
        val fpsW = screenFont.width(fpsText)
        g.drawString(screenFont, fpsText, x + w - fpsW - 10, y + 8, fpsCol, false)

        val winOpts = intArrayOf(5, 15, 30)
        var winBtnX = x + w - fpsW - 16
        for (idx in winOpts.indices.reversed()) {
            val sec = winOpts[idx]
            val lbl = "${sec}s"
            val bw = screenFont.width(lbl) + 8
            winBtnX -= (bw + 3)
            val sel = overviewTimeWindowSec == sec
            val hov = mouseX in winBtnX until (winBtnX + bw) && mouseY in (y + 6) until (y + 18)
            val bg = when {
                sel -> PanelTheme.INK_CONSOLE
                hov -> PanelTheme.PAPER_SUBPANEL
                else -> PanelTheme.PAPER_MUTED_BLOCK
            }
            g.fill(winBtnX, y + 6, winBtnX + bw, y + 18, bg)
            if (sel) {
                g.fill(winBtnX, y + 17, winBtnX + bw, y + 18, PanelTheme.ACCENT_ORANGE)
            }
            g.drawString(screenFont, lbl, winBtnX + 4, y + 8, if (sel) PanelTheme.TEXT_ON_DARK else PanelTheme.TEXT_BODY, false)
            registerHitRegion(HitRegion(winBtnX, y + 6, bw, 12, widgetId = "ov.win.$sec") {
                overviewTimeWindowSec = sec
            })
        }

        val sparkX = x + 10
        val sparkY = y + 22
        val sparkW = w - 20
        val sparkH = 48
        g.fill(sparkX, sparkY, sparkX + sparkW, sparkY + sparkH, PanelTheme.PAPER_TOPO_CANVAS)
        PanelTheme.drawOutline(g, sparkX, sparkY, sparkW, sparkH, PanelTheme.LINE_HAIRLINE)

        val winCount = OverviewRuntimeSampler.sampleTimeWindow(
            windowMs = overviewTimeWindowSec * 1000L,
            nowMs = System.currentTimeMillis(),
            outMs = overviewPerfTimesScratch,
            outNormX = overviewPerfNormXScratch
        )
        PanelTheme.drawTimeSeriesPerformancePlot(
            g = g,
            font = screenFont,
            x = sparkX + 3,
            y = sparkY + 2,
            w = sparkW - 6,
            h = sparkH - 3,
            timesMs = overviewPerfTimesScratch,
            normXs = overviewPerfNormXScratch,
            count = winCount,
            maxScale = max(36.0f, snap.p95Ms * 1.45f),
            windowSec = overviewTimeWindowSec,
            mouseX = mouseX,
            mouseY = mouseY,
            p95Ms = snap.p95Ms
        )

        val p50Str = String.format(Locale.ROOT, "%.1f", snap.p50Ms)
        val p95Str = String.format(Locale.ROOT, "%.1f", snap.p95Ms)
        val maxStr = String.format(Locale.ROOT, "%.1f", snap.maxMs)
        val percentileText = tr("epiphy_surface2d.panel.overview.perfPercentiles", p50Str, p95Str, maxStr)
        g.drawString(screenFont, ellipsize(percentileText, w - 20), x + 10, y + 73, PanelTheme.TEXT_CAPTION, false)

        val heapPct = (snap.heapRatio * 100f).roundToInt()
        val heapLabel = tr("epiphy_surface2d.panel.overview.perfHeap", snap.heapUsedMb, snap.heapMaxMb, heapPct)
        val gcStr = String.format(Locale.ROOT, "%.1f", snap.gcRatePerMin)
        val gcText = tr("epiphy_surface2d.panel.overview.perfGcRate", gcStr)
        val gcW = screenFont.width(gcText)
        g.drawString(screenFont, ellipsize(heapLabel, w - gcW - 28), x + 10, y + 86, PanelTheme.TEXT_BODY, false)
        g.drawString(screenFont, gcText, x + w - gcW - 10, y + 86, PanelTheme.TEXT_CAPTION, false)

        val heapBarY = y + 97
        val heapBarW = w - 20
        g.fill(x + 10, heapBarY, x + 10 + heapBarW, heapBarY + 5, PanelTheme.PAPER_SUBPANEL)
        val heapFillW = (heapBarW * snap.heapRatio.coerceIn(0.02f, 1f)).roundToInt()
        val heapCol = if (snap.heapRatio > 0.85f) PanelTheme.ACCENT_ORANGE else PanelTheme.INK_CONSOLE
        g.fill(x + 10, heapBarY, x + 10 + heapFillW, heapBarY + 5, heapCol)

        val worldCountTxt = tr("epiphy_surface2d.panel.overview.perfWorldCounts", snap.loadedChunks, snap.entityCount)
        val tickOrPingTxt = when (snap.modeKind) {
            OverviewRuntimeSampler.SessionModeKind.SINGLEPLAYER -> if (snap.serverMspt >= 0f) {
                val msptStr = String.format(Locale.ROOT, "%.1f", snap.serverMspt)
                val tpsStr = String.format(Locale.ROOT, "%.1f", snap.serverTps)
                tr("epiphy_surface2d.panel.overview.perfServerSingle", msptStr, tpsStr)
            } else {
                ""
            }
            OverviewRuntimeSampler.SessionModeKind.MULTIPLAYER -> if (snap.multiplayerPingMs >= 0) {
                tr("epiphy_surface2d.panel.overview.perfPing", snap.multiplayerPingMs)
            } else {
                ""
            }
            OverviewRuntimeSampler.SessionModeKind.MENU -> tr("epiphy_surface2d.panel.overview.perfMenu")
        }
        val tpW = screenFont.width(tickOrPingTxt)
        g.drawString(screenFont, ellipsize(worldCountTxt, w - tpW - 28), x + 10, y + 108, PanelTheme.TEXT_CAPTION, false)
        if (tickOrPingTxt.isNotEmpty()) {
            g.drawString(screenFont, tickOrPingTxt, x + w - tpW - 10, y + 108, PanelTheme.TECH_NAVY, false)
        }
    }

    private fun renderOverviewSessionCard(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        snap: OverviewRuntimeSampler.OverviewRuntimeSnapshot,
        mouseX: Int,
        mouseY: Int
    ) {
        val screenFont = this.font
        val shX = 1.2f - overviewParallaxX * 3.2f * overviewTiltWeight
        val shY = 1.8f - overviewParallaxY * 2.2f * overviewTiltWeight
        PanelTheme.drawEditorialSheet(
            g, x, y, w, 76,
            bgColor = PanelTheme.PAPER_CARD_TERMINAL,
            anchorColor = PanelTheme.INK_CONSOLE,
            shadowOffsetX = shX,
            shadowOffsetY = shY
        )
        g.drawString(screenFont, tr("epiphy_surface2d.panel.overview.sessionCardTitle"), x + 10, y + 8, PanelTheme.TEXT_INK, false)
        val masked = OverviewRuntimeSampler.privacyMaskEnabled
        val maskLabel = tr(
            if (masked) "epiphy_surface2d.panel.overview.privacyMaskOn" else "epiphy_surface2d.panel.overview.privacyMaskOff"
        )
        val maskW = min(w / 2, screenFont.width(maskLabel) + 12)
        drawInteractiveChamferButton(
            g = g,
            id = "ov.privacyMask",
            label = ellipsize(maskLabel, maskW - 6),
            x = x + w - maskW - 8,
            y = y + 6,
            w = maskW,
            h = 15,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = masked,
            accentHighlight = masked,
            tooltipKey = "epiphy_surface2d.panel.overview.privacyMaskTip"
        ) {
            OverviewRuntimeSampler.togglePrivacyMask()
        }

        val mc = Minecraft.getInstance()
        val headX = x + 10
        val headY = y + 26
        val headSize = 28
        PanelTheme.drawOutline(g, headX - 1, headY - 1, headSize + 2, headSize + 2, PanelTheme.LINE_CARD_BORDER)
        if (masked) {
            g.fill(headX, headY, headX + headSize, headY + headSize, PanelTheme.PAPER_SUBPANEL)
            g.drawCenteredString(screenFont, "**", headX + headSize / 2, headY + (headSize - 8) / 2, PanelTheme.TEXT_MUTED)
        } else {
            val fallbackUuid = runCatching { UUID.fromString(snap.playerUuid) }.getOrElse { UUID(0L, 0L) }
            val skinLoc = mc.player?.skinTextureLocation ?: DefaultPlayerSkin.getDefaultSkin(fallbackUuid)
            PanelIndustrialWidgets.drawPlayerFaceWithAlpha(g, skinLoc, headX, headY, headSize, currentShellAlpha)
        }

        val infoX = headX + headSize + 8
        val infoMaxW = max(40, w - headSize - 28)
        val authKey = when (snap.authKind) {
            OverviewRuntimeSampler.AccountAuthKind.MICROSOFT_MSA -> "epiphy_surface2d.panel.overview.auth.msa"
            OverviewRuntimeSampler.AccountAuthKind.THIRD_PARTY_AUTHLIB -> "epiphy_surface2d.panel.overview.auth.thirdParty"
            OverviewRuntimeSampler.AccountAuthKind.OFFLINE -> "epiphy_surface2d.panel.overview.auth.offline"
            OverviewRuntimeSampler.AccountAuthKind.UNKNOWN -> "epiphy_surface2d.panel.overview.auth.unknown"
        }
        val authBadgeCol = when (snap.authKind) {
            OverviewRuntimeSampler.AccountAuthKind.MICROSOFT_MSA -> PanelTheme.AUTH_MSA_BADGE
            OverviewRuntimeSampler.AccountAuthKind.THIRD_PARTY_AUTHLIB -> PanelTheme.AUTH_THIRD_PARTY_BADGE
            OverviewRuntimeSampler.AccountAuthKind.OFFLINE -> PanelTheme.AUTH_OFFLINE_BADGE
            OverviewRuntimeSampler.AccountAuthKind.UNKNOWN -> PanelTheme.INK_CONSOLE
        }
        val authTxt = tr(authKey)
        val authBadgeW = screenFont.width(authTxt) + 10
        val nameMaxW = max(30, infoMaxW - authBadgeW - 6)
        g.drawString(screenFont, ellipsize(snap.playerName, nameMaxW), infoX, y + 26, PanelTheme.TEXT_INK, false)
        PanelTheme.drawChamferedBox(
            g = g,
            x = x + w - authBadgeW - 10,
            y = y + 24,
            w = authBadgeW,
            h = 12,
            chamferBottomRight = 3,
            fillColor = authBadgeCol
        )
        g.drawString(screenFont, authTxt, x + w - authBadgeW - 5, y + 26, PanelTheme.TEXT_ON_DARK, false)

        val modeTxt = when (snap.modeKind) {
            OverviewRuntimeSampler.SessionModeKind.SINGLEPLAYER -> "${tr("epiphy_surface2d.panel.overview.modeSingle")} · ${snap.serverLabel}"
            OverviewRuntimeSampler.SessionModeKind.MULTIPLAYER -> "${tr("epiphy_surface2d.panel.overview.modeMulti")} · ${snap.serverLabel}"
            OverviewRuntimeSampler.SessionModeKind.MENU -> tr("epiphy_surface2d.panel.overview.modeMenu")
        }
        g.drawString(screenFont, ellipsize(modeTxt, infoMaxW), infoX, y + 39, PanelTheme.TEXT_BODY, false)

        val coordsTxt = if (masked) {
            tr("epiphy_surface2d.panel.overview.coordsHidden")
        } else if (snap.modeKind == OverviewRuntimeSampler.SessionModeKind.MENU) {
            snap.dimensionId
        } else {
            tr("epiphy_surface2d.panel.overview.coordsFmt", snap.dimensionId, snap.posX, snap.posY, snap.posZ)
        }
        g.drawString(screenFont, ellipsize(coordsTxt, infoMaxW), infoX, y + 51, PanelTheme.TEXT_CAPTION, false)
    }

    private fun renderOverviewEnvCard(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        snap: OverviewRuntimeSampler.OverviewRuntimeSnapshot
    ) {
        val screenFont = this.font
        val shX = 1.2f - overviewParallaxX * 3.2f * overviewTiltWeight
        val shY = 1.8f - overviewParallaxY * 2.2f * overviewTiltWeight
        PanelTheme.drawEditorialSheet(
            g, x, y, w, 64,
            bgColor = PanelTheme.PAPER_CARD_TERMINAL,
            shadowOffsetX = shX,
            shadowOffsetY = shY
        )
        g.drawString(screenFont, tr("epiphy_surface2d.panel.overview.envCardTitle"), x + 10, y + 8, PanelTheme.TEXT_INK, false)
        val envLine1 = tr(
            "epiphy_surface2d.panel.overview.envSummary",
            snap.mcVersion,
            snap.forgeVersion,
            snap.kffVersion,
            snap.modCount,
            snap.guiScale
        )
        g.drawString(screenFont, ellipsize(envLine1, w - 20), x + 10, y + 22, PanelTheme.TEXT_BODY, false)
        val envLine2 = tr("epiphy_surface2d.panel.overview.envGpu", snap.gpuSummary, snap.glVersionSummary)
        g.drawString(screenFont, ellipsize(envLine2, w - 20), x + 10, y + 34, PanelTheme.TEXT_CAPTION, false)
        val shaderLine = when (snap.shaderState) {
            OverviewRuntimeSampler.ShaderPackState.NOT_INSTALLED -> tr("epiphy_surface2d.panel.overview.shaderNone")
            OverviewRuntimeSampler.ShaderPackState.INSTALLED_INACTIVE -> tr("epiphy_surface2d.panel.overview.shaderInactive", snap.shaderModLabel)
            OverviewRuntimeSampler.ShaderPackState.ACTIVE -> tr("epiphy_surface2d.panel.overview.shaderActive", snap.shaderModLabel)
        }
        val shaderCol = when (snap.shaderState) {
            OverviewRuntimeSampler.ShaderPackState.ACTIVE -> PanelTheme.ACCENT_ORANGE
            OverviewRuntimeSampler.ShaderPackState.INSTALLED_INACTIVE -> PanelTheme.TECH_NAVY
            OverviewRuntimeSampler.ShaderPackState.NOT_INSTALLED -> PanelTheme.TEXT_CAPTION
        }
        g.drawString(screenFont, ellipsize(shaderLine, w - 20), x + 10, y + 46, shaderCol, false)
    }

    private fun renderOverviewHealthCard(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        healthRows: List<PanelHealthRow>,
        failedChecks: Int,
        mouseX: Int,
        mouseY: Int
    ) {
        val screenFont = this.font
        val totalChecks = healthRows.size
        val passedChecks = totalChecks - failedChecks
        val hCardH = 44 + max(1, totalChecks) * 15
        PanelTheme.drawEditorialSheet(
            g = g,
            x = x,
            y = y,
            w = w,
            h = hCardH,
            bgColor = PanelTheme.PAPER_CARD_TERMINAL,
            anchorColor = if (failedChecks == 0) PanelTheme.INK_CONSOLE else PanelTheme.ACCENT_ORANGE
        )
        g.drawString(screenFont, tr("epiphy_surface2d.panel.overview.healthCardTitle"), x + 10, y + 8, PanelTheme.TEXT_INK, false)

        val recheckLbl = tr("epiphy_surface2d.panel.debug.runHealthBtn")
        val recheckW = min(w / 2, screenFont.width(recheckLbl) + 12)
        drawInteractiveChamferButton(
            g = g,
            id = "ov.recheck",
            label = ellipsize(recheckLbl, recheckW - 4),
            x = x + w - recheckW - 8,
            y = y + 6,
            w = recheckW,
            h = 15,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = false
        ) {
            viewModel.refreshDiagnostics()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.healthChecked")
        }

        val statusSummary = if (failedChecks == 0) {
            tr("epiphy_surface2d.panel.overview.healthAllPass", passedChecks, totalChecks)
        } else {
            tr("epiphy_surface2d.panel.overview.healthHasIssue", failedChecks)
        }
        val summaryCol = if (failedChecks == 0) PanelTheme.STATE_OK else PanelTheme.STATE_DANGER
        g.drawString(screenFont, ellipsize(statusSummary, w - 20), x + 10, y + 23, summaryCol, false)
        g.fill(x + 10, y + 34, x + w - 10, y + 35, PanelTheme.LINE_HAIRLINE)

        var checkY = y + 39
        for (hc in healthRows) {
            val dot = if (hc.passed) PanelTheme.STATE_OK else PanelTheme.STATE_DANGER
            PanelTheme.drawStatusDot(g, (x + 12).toFloat(), (checkY + 4).toFloat(), radius = 2.2f, color = dot)
            val label = ellipsize(formatHealthRowLabel(hc), w - 28)
            g.drawString(screenFont, label, x + 18, checkY, PanelTheme.TEXT_BODY, false)
            registerHitRegion(HitRegion(x + 8, checkY - 1, w - 16, 13, rawTooltipText = "${hc.groupId}.${hc.checkName}\n${hc.detail}") {})
            checkY += 15
        }
    }

    private fun renderOverviewDomainsCard(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        domains: List<dev.epiphy.api.panel.PanelDomainStatus>
    ) {
        val screenFont = this.font
        val domainCardH = 30 + max(1, domains.size) * 16
        PanelTheme.drawEditorialSheet(
            g = g,
            x = x,
            y = y,
            w = w,
            h = domainCardH,
            bgColor = PanelTheme.PAPER_CARD_TERMINAL
        )
        val domHeadTitle = "${tr("epiphy_surface2d.panel.overview.wiredCardTitle")} (${domains.size})"
        g.drawString(screenFont, ellipsize(domHeadTitle, w - 20), x + 10, y + 8, PanelTheme.TEXT_INK, false)
        g.fill(x + 10, y + 22, x + w - 10, y + 23, PanelTheme.LINE_HAIRLINE)
        var dy = y + 27
        for (dom in domains) {
            val stFb = runCatching { dom.statusSupplier() }.getOrElse { PanelActionFeedback(true, "") }
            val dotCol = if (stFb.ok) PanelTheme.STATE_OK else PanelTheme.ACCENT_ORANGE
            PanelTheme.drawStatusDot(g, (x + 12).toFloat(), (dy + 4).toFloat(), radius = 2.2f, color = dotCol)
            val stateStr = if (stFb.messageKey.isEmpty()) "" else tr(stFb.messageKey, *stFb.args.toTypedArray())
            val stateW = screenFont.width(stateStr)
            g.drawString(screenFont, ellipsize(tr(dom.titleKey), w - stateW - 30), x + 18, dy, PanelTheme.TEXT_BODY, false)
            g.drawString(screenFont, stateStr, x + w - stateW - 10, dy, PanelTheme.TEXT_CAPTION, false)
            dy += 16
        }
    }

    private fun renderRightStudioDock(
        g: GuiGraphics,
        sx: Int,
        sy: Int,
        sw: Int,
        sh: Int,
        mouseX: Int,
        mouseY: Int
    ) {
        val screenFont = this.font
        val dockAnim = motion.toggleProgress("studio.dock", studioDockExpanded)
        val handleW = 16
        val handleH = 74
        val handleY = sy + PanelTheme.TOP_BAR_HEIGHT + 16
        val canHangOutside = (sx + sw + handleW + 2) <= this.width
        val handleX = if (canHangOutside) (sx + sw) else (sx + sw - handleW)

        val fullDrawerW = 166
        val drawerW = (fullDrawerW * dockAnim).roundToInt()
        val targets = ControlPanelRegistry.snapshotStudioTargetsSorted()
        val visibleTargets = targets.take(6)
        val drawerH = (56 + visibleTargets.size * 19).coerceAtMost(max(92, sh - PanelTheme.TOP_BAR_HEIGHT - PanelTheme.FOOTER_HEIGHT - 24))
        val hangDrawerOutside = (sx + sw + handleW + fullDrawerW + 6) <= this.width
        val drawerX = if (hangDrawerOutside) {
            sx + sw + handleW
        } else {
            sx + sw - drawerW - (if (canHangOutside) 0 else handleW)
        }

        g.pose().withPose {
            translate(0.0, 0.0, 220.0)

            val handleHover = mouseX in handleX until (handleX + handleW) && mouseY in handleY until (handleY + handleH)
            val handleBg = if (studioDockExpanded || handleHover) PanelTheme.INK_CONSOLE_HOVER else PanelTheme.INK_CONSOLE
            PanelTheme.drawChamferedBox(
                g = g,
                x = handleX,
                y = handleY,
                w = handleW,
                h = handleH,
                chamferBottomRight = 4,
                fillColor = handleBg,
                outlineColor = if (studioDockExpanded) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_SHELL_OUTER
            )
            g.fill(handleX + 2, handleY + 4, handleX + handleW - 2, handleY + 6, PanelTheme.ACCENT_ORANGE)
            val tagLetters = arrayOf("S", "T", "D", if (studioDockExpanded) "<" else ">")
            for (idx in tagLetters.indices) {
                g.drawCenteredString(screenFont, tagLetters[idx], handleX + handleW / 2, handleY + 13 + idx * 14, PanelTheme.TEXT_ON_DARK)
            }
            registerHitRegion(
                HitRegion(
                    x = handleX,
                    y = handleY,
                    w = handleW,
                    h = handleH,
                    widgetId = "studio.dockToggle",
                    tooltipKey = "epiphy_surface2d.panel.overview.openStudioTip"
                ) {
                    studioDockExpanded = !studioDockExpanded
                }
            )

            if (drawerW >= 24 && dockAnim > 0.05f) {
                scissorStack.pushRect(g, drawerX, handleY, drawerW, drawerH)
                try {
                    PanelTheme.drawChamferedBox(
                        g = g,
                        x = drawerX,
                        y = handleY,
                        w = drawerW,
                        h = drawerH,
                        chamferBottomRight = 6,
                        fillColor = PanelTheme.PAPER_CARD,
                        outlineColor = PanelTheme.INK_CONSOLE
                    )
                    g.fill(drawerX, handleY, drawerX + min(42, drawerW), handleY + 3, PanelTheme.ACCENT_ORANGE)
                    g.drawString(screenFont, "EPIPHY STUDIO", drawerX + 8, handleY + 8, PanelTheme.TEXT_INK, false)

                    val mainBtnW = drawerW - 16
                    if (mainBtnW >= 40) {
                        drawInteractiveChamferButton(
                            g = g,
                            id = "dock.openStudio",
                            label = ellipsize(tr("epiphy_surface2d.panel.overview.openStudioBtn"), mainBtnW - 6),
                            x = drawerX + 8,
                            y = handleY + 22,
                            w = mainBtnW,
                            h = 19,
                            mouseX = mouseX,
                            mouseY = mouseY,
                            primary = true,
                            accentHighlight = true
                        ) {
                            val studio = EpiphyPanelHostBridge.createStudioScreenOrNull(this@EpiphyControlPanelScreen, null)
                            if (studio != null) {
                                this@EpiphyControlPanelScreen.minecraft?.setScreen(studio)
                            }
                        }

                        var ty = handleY + 46
                        for (tgt in visibleTargets) {
                            val btnH = 17
                            val lbl = ellipsize(tgt.targetId, mainBtnW - 8)
                            drawInteractiveChamferButton(
                                g = g,
                                id = "dock.tgt.${tgt.targetId}",
                                label = lbl,
                                x = drawerX + 8,
                                y = ty,
                                w = mainBtnW,
                                h = btnH,
                                mouseX = mouseX,
                                mouseY = mouseY,
                                primary = false
                            ) {
                                val studio = EpiphyPanelHostBridge.createStudioScreenOrNull(this@EpiphyControlPanelScreen, tgt.targetId)
                                if (studio != null) {
                                    this@EpiphyControlPanelScreen.minecraft?.setScreen(studio)
                                }
                            }
                            ty += btnH + 2
                        }
                    }
                } finally {
                    g.flush()
                    scissorStack.pop(g)
                }
            }
            g.flush()
        }
    }

    // =========================================================================
    // 页签 2：组件设置（动态渲染各模块注册的 PanelSectionContributor）
    // =========================================================================

    private fun renderModuleSettingsPage(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        mouseX: Int,
        mouseY: Int
    ): Int {
        var cy = y
        val sections = viewModel.activeSections
        if (sections.isEmpty()) {
            g.drawString(this.font, tr("epiphy_surface2d.panel.controls.empty"), x, cy + 12, PanelTheme.TEXT_BODY, false)
            return 60
        }

        val activeSec = viewModel.currentSection() ?: sections.first()
        val allControls = activeSec.buildControls()
        val statBadges = allControls.filterIsInstance<PanelControlItem.StatBadge>()
        val editableControls = allControls.filter { it !is PanelControlItem.StatBadge && it !is PanelControlItem.ActionTrigger }
        val actionControls = allControls.filterIsInstance<PanelControlItem.ActionTrigger>()

        g.drawString(this.font, "// CONFIG", x, cy, PanelTheme.TEXT_CAPTION, false)
        cy += 12

        val segW = min(w, max(190, sections.size * 116))
        val selectedSecIdx = sections.indexOfFirst { it.sectionId.equals(activeSec.sectionId, ignoreCase = true) }.coerceAtLeast(0)
        val sectionLabels = sections.map { sec ->
            val shortKey = dev.epiphy.api.panel.ControlPanelRegistry.resolveModuleShortLabelKey(sec.moduleId)
            if (shortKey != null) tr(shortKey) else tr(sec.titleKey)
        }
        renderSegmentedSelector(
            g = g,
            controlId = "controls.moduleSeg",
            x = x,
            y = cy,
            w = segW,
            h = 22,
            labels = sectionLabels,
            selectedIndex = selectedSecIdx,
            enabled = true,
            mouseX = mouseX,
            mouseY = mouseY
        ) { nextIdx ->
            val target = sections.getOrNull(nextIdx)
            if (target != null && !target.sectionId.equals(activeSec.sectionId, ignoreCase = true)) {
                viewModel.selectSection(target.sectionId)
                targetScrollY = 0.0
                motion.snapScrollTo(0.0)
                motion.triggerSubViewTransition(direction = if (nextIdx >= selectedSecIdx) 1 else -1)
            }
        }

        if (statBadges.isNotEmpty() && w - segW > 110) {
            var rx = x + w
            for (badge in statBadges.asReversed()) {
                val txt = "${tr(badge.labelKey)}: ${badge.valueSupplier()}"
                val tw = this.font.width(txt) + 12
                rx -= tw
                if (rx <= x + segW + 8) break
                PanelTheme.drawChamferedBox(
                    g = g,
                    x = rx,
                    y = cy + 2,
                    w = tw,
                    h = 18,
                    chamferBottomRight = 4,
                    fillColor = PanelTheme.PAPER_CARD,
                    outlineColor = PanelTheme.LINE_CARD_BORDER
                )
                g.drawString(this.font, txt, rx + 6, cy + 6, PanelTheme.TEXT_BODY, false)
                registerHitRegion(HitRegion(rx, cy + 2, tw, 18, tooltipKey = badge.tooltipKey) {})
                rx -= 6
            }
        }
        cy += 28

        // 子模块内容区应用局部机械滑入 + 柔和淡入 + 逐行错峰微落，消除切大类时的硬闪秒切
        val subSlideX = motion.currentSubViewSlideX().roundToInt()
        val subReveal = motion.currentSubViewReveal().coerceIn(0.18f, 1f)
        val bodyX = x + subSlideX
        val applySubFade = subReveal < 0.995f
        if (applySubFade) {
            g.flush()
            RenderSystem.setShaderColor(1f, 1f, 1f, currentShellAlpha * subReveal)
        }
        try {
            val subKey = activeSec.subtitleKey
            if (subKey.isNotEmpty()) {
                g.drawString(this.font, ellipsize(tr(subKey), w), bodyX, cy, PanelTheme.TEXT_CAPTION, false)
                cy += 14
            }

            val rowHeight = 36
            val sheetH = max(44, editableControls.size * rowHeight + 12)
            val focusAmt = motion.focusHighlightAmount("controls.card")
            val cardBorder = PanelTheme.lerpArgb(PanelTheme.LINE_CARD_BORDER, PanelTheme.ACCENT_ORANGE, focusAmt)
            PanelTheme.drawEditorialSheet(
                g = g,
                x = bodyX,
                y = cy,
                w = w,
                h = sheetH,
                borderColor = cardBorder,
                anchorColor = PanelTheme.lerpArgb(PanelTheme.INK_CONSOLE, PanelTheme.ACCENT_ORANGE, focusAmt)
            )

            val locked = viewModel.isReadOnlyLocked
            var rowY = cy + 6
            for ((idx, item) in editableControls.withIndex()) {
                val stagger = motion.cardStaggerOffsetY(idx.coerceAtMost(5)).roundToInt()
                if (idx > 0) {
                    g.fill(bodyX + 12, rowY + stagger, bodyX + w - 12, rowY + stagger + 1, PanelTheme.LINE_HAIRLINE)
                }
                renderSettingRow(g, bodyX + 12, rowY + stagger, w - 24, rowHeight, item, locked, mouseX, mouseY)
                rowY += rowHeight
            }
            cy += sheetH + 12

            if (actionControls.isNotEmpty()) {
                renderSectionDividerWithHatch(g, bodyX, cy, w, tr("epiphy_surface2d.panel.controls.actionsHeader"))
                cy += 15
                for ((aIdx, act) in actionControls.withIndex()) {
                    val stagger = motion.cardStaggerOffsetY((editableControls.size + aIdx).coerceAtMost(6)).roundToInt()
                    val pendingConfirm = viewModel.pendingDangerousAction?.takeIf { it.actionId == act.id }
                    val ah = if (pendingConfirm != null) 38 else 30
                    PanelTheme.drawChamferedBox(
                        g = g,
                        x = bodyX,
                        y = cy + stagger,
                        w = w,
                        h = ah,
                        chamferBottomRight = 4,
                        fillColor = PanelTheme.PAPER_CARD,
                        outlineColor = if (pendingConfirm != null) PanelTheme.STATE_DANGER else PanelTheme.LINE_CARD_BORDER
                    )
                    if (pendingConfirm != null) {
                        val confirmLabel = tr("epiphy_surface2d.panel.confirm.proceedBtn")
                        val abortLabel = tr("epiphy_surface2d.panel.confirm.abortBtn")
                        val confirmW = max(56, this.font.width(confirmLabel) + 14)
                        val abortW = max(44, this.font.width(abortLabel) + 12)
                        val rightButtonsW = confirmW + abortW + 6
                        val maxLabelW = max(60, w - rightButtonsW - 28)
                        val promptText = tr(pendingConfirm.promptKey, *pendingConfirm.promptArgs.toTypedArray())
                        g.drawString(this.font, ellipsize(tr(act.labelKey), maxLabelW), bodyX + 12, cy + stagger + 5, PanelTheme.STATE_DANGER, false)
                        g.drawString(this.font, ellipsize(promptText, maxLabelW), bodyX + 12, cy + stagger + 19, PanelTheme.TEXT_INK, false)

                        val abortX = bodyX + w - abortW - 10
                        val confirmX = abortX - confirmW - 6
                        drawInteractiveChamferButton(
                            g = g,
                            id = "act.confirm.${act.id}",
                            label = confirmLabel,
                            x = confirmX,
                            y = cy + stagger + (ah - 20) / 2,
                            w = confirmW,
                            h = 20,
                            mouseX = mouseX,
                            mouseY = mouseY,
                            primary = true,
                            dangerStyle = true,
                            enabled = !locked
                        ) {
                            viewModel.triggerOrConfirmAction(act.id, act.dangerous, act.confirmPromptSupplier) {
                                act.onInvoke()
                            }
                        }
                        drawInteractiveChamferButton(
                            g = g,
                            id = "act.abort.${act.id}",
                            label = abortLabel,
                            x = abortX,
                            y = cy + stagger + (ah - 20) / 2,
                            w = abortW,
                            h = 20,
                            mouseX = mouseX,
                            mouseY = mouseY,
                            primary = false,
                            enabled = true
                        ) {
                            viewModel.cancelDangerousConfirmation()
                        }
                    } else {
                        val descLine = resolveInlineDesc(act.labelKey, act.tooltipKey)
                        val btnText = tr(act.buttonLabelKey)
                        val btnW = max(72, this.font.width(btnText) + 20)
                        val maxLabelW = w - btnW - 28
                        if (descLine != null) {
                            g.drawString(this.font, ellipsize(tr(act.labelKey), maxLabelW), bodyX + 12, cy + stagger + 5, PanelTheme.TEXT_INK, false)
                            g.drawString(this.font, ellipsize(descLine, maxLabelW), bodyX + 12, cy + stagger + 17, PanelTheme.TEXT_CAPTION, false)
                        } else {
                            g.drawString(this.font, ellipsize(tr(act.labelKey), maxLabelW), bodyX + 12, cy + stagger + 11, PanelTheme.TEXT_INK, false)
                        }

                        drawInteractiveChamferButton(
                            g = g,
                            id = "act.${act.id}",
                            label = btnText,
                            x = bodyX + w - btnW - 10,
                            y = cy + stagger + 5,
                            w = btnW,
                            h = 20,
                            mouseX = mouseX,
                            mouseY = mouseY,
                            primary = !act.dangerous,
                            dangerStyle = act.dangerous,
                            enabled = !locked,
                            tooltipKey = act.tooltipKey
                        ) {
                            viewModel.triggerOrConfirmAction(act.id, act.dangerous, act.confirmPromptSupplier) {
                                act.onInvoke()
                            }
                        }
                    }
                    cy += ah + 6
                }
            }
        } finally {
            if (applySubFade) {
                g.flush()
                RenderSystem.setShaderColor(1f, 1f, 1f, currentShellAlpha)
            }
        }

        return cy - y + 10
    }

    private fun renderSettingRow(
        g: GuiGraphics,
        rx: Int,
        ry: Int,
        rw: Int,
        rh: Int,
        item: PanelControlItem,
        locked: Boolean,
        mouseX: Int,
        mouseY: Int
    ) {
        val inlineDesc = resolveInlineDesc(item.labelKey, item.tooltipKey)
        val rowHovered = mouseX >= rx - 8 && mouseX < rx + rw + 8 && mouseY >= ry && mouseY < ry + rh
        val snapHv = motion.widgetSnapHover("cfg.row.${item.id}", rowHovered)
        if (snapHv > 0.02f) {
            g.fill(rx - 8, ry + 1, rx + rw + 8, ry + rh - 1, PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_SUBPANEL, snapHv * 0.35f))
        }
        val textShiftX = drawSnapDropBar(
            g = g,
            barX = rx - 8,
            barY = ry + 3,
            barMaxH = rh - 6,
            snapProgress = snapHv,
            selected = false,
            hoverColor = PanelTheme.ACCENT_ORANGE,
            maxShiftPx = 4f
        )

        when (item) {
            is PanelControlItem.Toggle -> {
                val maxTextW = rw - 56 - textShiftX
                drawTitleWithSubDesc(g, rx + textShiftX, ry, rh, maxTextW, tr(item.labelKey), inlineDesc)
                val curVal = item.getter()
                val swW = 36
                val swH = 16
                renderAnimatedRectToggle(
                    g = g,
                    controlId = item.id,
                    x = rx + rw - swW,
                    y = ry + (rh - swH) / 2,
                    w = swW,
                    h = swH,
                    value = curVal,
                    enabled = !locked,
                    tooltipKey = item.tooltipKey,
                    mouseX = mouseX,
                    mouseY = mouseY
                ) {
                    if (viewModel.markDraftMutated()) {
                        item.setter(!curVal)
                    }
                }
            }

            is PanelControlItem.Choice -> {
                val segW = min(rw / 2 + 24, max(136, item.options.size * 42))
                val maxTextW = rw - segW - 12 - textShiftX
                drawTitleWithSubDesc(g, rx + textShiftX, ry, rh, maxTextW, tr(item.labelKey), inlineDesc)
                val curId = item.getter()
                val selIdx = item.options.indexOfFirst { it.optionId.equals(curId, ignoreCase = true) }.coerceAtLeast(0)
                val labels = item.options.map { tr(it.labelKey) }
                val fitsInline = item.options.size <= 3 && labels.all { this.font.width(it) + 10 <= segW / max(1, item.options.size) }
                val ctrlX = rx + rw - segW
                val ctrlY = ry + (rh - 20) / 2
                if (fitsInline) {
                    renderSegmentedSelector(
                        g = g,
                        controlId = item.id,
                        x = ctrlX,
                        y = ctrlY,
                        w = segW,
                        h = 20,
                        labels = labels,
                        selectedIndex = selIdx,
                        enabled = !locked,
                        tooltipKey = item.tooltipKey,
                        mouseX = mouseX,
                        mouseY = mouseY
                    ) { nextIdx ->
                        val chosen = item.options.getOrNull(nextIdx)
                        if (chosen != null && viewModel.markDraftMutated()) {
                            item.setter(chosen.optionId)
                        }
                    }
                } else {
                    val activeLbl = labels.getOrNull(selIdx) ?: curId
                    drawInteractiveChamferButton(
                        g = g,
                        id = "cfg.dd.${item.id}",
                        label = "${ellipsize(activeLbl, max(24, segW - 22))} ▾",
                        x = ctrlX,
                        y = ctrlY,
                        w = segW,
                        h = 20,
                        mouseX = mouseX,
                        mouseY = mouseY,
                        primary = false,
                        enabled = !locked && item.options.isNotEmpty(),
                        tooltipKey = item.tooltipKey
                    ) {
                        val pairs = item.options.map { it.optionId to tr(it.labelKey) }
                        activeControlDropdown = PanelIndustrialWidgets.PanelDropdownOverlay(
                            anchorX = ctrlX,
                            anchorY = ctrlY + 2,
                            anchorW = segW,
                            options = pairs,
                            selectedId = curId,
                            onSelect = { chosen ->
                                if (viewModel.markDraftMutated()) {
                                    item.setter(chosen)
                                }
                                activeControlDropdown = null
                            },
                            onDismiss = { activeControlDropdown = null }
                        )
                    }
                }
            }

            is PanelControlItem.RangeNumber -> {
                val sliderTotalW = min(170, rw / 2)
                val maxTextW = rw - sliderTotalW - 12 - textShiftX
                drawTitleWithSubDesc(g, rx + textShiftX, ry, rh, maxTextW, tr(item.labelKey), inlineDesc)

                val curVal = item.getter().coerceIn(item.min, item.max)
                val fmt = "%.${item.decimals.coerceIn(0, 3)}f"
                val valStr = String.format(Locale.ROOT, fmt, curVal) +
                    (if (item.unitSuffix.isEmpty()) "" else " ${item.unitSuffix}")
                val valW = max(44, this.font.width(valStr) + 6)
                val barW = max(56, sliderTotalW - valW - 6)

                renderPrecisionSlider(
                    g = g,
                    sliderId = item.id,
                    x = rx + rw - sliderTotalW,
                    y = ry + (rh - 6) / 2,
                    w = barW,
                    value = curVal,
                    minVal = item.min,
                    maxVal = item.max,
                    stepVal = item.step,
                    enabled = !locked,
                    valueText = valStr,
                    tooltipKey = item.tooltipKey,
                    onValueChange = { next ->
                        if (viewModel.markDraftMutated()) {
                            item.setter(next)
                        }
                    }
                )
            }

            else -> Unit
        }
    }

    // =========================================================================
    // 页签 3：注入与织入拓扑（四视图分离：清单列表 | 整体结构全景 | 单点聚焦链 | 来源 Mod 足迹 + 导航面包屑）
    // =========================================================================

    private fun navigateToTopologyPivot(link: PanelTopologyPivotLink) {
        if (viewModel.navigateToPivot(link)) {
            graphCamera.snapReset()
            motion.triggerSubViewTransition(direction = 1)
        }
    }

    private fun renderTopologyPage(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        mouseX: Int,
        mouseY: Int
    ): Int {
        val providers = viewModel.activeTopologyProviders
        if (providers.isEmpty()) {
            g.drawString(this.font, tr("epiphy_surface2d.panel.eom.emptyTargets"), x + 4, y + 12, PanelTheme.TEXT_BODY, false)
            return h
        }

        val activeProvider = viewModel.currentTopologyProvider() ?: providers.first()
        val topH = 22

        // 1. 顶部工具栏：右侧固定分组框（刷新 | 附加导出 | 复制 JSON，不支持时置灰防位移）-> 左侧数据源与视图分段器
        val copyLabel = tr("epiphy_surface2d.panel.eom.copyJsonBtn")
        val copyW = this.font.width(copyLabel) + 12
        val extraAct = activeProvider.toolbarActions().firstOrNull()
        val extraLabel = if (extraAct != null) tr(extraAct.labelKey) else tr("epiphy_surface2d.panel.topo.extraPlaceholderBtn")
        val extraW = this.font.width(extraLabel) + 12
        val refreshLabel = tr("epiphy_surface2d.panel.eom.refreshBtn")
        val refreshW = this.font.width(refreshLabel) + 12

        val groupTotalW = refreshW + 3 + extraW + 3 + copyW + 6
        val groupX = x + w - groupTotalW
        PanelTheme.drawChamferedBox(
            g = g,
            x = groupX,
            y = y,
            w = groupTotalW,
            h = topH,
            chamferBottomRight = 4,
            fillColor = PanelTheme.PAPER_CARD,
            outlineColor = PanelTheme.LINE_CARD_BORDER
        )
        var grpCursor = groupX + 3
        drawInteractiveChamferButton(g, "topo.refresh", refreshLabel, grpCursor, y + 2, refreshW, 18, mouseX, mouseY, primary = false) {
            viewModel.refreshTopologyProviders()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.eomRefreshed")
        }
        grpCursor += refreshW + 3
        drawInteractiveChamferButton(
            g = g,
            id = "topo.tb.extra",
            label = extraLabel,
            x = grpCursor,
            y = y + 2,
            w = extraW,
            h = 18,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = false,
            enabled = extraAct != null,
            tooltipKey = extraAct?.tooltipKey
        ) {
            if (extraAct != null) {
                val fb = runCatching { extraAct.onInvoke() }.getOrElse {
                    PanelActionFeedback(false, "epiphy_surface2d.panel.toast.actionFailed")
                }
                viewModel.postFeedback(fb)
            }
        }
        grpCursor += extraW + 3
        drawInteractiveChamferButton(
            g = g,
            id = "topo.copy",
            label = copyLabel,
            x = grpCursor,
            y = y + 2,
            w = copyW,
            h = 18,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = false,
            enabled = activeProvider.supportsClipboardExport
        ) {
            val txt = activeProvider.exportClipboardText().orEmpty()
            Minecraft.getInstance().keyboardHandler.clipboard = txt
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.copiedClipboard")
        }
        val rightCursor = groupX - 6

        // 左侧数据源分段器
        val selProvIdx = providers.indexOfFirst { it.providerId == activeProvider.providerId }.coerceAtLeast(0)
        val provSegW = min(max(96, providers.size * 86), max(96, (rightCursor - x) / 2))
        renderSegmentedSelector(
            g = g,
            controlId = "topo.providers",
            x = x,
            y = y,
            w = provSegW,
            h = topH,
            labels = providers.map { tr(it.tabLabelKey) },
            selectedIndex = selProvIdx,
            enabled = true,
            mouseX = mouseX,
            mouseY = mouseY
        ) { idx ->
            viewModel.selectTopologyProviderByIndex(idx)
            topologyListScrollY = 0.0
            graphCamera.snapReset()
            motion.triggerSubViewTransition(direction = 1)
        }

        // 一级视图模式分段器：[清单列表] | [整体结构] | [单点聚焦链]
        val viewSegX = x + provSegW + 6
        val viewSegW = min(max(138, rightCursor - viewSegX), 216)
        val modeIdx = when (viewModel.topologyViewMode) {
            PanelTopologyViewMode.LIST_LEDGER -> 0
            PanelTopologyViewMode.GLOBAL_GRAPH -> 1
            PanelTopologyViewMode.FOCUSED_CHAIN, PanelTopologyViewMode.MOD_FOOTPRINT -> 2
        }
        if (rightCursor - viewSegX >= 96) {
            renderSegmentedSelector(
                g = g,
                controlId = "topo.viewMode",
                x = viewSegX,
                y = y,
                w = viewSegW,
                h = topH,
                labels = listOf(
                    tr("epiphy_surface2d.panel.topo.mode.list"),
                    tr("epiphy_surface2d.panel.topo.mode.global"),
                    tr("epiphy_surface2d.panel.topo.mode.chain")
                ),
                selectedIndex = modeIdx,
                enabled = true,
                mouseX = mouseX,
                mouseY = mouseY
            ) { idx ->
                val targetMode = when (idx) {
                    0 -> PanelTopologyViewMode.LIST_LEDGER
                    1 -> PanelTopologyViewMode.GLOBAL_GRAPH
                    else -> PanelTopologyViewMode.FOCUSED_CHAIN
                }
                if (viewModel.topologyViewMode != targetMode) {
                    viewModel.setTopologyViewMode(targetMode)
                    graphCamera.snapReset()
                    motion.triggerSubViewTransition(direction = if (idx >= modeIdx) 1 else -1)
                } else if (targetMode == PanelTopologyViewMode.GLOBAL_GRAPH) {
                    graphCamera.snapReset()
                }
            }
        }

        // 2. 次级面包屑与上下文工具条（[← 返回] + 路径指示 + 搜索框 / 相邻目标切换 / 适应画布）
        val breadY = y + topH + 5
        val breadH = 20
        var breadLeft = x
        val canBack = viewModel.canNavigateBack()
        val backLabel = tr("epiphy_surface2d.panel.topo.backBtn")
        val backW = this.font.width(backLabel) + 12
        drawInteractiveChamferButton(
            g = g,
            id = "topo.back",
            label = backLabel,
            x = breadLeft,
            y = breadY,
            w = backW,
            h = breadH,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = false,
            accentHighlight = canBack,
            enabled = canBack
        ) {
            if (viewModel.navigateBack()) {
                graphCamera.snapReset()
                motion.triggerSubViewTransition(direction = -1)
            }
        }
        breadLeft += backW + 6

        var breadRight = x + w
        val curViewMode = viewModel.topologyViewMode
        if (curViewMode == PanelTopologyViewMode.LIST_LEDGER) {
            val searchW = min(230, max(96, breadRight - breadLeft - 60))
            val searchX = breadRight - searchW
            PanelTheme.drawChamferedBox(
                g = g,
                x = searchX,
                y = breadY,
                w = searchW,
                h = breadH,
                chamferBottomRight = 4,
                fillColor = PanelTheme.PAPER_INPUT,
                outlineColor = if (searchInputFocused) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER
            )
            val query = viewModel.topologyFilterQuery
            val cursor = if (searchInputFocused && ((System.currentTimeMillis() / 500L) % 2L == 0L)) "|" else ""
            val shown = if (query.isEmpty() && !searchInputFocused) {
                ellipsize(tr("epiphy_surface2d.panel.eom.searchPlaceholder"), searchW - 12)
            } else {
                ellipsize(query + cursor, searchW - 12)
            }
            val txtCol = if (query.isEmpty() && !searchInputFocused) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_INK
            g.drawString(this.font, shown, searchX + 6, breadY + 6, txtCol, false)
            registerHitRegion(HitRegion(searchX, breadY, searchW, breadH) { searchInputFocused = true })
            breadRight = searchX - 8
        } else if (curViewMode == PanelTopologyViewMode.FOCUSED_CHAIN) {
            val btnW = 20
            breadRight -= btnW
            drawInteractiveChamferButton(g, "topo.nextTgt", "▸", breadRight, breadY, btnW, breadH, mouseX, mouseY, primary = false) {
                viewModel.selectAdjacentTarget(1)
                motion.triggerSubViewTransition(direction = 1)
            }
            breadRight -= (btnW + 3)
            drawInteractiveChamferButton(g, "topo.prevTgt", "◂", breadRight, breadY, btnW, breadH, mouseX, mouseY, primary = false) {
                viewModel.selectAdjacentTarget(-1)
                motion.triggerSubViewTransition(direction = -1)
            }
            breadRight -= 8
        }

        val activeGraphPreview = if (curViewMode != PanelTopologyViewMode.LIST_LEDGER) viewModel.buildActiveTopologyGraph() else null
        if (activeGraphPreview != null && activeGraphPreview.interactiveCamera) {
            val hiddenCnt = graphCamera.hiddenCount()
            if (hiddenCnt > 0) {
                val resLabel = tr("epiphy_surface2d.panel.topo.restoreHiddenBtn", hiddenCnt)
                val resW = this.font.width(resLabel) + 12
                breadRight -= resW
                drawInteractiveChamferButton(g, "topo.restoreHidden", resLabel, breadRight, breadY, resW, breadH, mouseX, mouseY, primary = true) {
                    graphCamera.restoreHiddenNodes()
                }
                breadRight -= 6
            }
        }

        // 面包屑定位文本
        val modeTitle = when (curViewMode) {
            PanelTopologyViewMode.LIST_LEDGER -> tr("epiphy_surface2d.panel.topo.mode.list")
            PanelTopologyViewMode.GLOBAL_GRAPH -> tr("epiphy_surface2d.panel.topo.mode.global")
            PanelTopologyViewMode.FOCUSED_CHAIN -> tr("epiphy_surface2d.panel.topo.mode.chain")
            PanelTopologyViewMode.MOD_FOOTPRINT -> tr("epiphy_surface2d.panel.topo.mode.footprint")
        }
        val detailEntity = when (curViewMode) {
            PanelTopologyViewMode.FOCUSED_CHAIN -> viewModel.selectedTopologyTargetId?.removePrefix("minecraft.").orEmpty()
            PanelTopologyViewMode.MOD_FOOTPRINT -> viewModel.selectedTopologyModId.orEmpty()
            else -> ""
        }
        val breadText = if (detailEntity.isNotEmpty()) "$modeTitle  ▸  $detailEntity" else modeTitle
        if (breadRight > breadLeft + 24) {
            g.drawString(this.font, ellipsize(breadText, breadRight - breadLeft), breadLeft, breadY + 6, PanelTheme.TEXT_BODY, false)
        }

        // 3. 主体区：「全宽清单表」或「左侧阻尼可收起抽屉 + 边缘一体把手 + 右侧拓扑画布 + 统一规格可展开检视器」
        val bodyY = breadY + breadH + 5
        val bodyH = max(84, h - (bodyY - y))

        if (curViewMode == PanelTopologyViewMode.LIST_LEDGER) {
            renderTopologyLedgerTable(g, x, bodyY, w, bodyH, mouseX, mouseY)
            return h
        }

        // 左侧一体化可收起目标抽屉：展开时顶栏内置收起键，收起时化为左缘 16px 全高工业侧条（点击整条即可展开）
        val maxDrawerW = min(196, max(138, (w * 0.27f).roundToInt()))
        val drawerOpen = motion.currentTopoDrawerOpen()
        val collapsedStripW = 16
        val occupiedLeftW = collapsedStripW + ((maxDrawerW - collapsedStripW) * drawerOpen).roundToInt()
        val graphAreaX = x + occupiedLeftW + 5
        val graphAreaW = max(140, x + w - graphAreaX)

        if (drawerOpen > 0.06f) {
            val drawW = max(collapsedStripW, occupiedLeftW)
            scissorStack.pushRect(g, x, bodyY, drawW, bodyH)
            try {
                val slideOffset = drawW - maxDrawerW
                renderTopologySideDrawer(g, x + slideOffset, bodyY, maxDrawerW, bodyH, mouseX, mouseY)
            } finally {
                scissorStack.pop(g)
            }
        } else {
            val stripHovered = mouseX >= x && mouseX < x + collapsedStripW && mouseY >= bodyY && mouseY < bodyY + bodyH
            motion.computePassThroughWipe("topo.collapsedStrip", stripHovered, wipeSpanScratch)
            PanelTheme.drawEditorialSheet(
                g = g,
                x = x,
                y = bodyY,
                w = collapsedStripW,
                h = bodyH,
                bgColor = PanelTheme.PAPER_CARD,
                anchorColor = PanelTheme.ACCENT_ORANGE,
                anchorWidth = 10,
                chamferBottomRight = 3
            )
            if (wipeSpanScratch[1] - wipeSpanScratch[0] > 0.015f) {
                SmoothVectorRenderer.drawSmoothChamferedPassThroughWipe(
                    g,
                    x.toFloat(),
                    (bodyY + 3).toFloat(),
                    collapsedStripW.toFloat(),
                    (bodyH - 4).toFloat(),
                    3f,
                    wipeSpanScratch[0],
                    wipeSpanScratch[1],
                    PanelTheme.ACCENT_ORANGE,
                    PanelTheme.ACCENT_ORANGE,
                    PanelTheme.withAlpha(PanelTheme.PAPER_CARD_SPECULAR, 0.38f)
                )
            }
            val midArrowCol = if (stripHovered) PanelTheme.TEXT_ON_DARK else PanelTheme.ACCENT_ORANGE
            g.drawString(this.font, "▸", x + 5, bodyY + (bodyH - 8) / 2, midArrowCol, false)
            registerHitRegion(
                HitRegion(
                    x,
                    bodyY,
                    collapsedStripW,
                    bodyH,
                    widgetId = "topo.collapsedStrip",
                    tooltipKey = "epiphy_surface2d.panel.topo.drawerExpand"
                ) {
                    topologyDrawerExpanded = true
                }
            )
        }

        if (activeGraphPreview != null) {
            val line1 = if (activeGraphPreview.inspectorPrimaryKey != null) {
                tr(activeGraphPreview.inspectorPrimaryKey!!, *activeGraphPreview.inspectorPrimaryArgs.toTypedArray())
            } else {
                activeGraphPreview.inspectorPrimaryRaw
            }
            val secondaryRaw = activeGraphPreview.inspectorSecondaryRaw
            val detailRows = activeGraphPreview.inspectorDetailRows
            val sigKey = "$line1||$secondaryRaw||${detailRows.size}"
            if (sigKey != lastInspectorSignature) {
                if (lastInspectorSignature.isNotEmpty()) {
                    motion.triggerInspectorContentTransition()
                }
                lastInspectorSignature = sigKey
                inspectorScrollY = 0.0
                if (!inspectorPinnedOpen) {
                    inspectorDetailExpanded = false
                }
            }

            val toggleCtrl = activeGraphPreview.inspectorToggle
            val actCtrl = activeGraphPreview.inspectorAction
            val pivots = activeGraphPreview.inspectorPivots

            var previewCtrlWidth = 10
            if (toggleCtrl != null) {
                previewCtrlWidth += 36 + this.font.width(tr(toggleCtrl.labelKey)) + 16
            }
            if (actCtrl != null) {
                previewCtrlWidth += this.font.width(tr(actCtrl.labelKey)) + 18
            }
            for (pv in pivots.take(2)) {
                val pLabel = tr(pv.labelKey, *pv.labelArgs.toTypedArray())
                previewCtrlWidth += min(124, this.font.width(pLabel) + 14) + 6
            }

            val line1CompactMaxW = max(84, graphAreaW - previewCtrlWidth - 18)
            val sigCompactMaxW = max(96, graphAreaW - 88)
            val line1Overflows = this.font.width(line1) > line1CompactMaxW
            val sigOverflows = this.font.width(secondaryRaw) > sigCompactMaxW
            val anyNeedsExpand = detailRows.isNotEmpty() || line1Overflows || sigOverflows

            val wrapWidth = max(120, graphAreaW - 24)
            val expandedPrimaryLines = if (inspectorDetailExpanded && anyNeedsExpand) {
                this.font.split(net.minecraft.network.chat.Component.literal(line1), wrapWidth)
            } else {
                emptyList()
            }
            val expandedSecondaryLines = if (inspectorDetailExpanded && anyNeedsExpand && detailRows.isEmpty() && secondaryRaw.isNotBlank()) {
                this.font.split(net.minecraft.network.chat.Component.literal(secondaryRaw), wrapWidth)
            } else {
                emptyList()
            }

            val detailContentTotalH = if (detailRows.isNotEmpty()) {
                expandedPrimaryLines.size * 11 + 4 + detailRows.size * 22
            } else {
                expandedPrimaryLines.size * 11 + expandedSecondaryLines.size * 11
            }

            val maxAllowedInspH = min(168, max(54, bodyH - 74))
            val desiredInspH = if (inspectorDetailExpanded && anyNeedsExpand) {
                min(maxAllowedInspH, max(76, 34 + detailContentTotalH + 8))
            } else {
                50
            }
            targetInspectorHeightPx = desiredInspH.toDouble()
            val inspectorH = motion.currentInspectorHeightPx(desiredInspH.toFloat()).roundToInt().coerceIn(48, maxAllowedInspH)
            val canvasH = max(58, bodyH - inspectorH - 6)

            cachedGraphCanvasBounds[0] = graphAreaX
            cachedGraphCanvasBounds[1] = bodyY
            cachedGraphCanvasBounds[2] = graphAreaW
            cachedGraphCanvasBounds[3] = canvasH
            activeGraphSupportsCamera = activeGraphPreview.interactiveCamera

            cachedGraphTargets.clear()
            val focusTopo = motion.focusHighlightAmount("topology.canvas")
            val subSlideX = motion.currentSubViewSlideX().roundToInt()
            val subReveal = motion.currentSubViewReveal().coerceIn(0.22f, 1f)
            val applySubFade = subReveal < 0.995f
            scissorStack.pushRect(g, graphAreaX, bodyY, graphAreaW, canvasH)
            if (applySubFade) {
                g.flush()
                RenderSystem.setShaderColor(1f, 1f, 1f, currentShellAlpha * subReveal)
            }
            try {
                TopologyGraphRenderer.renderGraphView(
                    g = g,
                    font = this.font,
                    x = graphAreaX + subSlideX,
                    y = bodyY,
                    w = graphAreaW,
                    h = canvasH,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    graph = activeGraphPreview,
                    motion = motion,
                    camera = if (activeGraphPreview.interactiveCamera) graphCamera else null,
                    onSelectNode = { nodeId -> viewModel.selectTopologyNode(nodeId) },
                    onActionFeedback = { fb ->
                        viewModel.refreshTopologyProviders()
                        viewModel.postFeedback(fb)
                    },
                    outTargets = cachedGraphTargets
                )

                // 画布右上角内嵌式缩放与帮助芯片组：[?]  [−] [100%] [+] [适应]（状态显示与动作解耦）
                renderCanvasHeaderOverlayControls(
                    g = g,
                    canvasX = graphAreaX + subSlideX,
                    canvasY = bodyY,
                    canvasW = graphAreaW,
                    interactiveCamera = activeGraphPreview.interactiveCamera,
                    mouseX = mouseX,
                    mouseY = mouseY
                )

                if (focusTopo > 0.05f) {
                    SmoothVectorRenderer.drawSmoothChamferedOutline(
                        g,
                        graphAreaX.toFloat(),
                        bodyY.toFloat(),
                        graphAreaW.toFloat(),
                        canvasH.toFloat(),
                        0f,
                        6f,
                        1.4f,
                        PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, focusTopo)
                    )
                }
                for (gt in cachedGraphTargets) {
                    registerHitRegion(
                        HitRegion(gt.x, gt.y, gt.w, gt.h, rawTooltipText = gt.rawTooltip) {
                            val nowMs = System.currentTimeMillis()
                            if (gt.doubleClickPivot != null && lastClickedNodeId == gt.nodeId && (nowMs - lastClickedNodeMs) <= 380L) {
                                lastClickedNodeId = null
                                navigateToTopologyPivot(gt.doubleClickPivot)
                            } else {
                                lastClickedNodeId = gt.nodeId
                                lastClickedNodeMs = nowMs
                                gt.onClick()
                            }
                        }
                    )
                }
            } finally {
                if (applySubFade) {
                    g.flush()
                    RenderSystem.setShaderColor(1f, 1f, 1f, currentShellAlpha)
                }
                scissorStack.pop(g)
            }

            // 底部平滑高度过渡检视器（支持完整滚轮浏览、方法级注入点 & 同方法 EOM 并列对照、固定展开开关）
            val inspY = bodyY + canvasH + 6
            PanelTheme.drawEditorialSheet(
                g = g,
                x = graphAreaX,
                y = inspY,
                w = graphAreaW,
                h = inspectorH,
                anchorColor = PanelTheme.INK_CONSOLE
            )

            val inspReveal = motion.currentInspectorContentReveal()
            val inspLiftY = ((1f - inspReveal) * 3f).roundToInt()
            val ctrlRowY = inspY + 6
            var ctrlRightEdge = graphAreaX + graphAreaW - 8

            if (inspectorDetailExpanded && anyNeedsExpand) {
                val collapseLabel = tr("epiphy_surface2d.panel.topo.collapseDetail")
                val collapseW = this.font.width(collapseLabel) + 10
                ctrlRightEdge -= collapseW
                drawInteractiveChamferButton(
                    g = g,
                    id = "insp.collapseSig",
                    label = collapseLabel,
                    x = ctrlRightEdge,
                    y = ctrlRowY,
                    w = collapseW,
                    h = 17,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    primary = true
                ) {
                    inspectorDetailExpanded = false
                    inspectorPinnedOpen = false
                }
                ctrlRightEdge -= 4

                val pinLabel = tr(
                    if (inspectorPinnedOpen) "epiphy_surface2d.panel.topo.unpinExpandBtn" else "epiphy_surface2d.panel.topo.pinExpandBtn"
                )
                val pinW = this.font.width(pinLabel) + 10
                ctrlRightEdge -= pinW
                drawInteractiveChamferButton(
                    g = g,
                    id = "insp.pinOpen",
                    label = pinLabel,
                    x = ctrlRightEdge,
                    y = ctrlRowY,
                    w = pinW,
                    h = 17,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    primary = false,
                    accentHighlight = inspectorPinnedOpen
                ) {
                    inspectorPinnedOpen = !inspectorPinnedOpen
                }
                ctrlRightEdge -= 4

                val copyLabel = tr("epiphy_surface2d.panel.topo.copySignature")
                val copyW = this.font.width(copyLabel) + 10
                ctrlRightEdge -= copyW
                drawInteractiveChamferButton(
                    g = g,
                    id = "insp.copySig",
                    label = copyLabel,
                    x = ctrlRightEdge,
                    y = ctrlRowY,
                    w = copyW,
                    h = 17,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    primary = false
                ) {
                    val fullDump = buildString {
                        append(line1)
                        if (secondaryRaw.isNotBlank()) append('\n').append(secondaryRaw)
                        for (dr in detailRows) {
                            val badge = dr.badgeKey?.let { tr(it, *dr.badgeArgs.toTypedArray()) } ?: dr.badgeText
                            val secondary = dr.secondaryKey?.let { tr(it, *dr.secondaryArgs.toTypedArray()) } ?: dr.secondaryText
                            append('\n').append('[').append(badge).append("] ")
                                .append(dr.copyPayload.ifBlank { "${dr.primaryText} ($secondary)" })
                        }
                    }
                    Minecraft.getInstance().keyboardHandler.clipboard = fullDump
                    viewModel.postToast(true, "epiphy_surface2d.panel.toast.signatureCopied")
                }
                ctrlRightEdge -= 5
            }

            if (toggleCtrl != null) {
                val swW = 36
                val swX = ctrlRightEdge - swW
                val swY = ctrlRowY + 1
                val swLabel = tr(toggleCtrl.labelKey)
                val swLabelW = this.font.width(swLabel)
                g.drawString(this.font, swLabel, swX - swLabelW - 5, swY + 4, PanelTheme.TEXT_BODY, false)
                renderAnimatedRectToggle(
                    g = g,
                    controlId = toggleCtrl.controlId,
                    x = swX,
                    y = swY,
                    w = swW,
                    h = 15,
                    value = toggleCtrl.active,
                    enabled = !viewModel.isReadOnlyLocked,
                    mouseX = mouseX,
                    mouseY = mouseY
                ) {
                    val fb = toggleCtrl.onToggle()
                    viewModel.refreshTopologyProviders()
                    viewModel.postFeedback(fb)
                }
                ctrlRightEdge = swX - swLabelW - 10
            }

            if (actCtrl != null) {
                val topoActKey = "topo.${actCtrl.actionId}"
                val pendingTopo = viewModel.pendingDangerousAction?.takeIf { it.actionId == topoActKey }
                if (pendingTopo != null) {
                    val abortLabel = tr("epiphy_surface2d.panel.confirm.abortBtn")
                    val confirmLabel = tr("epiphy_surface2d.panel.confirm.proceedBtn")
                    val abortW = this.font.width(abortLabel) + 10
                    val confirmW = this.font.width(confirmLabel) + 12
                    drawInteractiveChamferButton(
                        g = g,
                        id = "insp.act.abort.${actCtrl.actionId}",
                        label = abortLabel,
                        x = ctrlRightEdge - abortW,
                        y = ctrlRowY,
                        w = abortW,
                        h = 17,
                        mouseX = mouseX,
                        mouseY = mouseY,
                        primary = false
                    ) {
                        viewModel.cancelDangerousConfirmation()
                    }
                    ctrlRightEdge -= (abortW + 4)
                    drawInteractiveChamferButton(
                        g = g,
                        id = "insp.act.confirm.${actCtrl.actionId}",
                        label = confirmLabel,
                        x = ctrlRightEdge - confirmW,
                        y = ctrlRowY,
                        w = confirmW,
                        h = 17,
                        mouseX = mouseX,
                        mouseY = mouseY,
                        primary = true,
                        dangerStyle = true,
                        enabled = !viewModel.isReadOnlyLocked
                    ) {
                        viewModel.triggerOrConfirmAction(topoActKey, actCtrl.dangerous, actCtrl.confirmPromptSupplier) {
                            val fb = actCtrl.onInvoke()
                            viewModel.refreshTopologyProviders()
                            fb
                        }
                    }
                    ctrlRightEdge -= (confirmW + 5)
                } else {
                    val rstLabel = tr(actCtrl.labelKey)
                    val rstW = this.font.width(rstLabel) + 12
                    drawInteractiveChamferButton(
                        g = g,
                        id = "insp.act.${actCtrl.actionId}",
                        label = rstLabel,
                        x = ctrlRightEdge - rstW,
                        y = ctrlRowY,
                        w = rstW,
                        h = 17,
                        mouseX = mouseX,
                        mouseY = mouseY,
                        primary = false,
                        dangerStyle = actCtrl.dangerous,
                        enabled = !viewModel.isReadOnlyLocked,
                        tooltipKey = actCtrl.tooltipKey
                    ) {
                        viewModel.triggerOrConfirmAction(topoActKey, actCtrl.dangerous, actCtrl.confirmPromptSupplier) {
                            val fb = actCtrl.onInvoke()
                            viewModel.refreshTopologyProviders()
                            fb
                        }
                    }
                    ctrlRightEdge -= (rstW + 5)
                }
            }

            for ((pIdx, pv) in pivots.take(2).withIndex()) {
                val pLabel = tr(pv.labelKey, *pv.labelArgs.toTypedArray())
                val pW = min(122, this.font.width(pLabel) + 12)
                if (ctrlRightEdge - pW < graphAreaX + 86) break
                drawInteractiveChamferButton(
                    g = g,
                    id = "insp.pv.slot$pIdx",
                    label = ellipsize(pLabel, pW - 8),
                    x = ctrlRightEdge - pW,
                    y = ctrlRowY,
                    w = pW,
                    h = 17,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    primary = pIdx == 0,
                    accentHighlight = false
                ) {
                    navigateToTopologyPivot(pv)
                }
                ctrlRightEdge -= (pW + 5)
            }

            val mainInkCol = PanelTheme.withAlpha(PanelTheme.TEXT_INK, inspReveal)
            val subCapCol = PanelTheme.withAlpha(PanelTheme.TEXT_CAPTION, inspReveal)

            if (inspectorDetailExpanded && anyNeedsExpand && inspectorH >= 64) {
                g.drawString(
                    this.font,
                    ellipsize(tr("epiphy_surface2d.panel.topo.detailHeader"), max(50, ctrlRightEdge - graphAreaX - 14)),
                    graphAreaX + 10,
                    inspY + 10,
                    subCapCol,
                    false
                )
                g.fill(graphAreaX + 8, inspY + 25, graphAreaX + graphAreaW - 8, inspY + 26, PanelTheme.LINE_HAIRLINE)

                val scrollTop = inspY + 28
                val scrollH = max(18, inspectorH - 32)
                cachedInspectorScrollBounds[0] = graphAreaX + 4
                cachedInspectorScrollBounds[1] = scrollTop
                cachedInspectorScrollBounds[2] = graphAreaW - 8
                cachedInspectorScrollBounds[3] = scrollH

                inspectorMaxScrollY = max(0, detailContentTotalH - scrollH + 6).toDouble()
                inspectorScrollY = inspectorScrollY.coerceIn(0.0, inspectorMaxScrollY)
                val scrY = inspectorScrollY.roundToInt()

                scissorStack.pushRect(g, graphAreaX + 6, scrollTop, max(20, graphAreaW - 12), scrollH)
                try {
                    var ly = scrollTop - scrY + inspLiftY
                    for (seq in expandedPrimaryLines) {
                        if (ly + 10 >= scrollTop && ly <= scrollTop + scrollH) {
                            g.drawString(this.font, seq, graphAreaX + 10, ly, mainInkCol, false)
                        }
                        ly += 11
                    }
                    if (detailRows.isNotEmpty()) {
                        ly += 3
                        val rowAvailW = graphAreaW - 24
                        for ((rIdx, dr) in detailRows.withIndex()) {
                            val badge = dr.badgeKey?.let { tr(it, *dr.badgeArgs.toTypedArray()) } ?: dr.badgeText
                            val secondary = dr.secondaryKey?.let { tr(it, *dr.secondaryArgs.toTypedArray()) } ?: dr.secondaryText
                            val drH = 21
                            if (ly + drH >= scrollTop && ly <= scrollTop + scrollH) {
                                val rHover = mouseX >= graphAreaX + 8 && mouseX < graphAreaX + graphAreaW - 12 &&
                                    mouseY >= max(scrollTop, ly) && mouseY < min(scrollTop + scrollH, ly + drH)
                                val rSnap = motion.widgetSnapHover("insp.dr.$rIdx", rHover)
                                val rBg = if (rSnap > 0.02f) {
                                    PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_SUBPANEL, rSnap * 0.65f)
                                } else {
                                    PanelTheme.PAPER_CARD
                                }
                                g.fill(graphAreaX + 8, ly, graphAreaX + graphAreaW - 12, ly + drH - 1, rBg)
                                val rShift = drawSnapDropBar(
                                    g = g,
                                    barX = graphAreaX + 8,
                                    barY = ly + 1,
                                    barMaxH = drH - 3,
                                    snapProgress = rSnap,
                                    selected = dr.highlighted,
                                    hoverColor = PanelTheme.ACCENT_ORANGE,
                                    maxShiftPx = 3f
                                )
                                val badgeBg = when {
                                    dr.highlighted -> PanelTheme.ACCENT_ORANGE
                                    dr.tone == PanelMetricTone.FAULT_CRIMSON -> PanelTheme.STATE_DANGER
                                    else -> PanelTheme.INK_CONSOLE
                                }
                                val badgeW = PanelTheme.drawNumberTag(
                                    g = g,
                                    font = this.font,
                                    label = badge,
                                    x = graphAreaX + 13 + rShift,
                                    y = ly + 4,
                                    bgColor = badgeBg,
                                    fgColor = PanelTheme.TEXT_ON_DARK
                                )
                                val textStartX = graphAreaX + 13 + rShift + badgeW + 6
                                val textMaxW = max(40, rowAvailW - badgeW - 16 - rShift)
                                g.drawString(this.font, ellipsize(dr.primaryText, textMaxW), textStartX, ly + 2, mainInkCol, false)
                                if (secondary.isNotEmpty()) {
                                    g.drawString(this.font, ellipsize(secondary, textMaxW), textStartX, ly + 12, subCapCol, false)
                                }
                                g.fill(graphAreaX + 10, ly + drH - 1, graphAreaX + graphAreaW - 14, ly + drH, PanelTheme.LINE_HAIRLINE)

                                val copyStr = dr.copyPayload.ifBlank { "$badge ${dr.primaryText} ($secondary)" }
                                registerHitRegion(
                                    HitRegion(graphAreaX + 8, ly, rowAvailW, drH - 1, rawTooltipText = "${dr.primaryText}\n$secondary") {
                                        Minecraft.getInstance().keyboardHandler.clipboard = copyStr
                                        viewModel.postToast(true, "epiphy_surface2d.panel.toast.signatureCopied")
                                    }
                                )
                            }
                            ly += drH + 1
                        }
                    } else {
                        for (seq in expandedSecondaryLines) {
                            if (ly + 10 >= scrollTop && ly <= scrollTop + scrollH) {
                                g.drawString(this.font, seq, graphAreaX + 10, ly, subCapCol, false)
                            }
                            ly += 11
                        }
                    }

                    // 检视器右侧细滚动进度条
                    if (inspectorMaxScrollY > 2.0) {
                        val sbX = graphAreaX + graphAreaW - 7
                        g.fill(sbX, scrollTop, sbX + 2, scrollTop + scrollH, PanelTheme.LINE_CARD_BORDER)
                        val thumbH = max(12, (scrollH * (scrollH.toDouble() / max(1, detailContentTotalH))).roundToInt()).coerceAtMost(scrollH)
                        val ratio = (inspectorScrollY / inspectorMaxScrollY).coerceIn(0.0, 1.0)
                        val thumbY = scrollTop + ((scrollH - thumbH) * ratio).roundToInt()
                        g.fill(sbX, thumbY, sbX + 2, thumbY + thumbH, PanelTheme.ACCENT_ORANGE)
                    }
                } finally {
                    scissorStack.pop(g)
                }
            } else {
                val line1MaxW = max(80, ctrlRightEdge - (graphAreaX + 14))
                g.drawString(this.font, ellipsize(line1, line1MaxW), graphAreaX + 10, inspY + 10 + inspLiftY, mainInkCol, false)
                if (anyNeedsExpand) {
                    registerHitRegion(
                        HitRegion(graphAreaX + 10, inspY + 6, line1MaxW, 15, rawTooltipText = line1) {
                            inspectorDetailExpanded = true
                        }
                    )
                }

                val compactLine2 = if (detailRows.isNotEmpty()) {
                    val firstRow = detailRows.first()
                    val badge = firstRow.badgeKey?.let { tr(it, *firstRow.badgeArgs.toTypedArray()) } ?: firstRow.badgeText
                    val extra = if (detailRows.size > 1) "  [+${detailRows.size - 1}]" else ""
                    "$badge ${firstRow.primaryText}$extra"
                } else {
                    secondaryRaw
                }

                if (anyNeedsExpand) {
                    val expLabel = tr("epiphy_surface2d.panel.topo.expandDetail")
                    val expW = this.font.width(expLabel) + 12
                    val expX = graphAreaX + graphAreaW - expW - 8
                    val expY = inspY + 27
                    val sigMaxW = max(60, expX - (graphAreaX + 16))
                    g.drawString(this.font, ellipsize(compactLine2, sigMaxW), graphAreaX + 10, inspY + 30 + inspLiftY, subCapCol, false)
                    registerHitRegion(
                        HitRegion(graphAreaX + 10, inspY + 26, sigMaxW, 16, rawTooltipText = "$line1\n$compactLine2") {
                            inspectorDetailExpanded = true
                        }
                    )
                    drawInteractiveChamferButton(
                        g = g,
                        id = "insp.expandSig",
                        label = expLabel,
                        x = expX,
                        y = expY,
                        w = expW,
                        h = 17,
                        mouseX = mouseX,
                        mouseY = mouseY,
                        primary = false
                    ) {
                        inspectorDetailExpanded = true
                    }
                } else {
                    val sigFullW = max(80, graphAreaW - 20)
                    g.drawString(this.font, compactLine2, graphAreaX + 10, inspY + 30 + inspLiftY, subCapCol, false)
                    if (compactLine2.isNotBlank()) {
                        registerHitRegion(HitRegion(graphAreaX + 10, inspY + 26, sigFullW, 15, rawTooltipText = compactLine2) {})
                    }
                }
            }
        } else {
            targetInspectorHeightPx = 50.0
            PanelTheme.drawEditorialSheet(g, graphAreaX, bodyY, graphAreaW, bodyH)
            g.drawString(
                this.font,
                tr("epiphy_surface2d.panel.eom.emptyTargets"),
                graphAreaX + 14,
                bodyY + 20,
                PanelTheme.TEXT_CAPTION,
                false
            )
        }

        return h
    }

    private fun renderCanvasHeaderOverlayControls(
        g: GuiGraphics,
        canvasX: Int,
        canvasY: Int,
        canvasW: Int,
        interactiveCamera: Boolean,
        mouseX: Int,
        mouseY: Int
    ) {
        if (canvasW < 180) return
        var rx = canvasX + canvasW - 6
        val cy = canvasY + 3
        val ch = 15

        // [?] 悬停操作指南芯片
        rx -= 15
        drawInteractiveChamferButton(
            g = g,
            id = "canvas.helpChip",
            label = "?",
            x = rx,
            y = cy,
            w = 15,
            h = ch,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = false,
            tooltipKey = "epiphy_surface2d.panel.topo.canvasHelpTip"
        ) {}
        rx -= 4

        if (!interactiveCamera) return

        // [适应] 按钮（触发真实包围盒居中适配）
        val fitTxt = tr("epiphy_surface2d.panel.topo.fitShortBtn")
        val fitW = this.font.width(fitTxt) + 10
        rx -= fitW
        drawInteractiveChamferButton(g, "canvas.fit", fitTxt, rx, cy, fitW, ch, mouseX, mouseY, primary = false) {
            graphCamera.fitToContent()
        }
        rx -= 3

        // [+] 放大
        rx -= 15
        drawInteractiveChamferButton(g, "canvas.zoomIn", "+", rx, cy, 15, ch, mouseX, mouseY, primary = false) {
            graphCamera.zoomAt(1.22f, canvasW * 0.5f, 110f)
        }
        rx -= 2

        // 独立百分比状态标签（纯读数，不与按钮混杂）
        val pctStr = "${(graphCamera.zoom * 100f).roundToInt()}%"
        val pctW = max(28, this.font.width(pctStr) + 6)
        rx -= pctW
        PanelTheme.drawChamferedBox(g, rx, cy, pctW, ch, chamferBottomRight = 2, fillColor = PanelTheme.PAPER_CARD, outlineColor = PanelTheme.LINE_CARD_BORDER)
        g.drawString(this.font, pctStr, rx + (pctW - this.font.width(pctStr)) / 2, cy + 4, PanelTheme.ACCENT_ORANGE, false)
        rx -= 2

        // [−] 缩小
        rx -= 15
        drawInteractiveChamferButton(g, "canvas.zoomOut", "-", rx, cy, 15, ch, mouseX, mouseY, primary = false) {
            graphCamera.zoomAt(1f / 1.22f, canvasW * 0.5f, 110f)
        }
    }

    /**
     * 拓扑图模式下位于左侧的一体化可收起工业目标抽屉：
     * - 顶栏整合计数与 `[◂]` 收起键；
     * - 列表行接入 200ms Snap 浅蓝色条自顶向下落下 + 整行右移，并在行尾提供 `[+]` 将目标钉入当前画布。
     */
    private fun renderTopologySideDrawer(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        mouseX: Int,
        mouseY: Int
    ) {
        cachedTopologyListBounds[0] = x
        cachedTopologyListBounds[1] = y
        cachedTopologyListBounds[2] = w
        cachedTopologyListBounds[3] = h

        PanelTheme.drawEditorialSheet(
            g = g,
            x = x,
            y = y,
            w = w,
            h = h,
            bgColor = PanelTheme.PAPER_CARD,
            anchorColor = PanelTheme.ACCENT_ORANGE,
            anchorWidth = min(28, w - 10)
        )

        val targets = viewModel.filteredTopologyTargets()
        scissorStack.pushRect(g, x + 2, y + 4, max(4, w - 4), max(4, h - 8))
        try {
            // 抽屉一体化顶栏：目标计数 + 右侧 [◂] 收起按钮
            val hdrY = y + 6
            val hdrTitle = tr("epiphy_surface2d.panel.topo.drawerTitle", targets.size)
            g.drawString(this.font, ellipsize(hdrTitle, w - 30), x + 7, hdrY + 3, PanelTheme.TEXT_CAPTION, false)
            drawInteractiveChamferButton(
                g = g,
                id = "topo.drawerCollapseBtn",
                label = "◂",
                x = x + w - 21,
                y = hdrY,
                w = 15,
                h = 14,
                mouseX = mouseX,
                mouseY = mouseY,
                primary = false,
                tooltipKey = "epiphy_surface2d.panel.topo.drawerCollapse"
            ) {
                topologyDrawerExpanded = false
            }

            // 紧凑搜索框
            val searchX = x + 6
            val searchY = hdrY + 16
            val searchW = max(24, w - 12)
            val searchH = 15
            PanelTheme.drawChamferedBox(
                g = g,
                x = searchX,
                y = searchY,
                w = searchW,
                h = searchH,
                chamferBottomRight = 3,
                fillColor = PanelTheme.PAPER_INPUT,
                outlineColor = if (searchInputFocused) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER
            )
            val query = viewModel.topologyFilterQuery
            val cursor = if (searchInputFocused && ((System.currentTimeMillis() / 500L) % 2L == 0L)) "|" else ""
            val shown = if (query.isEmpty() && !searchInputFocused) {
                ellipsize(tr("epiphy_surface2d.panel.eom.searchPlaceholder"), searchW - 8)
            } else {
                ellipsize(query + cursor, searchW - 8)
            }
            val txtCol = if (query.isEmpty() && !searchInputFocused) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_INK
            g.drawString(this.font, shown, searchX + 4, searchY + 4, txtCol, false)
            registerHitRegion(HitRegion(searchX, searchY, searchW, searchH) { searchInputFocused = true })

            val listTop = searchY + searchH + 4
            val listH = max(12, y + h - listTop - 4)
            val rowH = 26
            val totalH = targets.size * rowH
            topologyListMaxScroll = max(0, totalH - listH).toDouble()
            topologyListScrollY = topologyListScrollY.coerceIn(0.0, topologyListMaxScroll)

            scissorStack.pushRect(g, x + 3, listTop, max(4, w - 6), listH)
            try {
                if (targets.isEmpty()) {
                    g.drawString(
                        this.font,
                        ellipsize(tr("epiphy_surface2d.panel.eom.emptyTargets"), w - 16),
                        x + 8,
                        listTop + 8,
                        PanelTheme.TEXT_CAPTION,
                        false
                    )
                } else {
                    val offset = topologyListScrollY.roundToInt()
                    val firstRow = (offset / rowH).coerceAtMost(targets.size)
                    val lastRow = ((offset + listH) / rowH + 1).coerceAtMost(targets.size)
                    var ry = listTop - offset + firstRow * rowH
                    for (index in firstRow until lastRow) {
                        val entry = targets[index]
                        if (ry + rowH >= listTop && ry <= listTop + listH) {
                            val selected = entry.targetId == viewModel.selectedTopologyTargetId
                            val hovered = mouseX >= x + 4 && mouseX < x + w - 4 &&
                                mouseY >= max(listTop, ry) && mouseY < min(listTop + listH, ry + rowH - 1)
                            val snapHv = motion.widgetSnapHover("drw.row.$index", hovered)
                            val rowBg = when {
                                selected -> PanelTheme.PAPER_SUBPANEL
                                snapHv > 0.02f -> PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_SUBPANEL, snapHv * 0.55f)
                                else -> PanelTheme.PAPER_CARD
                            }
                            g.fill(x + 4, ry, x + w - 4, ry + rowH - 1, rowBg)
                            val shiftX = drawSnapDropBar(
                                g = g,
                                barX = x + 4,
                                barY = ry + 1,
                                barMaxH = rowH - 2,
                                snapProgress = snapHv,
                                selected = selected,
                                hoverColor = PanelTheme.ACCENT_ORANGE,
                                maxShiftPx = 4f
                            )
                            g.fill(x + 6, ry + rowH - 1, x + w - 6, ry + rowH, PanelTheme.LINE_HAIRLINE)

                            val reservePinW = if (hovered && activeGraphSupportsCamera) 18 else 0
                            PanelTheme.drawStatusDot(g, (x + 11 + shiftX).toFloat(), (ry + 8).toFloat(), 2.1f, PanelTheme.toneColor(entry.statusTone))
                            val titleStr = entry.titleKey?.let { tr(it) } ?: entry.fallbackTitle
                            g.drawString(
                                this.font,
                                ellipsize(titleStr, w - 24 - shiftX - reservePinW),
                                x + 17 + shiftX,
                                ry + 4,
                                if (selected) PanelTheme.TEXT_INK else PanelTheme.TEXT_BODY,
                                false
                            )
                            val subStr = entry.ownerModLabel.ifBlank { entry.subtitle }
                            g.drawString(
                                this.font,
                                ellipsize(subStr, w - 24 - shiftX - reservePinW),
                                x + 17 + shiftX,
                                ry + 14,
                                PanelTheme.TEXT_MUTED,
                                false
                            )

                            val tid = entry.targetId
                            if (hovered && activeGraphSupportsCamera) {
                                val pinX = x + w - 19
                                val pinY = ry + 6
                                drawInteractiveChamferButton(
                                    g = g,
                                    id = "drw.pin.$index",
                                    label = "+",
                                    x = pinX,
                                    y = pinY,
                                    w = 13,
                                    h = 13,
                                    mouseX = mouseX,
                                    mouseY = mouseY,
                                    primary = false,
                                    tooltipKey = "epiphy_surface2d.panel.topo.pinIntoGraphTip"
                                ) {
                                    val graphNow = viewModel.buildActiveTopologyGraph()
                                    val matchedTargetNode = graphNow?.nodes?.firstOrNull { n ->
                                        n.nodeId == tid || n.nodeId.endsWith(":$tid") || n.rawTooltip == tid
                                    }?.nodeId
                                    val matchedOwnerNode = if (entry.ownerModId.isNotBlank()) {
                                        val oid = entry.ownerModId
                                        graphNow?.nodes?.firstOrNull { n ->
                                            n.nodeId == oid || n.nodeId.endsWith(":$oid")
                                        }?.nodeId
                                    } else {
                                        null
                                    }
                                    graphCamera.pinNodes(listOfNotNull(matchedTargetNode ?: tid, matchedOwnerNode))
                                    viewModel.selectTopologyTarget(tid)
                                    if (matchedTargetNode != null) {
                                        viewModel.selectTopologyNode(matchedTargetNode)
                                    }
                                    motion.triggerGuidedFocus("topology.canvas")
                                }
                            }

                            registerHitRegion(HitRegion(x + 4, ry, w - 8 - reservePinW, rowH - 1, rawTooltipText = tid) {
                                val nowMs = System.currentTimeMillis()
                                val isDoubleClick = (lastClickedDrawerTargetId == tid) && (nowMs - lastClickedDrawerMs <= 380L)
                                lastClickedDrawerTargetId = tid
                                lastClickedDrawerMs = nowMs

                                if (isDoubleClick && viewModel.topologyViewMode != PanelTopologyViewMode.FOCUSED_CHAIN) {
                                    lastClickedDrawerTargetId = null
                                    viewModel.openFocusedTarget(tid)
                                    graphCamera.snapReset()
                                    motion.triggerSubViewTransition(direction = 1)
                                } else {
                                    // 单击左侧目标清单保持当前视图模式不变：在整体结构/Mod足迹中定位高亮并居中聚焦，在单点链中切换目标
                                    viewModel.selectTopologyTarget(tid)
                                    if (viewModel.topologyViewMode == PanelTopologyViewMode.FOCUSED_CHAIN) {
                                        graphCamera.snapReset()
                                        motion.triggerSubViewTransition(direction = 1)
                                    } else {
                                        val graphNow = viewModel.buildActiveTopologyGraph()
                                        val matchedNodeId = graphNow?.nodes?.firstOrNull { n ->
                                            n.nodeId == tid || n.nodeId.endsWith(":$tid") || n.rawTooltip == tid
                                        }?.nodeId
                                        if (matchedNodeId != null) {
                                            viewModel.selectTopologyNode(matchedNodeId)
                                            graphCamera.requestFocusNode(matchedNodeId)
                                        } else {
                                            graphCamera.requestFocusNode(tid)
                                        }
                                        motion.triggerGuidedFocus("topology.canvas")
                                    }
                                }
                            })
                        }
                        ry += rowH
                    }
                }
            } finally {
                scissorStack.pop(g)
            }
        } finally {
            scissorStack.pop(g)
        }
    }

    private fun renderTopologyLedgerTable(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        mouseX: Int,
        mouseY: Int
    ) {
        cachedTopologyListBounds[0] = x
        cachedTopologyListBounds[1] = y
        cachedTopologyListBounds[2] = w
        cachedTopologyListBounds[3] = h
        PanelTheme.drawEditorialSheet(g, x, y, w, h, anchorWidth = 36)

        // 全宽表头栏
        val headerH = 18
        val colTargetX = x + 16
        val colSourceX = x + (w * 0.44f).roundToInt()
        val colSlotX = x + (w * 0.64f).roundToInt()
        val colActX = x + w - 108

        g.fill(x + 2, y + 4, x + w - 2, y + 4 + headerH, PanelTheme.PAPER_SUBPANEL)
        g.drawString(this.font, tr("epiphy_surface2d.panel.topo.colTarget"), colTargetX, y + 9, PanelTheme.TEXT_CAPTION, false)
        g.drawString(this.font, tr("epiphy_surface2d.panel.topo.colSource"), colSourceX, y + 9, PanelTheme.TEXT_CAPTION, false)
        g.drawString(this.font, tr("epiphy_surface2d.panel.topo.colSlot"), colSlotX, y + 9, PanelTheme.TEXT_CAPTION, false)
        g.drawString(this.font, tr("epiphy_surface2d.panel.topo.colAction"), colActX, y + 9, PanelTheme.TEXT_CAPTION, false)

        val targets = viewModel.filteredTopologyTargets()
        val listTop = y + 4 + headerH + 1
        val listH = max(24, h - headerH - 8)
        val rowH = 30
        topologyListMaxScroll = max(0, targets.size * rowH - listH).toDouble()
        clampScroll()
        val scrollInt = topologyListScrollY.roundToInt()

        scissorStack.pushRect(g, x + 2, listTop, w - 4, listH)
        try {
            if (targets.isEmpty()) {
                g.drawString(this.font, tr("epiphy_surface2d.panel.eom.emptyTargets"), x + 14, listTop + 12, PanelTheme.TEXT_CAPTION, false)
                return
            }
            val firstRow = (scrollInt / rowH - 2).coerceIn(0, targets.size)
            val lastRow = ((scrollInt + listH) / rowH + 3).coerceAtMost(targets.size)
            var ry = listTop - scrollInt + firstRow * rowH
            for (idx in firstRow until lastRow) {
                val entry = targets[idx]
                val drawRy = ry + motion.cardStaggerOffsetY(idx.coerceAtMost(5)).roundToInt()
                if (drawRy + rowH >= listTop && drawRy <= listTop + listH) {
                    val isSel = entry.targetId == viewModel.selectedTopologyTargetId
                    val inClipY = mouseY >= max(drawRy, listTop) && mouseY < min(drawRy + rowH, listTop + listH)
                    val hovered = mouseX >= x && mouseX < x + w && inClipY
                    val snapHv = motion.widgetSnapHover("ledger.row.$idx", hovered)

                    val bg = when {
                        isSel -> PanelTheme.PAPER_SUBPANEL
                        snapHv > 0.02f -> PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_SUBPANEL, snapHv * 0.55f)
                        else -> PanelTheme.PAPER_CARD
                    }
                    g.fill(x + 2, drawRy, x + w - 2, drawRy + rowH - 1, bg)
                    g.fill(x + 6, drawRy + rowH - 1, x + w - 6, drawRy + rowH, PanelTheme.LINE_HAIRLINE)
                    val shiftX = drawSnapDropBar(
                        g = g,
                        barX = x + 2,
                        barY = drawRy + 2,
                        barMaxH = rowH - 4,
                        snapProgress = snapHv,
                        selected = isSel,
                        hoverColor = PanelTheme.ACCENT_ORANGE,
                        maxShiftPx = 4f
                    )

                    PanelTheme.drawStatusDot(g, (x + 10 + shiftX).toFloat(), (drawRy + 10).toFloat(), radius = 2.2f, color = PanelTheme.toneColor(entry.statusTone))
                    val titleStr = if (entry.titleKey != null) tr(entry.titleKey!!) else entry.fallbackTitle
                    g.drawString(this.font, ellipsize(titleStr, colSourceX - colTargetX - 8 - shiftX), colTargetX + shiftX, drawRy + 5, PanelTheme.TEXT_INK, false)
                    g.drawString(this.font, ellipsize(entry.subtitle, colSourceX - colTargetX - 8 - shiftX), colTargetX + shiftX, drawRy + 17, PanelTheme.TEXT_CAPTION, false)

                    // 来源模组列（可点击一键跳入 Mod 改动足迹）
                    val modText = entry.ownerModLabel.ifBlank { entry.ownerModId }
                    if (modText.isNotEmpty()) {
                        val modMaxW = colSlotX - colSourceX - 8
                        val modBtnW = min(modMaxW, this.font.width(modText) + 10)
                        drawInteractiveChamferButton(
                            g = g,
                            id = "ledger.mod.${entry.targetId}",
                            label = ellipsize(modText, modBtnW - 6),
                            x = colSourceX,
                            y = drawRy + 6,
                            w = modBtnW,
                            h = 17,
                            mouseX = mouseX,
                            mouseY = mouseY,
                            primary = false,
                            tooltipKey = "epiphy_surface2d.panel.topo.openModBtn"
                        ) {
                            viewModel.openModFootprint(entry.ownerModId.ifBlank { modText })
                            graphCamera.snapReset()
                            motion.triggerSubViewTransition(direction = 1)
                        }
                    }

                    // 槽位 / 共存摘要列
                    g.drawString(this.font, ellipsize(entry.slotSummary.ifBlank { entry.badgeText }, colActX - colSlotX - 8), colSlotX, drawRy + 10, PanelTheme.TEXT_BODY, false)

                    // 右侧快捷操作：可选行内 FastGate 开关 + [查看单链 ▸]
                    var ax = x + w - 8
                    val chainLabel = tr("epiphy_surface2d.panel.topo.openChainBtn")
                    val chainW = this.font.width(chainLabel) + 10
                    ax -= chainW
                    drawInteractiveChamferButton(
                        g = g,
                        id = "ledger.chain.${entry.targetId}",
                        label = chainLabel,
                        x = ax,
                        y = drawRy + 6,
                        w = chainW,
                        h = 17,
                        mouseX = mouseX,
                        mouseY = mouseY,
                        primary = true
                    ) {
                        viewModel.openFocusedTarget(entry.targetId)
                        graphCamera.snapReset()
                        motion.triggerSubViewTransition(direction = 1)
                    }

                    val qt = entry.quickToggle
                    if (qt != null) {
                        ax -= 42
                        renderAnimatedRectToggle(
                            g = g,
                            controlId = qt.controlId,
                            x = ax,
                            y = drawRy + 7,
                            w = 36,
                            h = 15,
                            value = qt.active,
                            enabled = !viewModel.isReadOnlyLocked,
                            mouseX = mouseX,
                            mouseY = mouseY
                        ) {
                            val fb = qt.onToggle()
                            viewModel.refreshTopologyProviders()
                            viewModel.postFeedback(fb)
                        }
                    }

                    // 整行空白区域点击也可选中目标
                    registerHitRegion(
                        HitRegion(x + 2, drawRy, colSourceX - x - 4, rowH, rawTooltipText = entry.targetId) {
                            viewModel.selectTopologyTarget(entry.targetId)
                        }
                    )
                }
                ry += rowH
            }
        } finally {
            scissorStack.pop(g)
        }
    }

    // =========================================================================
    // 页签 4：调试遥测（左栏消费已注册 PanelDiagnosticsContributor，右栏承载本模块 2D 预览台）
    // =========================================================================

    private fun renderTelemetryAndStagePage(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        mouseX: Int,
        mouseY: Int
    ): Int {
        val twoCol = w >= 440
        val gap = 12
        val leftW = if (twoCol) ((w - gap) * 0.50f).roundToInt() else w
        val rightW = if (twoCol) (w - gap - leftW) else w
        val rightX = if (twoCol) (x + leftW + gap) else x

        var ly = y
        g.drawString(this.font, "// TELEMETRY & HEALTH", x, ly, PanelTheme.TEXT_CAPTION, false)
        ly += 12

        val latencyRows = viewModel.collectAllLatencyRows()
        val healthRows = viewModel.collectAllHealthRows()
        val perfRowsH = if (latencyRows.isEmpty() || latencyRows.all { it.totalSamples == 0L }) 26 else (latencyRows.size * 34 + 6)
        val checksH = max(24, healthRows.size * 16 + 10)
        val leftCardH = 34 + perfRowsH + 20 + checksH

        PanelTheme.drawEditorialSheet(g, x, ly, leftW, leftCardH)
        g.drawString(this.font, tr("epiphy_surface2d.panel.debug.telemetryTitle"), x + 10, ly + 8, PanelTheme.TEXT_INK, false)

        val rstBrkLabel = tr("epiphy_surface2d.panel.debug.resetBreakersBtn")
        val runHcLabel = tr("epiphy_surface2d.panel.debug.runHealthBtn")
        val rstW = this.font.width(rstBrkLabel) + 10
        val hcW = this.font.width(runHcLabel) + 10
        drawInteractiveChamferButton(g, "dbg.rstBrk", rstBrkLabel, x + leftW - rstW - 8, ly + 6, rstW, 15, mouseX, mouseY, primary = false) {
            viewModel.resetAllRegisteredCircuitBreakers()
            overviewBreaker.reset()
            controlsBreaker.reset()
            topologyBreaker.reset()
            debugBreaker.reset()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.breakersReset")
        }
        drawInteractiveChamferButton(
            g, "dbg.runHc", runHcLabel, x + leftW - rstW - hcW - 12, ly + 6, hcW, 15, mouseX, mouseY, primary = false
        ) {
            viewModel.refreshDiagnostics()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.healthChecked")
        }

        var py = ly + 28
        if (latencyRows.isEmpty() || latencyRows.all { it.totalSamples == 0L }) {
            g.drawString(
                this.font,
                ellipsize(tr("epiphy_surface2d.panel.debug.noTelemetry"), leftW - 20),
                x + 10,
                py + 4,
                PanelTheme.TEXT_CAPTION,
                false
            )
            py += 26
        } else {
            for (row in latencyRows) {
                g.drawString(this.font, ellipsize(row.label, leftW - 20), x + 10, py, PanelTheme.TEXT_INK, false)
                val statTxt = String.format(
                    Locale.ROOT,
                    "Avg %.3f ms · P95 %.3f ms · Max %.3f ms",
                    row.avgMs,
                    row.p95Ms,
                    row.maxMs
                )
                g.drawString(this.font, ellipsize(statTxt, leftW - 20), x + 10, py + 11, PanelTheme.TEXT_CAPTION, false)
                val barW = leftW - 20
                g.fill(x + 10, py + 23, x + 10 + barW, py + 27, PanelTheme.PAPER_SUBPANEL)
                val ratio = (row.p95Ms / 4.0).coerceIn(0.02, 1.0)
                val fillW = (barW * ratio).roundToInt()
                val barCol = if (row.p95Ms > 2.5) PanelTheme.ACCENT_ORANGE else PanelTheme.INK_CONSOLE
                g.fill(x + 10, py + 23, x + 10 + fillW, py + 27, barCol)
                py += 34
            }
        }

        renderSectionDividerWithHatch(g, x + 10, py + 2, leftW - 20, tr("epiphy_surface2d.panel.debug.healthHeader"))
        py += 18
        for (hc in healthRows) {
            val dotCol = if (hc.passed) PanelTheme.STATE_OK else PanelTheme.STATE_DANGER
            PanelTheme.drawStatusDot(g, (x + 12).toFloat(), (py + 4).toFloat(), radius = 2.2f, color = dotCol)
            val txt = ellipsize(formatHealthRowLabel(hc), leftW - 28)
            g.drawString(
                this.font,
                txt,
                x + 18,
                py,
                if (hc.passed) PanelTheme.TEXT_BODY else PanelTheme.STATE_DANGER,
                false
            )
            registerHitRegion(HitRegion(x + 8, py - 1, leftW - 16, 13, rawTooltipText = "${hc.groupId}.${hc.checkName}\n${hc.detail}") {})
            py += 16
        }
        ly += leftCardH

        // 右栏：Surface2D 动效实时预览视口 + V7 导出
        var ry = if (twoCol) y else (ly + 12)
        g.drawString(this.font, "// 2D MOTION STAGE", rightX, ry, PanelTheme.TEXT_CAPTION, false)
        ry += 12

        val stageCardH = 216
        val focusStage = motion.focusHighlightAmount("debug.stage")
        PanelTheme.drawEditorialSheet(
            g = g,
            x = rightX,
            y = ry,
            w = rightW,
            h = stageCardH,
            borderColor = PanelTheme.lerpArgb(PanelTheme.LINE_CARD_BORDER, PanelTheme.ACCENT_ORANGE, focusStage),
            anchorColor = PanelTheme.lerpArgb(PanelTheme.INK_CONSOLE, PanelTheme.ACCENT_ORANGE, focusStage)
        )
        g.drawString(this.font, tr("epiphy_surface2d.panel.debug.sandboxTitle"), rightX + 10, ry + 8, PanelTheme.TEXT_INK, false)

        val stageX = rightX + 10
        val stageY = ry + 23
        val stageW = rightW - 20
        val stageH = 74
        g.fill(stageX, stageY, stageX + stageW, stageY + stageH, PanelTheme.PAPER_TOPO_CANVAS)
        PanelTheme.drawOutline(g, stageX, stageY, stageW, stageH, PanelTheme.LINE_CARD_BORDER)
        val scx = stageX + stageW / 2
        val scy = stageY + stageH / 2
        g.fill(scx - 6, scy, scx + 7, scy + 1, PanelTheme.LINE_HATCH)
        g.fill(scx, scy - 6, scx + 1, scy + 7, PanelTheme.LINE_HATCH)

        scissorStack.pushRect(g, stageX + 1, stageY + 1, stageW - 2, stageH - 2)
        try {
            motion.renderSandboxPreview(
                graphics = g,
                font = this.font,
                centerX = scx.toFloat(),
                centerY = scy.toFloat(),
                presetIndex = viewModel.sandboxPresetIndex,
                scale = viewModel.sandboxScale.toFloat(),
                angleDeg = viewModel.sandboxAngleDeg.toFloat(),
                shakeMode = viewModel.sandboxShakeMode,
                titleText = tr("epiphy_surface2d.panel.debug.previewHeadline"),
                subText = tr("epiphy_surface2d.panel.debug.previewSubline")
            )
        } finally {
            scissorStack.pop(g)
        }

        var ctrlY = stageY + stageH + 8
        val labelColW = 54
        val ctrlRightW = stageW - labelColW
        g.drawString(this.font, tr("epiphy_surface2d.panel.debug.presetLabel"), stageX, ctrlY + 5, PanelTheme.TEXT_BODY, false)
        renderSegmentedSelector(
            g = g,
            controlId = "dbg.presetSeg",
            x = stageX + labelColW,
            y = ctrlY,
            w = ctrlRightW,
            h = 18,
            labels = listOf(
                tr("epiphy_surface2d.panel.debug.preset1"),
                tr("epiphy_surface2d.panel.debug.preset2"),
                tr("epiphy_surface2d.panel.debug.preset3")
            ),
            selectedIndex = viewModel.sandboxPresetIndex,
            enabled = true,
            mouseX = mouseX,
            mouseY = mouseY
        ) { idx ->
            viewModel.selectSandboxPreset(idx)
            motion.triggerSandboxImpulse(0.8)
        }
        ctrlY += 22

        val shakeModes = listOf("decay", "pulse", "per_char", "none")
        g.drawString(this.font, tr("epiphy_surface2d.panel.debug.shakeLabel"), stageX, ctrlY + 5, PanelTheme.TEXT_BODY, false)
        renderSegmentedSelector(
            g = g,
            controlId = "dbg.shakeSeg",
            x = stageX + labelColW,
            y = ctrlY,
            w = ctrlRightW,
            h = 18,
            labels = listOf(
                tr("epiphy_surface2d.panel.debug.shakeDecay"),
                tr("epiphy_surface2d.panel.debug.shakePulse"),
                tr("epiphy_surface2d.panel.debug.shakeChar"),
                tr("epiphy_surface2d.panel.debug.shakeNone")
            ),
            selectedIndex = shakeModes.indexOf(viewModel.sandboxShakeMode).coerceAtLeast(0),
            enabled = true,
            mouseX = mouseX,
            mouseY = mouseY
        ) { idx ->
            viewModel.selectSandboxShakeMode(shakeModes[idx])
            motion.triggerSandboxImpulse(1.0)
        }
        ctrlY += 23

        g.drawString(this.font, tr("epiphy_surface2d.panel.debug.scaleLabel"), stageX, ctrlY, PanelTheme.TEXT_BODY, false)
        renderPrecisionSlider(
            g = g,
            sliderId = "dbg.scale",
            x = stageX + labelColW,
            y = ctrlY + 1,
            w = max(50, ctrlRightW - 44),
            value = viewModel.sandboxScale,
            minVal = 0.6,
            maxVal = 1.5,
            stepVal = 0.05,
            enabled = true,
            valueText = String.format(Locale.ROOT, "%.2fx", viewModel.sandboxScale),
            onValueChange = viewModel::updateSandboxScale
        )
        ctrlY += 16

        g.drawString(this.font, tr("epiphy_surface2d.panel.debug.angleLabel"), stageX, ctrlY, PanelTheme.TEXT_BODY, false)
        renderPrecisionSlider(
            g = g,
            sliderId = "dbg.angle",
            x = stageX + labelColW,
            y = ctrlY + 1,
            w = max(50, ctrlRightW - 44),
            value = viewModel.sandboxAngleDeg,
            minVal = -25.0,
            maxVal = 25.0,
            stepVal = 1.0,
            enabled = true,
            valueText = String.format(Locale.ROOT, "%.0f°", viewModel.sandboxAngleDeg),
            onValueChange = viewModel::updateSandboxAngle
        )
        ctrlY += 18

        data class StageActionBtn(val id: String, val label: String, val primary: Boolean, val onClick: () -> Unit)
        val btns = listOf(
            StageActionBtn("dbg.pulse", tr("epiphy_surface2d.panel.sandbox.impulseBtn"), false) {
                motion.triggerSandboxImpulse(1.3)
            },
            StageActionBtn("dbg.hud", tr("epiphy_surface2d.panel.sandbox.projectHudBtn"), true) {
                projectLocalPreviewBanner()
                viewModel.postToast(true, "epiphy_surface2d.panel.toast.projectedHud")
            },
            StageActionBtn("dbg.cmd", tr("epiphy_surface2d.panel.sandbox.copyCmdBtn"), false) {
                Minecraft.getInstance().keyboardHandler.clipboard = viewModel.exportSandboxFlatCommand()
                viewModel.postToast(true, "epiphy_surface2d.panel.toast.copiedClipboard")
            },
            StageActionBtn("dbg.json", tr("epiphy_surface2d.panel.sandbox.copyV7JsonBtn"), false) {
                Minecraft.getInstance().keyboardHandler.clipboard = viewModel.exportSandboxStepJson()
                viewModel.postToast(true, "epiphy_surface2d.panel.toast.copiedClipboard")
            }
        )
        val btnGap = 4
        val eachBtnW = max(36, (stageW - btnGap * 3) / 4)
        for ((bIdx, bSpec) in btns.withIndex()) {
            val bx = stageX + bIdx * (eachBtnW + btnGap)
            drawInteractiveChamferButton(
                g = g,
                id = bSpec.id,
                label = ellipsize(bSpec.label, eachBtnW - 6),
                x = bx,
                y = ctrlY,
                w = eachBtnW,
                h = 19,
                mouseX = mouseX,
                mouseY = mouseY,
                primary = bSpec.primary,
                onClick = bSpec.onClick
            )
        }
        ry += stageCardH
        return max(ly, ry) - y + 10
    }

    // =========================================================================
    // 公共抗锯齿工业平面交互控件集
    // =========================================================================

    private fun drawTitleWithSubDesc(
        g: GuiGraphics,
        x: Int,
        y: Int,
        h: Int,
        maxWidth: Int,
        title: String,
        subDesc: String?
    ) {
        if (subDesc != null) {
            g.drawString(this.font, ellipsize(title, maxWidth), x, y + 6, PanelTheme.TEXT_INK, false)
            g.drawString(this.font, ellipsize(subDesc, maxWidth), x, y + 19, PanelTheme.TEXT_CAPTION, false)
        } else {
            g.drawString(this.font, ellipsize(title, maxWidth), x, y + (h - 8) / 2, PanelTheme.TEXT_INK, false)
        }
    }

    private fun resolveInlineDesc(labelKey: String, explicitTooltipKey: String?): String? {
        val key = explicitTooltipKey ?: "$labelKey.tooltip"
        val raw = tr(key)
        if (raw == key || raw.isBlank()) return null
        return raw.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun renderSectionDividerWithHatch(g: GuiGraphics, x: Int, y: Int, w: Int, title: String) {
        g.fill(x, y + 1, x + 3, y + 10, PanelTheme.INK_CONSOLE)
        g.fill(x + 4, y + 1, x + 6, y + 10, PanelTheme.ACCENT_ORANGE)
        g.drawString(this.font, title, x + 10, y + 1, PanelTheme.TEXT_INK, false)
        val tw = this.font.width(title)
        val hx = x + tw + 16
        val hw = (x + w) - hx
        if (hw > 16) {
            PanelTheme.drawDiagonalHatch(
                g = g,
                x = hx,
                y = y + 2,
                w = hw,
                h = 7,
                color = PanelTheme.LINE_HATCH,
                stepPx = 6f,
                thickness = 1.0f,
                phaseOffsetPx = (motion.ageSeconds * 3.8).toFloat()
            )
        }
    }

    private fun renderAnimatedRectToggle(
        g: GuiGraphics,
        controlId: String,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        value: Boolean,
        enabled: Boolean,
        tooltipKey: String? = null,
        mouseX: Int,
        mouseY: Int,
        onToggle: () -> Unit
    ) {
        val hovered = enabled && mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h
        val hv = motion.widgetHover("tg.hv.$controlId", hovered)
        val prog = motion.toggleProgress(controlId, value)

        val trackBg = PanelTheme.lerpArgb(PanelTheme.PAPER_MUTED_BLOCK, PanelTheme.ACCENT_ORANGE, prog)
        val borderCol = if (hv > 0.1f) PanelTheme.INK_CONSOLE else PanelTheme.LINE_CARD_BORDER
        PanelTheme.drawChamferedBox(
            g = g,
            x = x,
            y = y,
            w = w,
            h = h,
            chamferBottomRight = 3,
            fillColor = trackBg,
            outlineColor = borderCol
        )

        val pad = 2
        val thumbW = (w - pad * 2) / 2
        val thumbH = h - pad * 2
        val maxShift = (w - pad * 2) - thumbW
        val thumbX = x + pad + (maxShift * prog).roundToInt()
        val thumbCol = PanelTheme.lerpArgb(PanelTheme.PAPER_INPUT, PanelTheme.INK_CONSOLE, prog)
        PanelTheme.drawChamferedBox(g, thumbX, y + pad, thumbW, thumbH, chamferBottomRight = 2, fillColor = thumbCol)

        registerHitRegion(
            HitRegion(x, y, w, h, widgetId = "tg.$controlId", tooltipKey = tooltipKey, enabled = enabled, onClick = onToggle)
        )
    }

    /**
     * 绘制「色条自顶向下落下 + 整行内容右移（200ms Snap）」交互修饰，并返回水平右移像素量。
     */
    private fun drawSnapDropBar(
        g: GuiGraphics,
        barX: Int,
        barY: Int,
        barMaxH: Int,
        snapProgress: Float,
        selected: Boolean,
        hoverColor: Int,
        maxShiftPx: Float = 4f
    ): Int {
        if (selected) {
            g.fill(barX, barY, barX + 3, barY + barMaxH, PanelTheme.ACCENT_ORANGE)
        } else if (snapProgress > 0.02f && barMaxH > 2) {
            val dropH = max(2, (barMaxH * snapProgress).roundToInt())
            g.fill(barX, barY, barX + 3, barY + dropH, hoverColor)
        }
        return (snapProgress * maxShiftPx).roundToInt()
    }

    private fun renderSegmentedSelector(
        g: GuiGraphics,
        controlId: String,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        labels: List<String>,
        selectedIndex: Int,
        enabled: Boolean,
        tooltipKey: String? = null,
        mouseX: Int,
        mouseY: Int,
        onSelect: (Int) -> Unit
    ) {
        if (labels.isEmpty() || w <= 12) return
        val count = labels.size
        val cellW = w / count
        val clampedIdx = selectedIndex.coerceIn(0, count - 1)

        PanelTheme.drawChamferedBox(
            g = g,
            x = x,
            y = y,
            w = w,
            h = h,
            chamferBottomRight = 4,
            fillColor = PanelTheme.PAPER_INPUT,
            outlineColor = PanelTheme.INK_CONSOLE
        )

        val targetSlideX = (x + clampedIdx * cellW).toFloat()
        val animSlideX = motion.segmentedSlideX(controlId, targetSlideX).roundToInt()
            .coerceIn(x, x + w - cellW)
        val activeCellW = if (clampedIdx == count - 1) (x + w - animSlideX) else cellW
        val rightCut = if (clampedIdx == count - 1) 4 else 0
        PanelTheme.drawChamferedBox(g, animSlideX, y, activeCellW, h, chamferBottomRight = rightCut, fillColor = PanelTheme.INK_CONSOLE)
        // 选中块顶部 2px 雾钢浅蓝精密指示条
        g.fill(animSlideX + 2, y + 1, animSlideX + min(20, max(6, activeCellW - 4)), y + 3, PanelTheme.ACCENT_ORANGE)

        val slideRight = animSlideX + activeCellW
        for (i in 0 until count) {
            val cx = x + i * cellW
            val cw = if (i == count - 1) (x + w - cx) else cellW
            if (i > 0) {
                g.fill(cx, y + 1, cx + 1, y + h - 1, PanelTheme.LINE_CARD_BORDER)
            }
            val hovered = enabled && mouseX >= cx && mouseX < cx + cw && mouseY >= y && mouseY < y + h
            val hv = motion.widgetHover("seg.$controlId.$i", hovered)

            // 按滑块与当前格的实时重叠比例插值文字反白色，告别点击瞬切
            val overlapPx = (min(slideRight, cx + cw) - max(animSlideX, cx)).coerceAtLeast(0)
            val overlapRatio = (overlapPx.toFloat() / max(1, cw)).coerceIn(0f, 1f)
            val idleFg = PanelTheme.lerpArgb(PanelTheme.TEXT_INK, PanelTheme.ACCENT_ORANGE, hv * 0.8f)
            val fg = PanelTheme.lerpArgb(idleFg, PanelTheme.TEXT_ON_DARK, overlapRatio)

            val txt = ellipsize(labels[i], cw - 6)
            val tx = cx + (cw - this.font.width(txt)) / 2
            val ty = y + (h - 8) / 2
            g.drawString(this.font, txt, tx, ty, fg, false)

            registerHitRegion(
                HitRegion(cx, y, cw, h, widgetId = "seg.$controlId.$i", tooltipKey = tooltipKey, enabled = enabled) {
                    onSelect(i)
                }
            )
        }
    }

    private fun renderPrecisionSlider(
        g: GuiGraphics,
        sliderId: String,
        x: Int,
        y: Int,
        w: Int,
        value: Double,
        minVal: Double,
        maxVal: Double,
        stepVal: Double,
        enabled: Boolean,
        valueText: String,
        tooltipKey: String? = null,
        onValueChange: (Double) -> Unit
    ) {
        val span = (maxVal - minVal).coerceAtLeast(1e-6)
        val norm = ((value - minVal) / span).coerceIn(0.0, 1.0)
        val trackH = 6
        val dragging = activeDragSliderId == sliderId
        val dragFocus = motion.widgetHover("sl.drag.$sliderId", dragging)

        g.fill(x, y, x + w, y + trackH, PanelTheme.PAPER_SUBPANEL)
        PanelTheme.drawOutline(g, x, y, w, trackH, PanelTheme.lerpArgb(PanelTheme.LINE_CARD_BORDER, PanelTheme.ACCENT_ORANGE, dragFocus * 0.7f))
        val fillW = (w * norm).roundToInt()
        if (fillW > 0) {
            val fillCol = PanelTheme.lerpArgb(PanelTheme.INK_CONSOLE, PanelTheme.ACCENT_ORANGE, dragFocus)
            g.fill(x, y, x + fillW, y + trackH, fillCol)
        }

        val knobW = if (dragFocus > 0.25f) 6 else 5
        val knobX = (x + fillW - knobW / 2).coerceIn(x, x + w - knobW)
        val knobCol = PanelTheme.lerpArgb(PanelTheme.INK_CONSOLE, PanelTheme.ACCENT_ORANGE, dragFocus * 0.55f)
        PanelTheme.drawChamferedBox(g, knobX, y - 3, knobW, trackH + 6, chamferBottomRight = 2, fillColor = knobCol)
        g.drawString(this.font, valueText, x + w + 6, y - 1, PanelTheme.TEXT_INK, false)

        val applyNorm: (Double) -> Unit = { n ->
            val raw = minVal + n * span
            val snapped = if (stepVal > 0.0) {
                (kotlin.math.round((raw - minVal) / stepVal) * stepVal + minVal).coerceIn(minVal, maxVal)
            } else {
                raw.coerceIn(minVal, maxVal)
            }
            onValueChange(snapped)
        }

        registerSliderRegion(DragSliderRegion(sliderId, x, y - 5, w, trackH + 10, enabled, applyNorm))
        if (tooltipKey != null) {
            registerHitRegion(HitRegion(x, y - 5, w + 46, trackH + 10, tooltipKey = tooltipKey, enabled = enabled) {})
        }
    }

    private fun drawInteractiveChamferButton(
        g: GuiGraphics,
        id: String,
        label: String,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        mouseX: Int,
        mouseY: Int,
        primary: Boolean,
        accentHighlight: Boolean = false,
        dangerStyle: Boolean = false,
        enabled: Boolean = true,
        tooltipKey: String? = null,
        onClick: () -> Unit
    ) {
        val visibleHit = scissorStack.clipRectToActive(x, y, w, h, clipScratch)
        val hovered = enabled && visibleHit &&
            mouseX >= clipScratch[0] && mouseX < clipScratch[0] + clipScratch[2] &&
            mouseY >= clipScratch[1] && mouseY < clipScratch[1] + clipScratch[3]

        motion.computePassThroughWipe("btn.$id", hovered, wipeSpanScratch)
        val leftRatio = wipeSpanScratch[0]
        val rightRatio = wipeSpanScratch[1]
        val wipeSpan = (rightRatio - leftRatio).coerceIn(0f, 1f)

        val pressAmt = motion.widgetPress("btn.$id")
        val pressInset = if (pressAmt > 0.20f) 1 else 0

        val baseBg = when {
            !enabled -> PanelTheme.PAPER_MUTED_BLOCK
            accentHighlight -> PanelTheme.ACCENT_ORANGE
            dangerStyle -> PanelTheme.PAPER_SUBPANEL
            primary -> PanelTheme.INK_CONSOLE
            else -> PanelTheme.PAPER_SUBPANEL
        }
        val wipeBg = when {
            !enabled -> PanelTheme.PAPER_MUTED_BLOCK
            accentHighlight -> PanelTheme.INK_CONSOLE
            dangerStyle -> PanelTheme.STATE_DANGER
            primary -> PanelTheme.ACCENT_ORANGE
            else -> PanelTheme.ACCENT_ORANGE
        }
        val baseFg = when {
            !enabled -> PanelTheme.TEXT_MUTED
            accentHighlight || primary -> PanelTheme.TEXT_ON_DARK
            dangerStyle -> PanelTheme.STATE_DANGER
            else -> PanelTheme.TEXT_INK
        }
        val hoverFg = if (!enabled) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_ON_DARK

        val borderCol = when {
            pressAmt > 0.08f -> PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, 0.35f + 0.65f * pressAmt)
            !primary && !accentHighlight && wipeSpan < 0.35f -> PanelTheme.LINE_CARD_BORDER
            else -> PanelTheme.TRANSPARENT
        }
        val chamfer = min(5, max(3, h / 4))
        val bx = x + pressInset
        val by = y + pressInset
        val bw = max(4, w - pressInset * 2)
        val bh = max(4, h - pressInset * 2)

        // 1. 静态底座斜切几何体
        PanelTheme.drawChamferedBox(
            g = g,
            x = bx,
            y = by,
            w = bw,
            h = bh,
            chamferBottomRight = chamfer,
            fillColor = baseBg,
            outlineColor = borderCol
        )

        // 2. 穿出式擦入/退场填充 + 前沿航天橙扫描光刃 + 3 道深度扫描细纹（纯几何，零 scissor）
        if (enabled && wipeSpan > 0.012f) {
            val wipeFill = if (pressAmt > 0.15f) PanelTheme.lerpArgb(wipeBg, PanelTheme.INK_CONSOLE, 0.20f) else wipeBg
            SmoothVectorRenderer.drawSmoothChamferedPassThroughWipe(
                g,
                bx.toFloat(),
                by.toFloat(),
                bw.toFloat(),
                bh.toFloat(),
                chamfer.toFloat(),
                leftRatio,
                rightRatio,
                wipeFill,
                PanelTheme.ACCENT_ORANGE,
                PanelTheme.withAlpha(PanelTheme.PAPER_CARD_SPECULAR, 0.40f)
            )
        }

        // 3. 按下瞬间四角精密定位微卡扣反馈（180ms 弹性收敛）
        if (enabled && pressAmt > 0.08f) {
            val brkCol = PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, pressAmt)
            g.fill(x - 1, y - 1, x + 3, y, brkCol)
            g.fill(x - 1, y - 1, x, y + 3, brkCol)
            g.fill(x + w - 3, y + h, x + w + 1, y + h + 1, brkCol)
            g.fill(x + w, y + h - 3, x + w + 1, y + h + 1, brkCol)
        }

        // 4. 逐字符跨界反白绘制：色带覆盖区间内使用反白亮色，未覆盖区间保持原色高对比度
        val tx = bx + max(3, (bw - this.font.width(label)) / 2)
        val ty = by + max(2, (bh - 8) / 2)
        if (!enabled || wipeSpan <= 0.015f) {
            g.drawString(this.font, label, tx, ty, baseFg, false)
        } else if (wipeSpan >= 0.985f || baseFg == hoverFg) {
            g.drawString(this.font, label, tx, ty, hoverFg, false)
        } else {
            val wipePxLeft = bx + bw * leftRatio
            val wipePxRight = bx + bw * rightRatio
            var charX = tx
            for (ch in label) {
                val s = ch.toString()
                val cw = this.font.width(s)
                val center = charX + cw * 0.5f
                val chCol = if (center >= wipePxLeft && center <= wipePxRight) hoverFg else baseFg
                g.drawString(this.font, s, charX, ty, chCol, false)
                charX += cw
            }
        }

        registerHitRegion(
            HitRegion(x, y, w, h, widgetId = "btn.$id", tooltipKey = tooltipKey, enabled = enabled, onClick = onClick)
        )
    }

    // =========================================================================
    // 底部操作条、熔断保护降级卡、浮动提示与本地预览投射
    // =========================================================================

    private fun renderFooterBar(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, mouseX: Int, mouseY: Int) {
        g.fill(x, y, x + w, y + h, PanelTheme.PAPER_FOOTER)
        g.fill(x, y, x + w, y + 1, PanelTheme.LINE_CARD_BORDER)

        val locked = viewModel.isReadOnlyLocked
        val unsaved = viewModel.hasUnsavedDrafts

        val saveLabel = tr("epiphy_surface2d.panel.footer.saveBtn")
        val cancelLabel = tr("epiphy_surface2d.panel.footer.cancelBtn")
        val resetLabel = tr("epiphy_surface2d.panel.footer.resetBtn")

        val saveW = max(78, this.font.width(saveLabel) + 18)
        val cancelW = max(48, this.font.width(cancelLabel) + 16)
        val resetW = max(56, this.font.width(resetLabel) + 16)
        val btnH = 20
        val btnY = y + (h - btnH) / 2

        val onControlsTab = viewModel.activeTab == PanelWorkspaceTab.MODULE_CONTROLS
        val saveX = x + w - saveW - 10
        val cancelX = saveX - cancelW - 6
        val resetX = cancelX - resetW - 6

        if (onControlsTab) {
            drawInteractiveChamferButton(
                g = g,
                id = "footer.reset",
                label = resetLabel,
                x = resetX,
                y = btnY,
                w = resetW,
                h = btnH,
                mouseX = mouseX,
                mouseY = mouseY,
                primary = false,
                enabled = !locked
            ) {
                viewModel.resetActiveSectionDrafts()
            }
        }

        drawInteractiveChamferButton(
            g = g,
            id = "footer.cancel",
            label = cancelLabel,
            x = cancelX,
            y = btnY,
            w = cancelW,
            h = btnH,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = false
        ) {
            onClose()
        }

        drawInteractiveChamferButton(
            g = g,
            id = "footer.save",
            label = saveLabel,
            x = saveX,
            y = btnY,
            w = saveW,
            h = btnH,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = true,
            accentHighlight = unsaved,
            enabled = !locked
        ) {
            viewModel.commitAllDrafts()
        }

        val dotCol: Int
        val statusText: String
        when {
            locked -> {
                dotCol = PanelTheme.STATE_DANGER
                statusText = tr("epiphy_surface2d.panel.footer.quarantineReadOnly")
            }
            viewModel.failedSaveSectionIds.isNotEmpty() -> {
                dotCol = PanelTheme.STATE_DANGER
                statusText = tr(
                    "epiphy_surface2d.panel.footer.partialSavePending",
                    viewModel.lastSavedSectionCount,
                    viewModel.activeSections.size,
                    viewModel.failedSaveSectionIds.joinToString(", ")
                )
            }
            unsaved -> {
                dotCol = PanelTheme.ACCENT_ORANGE
                statusText = tr("epiphy_surface2d.panel.footer.unsavedChanges")
            }
            else -> {
                dotCol = PanelTheme.STATE_OK
                statusText = tr("epiphy_surface2d.panel.footer.synced")
            }
        }
        val statusRightEdge = if (onControlsTab) resetX else cancelX
        val maxStatusW = max(60, statusRightEdge - (x + 22))
        PanelTheme.drawStatusDot(g, (x + 12).toFloat(), (y + h * 0.5f), radius = 2.4f, color = dotCol)
        g.drawString(this.font, ellipsize(statusText, maxStatusW), x + 19, y + (h - 8) / 2, PanelTheme.TEXT_BODY, false)
    }

    private fun renderToastBannerIfActive(g: GuiGraphics, sx: Int, y: Int, sw: Int) {
        val toast = viewModel.activeToast ?: return
        val reveal = motion.currentToastReveal()
        if (reveal <= 0.02f) return
        val msg = tr(toast.messageKey, *toast.args.toTypedArray())
        val boxW = min(sw - 32, max(160, this.font.width(msg) + 28))
        val boxX = sx + (sw - boxW) / 2
        val slideOffset = ((1f - reveal) * 6f).roundToInt()
        val drawY = y + slideOffset

        PanelTheme.drawChamferedBox(
            g = g,
            x = boxX,
            y = drawY,
            w = boxW,
            h = 22,
            chamferBottomRight = 5,
            fillColor = PanelTheme.withAlpha(PanelTheme.INK_CONSOLE, reveal)
        )
        val barCol = if (toast.ok) PanelTheme.ACCENT_ORANGE else PanelTheme.STATE_DANGER
        g.fill(boxX, drawY, boxX + 4, drawY + 22, PanelTheme.withAlpha(barCol, reveal))
        g.drawString(
            this.font,
            ellipsize(msg, boxW - 16),
            boxX + 10,
            drawY + 7,
            PanelTheme.withAlpha(PanelTheme.TEXT_ON_DARK, reveal),
            false
        )
    }

    private fun renderHoveredTooltip(g: GuiGraphics, mouseX: Int, mouseY: Int) {
        if (activeDragSliderId != null) {
            hoveredTooltipKeyId = ""
            return
        }
        val hoveredHit = hitRegions.asReversed().firstOrNull { it.contains(mouseX.toDouble(), mouseY.toDouble()) }
        val text = when {
            hoveredHit == null -> null
            hoveredHit.rawTooltipText != null -> hoveredHit.rawTooltipText
            hoveredHit.tooltipKey != null -> {
                val resolved = tr(hoveredHit.tooltipKey, *hoveredHit.tooltipArgs.toTypedArray())
                if (resolved == hoveredHit.tooltipKey) null else resolved
            }
            else -> null
        }
        if (text.isNullOrBlank()) {
            hoveredTooltipKeyId = ""
            return
        }

        val sig = "${hoveredHit!!.x}:${hoveredHit.y}:${text.hashCode()}"
        val nowMs = System.currentTimeMillis()
        if (sig != hoveredTooltipKeyId) {
            hoveredTooltipKeyId = sig
            hoveredTooltipStartMs = nowMs
            return
        }
        val elapsedMs = nowMs - hoveredTooltipStartMs
        if (elapsedMs < 320L) return
        val fadeAlpha = ((elapsedMs - 320L) / 130f).coerceIn(0.05f, 1f)

        val rawLines = text.split('\n').filter { it.isNotBlank() }
        if (rawLines.isEmpty()) return
        val screenFont = this.font
        val wrapped = ArrayList<net.minecraft.util.FormattedCharSequence>()
        for (ln in rawLines) {
            wrapped.addAll(screenFont.split(net.minecraft.network.chat.Component.literal(ln), 236))
        }
        if (wrapped.isEmpty()) return

        val maxLineW = wrapped.maxOf { screenFont.width(it) }
        val boxW = maxLineW + 14
        val boxH = wrapped.size * 11 + 10
        val tx = (mouseX + 10).coerceIn(6, max(6, this.width - boxW - 6))
        val topBarBottom = shellY() + PanelTheme.TOP_BAR_HEIGHT + PanelTheme.RIBBON_HEIGHT + 3
        val rawTy = if (mouseY <= topBarBottom) max(topBarBottom, mouseY + 14) else (mouseY + 12)
        val ty = rawTy.coerceIn(6, max(6, this.height - boxH - 6))

        g.pose().withPose {
            translate(0.0, 0.0, 300.0)
            PanelTheme.drawChamferedBox(
                g, tx, ty, boxW, boxH,
                chamferBottomRight = 5,
                fillColor = PanelTheme.withAlpha(PanelTheme.INK_CONSOLE, fadeAlpha)
            )
            g.fill(tx, ty, tx + 22, ty + 2, PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, fadeAlpha))
            g.fill(tx + 24, ty, tx + 30, ty + 2, PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, fadeAlpha))
            val txtCol = PanelTheme.withAlpha(PanelTheme.TEXT_ON_DARK, fadeAlpha)
            for ((idx, seq) in wrapped.withIndex()) {
                g.drawString(screenFont, seq, tx + 7, ty + 6 + idx * 11, txtCol, false)
            }
        }
    }

    private fun renderSubViewGuarded(
        g: GuiGraphics,
        breaker: RenderFaultCircuitBreaker,
        vx: Int,
        vy: Int,
        vw: Int,
        mouseX: Int,
        mouseY: Int,
        block: () -> Int
    ): Int {
        if (breaker.isTripped) {
            val cardW = min(vw - 28, 320)
            val cardX = vx + (vw - cardW) / 2
            val cardY = vy + 24
            PanelTheme.drawEditorialSheet(g, cardX, cardY, cardW, 64, anchorColor = PanelTheme.STATE_DANGER)
            g.drawString(
                this.font,
                ellipsize(tr("epiphy_surface2d.panel.breaker.trippedTitle"), cardW - 20),
                cardX + 10,
                cardY + 12,
                PanelTheme.STATE_DANGER,
                false
            )
            val rstLabel = tr("epiphy_surface2d.panel.breaker.resetBtn")
            val rstW = this.font.width(rstLabel) + 18
            drawInteractiveChamferButton(
                g, "brk.reset", rstLabel, cardX + 10, cardY + 34, rstW, 20, mouseX, mouseY, primary = true, dangerStyle = true
            ) {
                breaker.reset()
            }
            return 100
        }
        var heightOut = 100
        val savedDepth = scissorStack.currentDepth()
        breaker.runGuarded {
            heightOut = block()
        }
        while (scissorStack.currentDepth() > savedDepth) {
            scissorStack.pop(g)
        }
        return heightOut
    }

    private fun projectLocalPreviewBanner() {
        val env = Surface2DFrameEnvelope(
            action = SurfaceAction.PUSH,
            namespace = PREVIEW_NAMESPACE,
            slotId = "console_stage_preview",
            group = "preview",
            lifeMode = SurfaceLifeMode.TIMED,
            stayMs = viewModel.sandboxStayMs,
            fadeMs = 360,
            posPreset = "above_hotbar",
            scale = viewModel.sandboxScale.toFloat(),
            angleDeg = viewModel.sandboxAngleDeg.toFloat(),
            title = tr("epiphy_surface2d.panel.debug.previewHeadline"),
            sub = tr("epiphy_surface2d.panel.debug.previewSubline"),
            colorRgb = PanelTheme.rgb24(viewModel.sandboxAccentColorArgb()),
            outlineMode = TextOutlineMode.GLOW,
            shakeMode = viewModel.sandboxShakeMode,
            typewriter = viewModel.sandboxTypewriter
        )
        Surface2DClientEngine.enqueueEnvelope(env)
    }

    // =========================================================================
    // 鼠标、滚轮与键盘事件处理（支持小键盘 Num 呼出键再次按下收起面板）
    // =========================================================================

    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (motion.isClosing) return true
        val dd = activeControlDropdown
        if (dd != null) {
            return dd.mouseClicked(mouseX, mouseY, button)
        }
        // 右键点击交互拓扑画布中的任意节点：临时隐藏该节点及杂乱连线以辅助聚焦分析
        if (button == 1 && viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY && activeGraphSupportsCamera) {
            val hitNode = cachedGraphTargets.asReversed().firstOrNull {
                mouseX >= it.x && mouseX < it.x + it.w && mouseY >= it.y && mouseY < it.y + it.h
            }
            if (hitNode != null) {
                graphCamera.hideNode(hitNode.nodeId)
                return true
            }
        }
        if (button == 0) {
            searchInputFocused = false
            searchSelectionAll = false
            draggingGraphCanvas = false
            pendingDragNode = null
            draggingNodeId = null
            nodeDragMoved = false
            for (sl in sliderRegions.asReversed()) {
                if (sl.enabled && sl.contains(mouseX, mouseY)) {
                    activeDragSliderId = sl.id
                    sl.applyMouseX(mouseX)
                    return true
                }
            }
            if (mainScrollbar.mouseClicked(mouseX, mouseY, targetScrollY) { next ->
                    targetScrollY = next.coerceIn(0.0, maxScrollY())
                    clampScroll()
                }
            ) {
                return true
            }
            // 在交互拓扑画布内左键点中节点时，先记录待拖拽态（拖动 >4px 移动该节点，原地释放则执行选中/双击）
            if (viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY && activeGraphSupportsCamera) {
                val cb = cachedGraphCanvasBounds
                if (cb[2] > 0 && mouseX >= cb[0] && mouseX < cb[0] + cb[2] && mouseY >= cb[1] && mouseY < cb[1] + cb[3]) {
                    val hitNode = cachedGraphTargets.asReversed().firstOrNull {
                        mouseX >= it.x && mouseX < it.x + it.w && mouseY >= it.y && mouseY < it.y + it.h
                    }
                    if (hitNode != null) {
                        pendingDragNode = hitNode
                        nodeDragStartX = mouseX
                        nodeDragStartY = mouseY
                        nodeDragMoved = false
                        return true
                    }
                }
            }
            // 概览页视口内优先使用逆仿射坐标命中环形扇区与圆盘，再匹配常规矩形热区
            val vb = overviewViewportBounds
            val inOvViewport = viewModel.activeTab == PanelWorkspaceTab.OVERVIEW_GUIDE &&
                mouseX >= vb[0] && mouseX < vb[0] + vb[2] &&
                mouseY >= vb[1] && mouseY < vb[1] + vb[3]
            var testMx = mouseX
            var testMy = mouseY
            if (inOvViewport && overviewTiltActive) {
                inverseProjectOverviewPoint(
                    mouseX,
                    mouseY,
                    overviewTiltCx,
                    overviewTiltCy,
                    overviewParallaxX,
                    overviewParallaxY,
                    overviewTiltWeight,
                    overviewInvMouseScratch
                )
                testMx = overviewInvMouseScratch[0]
                testMy = overviewInvMouseScratch[1]
            }
            if (inOvViewport) {
                for (handler in overviewPolarHandlers.asReversed()) {
                    if (handler(testMx, testMy)) {
                        return true
                    }
                }
            }
            val hit = hitRegions.asReversed().firstOrNull {
                if (inOvViewport && it.y >= vb[1] && it.y + it.h <= vb[1] + vb[3]) {
                    it.contains(testMx, testMy)
                } else {
                    it.contains(mouseX, mouseY)
                }
            }
            if (hit != null) {
                if (hit.enabled) {
                    if (hit.widgetId != null) {
                        motion.triggerWidgetPress(hit.widgetId)
                    }
                    hit.onClick.invoke()
                } else if (viewModel.isReadOnlyLocked) {
                    viewModel.postToast(false, "epiphy_surface2d.panel.toast.quarantineLocked")
                }
                return true
            }
            if (viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY && activeGraphSupportsCamera) {
                val cb = cachedGraphCanvasBounds
                if (cb[2] > 0 && mouseX >= cb[0] && mouseX < cb[0] + cb[2] && mouseY >= cb[1] && mouseY < cb[1] + cb[3]) {
                    draggingGraphCanvas = true
                    return true
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button)
    }

    override fun mouseDragged(mouseX: Double, mouseY: Double, button: Int, dragX: Double, dragY: Double): Boolean {
        val dd = activeControlDropdown
        if (dd != null && button == 0) {
            return dd.mouseDragged(mouseY)
        }
        if (button == 0 && mainScrollbar.dragging) {
            mainScrollbar.mouseDragged(mouseY) { next ->
                targetScrollY = next.coerceIn(0.0, maxScrollY())
                clampScroll()
            }
            return true
        }
        val dragId = activeDragSliderId
        if (button == 0 && dragId != null) {
            val sl = sliderRegions.firstOrNull { it.id == dragId }
            if (sl != null && sl.enabled) {
                sl.applyMouseX(mouseX)
                return true
            }
        }
        val pend = pendingDragNode
        if (button == 0 && pend != null && activeGraphSupportsCamera) {
            if (!nodeDragMoved && kotlin.math.hypot(mouseX - nodeDragStartX, mouseY - nodeDragStartY) >= 4.0) {
                nodeDragMoved = true
                draggingNodeId = pend.nodeId
            }
            if (nodeDragMoved && draggingNodeId != null) {
                graphCamera.dragNodeBy(draggingNodeId!!, dragX.toFloat(), dragY.toFloat())
                return true
            }
        }
        if (button == 0 && draggingGraphCanvas && activeGraphSupportsCamera) {
            graphCamera.panBy(dragX.toFloat(), dragY.toFloat())
            return true
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY)
    }

    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        val dd = activeControlDropdown
        if (dd != null) {
            dd.mouseReleased()
            return true
        }
        if (button == 0) {
            if (mainScrollbar.dragging) {
                mainScrollbar.mouseReleased()
                return true
            }
            if (activeDragSliderId != null) {
                activeDragSliderId = null
                return true
            }
            val pend = pendingDragNode
            if (pend != null) {
                val wasDragged = nodeDragMoved
                pendingDragNode = null
                draggingNodeId = null
                nodeDragMoved = false
                if (!wasDragged) {
                    val nowMs = System.currentTimeMillis()
                    if (pend.doubleClickPivot != null && lastClickedNodeId == pend.nodeId && (nowMs - lastClickedNodeMs) <= 380L) {
                        lastClickedNodeId = null
                        navigateToTopologyPivot(pend.doubleClickPivot)
                    } else {
                        lastClickedNodeId = pend.nodeId
                        lastClickedNodeMs = nowMs
                        pend.onClick()
                    }
                }
                return true
            }
            if (draggingGraphCanvas) {
                draggingGraphCanvas = false
                return true
            }
        }
        return super.mouseReleased(mouseX, mouseY, button)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, delta: Double): Boolean {
        if (motion.isClosing) return true
        val dd = activeControlDropdown
        if (dd != null) {
            return dd.mouseScrolled(delta)
        }
        activeControlDropdown = null
        if (viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY) {
            val ib = cachedInspectorScrollBounds
            if (ib[2] > 0 && inspectorMaxScrollY > 0.0 &&
                mouseX >= ib[0] && mouseX < ib[0] + ib[2] &&
                mouseY >= ib[1] && mouseY < ib[1] + ib[3]
            ) {
                inspectorScrollY = (inspectorScrollY - delta * 18.0).coerceIn(0.0, inspectorMaxScrollY)
                return true
            }
            if (activeGraphSupportsCamera) {
                val cb = cachedGraphCanvasBounds
                if (cb[2] > 0 && mouseX >= cb[0] && mouseX < cb[0] + cb[2] && mouseY >= cb[1] && mouseY < cb[1] + cb[3]) {
                    val factor = if (delta > 0.0) 1.14f else (1f / 1.14f)
                    graphCamera.zoomAt(factor, (mouseX - cb[0]).toFloat(), (mouseY - cb[1]).toFloat())
                    return true
                }
            }
            val b = cachedTopologyListBounds
            if (b[2] > 0 && mouseX >= b[0] && mouseX < b[0] + b[2] && mouseY >= b[1] && mouseY < b[1] + b[3]) {
                topologyListScrollY = (topologyListScrollY - delta * 22.0).coerceIn(0.0, topologyListMaxScroll)
                return true
            }
        }
        targetScrollY = (targetScrollY - delta * 24.0).coerceIn(0.0, maxScrollY())
        return true
    }

    override fun charTyped(codePoint: Char, modifiers: Int): Boolean {
        if (searchInputFocused && SharedConstants.isAllowedChatCharacter(codePoint)) {
            val base = if (searchSelectionAll) "" else viewModel.topologyFilterQuery
            searchSelectionAll = false
            viewModel.updateTopologyFilter((base + codePoint).take(128))
            return true
        }
        return super.charTyped(codePoint, modifiers)
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        if (searchInputFocused) {
            when {
                keyCode == GLFW.GLFW_KEY_BACKSPACE -> {
                    val cur = viewModel.topologyFilterQuery
                    if (searchSelectionAll) {
                        viewModel.updateTopologyFilter("")
                        searchSelectionAll = false
                    } else if (cur.isNotEmpty()) {
                        viewModel.updateTopologyFilter(cur.dropLast(1))
                    }
                    return true
                }
                Screen.isSelectAll(keyCode) -> {
                    searchSelectionAll = true
                    return true
                }
                Screen.isPaste(keyCode) -> {
                    val pasted = Minecraft.getInstance().keyboardHandler.clipboard.filter(SharedConstants::isAllowedChatCharacter)
                    val prefix = if (searchSelectionAll) "" else viewModel.topologyFilterQuery
                    searchSelectionAll = false
                    viewModel.updateTopologyFilter((prefix + pasted).take(128))
                    return true
                }
                keyCode == GLFW.GLFW_KEY_ESCAPE || keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER -> {
                    searchInputFocused = false
                    searchSelectionAll = false
                    return true
                }
            }
        } else {
            if (activeControlDropdown != null && keyCode == GLFW.GLFW_KEY_ESCAPE) {
                activeControlDropdown = null
                return true
            }
            val pressedKey = InputConstants.getKey(keyCode, scanCode)
            if (keyCode == GLFW.GLFW_KEY_ESCAPE ||
                (pressedKey != InputConstants.UNKNOWN && EpiphySurface2DClientBootstrap.openPanelKeyMapping.key == pressedKey)
            ) {
                onClose()
                return true
            }
        }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    override fun onClose() {
        if (motion.isClosing) {
            finishCloseNow()
        } else {
            searchInputFocused = false
            draggingGraphCanvas = false
            activeDragSliderId = null
            motion.triggerScreenExit()
        }
    }

    private fun finishCloseNow() {
        Surface2DClientEngine.clearByOwnerNamespace(PREVIEW_NAMESPACE)
        this.minecraft?.setScreen(parent)
    }

    override fun isPauseScreen(): Boolean = false

    private fun formatHealthRowLabel(hc: PanelHealthRow): String {
        val groupKey = ControlPanelRegistry.resolveHealthGroupLabelKey(hc.groupId)
        val groupText = if (groupKey != null) {
            val resolved = tr(groupKey)
            if (resolved == groupKey) hc.groupId else resolved
        } else {
            hc.groupId
        }
        val checkKey = ControlPanelRegistry.resolveHealthCheckLabelKey(hc.groupId, hc.checkName)
        val checkText = if (checkKey != null) {
            val resolved = tr(checkKey)
            if (resolved == checkKey) hc.checkName else resolved
        } else {
            hc.checkName
        }
        return "$groupText · $checkText"
    }

    private fun ellipsize(text: String, maxWidth: Int): String {
        if (maxWidth <= 8) return ""
        if (this.font.width(text) <= maxWidth) return text
        val dots = ".."
        val targetW = (maxWidth - this.font.width(dots)).coerceAtLeast(4)
        return this.font.plainSubstrByWidth(text, targetW) + dots
    }
}
