// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelWorkspaceTab
import dev.epiphy.client.debug.EpiphyRenderPerfReporter
import dev.epiphy.client.util.RenderFaultCircuitBreaker
import dev.epiphy.client.util.withPose
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.debug.HealthCheckItem
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.core.storage.AtomicJsonStore
import dev.epiphy.surface2d.client.hook.GuiInterceptionHooks
import dev.epiphy.surface2d.client.scene.Surface2DClientEngine
import dev.epiphy.surface2d.common.Surface2DFrameEnvelope
import dev.epiphy.surface2d.common.SurfaceAction
import dev.epiphy.surface2d.common.SurfaceLifeMode
import dev.epiphy.surface2d.common.TextOutlineMode
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import org.lwjgl.glfw.GLFW
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Epiphy 工业几何控制面板、新手引导、EOM 拓扑检视与 2D 动效调试宿主界面。
 *
 * 工作机制与已知边界：
 * 1. 基于 [ControlPanelViewModel] 无头状态机、[PanelTheme] 集中式语义色板与 [PanelMotionController] 原生 2D 轨迹动效构建；
 * 2. 视口嵌套裁剪统一经 [ScissorStack] 在 `try / finally` 中配对闭合，四个顶层工作区各自挂载独立的 [RenderFaultCircuitBreaker]，
 *    单个工作区绘制异常仅降级显示故障隔离卡片而不中断客户端主渲染循环；
 * 3. `render()` 循环严格维持纯读取幂等，一切配置写盘、快照导出与本地预览派发均仅在鼠标或键盘交互回调中触发；
 * 4. 已知边界：本阶段底座接入 `Core`、`EOM` 与 `Surface2D` 三大核心组件；当关闭界面时，会自动清理本地 `epiphy_panel_preview` 沙盒命名空间下的试播图层并丢弃未点击保存的草稿变更。
 */
class EpiphyControlPanelScreen @JvmOverloads constructor(
    private val parent: Screen?,
    private val initialFocusSectionId: String? = null,
    private val initialTab: PanelWorkspaceTab? = null
) : Screen(BusMessages.ui("epiphy_surface2d.panel.title")) {

    companion object {
        const val PREVIEW_NAMESPACE: String = "epiphy_panel_preview"
    }

    private class HitRegion(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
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

    private val overviewBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Overview", 3)
    private val controlsBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Controls", 3)
    private val eomBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.EomTopology", 3)
    private val debugBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.DebugWorkbench", 3)

    private val hitRegions = ArrayList<HitRegion>(96)
    private val sliderRegions = ArrayList<DragSliderRegion>(12)
    private var activeDragSliderId: String? = null
    private var searchInputFocused: Boolean = false

    private var targetScrollY: Double = 0.0
    private var measuredContentHeight: Int = 0
    private var cachedHealthChecks: List<HealthCheckItem> = emptyList()
    private var initializedOnce: Boolean = false

    override fun init() {
        super.init()
        if (!initializedOnce) {
            initializedOnce = true
            viewModel.initializeSession(initialFocusSectionId, initialTab)
            refreshCachedHealthChecks()
            motion.triggerTabSwitch(snapScrollZero = true)
        }
    }

    private fun shellX(): Int = max(8, (this.width - shellWidth()) / 2)
    private fun shellY(): Int = max(6, (this.height - shellHeight()) / 2)
    private fun shellWidth(): Int = (this.width - 16).coerceIn(300, 680)
    private fun shellHeight(): Int = (this.height - 12).coerceIn(210, 430)

    private fun sidebarWidth(): Int = if (shellWidth() < 420) 104 else PanelTheme.SIDEBAR_WIDTH
    private fun viewportX(): Int = shellX() + sidebarWidth() + 1
    private fun viewportY(): Int = shellY() + PanelTheme.HEADER_HEIGHT + 1
    private fun viewportWidth(): Int = max(120, shellWidth() - sidebarWidth() - 1)
    private fun viewportHeight(): Int = max(80, shellHeight() - PanelTheme.HEADER_HEIGHT - PanelTheme.FOOTER_HEIGHT - 2)

    private fun maxScrollY(): Double = max(0, measuredContentHeight - viewportHeight() + 16).toDouble()

    private fun clampScroll() {
        targetScrollY = targetScrollY.coerceIn(0.0, maxScrollY())
    }

    private fun switchWorkspace(tab: PanelWorkspaceTab) {
        if (viewModel.activeTab != tab) {
            viewModel.switchTab(tab)
            searchInputFocused = false
            targetScrollY = 0.0
            motion.triggerTabSwitch(snapScrollZero = true)
            if (tab == PanelWorkspaceTab.DEBUG_WORKBENCH) {
                refreshCachedHealthChecks()
            }
        }
    }

    private fun refreshCachedHealthChecks() {
        cachedHealthChecks = runCatching {
            EpiphyRuntime.ensureInitialized()
            EpiphyRuntime.debugHub.collectAllHealthChecks()
        }.getOrDefault(emptyList())
    }

    override fun render(guiGraphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        viewModel.expireToastIfElapsed()
        hitRegions.clear()
        sliderRegions.clear()

        val sx = shellX()
        val sy = shellY()
        val sw = shellWidth()
        val sh = shellHeight()
        val sideW = sidebarWidth()
        val vx = viewportX()
        val vy = viewportY()
        val vw = viewportWidth()
        val vh = viewportHeight()

        val tabOrd = viewModel.activeTab.ordinal
        val navTargetY = (sy + PanelTheme.HEADER_HEIGHT + 12 + tabOrd * 32).toDouble()
        clampScroll()
        motion.stepFrame(
            nowNanos = System.nanoTime(),
            targetNavCursorY = navTargetY,
            targetScrollY = targetScrollY,
            targetGuideProgress = viewModel.onboardingProgressRatio(),
            toastVisible = viewModel.activeToast != null
        )

        // 1. 全屏半透明遮罩与主壳体外框
        guiGraphics.fill(0, 0, this.width, this.height, PanelTheme.BG_SCREEN_SCRIM)
        guiGraphics.fill(sx, sy, sx + sw, sy + sh, PanelTheme.BG_SHELL)
        PanelTheme.drawOutline(guiGraphics, sx, sy, sw, sh, PanelTheme.LINE_BORDER)
        PanelTheme.drawCornerTicks(guiGraphics, sx, sy, sw, sh, 6, PanelTheme.ACCENT_CYAN)

        // 2. 顶部模式感知横幅 + 2D 渲染器动态视差遥测饰带
        renderHeaderBar(guiGraphics, sx, sy, sw, mouseX, mouseY)

        // 3. 左侧工业轨道导航栏
        renderSidebar(guiGraphics, sx, sy + PanelTheme.HEADER_HEIGHT + 1, sideW, vh, mouseX, mouseY)

        // 4. 右侧主视口（配对裁剪栈 + 分区熔断保护 + 切页平滑过渡）
        guiGraphics.fill(vx, vy, vx + vw, vy + vh, PanelTheme.BG_VIEWPORT)
        PanelTheme.drawSparseDotGrid(guiGraphics, vx, vy, vw, vh, 22)

        val mouseInViewport = mouseX in vx until (vx + vw) && mouseY in vy until (vy + vh)
        val effMouseX = if (mouseInViewport) mouseX else -10000
        val effMouseY = if (mouseInViewport) mouseY else -10000

        val visible = scissorStack.push(guiGraphics, vx, vy, vx + vw, vy + vh)
        try {
            if (visible) {
                val reveal = motion.currentPageReveal()
                val slideOffsetY = ((1f - reveal) * 7f).roundToInt()
                val scrollPx = motion.currentScrollY().roundToInt()
                val contentStartY = vy + PanelTheme.INNER_PAD - scrollPx + slideOffsetY
                val innerX = vx + PanelTheme.INNER_PAD
                val innerW = max(80, vw - PanelTheme.INNER_PAD * 2 - 6)

                guiGraphics.pose().withPose {
                    val endY = when (viewModel.activeTab) {
                        PanelWorkspaceTab.OVERVIEW_GUIDE -> renderWithBreaker(
                            guiGraphics,
                            overviewBreaker,
                            innerX,
                            vy + 12,
                            innerW
                        ) {
                            renderOverviewAndGuideTab(guiGraphics, innerX, contentStartY, innerW, effMouseX, effMouseY)
                        }

                        PanelWorkspaceTab.MODULE_CONTROLS -> renderWithBreaker(
                            guiGraphics,
                            controlsBreaker,
                            innerX,
                            vy + 12,
                            innerW
                        ) {
                            renderModuleControlsTab(guiGraphics, innerX, contentStartY, innerW, effMouseX, effMouseY)
                        }

                        PanelWorkspaceTab.EOM_TOPOLOGY -> renderWithBreaker(
                            guiGraphics,
                            eomBreaker,
                            innerX,
                            vy + 12,
                            innerW
                        ) {
                            renderEomTopologyTab(guiGraphics, innerX, contentStartY, innerW, effMouseX, effMouseY)
                        }

                        PanelWorkspaceTab.DEBUG_WORKBENCH -> renderWithBreaker(
                            guiGraphics,
                            debugBreaker,
                            innerX,
                            vy + 12,
                            innerW
                        ) {
                            renderDebugWorkbenchTab(guiGraphics, innerX, contentStartY, innerW, effMouseX, effMouseY)
                        }
                    }
                    measuredContentHeight = max(0, endY - contentStartY)
                }
            }
        } finally {
            scissorStack.pop(guiGraphics)
        }

        // 视口右侧精密滚动刻度条
        val maxScr = maxScrollY()
        if (maxScr > 1.0) {
            val trackX = vx + vw - 5
            val trackY = vy + 4
            val trackH = max(16, vh - 8)
            val thumbH = ((vh.toDouble() / max(1, measuredContentHeight + 16)) * trackH).roundToInt().coerceIn(18, trackH)
            val ratio = (motion.currentScrollY() / maxScr).coerceIn(0.0, 1.0)
            val thumbY = trackY + ((trackH - thumbH) * ratio).roundToInt()
            guiGraphics.fill(trackX, trackY, trackX + 2, trackY + trackH, PanelTheme.LINE_SUBTLE)
            guiGraphics.fill(trackX, thumbY, trackX + 2, thumbY + thumbH, PanelTheme.ACCENT_CYAN)
        }

        // 5. 底部操作与草稿状态栏
        renderFooterBar(guiGraphics, sx, sy + sh - PanelTheme.FOOTER_HEIGHT, sw, PanelTheme.FOOTER_HEIGHT, mouseX, mouseY)

        // 6. 浮动反馈通知条
        renderToastBannerIfActive(guiGraphics, vx, sy + sh - PanelTheme.FOOTER_HEIGHT - 24, vw)

        // 7. 悬停双语提示框
        renderHoveredTooltip(guiGraphics, mouseX, mouseY)
    }

    private inline fun renderWithBreaker(
        guiGraphics: GuiGraphics,
        breaker: RenderFaultCircuitBreaker,
        x: Int,
        fallbackY: Int,
        w: Int,
        block: () -> Int
    ): Int {
        if (breaker.isTripped) {
            return renderCircuitTrippedCard(guiGraphics, breaker, x, fallbackY, w)
        }
        val savedDepth = scissorStack.currentDepth()
        return try {
            val outY = block()
            breaker.recordSuccess()
            outY
        } catch (t: Throwable) {
            while (scissorStack.currentDepth() > savedDepth) {
                scissorStack.pop(guiGraphics)
            }
            breaker.recordFailure(t)
            renderCircuitTrippedCard(guiGraphics, breaker, x, fallbackY, w)
        }
    }

    private fun renderCircuitTrippedCard(
        g: GuiGraphics,
        breaker: RenderFaultCircuitBreaker,
        x: Int,
        y: Int,
        w: Int
    ): Int {
        val h = 54
        PanelTheme.drawIndustrialCard(g, x, y, w, h, PanelTheme.STATE_CRIMSON_DIM, PanelTheme.STATE_CRIMSON, PanelTheme.STATE_CRIMSON)
        g.drawString(this.font, BusMessages.ui("epiphy_surface2d.panel.breaker.trippedTitle"), x + 10, y + 8, PanelTheme.TEXT_PRIMARY, false)
        g.drawString(this.font, breaker.channelTag, x + 10, y + 21, PanelTheme.TEXT_SECONDARY, false)
        drawActionButton(
            g = g,
            x = x + 10,
            y = y + 34,
            w = 96,
            h = 15,
            label = BusMessages.ui("epiphy_surface2d.panel.breaker.resetBtn").string,
            accent = PanelTheme.ACCENT_CYAN,
            mouseX = -1,
            mouseY = -1,
            enabled = true
        ) {
            breaker.reset()
        }
        return y + h
    }

    private fun renderHeaderBar(g: GuiGraphics, sx: Int, sy: Int, sw: Int, mouseX: Int, mouseY: Int) {
        val h = PanelTheme.HEADER_HEIGHT
        val mode = viewModel.operatingMode
        val modeAccent = PanelTheme.modeAccent(mode)

        g.fill(sx + 1, sy + 1, sx + sw - 1, sy + h, PanelTheme.BG_HEADER)
        g.fill(sx + 1, sy + h, sx + sw - 1, sy + h + 1, PanelTheme.LINE_BORDER)
        g.fill(sx + 1, sy + 1, sx + 4, sy + h, modeAccent)

        val badgeEnd = sx + 10 + PanelTheme.drawIndexBadge(
            g,
            this.font,
            "EPIPHY // SYS",
            sx + 10,
            sy + 6,
            modeAccent,
            PanelTheme.modeDimBg(mode)
        )
        g.drawString(this.font, this.title, badgeEnd + 6, sy + 7, PanelTheme.TEXT_PRIMARY, false)

        val modeTextKey = when (mode) {
            BusOperatingMode.GOVERNED_CORE_BUS -> "epiphy_surface2d.panel.mode.governed"
            BusOperatingMode.PASSTHROUGH_CORE_LITE -> "epiphy_surface2d.panel.mode.lite"
            BusOperatingMode.FAULT_QUARANTINED -> "epiphy_surface2d.panel.mode.quarantined"
        }
        g.drawString(this.font, BusMessages.ui(modeTextKey), sx + 10, sy + 22, modeAccent, false)

        // 右侧由 Surface2DPrimitiveRenderer 驱动的动态视差条与关闭按钮
        val closeW = 22
        val closeX = sx + sw - closeW - 8
        val closeY = sy + 8
        val stripW = (closeX - (sx + sw / 2)).coerceAtMost(168)
        if (stripW >= 56) {
            motion.renderHeaderMotionStrip(g, this.font, closeX - stripW - 8, sy + 8, stripW, 22, mode)
        }

        val closeHover = mouseX in closeX until (closeX + closeW) && mouseY in closeY until (closeY + 22)
        g.fill(closeX, closeY, closeX + closeW, closeY + 22, if (closeHover) PanelTheme.STATE_CRIMSON_DIM else PanelTheme.BG_BADGE_DARK)
        PanelTheme.drawOutline(g, closeX, closeY, closeW, 22, if (closeHover) PanelTheme.STATE_CRIMSON else PanelTheme.LINE_BORDER)
        g.drawCenteredString(this.font, "X", closeX + closeW / 2, closeY + 7, if (closeHover) PanelTheme.STATE_CRIMSON else PanelTheme.TEXT_SECONDARY)
        hitRegions.add(
            HitRegion(
                x = closeX,
                y = closeY,
                w = closeW,
                h = 22,
                tooltipKey = "epiphy.config.button.cancel",
                onClick = ::onClose
            )
        )
    }

    private fun renderSidebar(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, mouseX: Int, mouseY: Int) {
        g.fill(x + 1, y, x + w, y + h, PanelTheme.BG_SIDEBAR)
        g.fill(x + w, y, x + w + 1, y + h, PanelTheme.LINE_BORDER)

        val tabs = listOf(
            Triple(PanelWorkspaceTab.OVERVIEW_GUIDE, "01", "epiphy_surface2d.panel.tab.overview"),
            Triple(PanelWorkspaceTab.MODULE_CONTROLS, "02", "epiphy_surface2d.panel.tab.controls"),
            Triple(PanelWorkspaceTab.EOM_TOPOLOGY, "03", "epiphy_surface2d.panel.tab.eom"),
            Triple(PanelWorkspaceTab.DEBUG_WORKBENCH, "04", "epiphy_surface2d.panel.tab.debug")
        )

        val itemH = 28
        val gap = 4
        val startY = y + 11
        val smoothCursorY = motion.currentNavCursorY((startY + viewModel.activeTab.ordinal * (itemH + gap)).toFloat()).roundToInt()

        // 平滑插值跟随的选中底衬与左侧冰青游标
        g.fill(x + 4, smoothCursorY, x + w - 4, smoothCursorY + itemH, PanelTheme.ACCENT_CYAN_DIM)
        g.fill(x + 4, smoothCursorY, x + 7, smoothCursorY + itemH, PanelTheme.ACCENT_CYAN)

        for ((idx, entry) in tabs.withIndex()) {
            val (tab, code, labelKey) = entry
            val iy = startY + idx * (itemH + gap)
            val selected = viewModel.activeTab == tab
            val hovered = mouseX in (x + 4) until (x + w - 4) && mouseY in iy until (iy + itemH)
            if (hovered && !selected) {
                g.fill(x + 4, iy, x + w - 4, iy + itemH, PanelTheme.BG_CARD_HOVER)
            }
            PanelTheme.drawOutline(
                g,
                x + 4,
                iy,
                w - 8,
                itemH,
                if (selected) PanelTheme.ACCENT_CYAN else PanelTheme.LINE_SUBTLE
            )

            val codeColor = if (selected) PanelTheme.ACCENT_CYAN_BRIGHT else PanelTheme.TEXT_MUTED
            val textColor = if (selected || hovered) PanelTheme.TEXT_PRIMARY else PanelTheme.TEXT_SECONDARY
            g.drawString(this.font, "[$code]", x + 10, iy + 5, codeColor, false)
            val rawLabel = BusMessages.ui(labelKey).string
            val clipped = this.font.plainSubstrByWidth(rawLabel, max(36, w - 18))
            g.drawString(this.font, clipped, x + 10, iy + 16, textColor, false)

            hitRegions.add(
                HitRegion(
                    x = x + 4,
                    y = iy,
                    w = w - 8,
                    h = itemH,
                    tooltipKey = "$labelKey.tooltip",
                    onClick = { switchWorkspace(tab) }
                )
            )
        }

        // 侧边栏底部：当前底座已接入三大核心组件状态卡
        val statusBoxH = 68
        val statusBoxY = y + h - statusBoxH - 6
        if (statusBoxY > startY + tabs.size * (itemH + gap) + 6) {
            PanelTheme.drawIndustrialCard(
                g,
                x + 5,
                statusBoxY,
                w - 10,
                statusBoxH,
                PanelTheme.BG_CARD_ALT,
                PanelTheme.ACCENT_CORAL,
                PanelTheme.LINE_SUBTLE,
                drawCorners = false
            )
            g.drawString(
                this.font,
                this.font.plainSubstrByWidth(BusMessages.ui("epiphy_surface2d.panel.sidebar.wiredHeader").string, w - 18),
                x + 11,
                statusBoxY + 6,
                PanelTheme.ACCENT_CORAL,
                false
            )
            val snap = viewModel.eomSnapshot
            g.drawString(this.font, "CORE  :: READY", x + 11, statusBoxY + 21, PanelTheme.STATE_MINT, false)
            g.drawString(
                this.font,
                "EOM   :: ${snap.activeSlotCount}/${snap.totalManagedNodes}",
                x + 11,
                statusBoxY + 34,
                PanelTheme.ACCENT_CYAN,
                false
            )
            val s2dOn = dev.epiphy.surface2d.config.Surface2DConfig.surface2DEnabled
            g.drawString(
                this.font,
                "S2D   :: ${if (s2dOn) "ACTIVE" else "PAUSED"}",
                x + 11,
                statusBoxY + 47,
                if (s2dOn) PanelTheme.STATE_MINT else PanelTheme.ACCENT_CORAL,
                false
            )
        }
    }

    // =========================================================================
    // 工作区 01：总览与分步引导流 (OVERVIEW & ONBOARDING GUIDE)
    // =========================================================================

    private fun renderOverviewAndGuideTab(
        g: GuiGraphics,
        x: Int,
        startY: Int,
        w: Int,
        mouseX: Int,
        mouseY: Int
    ): Int {
        var curY = startY

        // 1. 顶部 4 格实时遥测摘要矩阵
        val cols = if (w >= 340) 4 else 2
        val cellGap = 6
        val cellW = (w - cellGap * (cols - 1)) / cols
        val cellH = 34
        val snap = viewModel.eomSnapshot
        val metrics = listOf(
            Triple("MODS", "${EpiphyModuleRegistry.snapshotAll().size}", PanelTheme.ACCENT_CYAN),
            Triple("EOM SLOTS", "${snap.activeSlotCount}/${snap.totalManagedNodes}", PanelTheme.STATE_MINT),
            Triple("2D OVERLAYS", "${Surface2DClientEngine.activeCount()}", PanelTheme.ACCENT_CORAL),
            Triple(
                "SAMPLING",
                if (EpiphyConfig.debugPerfSamplingEnabled) "ON" else "IDLE",
                if (EpiphyConfig.debugPerfSamplingEnabled) PanelTheme.STATE_MINT else PanelTheme.TEXT_SECONDARY
            )
        )
        for ((i, m) in metrics.withIndex()) {
            val r = i / cols
            val c = i % cols
            val cx = x + c * (cellW + cellGap)
            val cy = curY + r * (cellH + cellGap)
            PanelTheme.drawIndustrialCard(g, cx, cy, cellW, cellH, PanelTheme.BG_CARD, m.third, PanelTheme.LINE_BORDER)
            g.drawString(this.font, m.first, cx + 8, cy + 6, PanelTheme.TEXT_MUTED, false)
            g.drawString(this.font, m.second, cx + 8, cy + 19, m.third, false)
        }
        val metricRows = (metrics.size + cols - 1) / cols
        curY += metricRows * (cellH + cellGap) + 4

        // 2. 分步交互式新手引导主卡片 (Interactive Onboarding Stepper)
        val step = viewModel.currentOnboardingStep()
        val stepsAll = viewModel.onboardingSteps()
        if (step != null && stepsAll.isNotEmpty()) {
            val detailLines = this.font.split(BusMessages.ui(step.detailKey), max(100, w - 24))
            val guideH = max(104, 68 + detailLines.size * 11)
            PanelTheme.drawIndustrialCard(g, x, curY, w, guideH, PanelTheme.BG_CARD, PanelTheme.ACCENT_CORAL, PanelTheme.LINE_BORDER)

            val badgeW = PanelTheme.drawIndexBadge(
                g,
                this.font,
                "GUIDE ${step.indexCode}/${String.format(Locale.ROOT, "%02d", stepsAll.size)}",
                x + 10,
                curY + 8,
                PanelTheme.ACCENT_CORAL,
                PanelTheme.ACCENT_CORAL_DIM
            )
            g.drawString(this.font, BusMessages.ui(step.titleKey), x + 16 + badgeW, curY + 9, PanelTheme.TEXT_PRIMARY, false)
            g.drawString(this.font, BusMessages.ui(step.summaryKey), x + 10, curY + 24, PanelTheme.ACCENT_CYAN_BRIGHT, false)

            // 动态平滑引导进度细线
            val progTrackW = w - 20
            val progFillW = (progTrackW * motion.currentGuideProgress()).roundToInt().coerceIn(4, progTrackW)
            g.fill(x + 10, curY + 36, x + 10 + progTrackW, curY + 38, PanelTheme.BG_TRACK_GROOVE)
            g.fill(x + 10, curY + 36, x + 10 + progFillW, curY + 38, PanelTheme.ACCENT_CORAL)

            var textY = curY + 44
            for (line in detailLines) {
                g.drawString(this.font, line, x + 10, textY, PanelTheme.TEXT_SECONDARY, false)
                textY += 11
            }

            // 引导底部导航按钮行：上一步 / 步骤点选 / 下一步 / 直达目标工作区
            val btnY = curY + guideH - 22
            drawActionButton(
                g = g,
                x = x + 10,
                y = btnY,
                w = 54,
                h = 16,
                label = BusMessages.ui("epiphy_surface2d.panel.guide.prev").string,
                accent = PanelTheme.TEXT_SECONDARY,
                mouseX = mouseX,
                mouseY = mouseY,
                enabled = viewModel.onboardingIndex > 0
            ) {
                viewModel.stepOnboarding(-1)
            }

            drawActionButton(
                g = g,
                x = x + 68,
                y = btnY,
                w = 54,
                h = 16,
                label = BusMessages.ui("epiphy_surface2d.panel.guide.next").string,
                accent = PanelTheme.ACCENT_CYAN,
                mouseX = mouseX,
                mouseY = mouseY,
                enabled = viewModel.onboardingIndex < stepsAll.lastIndex
            ) {
                viewModel.stepOnboarding(1)
            }

            // 步骤快速跳转胶囊
            var dotX = x + 130
            for (sIdx in stepsAll.indices) {
                if (dotX + 18 < x + w - 116) {
                    val activeStep = sIdx == viewModel.onboardingIndex
                    drawActionButton(
                        g = g,
                        x = dotX,
                        y = btnY,
                        w = 16,
                        h = 16,
                        label = "${sIdx + 1}",
                        accent = if (activeStep) PanelTheme.ACCENT_CORAL else PanelTheme.TEXT_MUTED,
                        mouseX = mouseX,
                        mouseY = mouseY,
                        enabled = true
                    ) {
                        viewModel.selectOnboardingStep(sIdx)
                    }
                    dotX += 19
                }
            }

            val jumpW = min(114, max(80, w / 3))
            drawActionButton(
                g = g,
                x = x + w - jumpW - 10,
                y = btnY,
                w = jumpW,
                h = 16,
                label = BusMessages.ui("epiphy_surface2d.panel.guide.jumpAction").string,
                accent = PanelTheme.ACCENT_CORAL,
                mouseX = mouseX,
                mouseY = mouseY,
                enabled = true
            ) {
                val beforeTab = viewModel.activeTab
                viewModel.jumpFromCurrentOnboardingStep()
                if (viewModel.activeTab != beforeTab) {
                    targetScrollY = 0.0
                    motion.triggerTabSwitch(snapScrollZero = true)
                }
            }

            curY += guideH + 8
        }

        // 3. 本阶段已接入三大核心组件入口卡片
        g.drawString(
            this.font,
            BusMessages.ui("epiphy_surface2d.panel.overview.domainsHeader"),
            x + 2,
            curY + 2,
            PanelTheme.TEXT_SECONDARY,
            false
        )
        curY += 15

        val domainCards = listOf(
            Triple("CORE-01", "epiphy.config.category.audio_debug", "epiphy.panel.core.subtitle") to {
                viewModel.selectSection("core_debug")
                targetScrollY = 0.0
                motion.triggerTabSwitch(snapScrollZero = true)
            },
            Triple("EOM-DAG", "epiphy_surface2d.panel.card.eom.title", "epiphy_surface2d.panel.card.eom.sub") to {
                switchWorkspace(PanelWorkspaceTab.EOM_TOPOLOGY)
            },
            Triple("S2D-01", "epiphy_surface2d.config.category", "epiphy_surface2d.panel.card.s2d.sub") to {
                viewModel.selectSection("surface2d")
                targetScrollY = 0.0
                motion.triggerTabSwitch(snapScrollZero = true)
            }
        )

        for ((meta, action) in domainCards) {
            val cardH = 36
            val hover = mouseX in x until (x + w) && mouseY in curY until (curY + cardH)
            PanelTheme.drawIndustrialCard(
                g,
                x,
                curY,
                w,
                cardH,
                if (hover) PanelTheme.BG_CARD_HOVER else PanelTheme.BG_CARD,
                if (hover) PanelTheme.ACCENT_CYAN_BRIGHT else PanelTheme.ACCENT_CYAN,
                if (hover) PanelTheme.ACCENT_CYAN else PanelTheme.LINE_BORDER
            )
            val bw = PanelTheme.drawIndexBadge(
                g,
                this.font,
                meta.first,
                x + 9,
                curY + 6,
                PanelTheme.ACCENT_CYAN,
                PanelTheme.ACCENT_CYAN_DIM
            )
            g.drawString(this.font, BusMessages.ui(meta.second), x + 15 + bw, curY + 7, PanelTheme.TEXT_PRIMARY, false)
            val subClipped = this.font.plainSubstrByWidth(BusMessages.ui(meta.third).string, max(80, w - 76))
            g.drawString(this.font, subClipped, x + 9, curY + 21, PanelTheme.TEXT_SECONDARY, false)
            g.drawString(
                this.font,
                BusMessages.ui("epiphy_surface2d.panel.card.openArrow"),
                x + w - 48,
                curY + 13,
                if (hover) PanelTheme.ACCENT_CYAN_BRIGHT else PanelTheme.TEXT_MUTED,
                false
            )
            hitRegions.add(HitRegion(x, curY, w, cardH, onClick = action))
            curY += cardH + PanelTheme.CARD_GAP
        }

        return curY
    }

    // =========================================================================
    // 工作区 02：组件参数可视化控制 (MODULE CONTROLS — 单一事实源)
    // =========================================================================

    private fun renderModuleControlsTab(
        g: GuiGraphics,
        x: Int,
        startY: Int,
        w: Int,
        mouseX: Int,
        mouseY: Int
    ): Int {
        var curY = startY
        val sections = viewModel.activeSections
        if (sections.isEmpty()) {
            g.drawString(this.font, BusMessages.ui("epiphy_surface2d.panel.controls.empty"), x + 4, curY + 8, PanelTheme.TEXT_MUTED, false)
            return curY + 28
        }

        // 顶部分区选择标签条
        var pillX = x
        val pillH = 20
        for (sec in sections) {
            val label = "[${sec.indexBadge}] ${BusMessages.ui(sec.titleKey).string}"
            val clipped = this.font.plainSubstrByWidth(label, max(72, (w / sections.size) - 12))
            val pillW = min(w, this.font.width(clipped) + 16)
            if (pillX + pillW > x + w && pillX > x) {
                pillX = x
                curY += pillH + 4
            }
            val selected = viewModel.currentSection()?.sectionId == sec.sectionId
            drawActionButton(
                g = g,
                x = pillX,
                y = curY,
                w = pillW,
                h = pillH,
                label = clipped,
                accent = if (selected) PanelTheme.ACCENT_CYAN else PanelTheme.TEXT_SECONDARY,
                mouseX = mouseX,
                mouseY = mouseY,
                enabled = true,
                highlighted = selected
            ) {
                viewModel.selectSection(sec.sectionId)
            }
            pillX += pillW + 6
        }
        curY += pillH + 8

        val activeSec = viewModel.currentSection() ?: return curY
        PanelTheme.drawIndustrialCard(g, x, curY, w, 30, PanelTheme.BG_CARD_ALT, PanelTheme.ACCENT_CYAN, PanelTheme.LINE_BORDER)
        val bw = PanelTheme.drawIndexBadge(
            g,
            this.font,
            activeSec.indexBadge,
            x + 8,
            curY + 5,
            PanelTheme.ACCENT_CYAN,
            PanelTheme.ACCENT_CYAN_DIM
        )
        g.drawString(this.font, BusMessages.ui(activeSec.titleKey), x + 14 + bw, curY + 6, PanelTheme.TEXT_PRIMARY, false)
        g.drawString(
            this.font,
            this.font.plainSubstrByWidth(BusMessages.ui(activeSec.subtitleKey).string, max(80, w - 20)),
            x + 8,
            curY + 18,
            PanelTheme.TEXT_SECONDARY,
            false
        )
        curY += 36

        val locked = viewModel.isReadOnlyLocked
        val controlW = min(144, max(96, w / 3))
        for (item in activeSec.buildControls()) {
            val rowH = 26
            val hover = mouseX in x until (x + w) && mouseY in curY until (curY + rowH)
            g.fill(x, curY, x + w, curY + rowH, if (hover) PanelTheme.BG_CARD_HOVER else PanelTheme.BG_CARD)
            PanelTheme.drawOutline(g, x, curY, w, rowH, PanelTheme.LINE_SUBTLE)
            g.fill(x, curY, x + 2, curY + rowH, if (hover) PanelTheme.ACCENT_CYAN else PanelTheme.LINE_BORDER)

            val labelMaxW = max(60, w - controlW - 22)
            val labelText = this.font.plainSubstrByWidth(BusMessages.ui(item.labelKey).string, labelMaxW)
            g.drawString(this.font, labelText, x + 8, curY + 9, PanelTheme.TEXT_PRIMARY, false)

            val cx = x + w - controlW - 6
            val cy = curY + 4
            val ch = 18

            when (item) {
                is PanelControlItem.Toggle -> {
                    val v = item.getter()
                    val col = if (v) PanelTheme.STATE_MINT else PanelTheme.TEXT_MUTED
                    val bg = if (v) PanelTheme.STATE_MINT_DIM else PanelTheme.BG_INPUT
                    g.fill(cx, cy, cx + controlW, cy + ch, bg)
                    PanelTheme.drawOutline(g, cx, cy, controlW, ch, col)
                    val knobW = 14
                    val knobX = if (v) (cx + controlW - knobW - 2) else (cx + 2)
                    g.fill(knobX, cy + 2, knobX + knobW, cy + ch - 2, col)
                    val txt = BusMessages.ui(if (v) "epiphy.config.value.on" else "epiphy.config.value.off").string
                    g.drawCenteredString(this.font, txt, cx + controlW / 2, cy + 5, PanelTheme.TEXT_PRIMARY)
                    hitRegions.add(
                        HitRegion(
                            x = cx,
                            y = cy,
                            w = controlW,
                            h = ch,
                            tooltipKey = item.tooltipKey,
                            enabled = !locked
                        ) {
                            if (viewModel.markDraftMutated()) {
                                item.setter(!item.getter())
                            }
                        }
                    )
                }

                is PanelControlItem.Choice -> {
                    val curId = item.getter()
                    val opt = item.options.firstOrNull { it.optionId.equals(curId, ignoreCase = true) } ?: item.options.first()
                    val col = PanelTheme.toneColor(opt.tone)
                    g.fill(cx, cy, cx + controlW, cy + ch, PanelTheme.toneDimBg(opt.tone))
                    PanelTheme.drawOutline(g, cx, cy, controlW, ch, col)
                    val valTxt = this.font.plainSubstrByWidth(BusMessages.ui(opt.labelKey).string, controlW - 20)
                    g.drawCenteredString(this.font, "< $valTxt >", cx + controlW / 2, cy + 5, col)
                    hitRegions.add(
                        HitRegion(
                            x = cx,
                            y = cy,
                            w = controlW,
                            h = ch,
                            tooltipKey = item.tooltipKey,
                            enabled = !locked
                        ) {
                            if (viewModel.markDraftMutated()) {
                                val idx = item.options.indexOfFirst { it.optionId.equals(item.getter(), ignoreCase = true) }
                                val nextOpt = item.options[(if (idx < 0) 0 else idx + 1) % item.options.size]
                                item.setter(nextOpt.optionId)
                            }
                        }
                    )
                }

                is PanelControlItem.RangeNumber -> {
                    val curVal = item.getter().coerceIn(item.min, item.max)
                    val span = (item.max - item.min).coerceAtLeast(1e-6)
                    val ratio = ((curVal - item.min) / span).coerceIn(0.0, 1.0)
                    val fillW = (controlW * ratio).roundToInt().coerceIn(2, controlW)
                    g.fill(cx, cy, cx + controlW, cy + ch, PanelTheme.BG_TRACK_GROOVE)
                    g.fill(cx, cy, cx + fillW, cy + ch, PanelTheme.ACCENT_CYAN_DIM)
                    g.fill(cx + max(0, fillW - 2), cy, cx + fillW, cy + ch, PanelTheme.ACCENT_CYAN)
                    PanelTheme.drawOutline(g, cx, cy, controlW, ch, PanelTheme.LINE_BORDER)
                    val fmt = String.format(Locale.ROOT, "%.${item.decimals.coerceIn(0, 3)}f", curVal)
                    val txt = if (item.unitSuffix.isEmpty()) fmt else "$fmt ${item.unitSuffix}"
                    g.drawCenteredString(this.font, txt, cx + controlW / 2, cy + 5, PanelTheme.TEXT_PRIMARY)

                    sliderRegions.add(
                        DragSliderRegion(
                            id = "ctrl:${item.id}",
                            x = cx,
                            y = cy,
                            w = controlW,
                            h = ch,
                            enabled = !locked
                        ) { norm ->
                            if (viewModel.markDraftMutated()) {
                                val raw = item.min + norm * span
                                val snapped = ((raw / item.step).roundToInt() * item.step).coerceIn(item.min, item.max)
                                item.setter(snapped)
                            }
                        }
                    )
                }

                is PanelControlItem.ActionTrigger -> {
                    val accent = if (item.dangerous) PanelTheme.STATE_CRIMSON else PanelTheme.ACCENT_CORAL
                    drawActionButton(
                        g = g,
                        x = cx,
                        y = cy,
                        w = controlW,
                        h = ch,
                        label = BusMessages.ui(item.buttonLabelKey).string,
                        accent = accent,
                        mouseX = mouseX,
                        mouseY = mouseY,
                        enabled = !locked,
                        tooltipKey = item.tooltipKey
                    ) {
                        val fb = runCatching { item.onInvoke() }.getOrElse {
                            dev.epiphy.api.panel.PanelActionFeedback(false, "epiphy.config.button.exportFailed")
                        }
                        viewModel.postFeedback(fb)
                    }
                }

                is PanelControlItem.StatBadge -> {
                    val col = PanelTheme.toneColor(item.tone)
                    g.fill(cx, cy, cx + controlW, cy + ch, PanelTheme.toneDimBg(item.tone))
                    PanelTheme.drawOutline(g, cx, cy, controlW, ch, PanelTheme.withAlpha(col, 0.55f))
                    g.drawCenteredString(this.font, item.valueSupplier(), cx + controlW / 2, cy + 5, col)
                }
            }

            // 整行左半侧悬停显示详细说明
            hitRegions.add(
                HitRegion(
                    x = x,
                    y = curY,
                    w = max(24, w - controlW - 10),
                    h = rowH,
                    tooltipKey = item.tooltipKey,
                    onClick = {}
                )
            )

            curY += rowH + 4
        }

        return curY
    }

    // =========================================================================
    // 工作区 03：EOM 注入点与拓扑可视化 (EOM INJECTION & TOPOLOGY)
    // =========================================================================

    private fun renderEomTopologyTab(
        g: GuiGraphics,
        x: Int,
        startY: Int,
        w: Int,
        mouseX: Int,
        mouseY: Int
    ): Int {
        var curY = startY

        // 1. 诚实物理边界提示卡
        PanelTheme.drawIndustrialCard(g, x, curY, w, 28, PanelTheme.BG_CARD_ALT, PanelTheme.ACCENT_CORAL, PanelTheme.LINE_BORDER)
        g.drawString(
            this.font,
            this.font.plainSubstrByWidth(BusMessages.ui("epiphy_surface2d.panel.eom.boundaryNotice").string, max(80, w - 16)),
            x + 8,
            curY + 5,
            PanelTheme.ACCENT_CORAL,
            false
        )
        g.drawString(
            this.font,
            "Schema: ${viewModel.eomSnapshot.schemaVersion()}  |  Engines: ${viewModel.eomSnapshot.boundEngineCount()}  |  Active: ${viewModel.eomSnapshot.activeSlotCount()}  |  Bypassed/Tripped: ${viewModel.eomSnapshot.bypassedOrTrippedCount()}",
            x + 8,
            curY + 16,
            PanelTheme.TEXT_SECONDARY,
            false
        )
        curY += 34

        // 2. 搜索过滤输入框 + 刷新 + 导出 IDE JSON + 复制 JSON
        val btnW = 66
        val searchW = max(80, w - (btnW + 4) * 3)
        val searchBoxColor = if (searchInputFocused) PanelTheme.ACCENT_CYAN else PanelTheme.LINE_BORDER
        g.fill(x, curY, x + searchW, curY + 18, PanelTheme.BG_INPUT)
        PanelTheme.drawOutline(g, x, curY, searchW, 18, searchBoxColor)
        val queryDisplay = if (viewModel.eomFilterQuery.isEmpty() && !searchInputFocused) {
            BusMessages.ui("epiphy_surface2d.panel.eom.searchPlaceholder").string
        } else {
            val cursor = if (searchInputFocused && ((System.currentTimeMillis() / 500L) and 1L) == 0L) "_" else ""
            viewModel.eomFilterQuery + cursor
        }
        g.drawString(
            this.font,
            this.font.plainSubstrByWidth(queryDisplay, max(40, searchW - 12)),
            x + 6,
            curY + 5,
            if (viewModel.eomFilterQuery.isEmpty() && !searchInputFocused) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_PRIMARY,
            false
        )
        hitRegions.add(
            HitRegion(x, curY, searchW, 18) {
                searchInputFocused = true
            }
        )

        var bx = x + searchW + 4
        drawActionButton(
            g = g,
            x = bx,
            y = curY,
            w = btnW,
            h = 18,
            label = BusMessages.ui("epiphy_surface2d.panel.eom.refreshBtn").string,
            accent = PanelTheme.ACCENT_CYAN,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = true
        ) {
            viewModel.refreshEomSnapshot()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.eomRefreshed")
        }
        bx += btnW + 4

        drawActionButton(
            g = g,
            x = bx,
            y = curY,
            w = btnW,
            h = 18,
            label = BusMessages.ui("epiphy_surface2d.panel.eom.exportJsonBtn").string,
            accent = PanelTheme.ACCENT_CORAL,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = true,
            tooltipKey = "epiphy_surface2d.panel.eom.exportJsonBtn.tooltip"
        ) {
            onExportEomSnapshotToDisk()
        }
        bx += btnW + 4

        drawActionButton(
            g = g,
            x = bx,
            y = curY,
            w = btnW,
            h = 18,
            label = BusMessages.ui("epiphy_surface2d.panel.eom.copyJsonBtn").string,
            accent = PanelTheme.STATE_MINT,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = true
        ) {
            Minecraft.getInstance().keyboardHandler.clipboard = viewModel.exportEomSnapshotJson()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.copiedClipboard")
        }
        curY += 24

        // 3. 目标点拓扑卡片列表
        val targets = viewModel.filteredEomTargets()
        if (targets.isEmpty()) {
            PanelTheme.drawIndustrialCard(g, x, curY, w, 28, PanelTheme.BG_CARD, PanelTheme.TEXT_MUTED, PanelTheme.LINE_SUBTLE)
            g.drawString(this.font, BusMessages.ui("epiphy_surface2d.panel.eom.emptyTargets"), x + 10, curY + 10, PanelTheme.TEXT_MUTED, false)
            return curY + 34
        }

        val locked = viewModel.isReadOnlyLocked
        for (tp in targets) {
            val collapsed = viewModel.isTargetCollapsed(tp.targetPoint())
            val hdrH = 22
            val hdrHover = mouseX in x until (x + w) && mouseY in curY until (curY + hdrH)
            PanelTheme.drawIndustrialCard(
                g,
                x,
                curY,
                w,
                hdrH,
                if (hdrHover) PanelTheme.BG_CARD_HOVER else PanelTheme.BG_CARD,
                PanelTheme.ACCENT_CYAN,
                PanelTheme.LINE_BORDER
            )
            val arrow = if (collapsed) "[+]" else "[-]"
            val tpTitle = "$arrow ${tp.targetPoint()}"
            g.drawString(
                this.font,
                this.font.plainSubstrByWidth(tpTitle, max(80, w - 165)),
                x + 8,
                curY + 7,
                PanelTheme.TEXT_PRIMARY,
                false
            )
            val rightStats = "epoch=${tp.epoch()} | ok=${tp.admittedNodes().size} | rej=${tp.rejectedNodes().size}"
            g.drawString(
                this.font,
                rightStats,
                x + w - this.font.width(rightStats) - 8,
                curY + 7,
                PanelTheme.TEXT_SECONDARY,
                false
            )
            hitRegions.add(
                HitRegion(x, curY, w, hdrH) {
                    viewModel.toggleTargetCollapsed(tp.targetPoint())
                }
            )
            curY += hdrH + 2

            if (!collapsed) {
                for ((ordIdx, node) in tp.admittedNodes().withIndex()) {
                    val nodeH = 34
                    val nodeAccent = when {
                        node.isFaultTripped -> PanelTheme.STATE_CRIMSON
                        node.slotActive() -> PanelTheme.STATE_MINT
                        else -> PanelTheme.ACCENT_CORAL
                    }
                    g.fill(x + 8, curY, x + w, curY + nodeH, PanelTheme.BG_CARD_ALT)
                    PanelTheme.drawOutline(g, x + 8, curY, w - 8, nodeH, PanelTheme.LINE_SUBTLE)
                    g.fill(x + 8, curY, x + 11, curY + nodeH, nodeAccent)

                    val slotTag = if (node.fastGateSlotId() > 0) "SLOT #${node.fastGateSlotId()}" else "DYNAMIC"
                    val bw = PanelTheme.drawIndexBadge(
                        g,
                        this.font,
                        "#${ordIdx + 1} $slotTag",
                        x + 15,
                        curY + 4,
                        nodeAccent,
                        PanelTheme.withAlpha(nodeAccent, 0.18f)
                    )
                    val unitLabel = this.font.plainSubstrByWidth(node.unitId(), max(60, w - bw - 138))
                    g.drawString(this.font, unitLabel, x + 20 + bw, curY + 6, PanelTheme.TEXT_PRIMARY, false)

                    val metaLine = "${node.injectorKind()} · ${node.scope()} · ${node.intrusiveness()} · faults=${node.faultCount()}/${node.faultThreshold()}"
                    g.drawString(
                        this.font,
                        this.font.plainSubstrByWidth(metaLine, max(80, w - 130)),
                        x + 15,
                        curY + 20,
                        PanelTheme.TEXT_MUTED,
                        false
                    )

                    if (node.fastGateSlotId() > 0) {
                        val toggleW = 56
                        val toggleX = x + w - toggleW - 6
                        drawActionButton(
                            g = g,
                            x = toggleX,
                            y = curY + 8,
                            w = toggleW,
                            h = 18,
                            label = if (node.slotActive()) "ACTIVE" else "BYPASS",
                            accent = nodeAccent,
                            mouseX = mouseX,
                            mouseY = mouseY,
                            enabled = !locked,
                            rawTooltipText = "${node.mixinClassName()}#${node.methodName()}"
                        ) {
                            viewModel.toggleFastGateSlot(node.fastGateSlotId(), node.slotActive())
                        }

                        if (node.faultCount() > 0) {
                            drawActionButton(
                                g = g,
                                x = toggleX - 48,
                                y = curY + 8,
                                w = 44,
                                h = 18,
                                label = "RESET",
                                accent = PanelTheme.ACCENT_CYAN,
                                mouseX = mouseX,
                                mouseY = mouseY,
                                enabled = !locked
                            ) {
                                viewModel.resetFastGateSlotFaults(node.fastGateSlotId())
                            }
                        }
                    }

                    curY += nodeH + 2
                }

                // 展示阶段 B Kahn DAG 拓扑边
                for (edge in tp.dagEdges()) {
                    val edgeText = "DAG :: ${edge.fromUnitId()} -> ${edge.toUnitId()}"
                    g.drawString(
                        this.font,
                        this.font.plainSubstrByWidth(edgeText, max(80, w - 20)),
                        x + 14,
                        curY + 2,
                        PanelTheme.ACCENT_CYAN,
                        false
                    )
                    curY += 12
                }

                // 展示阶段 A/B 淘汰节点与原因码
                for (rej in tp.rejectedNodes()) {
                    val rejH = 22
                    g.fill(x + 8, curY, x + w, curY + rejH, PanelTheme.STATE_CRIMSON_DIM)
                    PanelTheme.drawOutline(g, x + 8, curY, w - 8, rejH, PanelTheme.STATE_CRIMSON)
                    val rejLine = "[REJECTED:${rej.stage()}/${rej.reasonCode()}] ${rej.unitId()} — ${rej.detail()}"
                    g.drawString(
                        this.font,
                        this.font.plainSubstrByWidth(rejLine, max(80, w - 20)),
                        x + 14,
                        curY + 7,
                        PanelTheme.STATE_CRIMSON,
                        false
                    )
                    curY += rejH + 2
                }

                curY += 4
            }
        }

        return curY
    }

    // =========================================================================
    // 工作区 04：五元组调试遥测与 2D 动效预览沙盒 (DEBUG & 2D WORKBENCH)
    // =========================================================================

    private fun renderDebugWorkbenchTab(
        g: GuiGraphics,
        x: Int,
        startY: Int,
        w: Int,
        mouseX: Int,
        mouseY: Int
    ): Int {
        val twoColumns = w >= 420
        if (!twoColumns) {
            val midY = renderTelemetryAndHealthColumn(g, x, startY, w, mouseX, mouseY)
            return renderSandboxWorkbenchColumn(g, x, midY + 8, w, mouseX, mouseY)
        }
        val colGap = 8
        val leftW = (w - colGap) / 2
        val rightW = w - colGap - leftW
        val leftEnd = renderTelemetryAndHealthColumn(g, x, startY, leftW, mouseX, mouseY)
        val rightEnd = renderSandboxWorkbenchColumn(g, x + leftW + colGap, startY, rightW, mouseX, mouseY)
        return max(leftEnd, rightEnd)
    }

    private fun renderTelemetryAndHealthColumn(
        g: GuiGraphics,
        x: Int,
        startY: Int,
        w: Int,
        mouseX: Int,
        mouseY: Int
    ): Int {
        var curY = startY
        PanelTheme.drawIndustrialCard(g, x, curY, w, 22, PanelTheme.BG_CARD_ALT, PanelTheme.ACCENT_CYAN, PanelTheme.LINE_BORDER)
        PanelTheme.drawIndexBadge(g, this.font, "DBG-5T", x + 6, curY + 5, PanelTheme.ACCENT_CYAN, PanelTheme.ACCENT_CYAN_DIM)
        g.drawString(
            this.font,
            this.font.plainSubstrByWidth(BusMessages.ui("epiphy_surface2d.panel.debug.telemetryTitle").string, max(60, w - 58)),
            x + 52,
            curY + 7,
            PanelTheme.TEXT_PRIMARY,
            false
        )
        curY += 26

        // 顶部快捷操作按钮行
        val locked = viewModel.isReadOnlyLocked
        val btnGap = 4
        val btnW = (w - btnGap * 2) / 3
        val samplingOn = EpiphyConfig.debugPerfSamplingEnabled
        drawActionButton(
            g = g,
            x = x,
            y = curY,
            w = btnW,
            h = 18,
            label = if (samplingOn) "SAMPLE: ON" else "SAMPLE: OFF",
            accent = if (samplingOn) PanelTheme.STATE_MINT else PanelTheme.TEXT_SECONDARY,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = !locked
        ) {
            onTogglePerfSamplingClicked()
        }
        drawActionButton(
            g = g,
            x = x + btnW + btnGap,
            y = curY,
            w = btnW,
            h = 18,
            label = BusMessages.ui("epiphy_surface2d.panel.debug.runHealthBtn").string,
            accent = PanelTheme.ACCENT_CYAN,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = true
        ) {
            refreshCachedHealthChecks()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.healthChecked")
        }
        drawActionButton(
            g = g,
            x = x + (btnW + btnGap) * 2,
            y = curY,
            w = w - (btnW + btnGap) * 2,
            h = 18,
            label = BusMessages.ui("epiphy_surface2d.panel.debug.resetBreakersBtn").string,
            accent = PanelTheme.ACCENT_CORAL,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = !locked
        ) {
            onResetCompositorBreakersClicked()
        }
        curY += 23

        // JVM 内存水位与五元组环境摘要卡
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxMb = (rt.maxMemory() / (1024L * 1024L)).coerceAtLeast(1L)
        val memRatio = (usedMb.toDouble() / maxMb.toDouble()).coerceIn(0.0, 1.0)
        PanelTheme.drawIndustrialCard(g, x, curY, w, 32, PanelTheme.BG_CARD, PanelTheme.ACCENT_CYAN, PanelTheme.LINE_SUBTLE)
        g.drawString(this.font, "JVM HEAP :: ${usedMb}MB / ${maxMb}MB", x + 8, curY + 6, PanelTheme.TEXT_SECONDARY, false)
        val barW = max(30, w - 16)
        g.fill(x + 8, curY + 19, x + 8 + barW, curY + 25, PanelTheme.BG_TRACK_GROOVE)
        g.fill(x + 8, curY + 19, x + 8 + (barW * memRatio).roundToInt(), curY + 25, PanelTheme.ACCENT_CYAN)
        curY += 36

        // 渲染子系统分位数卡片
        val providers = EpiphyRenderPerfReporter.snapshotProvidersSorted()
        for (p in providers) {
            val s = p.captureSnapshot()
            val cardH = 32
            PanelTheme.drawIndustrialCard(g, x, curY, w, cardH, PanelTheme.BG_CARD_ALT, PanelTheme.STATE_MINT, PanelTheme.LINE_SUBTLE)
            g.drawString(
                this.font,
                this.font.plainSubstrByWidth(s.subsystemId, max(60, w - 16)),
                x + 8,
                curY + 5,
                PanelTheme.TEXT_PRIMARY,
                false
            )
            val latLine = String.format(
                Locale.ROOT,
                "Avg %.2f | P95 %.2f | Max %.2f ms (n=%d)",
                s.avgMs,
                s.p95Ms,
                s.maxMs,
                s.windowSamples
            )
            g.drawString(
                this.font,
                this.font.plainSubstrByWidth(latLine, max(60, w - 16)),
                x + 8,
                curY + 18,
                PanelTheme.ACCENT_CYAN_BRIGHT,
                false
            )
            curY += cardH + 4
        }

        // 模块健康自检列表
        g.drawString(this.font, BusMessages.ui("epiphy_surface2d.panel.debug.healthHeader"), x + 2, curY + 3, PanelTheme.TEXT_SECONDARY, false)
        curY += 15
        for (hc in cachedHealthChecks) {
            val rowH = 18
            val col = if (hc.ok) PanelTheme.STATE_MINT else PanelTheme.STATE_CRIMSON
            g.fill(x, curY, x + w, curY + rowH, PanelTheme.BG_CARD)
            g.fill(x, curY, x + 3, curY + rowH, col)
            val txt = "[${if (hc.ok) "OK" else "ERR"}] ${hc.providerId}.${hc.checkName} (${hc.detail})"
            g.drawString(this.font, this.font.plainSubstrByWidth(txt, max(60, w - 12)), x + 7, curY + 5, col, false)
            curY += rowH + 3
        }

        return curY
    }

    private fun renderSandboxWorkbenchColumn(
        g: GuiGraphics,
        x: Int,
        startY: Int,
        w: Int,
        mouseX: Int,
        mouseY: Int
    ): Int {
        var curY = startY
        PanelTheme.drawIndustrialCard(g, x, curY, w, 22, PanelTheme.BG_CARD_ALT, PanelTheme.ACCENT_CORAL, PanelTheme.LINE_BORDER)
        PanelTheme.drawIndexBadge(g, this.font, "S2D-FX", x + 6, curY + 5, PanelTheme.ACCENT_CORAL, PanelTheme.ACCENT_CORAL_DIM)
        g.drawString(
            this.font,
            this.font.plainSubstrByWidth(BusMessages.ui("epiphy_surface2d.panel.debug.sandboxTitle").string, max(60, w - 58)),
            x + 52,
            curY + 7,
            PanelTheme.TEXT_PRIMARY,
            false
        )
        curY += 26

        // 内嵌 2D 渲染器实时动效预览舞台（ScissorStack 二级嵌套裁剪保护）
        val stageH = 76
        g.fill(x, curY, x + w, curY + stageH, PanelTheme.BG_SANDBOX_STAGE)
        PanelTheme.drawOutline(g, x, curY, w, stageH, PanelTheme.LINE_BORDER)
        PanelTheme.drawCornerTicks(g, x + 2, curY + 2, w - 4, stageH - 4, 4, viewModel.sandboxAccentColorArgb())
        PanelTheme.drawSparseDotGrid(g, x + 2, curY + 2, w - 4, stageH - 4, 16)

        val stageVisible = scissorStack.push(g, x + 1, curY + 1, x + w - 1, curY + stageH - 1)
        try {
            if (stageVisible) {
                motion.renderSandboxPreview(
                    graphics = g,
                    font = this.font,
                    centerX = x + w * 0.5f,
                    centerY = curY + stageH * 0.5f,
                    presetIndex = viewModel.sandboxPresetIndex,
                    scale = viewModel.sandboxScale.toFloat(),
                    angleDeg = viewModel.sandboxAngleDeg.toFloat(),
                    shakeMode = viewModel.sandboxShakeMode,
                    titleText = "EPIPHY // SURFACE2D",
                    subText = "PRESET #0${viewModel.sandboxPresetIndex + 1} · SHAKE=${viewModel.sandboxShakeMode.uppercase(Locale.ROOT)}"
                )
            }
        } finally {
            scissorStack.pop(g)
        }
        curY += stageH + 6

        // 动效参数调节行：预设切换 + 震动模式切换 + 停留时长切换
        val thirdW = (w - 8) / 3
        drawActionButton(
            g = g,
            x = x,
            y = curY,
            w = thirdW,
            h = 18,
            label = "STYLE #0${viewModel.sandboxPresetIndex + 1}",
            accent = viewModel.sandboxAccentColorArgb(),
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = true
        ) {
            viewModel.cycleSandboxPreset()
            motion.triggerSandboxImpulse(0.9)
        }
        drawActionButton(
            g = g,
            x = x + thirdW + 4,
            y = curY,
            w = thirdW,
            h = 18,
            label = "SHAKE: ${viewModel.sandboxShakeMode}",
            accent = PanelTheme.ACCENT_CYAN,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = true
        ) {
            viewModel.cycleSandboxShakeMode()
            motion.triggerSandboxImpulse(1.1)
        }
        drawActionButton(
            g = g,
            x = x + (thirdW + 4) * 2,
            y = curY,
            w = w - (thirdW + 4) * 2,
            h = 18,
            label = if (viewModel.sandboxTypewriter) "CHAR: ON" else "CHAR: OFF",
            accent = if (viewModel.sandboxTypewriter) PanelTheme.STATE_MINT else PanelTheme.TEXT_SECONDARY,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = true
        ) {
            viewModel.toggleSandboxTypewriter()
        }
        curY += 22

        // 缩放与倾角实时拖拽滑条
        curY = renderInlineMiniSlider(
            g = g,
            id = "sandbox:scale",
            label = String.format(Locale.ROOT, "SCALE  %.2fx", viewModel.sandboxScale),
            ratio = ((viewModel.sandboxScale - 0.6) / 1.4).coerceIn(0.0, 1.0),
            x = x,
            y = curY,
            w = w,
            accent = PanelTheme.ACCENT_CYAN
        ) { norm ->
            viewModel.updateSandboxScale(0.6 + norm * 1.4)
        }

        curY = renderInlineMiniSlider(
            g = g,
            id = "sandbox:angle",
            label = String.format(Locale.ROOT, "ANGLE  %.1f deg", viewModel.sandboxAngleDeg),
            ratio = ((viewModel.sandboxAngleDeg + 30.0) / 60.0).coerceIn(0.0, 1.0),
            x = x,
            y = curY,
            w = w,
            accent = PanelTheme.ACCENT_CORAL
        ) { norm ->
            viewModel.updateSandboxAngle(-30.0 + norm * 60.0)
        }

        // 4 个沙盒动作按钮：脉冲冲击 / 屏幕 HUD 试播 / 复制 V7 扁平指令 / 复制 V7 JSON
        val halfW = (w - 4) / 2
        drawActionButton(
            g = g,
            x = x,
            y = curY,
            w = halfW,
            h = 18,
            label = BusMessages.ui("epiphy_surface2d.panel.sandbox.impulseBtn").string,
            accent = PanelTheme.ACCENT_CYAN,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = true
        ) {
            motion.triggerSandboxImpulse(1.5)
        }
        drawActionButton(
            g = g,
            x = x + halfW + 4,
            y = curY,
            w = w - halfW - 4,
            h = 18,
            label = BusMessages.ui("epiphy_surface2d.panel.sandbox.projectHudBtn").string,
            accent = PanelTheme.ACCENT_CORAL,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = !viewModel.isReadOnlyLocked
        ) {
            onProjectSandboxToHudClicked()
        }
        curY += 22

        drawActionButton(
            g = g,
            x = x,
            y = curY,
            w = halfW,
            h = 18,
            label = BusMessages.ui("epiphy_surface2d.panel.sandbox.copyCmdBtn").string,
            accent = PanelTheme.STATE_MINT,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = true
        ) {
            Minecraft.getInstance().keyboardHandler.clipboard = viewModel.exportSandboxFlatCommand()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.copiedClipboard")
        }
        drawActionButton(
            g = g,
            x = x + halfW + 4,
            y = curY,
            w = w - halfW - 4,
            h = 18,
            label = BusMessages.ui("epiphy_surface2d.panel.sandbox.copyV7JsonBtn").string,
            accent = PanelTheme.ACCENT_CYAN_BRIGHT,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = true
        ) {
            Minecraft.getInstance().keyboardHandler.clipboard = viewModel.exportSandboxStepJson()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.copiedClipboard")
        }
        curY += 22

        return curY
    }

    private fun renderInlineMiniSlider(
        g: GuiGraphics,
        id: String,
        label: String,
        ratio: Double,
        x: Int,
        y: Int,
        w: Int,
        accent: Int,
        onNorm: (Double) -> Unit
    ): Int {
        val h = 16
        val fillW = (w * ratio.coerceIn(0.0, 1.0)).roundToInt().coerceIn(2, w)
        g.fill(x, y, x + w, y + h, PanelTheme.BG_TRACK_GROOVE)
        g.fill(x, y, x + fillW, y + h, PanelTheme.withAlpha(accent, 0.25f))
        g.fill(x + max(0, fillW - 2), y, x + fillW, y + h, accent)
        PanelTheme.drawOutline(g, x, y, w, h, PanelTheme.LINE_SUBTLE)
        g.drawString(this.font, label, x + 6, y + 4, PanelTheme.TEXT_PRIMARY, false)
        sliderRegions.add(DragSliderRegion(id, x, y, w, h, enabled = true, onNormalizedChange = onNorm))
        return y + h + 4
    }

    private fun renderFooterBar(g: GuiGraphics, sx: Int, fy: Int, sw: Int, fh: Int, mouseX: Int, mouseY: Int) {
        g.fill(sx + 1, fy, sx + sw - 1, fy + fh - 1, PanelTheme.BG_FOOTER)
        g.fill(sx + 1, fy, sx + sw - 1, fy + 1, PanelTheme.LINE_BORDER)

        val locked = viewModel.isReadOnlyLocked
        val statusKey = when {
            locked -> "epiphy_surface2d.panel.footer.quarantineReadOnly"
            viewModel.hasUnsavedDrafts -> "epiphy_surface2d.panel.footer.unsavedChanges"
            else -> "epiphy_surface2d.panel.footer.synced"
        }
        val statusCol = when {
            locked -> PanelTheme.STATE_CRIMSON
            viewModel.hasUnsavedDrafts -> PanelTheme.ACCENT_CORAL
            else -> PanelTheme.TEXT_MUTED
        }
        g.drawString(
            this.font,
            this.font.plainSubstrByWidth(BusMessages.ui(statusKey).string, max(60, sw - 290)),
            sx + 10,
            fy + 13,
            statusCol,
            false
        )

        val btnW = 84
        val gap = 6
        val rightStart = sx + sw - (btnW * 3 + gap * 2) - 8
        val by = fy + 8

        drawActionButton(
            g = g,
            x = rightStart,
            y = by,
            w = btnW,
            h = 18,
            label = BusMessages.ui("epiphy.config.button.resetPage").string,
            accent = PanelTheme.ACCENT_CORAL,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = !locked && viewModel.activeTab == PanelWorkspaceTab.MODULE_CONTROLS
        ) {
            viewModel.resetActiveSectionDrafts()
        }

        drawActionButton(
            g = g,
            x = rightStart + btnW + gap,
            y = by,
            w = btnW,
            h = 18,
            label = BusMessages.ui("epiphy.config.button.cancel").string,
            accent = PanelTheme.TEXT_SECONDARY,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = true,
            onClick = ::onClose
        )

        drawActionButton(
            g = g,
            x = rightStart + (btnW + gap) * 2,
            y = by,
            w = btnW,
            h = 18,
            label = BusMessages.ui("epiphy.config.button.save").string,
            accent = PanelTheme.ACCENT_CYAN,
            mouseX = mouseX,
            mouseY = mouseY,
            enabled = !locked,
            highlighted = viewModel.hasUnsavedDrafts
        ) {
            onSaveAllClicked()
        }
    }

    private fun renderToastBannerIfActive(g: GuiGraphics, vx: Int, baseY: Int, vw: Int) {
        val toast = viewModel.activeToast ?: return
        val reveal = motion.currentToastReveal()
        if (reveal <= 0.02f) return
        val bannerW = min(vw - 16, 320)
        val bx = vx + (vw - bannerW) / 2
        val by = baseY + ((1f - reveal) * 8f).roundToInt()
        val accent = if (toast.ok) PanelTheme.STATE_MINT else PanelTheme.STATE_CRIMSON
        PanelTheme.drawIndustrialCard(
            g,
            bx,
            by,
            bannerW,
            20,
            PanelTheme.withAlpha(PanelTheme.BG_HEADER, reveal),
            PanelTheme.withAlpha(accent, reveal),
            PanelTheme.withAlpha(accent, reveal * 0.8f)
        )
        val msg = BusMessages.ui(toast.messageKey, *toast.args.toTypedArray()).string
        g.drawCenteredString(
            this.font,
            this.font.plainSubstrByWidth(msg, bannerW - 16),
            bx + bannerW / 2,
            by + 6,
            PanelTheme.withAlpha(PanelTheme.TEXT_PRIMARY, reveal)
        )
    }

    private fun renderHoveredTooltip(g: GuiGraphics, mouseX: Int, mouseY: Int) {
        for (i in hitRegions.indices.reversed()) {
            val r = hitRegions[i]
            if (!r.contains(mouseX.toDouble(), mouseY.toDouble())) continue
            if (r.tooltipKey != null) {
                val comp = BusMessages.ui(r.tooltipKey, *r.tooltipArgs.toTypedArray())
                g.renderTooltip(this.font, this.font.split(comp, 220), mouseX, mouseY)
                return
            }
            if (!r.rawTooltipText.isNullOrEmpty()) {
                g.renderTooltip(this.font, this.font.split(Component.literal(r.rawTooltipText), 220), mouseX, mouseY)
                return
            }
        }
    }

    private fun drawActionButton(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        label: String,
        accent: Int,
        mouseX: Int,
        mouseY: Int,
        enabled: Boolean,
        highlighted: Boolean = false,
        tooltipKey: String? = null,
        rawTooltipText: String? = null,
        onClick: () -> Unit
    ) {
        val hover = enabled && mouseX in x until (x + w) && mouseY in y until (y + h)
        val bg = when {
            !enabled -> PanelTheme.BG_INPUT
            hover -> PanelTheme.withAlpha(accent, 0.30f)
            highlighted -> PanelTheme.withAlpha(accent, 0.20f)
            else -> PanelTheme.BG_BADGE_DARK
        }
        val border = when {
            !enabled -> PanelTheme.LINE_SUBTLE
            hover || highlighted -> accent
            else -> PanelTheme.LINE_BORDER
        }
        val fg = when {
            !enabled -> PanelTheme.TEXT_MUTED
            hover -> PanelTheme.TEXT_PRIMARY
            else -> accent
        }
        g.fill(x, y, x + w, y + h, bg)
        PanelTheme.drawOutline(g, x, y, w, h, border)
        g.fill(x, y, x + 2, y + h, if (enabled) accent else PanelTheme.LINE_SUBTLE)
        val clipped = this.font.plainSubstrByWidth(label, max(12, w - 8))
        g.drawCenteredString(this.font, clipped, x + w / 2 + 1, y + (h - 8) / 2, fg)

        hitRegions.add(
            HitRegion(
                x = x,
                y = y,
                w = w,
                h = h,
                tooltipKey = tooltipKey,
                rawTooltipText = rawTooltipText,
                enabled = enabled,
                onClick = onClick
            )
        )
    }

    // =========================================================================
    // 显式交互副作用处理函数（严格在 render() 之外由鼠标/按键回调触发）
    // =========================================================================

    private fun onSaveAllClicked() {
        viewModel.commitAllDrafts()
    }

    private fun onExportEomSnapshotToDisk() {
        val outPath = runCatching {
            EpiphyRuntime.ensureInitialized()
            val diagDir = EpiphyRuntime.dataManager.dataRoot.resolve("diagnostics")
            val target = diagDir.resolve("eom-inspection-snapshot.json")
            AtomicJsonStore.writeRawStringAtomically(target, viewModel.exportEomSnapshotJson(), rotateBackup = false)
            target
        }.getOrNull()

        if (outPath != null) {
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.eomExportedOk")
        } else {
            viewModel.postToast(false, "epiphy.config.button.exportFailed")
        }
    }

    private fun onTogglePerfSamplingClicked() {
        if (viewModel.isReadOnlyLocked) return
        val next = !EpiphyConfig.debugPerfSamplingEnabled
        EpiphyConfig.debugPerfSamplingEnabled = next
        runCatching {
            if (EpiphyConfig.CLIENT_SPEC.isLoaded) {
                EpiphyConfig.CLIENT.debugPerfSampling.set(next)
            }
            EpiphyConfig.saveClientAndSync()
        }
    }

    private fun onResetCompositorBreakersClicked() {
        if (viewModel.isReadOnlyLocked) return
        Surface2DClientEngine.circuitBreaker.reset()
        GuiInterceptionHooks.resetCircuitBreaker()
        overviewBreaker.reset()
        controlsBreaker.reset()
        eomBreaker.reset()
        debugBreaker.reset()
        refreshCachedHealthChecks()
        viewModel.postToast(true, "epiphy_surface2d.panel.toast.breakersReset")
    }

    private fun onProjectSandboxToHudClicked() {
        if (viewModel.isReadOnlyLocked) return
        val env = Surface2DFrameEnvelope(
            action = SurfaceAction.PUSH,
            namespace = PREVIEW_NAMESPACE,
            group = "panel_sandbox",
            slotId = "preview_banner",
            key = "preview_banner",
            lifeMode = SurfaceLifeMode.TIMED,
            priority = 7,
            posPreset = "above_hotbar",
            scale = viewModel.sandboxScale.toFloat(),
            angleDeg = viewModel.sandboxAngleDeg.toFloat(),
            title = "EPIPHY // SURFACE2D PREVIEW",
            sub = "SHAKE=${viewModel.sandboxShakeMode.uppercase(Locale.ROOT)} · STAY=${viewModel.sandboxStayMs}MS",
            colorRgb = PanelTheme.rgbOnly(viewModel.sandboxAccentColorArgb()),
            subColorRgb = PanelTheme.rgbOnly(PanelTheme.TEXT_SECONDARY),
            typewriter = viewModel.sandboxTypewriter,
            charMs = 28,
            stayMs = viewModel.sandboxStayMs,
            fadeMs = 500,
            fadeStyle = "char_first",
            shakeMode = viewModel.sandboxShakeMode,
            shakeAmp = 2.2f,
            outlineMode = TextOutlineMode.GLOW,
            showInGui = true
        )
        Surface2DClientEngine.enqueueEnvelope(env)
        motion.triggerSandboxImpulse(1.3)
        viewModel.postToast(true, "epiphy_surface2d.panel.toast.projectedHud")
    }

    // =========================================================================
    // 鼠标与键盘事件分发
    // =========================================================================

    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button == 0) {
            searchInputFocused = false
            for (slider in sliderRegions) {
                if (slider.enabled && slider.contains(mouseX, mouseY)) {
                    activeDragSliderId = slider.id
                    slider.applyMouseX(mouseX)
                    return true
                }
            }
            for (i in hitRegions.indices.reversed()) {
                val region = hitRegions[i]
                if (region.contains(mouseX, mouseY)) {
                    if (region.enabled) {
                        region.onClick.invoke()
                    } else if (viewModel.isReadOnlyLocked) {
                        viewModel.postToast(false, "epiphy_surface2d.panel.toast.quarantineLocked")
                    }
                    return true
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button)
    }

    override fun mouseDragged(mouseX: Double, mouseY: Double, button: Int, dragX: Double, dragY: Double): Boolean {
        val draggingId = activeDragSliderId
        if (button == 0 && draggingId != null) {
            val target = sliderRegions.firstOrNull { it.id == draggingId }
            if (target != null && target.enabled) {
                target.applyMouseX(mouseX)
                return true
            }
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY)
    }

    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        activeDragSliderId = null
        return super.mouseReleased(mouseX, mouseY, button)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, delta: Double): Boolean {
        val vx = viewportX()
        val vy = viewportY()
        if (mouseX >= vx && mouseX < (vx + viewportWidth()) && mouseY >= vy && mouseY < (vy + viewportHeight())) {
            targetScrollY -= delta * 22.0
            clampScroll()
            return true
        }
        return super.mouseScrolled(mouseX, mouseY, delta)
    }

    override fun charTyped(codePoint: Char, modifiers: Int): Boolean {
        if (searchInputFocused && viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY) {
            if (SharedConstants.isAllowedChatCharacter(codePoint)) {
                viewModel.updateEomFilter(viewModel.eomFilterQuery + codePoint)
                targetScrollY = 0.0
                return true
            }
        }
        return super.charTyped(codePoint, modifiers)
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        if (searchInputFocused && viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY) {
            when (keyCode) {
                GLFW.GLFW_KEY_BACKSPACE -> {
                    val cur = viewModel.eomFilterQuery
                    if (cur.isNotEmpty()) {
                        viewModel.updateEomFilter(cur.dropLast(1))
                    }
                    return true
                }
                GLFW.GLFW_KEY_ESCAPE -> {
                    searchInputFocused = false
                    return true
                }
                GLFW.GLFW_KEY_ENTER, GLFW.GLFW_KEY_KP_ENTER -> {
                    searchInputFocused = false
                    return true
                }
            }
        }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    override fun onClose() {
        Surface2DClientEngine.clearByOwnerNamespace(PREVIEW_NAMESPACE)
        this.minecraft?.setScreen(parent)
    }
}
