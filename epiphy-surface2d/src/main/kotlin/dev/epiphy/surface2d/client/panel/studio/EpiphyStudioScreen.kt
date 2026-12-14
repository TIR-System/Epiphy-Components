// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.StudioExportBundle
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.panel.StudioPresetOption
import dev.epiphy.api.panel.StudioPreviewCapability
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.panel.StudioTransform2D
import dev.epiphy.client.util.withPose
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.surface2d.client.panel.PanelIndustrialWidgets
import dev.epiphy.surface2d.client.panel.PanelMotionController
import dev.epiphy.surface2d.client.panel.PanelTheme
import dev.epiphy.surface2d.client.panel.ScissorStack
import dev.epiphy.surface2d.client.panel.SmoothVectorRenderer
import dev.epiphy.surface2d.client.panel.tr
import dev.epiphy.surface2d.client.scene.Surface2DClientEngine
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraftforge.registries.ForgeRegistries
import org.lwjgl.glfw.GLFW
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 独立可视化创作与声明式能力编排窗口（`EpiphyStudioScreen`，通过右侧可收起底座或指令接入主控制台）。
 *
 * 架构与已知边界：
 * 1. 纯 GUI 基座实现：仅消费 `:epiphy-api` 契约与 `ControlPanelRegistry` 登记的跨模块 `StudioTargetDescriptor`，
 *    参数显隐统一委托 [StudioTargetDescriptor.isParamVisible]，零横向耦合其他功能模块；
 * 2. 响应式三栏/紧凑窄屏切换（[StudioResponsiveLayout]）：宽度低于 500 GUI 单位（低至 320）时自动将左侧能力树折叠为顶部下拉选择器，
 *    中/右栏切换为「参数 | 预览」双页签，并将顶栏溢出按钮收入「更多 ▾」菜单；
 * 3. 单行文本、草稿名与滑块数值直输共享 [StudioTextEditorState]（光标、Shift 选区、剪切/复制/粘贴、多步撤销）；
 * 4. 实时预览节流同步与反馈超时由 [tick] 独立推进，[render] 保持纯只读绘制。
 */
class EpiphyStudioScreen @JvmOverloads constructor(
    private val parent: Screen? = null,
    private val initialTargetId: String? = null
) : Screen(BusMessages.ui("epiphy_surface2d.studio.screen.title")) {

    private sealed interface FocusedEditorTarget {
        data class TextParam(val targetId: String, val spec: StudioParamSpec.Text) : FocusedEditorTarget
        data class RangeDirect(val targetId: String, val spec: StudioParamSpec.Range, val originalValue: Double) : FocusedEditorTarget
        data object DraftTitle : FocusedEditorTarget
    }

    private val viewModel = StudioViewModel()
    private val scissorStack = ScissorStack()
    private val previewCanvas = StudioPreviewCanvas(viewModel, scissorStack)
    private val motion = PanelMotionController()
    private val wipeScratch = FloatArray(2)
    private val textEditor = StudioTextEditorState()

    private val targetListScrollbar = PanelIndustrialWidgets.PanelScrollbar()
    private val inspectorScrollbar = PanelIndustrialWidgets.PanelScrollbar()
    private val exportScrollbar = PanelIndustrialWidgets.PanelScrollbar()
    private val draftScrollbar = PanelIndustrialWidgets.PanelScrollbar()
    private val importDiffScrollbar = PanelIndustrialWidgets.PanelScrollbar()

    private var activeColorPicker: ColorPickerWidget? = null
    private var activeBlockItemPicker: BlockItemPickerModal? = null
    private var activeAudioBrowser: AudioBrowserModal? = null
    private var activeDropdown: PanelIndustrialWidgets.PanelDropdownOverlay? = null

    private var cachedDraftSummaries: List<StudioDraftStorage.DraftSummary> = emptyList()
    private var draftDrawerScrollRow: Int = 0
    private val draftDrawerVisibleRows: Int = 5
    private var importDiffScrollRow: Int = 0
    private val importDiffVisibleRows: Int = 5
    private var cachedExportTargetId: String? = null
    private var cachedExportRevision: Long = -1L
    private var cachedExportBundle: StudioExportBundle? = null
    private var exportPreviewScrollLine: Int = 0
    private var exportPreviewMaxScrollLine: Int = 0
    private var exportPreviewBounds = intArrayOf(0, 0, 0, 0)
    private var exportExpanded: Boolean = false

    private var compactWorkspaceTab = StudioResponsiveLayout.CompactWorkspaceTab.PARAMS
    private var fullscreen2DPreview: Boolean = false
    private var fullscreenSafeZone: Boolean = true
    private var studioInitializedOnce: Boolean = false

    private var inspectorScrollY = 0
    private var inspectorMaxScrollY = 0
    private var inspectorViewportH = 120
    private var inspectorContentH = 120
    private var targetListScrollY = 0
    private var targetListMaxScrollY = 0
    private var targetListViewportH = 120
    private var targetListContentH = 120

    private var focusedEditor: FocusedEditorTarget? = null
    private var activeRangeDrag: Triple<String, StudioParamSpec.Range, IntArray>? = null

    private var hoveredTooltipKeyId: String = ""
    private var hoveredTooltipStartMs: Long = 0L
    private var lastDisplayedFeedback: StudioViewModel.FeedbackBanner? = null
    private var draftModalBounds = intArrayOf(0, 0, 0, 0)
    private var importModalBounds = intArrayOf(0, 0, 0, 0)
    private var unsavedModalBounds = intArrayOf(0, 0, 0, 0)

    private data class HitBox(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val enabled: Boolean = true,
        val tooltipKey: String? = null,
        val rawTooltipText: String? = null,
        val onClick: () -> Unit
    )
    private val hitBoxes = ArrayList<HitBox>(128)
    private val clipScratch = IntArray(4)
    private var inspectorBounds = intArrayOf(0, 0, 0, 0)
    private var targetListBounds = intArrayOf(0, 0, 0, 0)

    override fun init() {
        super.init()
        if (!studioInitializedOnce) {
            studioInitializedOnce = true
            motion.triggerScreenEntrance()
        }
        viewModel.initialize(initialTargetId)
    }

    override fun tick() {
        super.tick()
        viewModel.expireFeedbackIfElapsed()
        viewModel.syncLivePreview()
    }

    override fun isPauseScreen(): Boolean = false

    override fun render(g: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        SmoothVectorRenderer.refreshFrameFeatherCache()
        hitBoxes.clear()

        motion.stepFrame(
            nowNanos = System.nanoTime(),
            targetTabX = 0.0,
            targetTabW = 0.0,
            targetScrollY = 0.0,
            toastVisible = viewModel.feedbackBanner != null
        )
        if (motion.isExitFinished()) {
            finishCloseNow()
            return
        }

        val activeTarget = viewModel.currentTarget()
        val canFullscreen2D = activeTarget != null && StudioPreviewCapability.CANVAS_2D_GIZMO in activeTarget.previewCapabilities
        if (fullscreen2DPreview && !canFullscreen2D) {
            fullscreen2DPreview = false
        }

        if (fullscreen2DPreview && activeTarget != null) {
            val values = viewModel.snapshotValues(activeTarget)
            previewCanvas.renderFullscreen2DPreview(g, this.font, this.width, this.height, values, showSafeZone = fullscreenSafeZone)
            g.flush()
            g.pose().withPose {
                translate(0.0, 0.0, 260.0)
                Surface2DClientEngine.renderStudioPreviewOverlay(g)
                g.flush()
            }
            renderFullscreen2DTopBar(g, mouseX, mouseY)
            renderFeedbackBannerIfActive(g, 8, 42, max(StudioResponsiveLayout.MIN_SHELL_WIDTH, this.width - 16))
            g.flush()
            return
        }

        val openProgress = motion.currentScreenOpen()
        val passthrough = viewModel.passthroughWorldMode
        val baseScrim = if (passthrough) PanelTheme.BG_STUDIO_PASSTHROUGH_SCRIM else PanelTheme.BG_SCREEN_SCRIM
        g.fill(0, 0, this.width, this.height, PanelTheme.withAlpha(baseScrim, openProgress))

        val yOffset = ((1f - openProgress) * 6f).roundToInt()
        val topH = 30
        val bodyLayout = StudioResponsiveLayout.computeWorkspaceBodyLayout(
            viewportWidth = this.width,
            viewportHeight = this.height,
            shellYOffset = yOffset,
            exportExpanded = exportExpanded,
            compactTab = compactWorkspaceTab,
            topBarHeight = topH,
            ribbonHeight = PanelTheme.RIBBON_HEIGHT
        )
        val sx = bodyLayout.shellRect.x
        val sy = bodyLayout.shellRect.y
        val sw = bodyLayout.shellRect.w
        val sh = bodyLayout.shellRect.h
        val revealH = PanelIndustrialWidgets.IndustrialBootTransition.computeScissorHeight(sh + 8, openProgress)
        if (revealH <= 2) return

        scissorStack.pushRect(g, sx - 4, sy - 4, sw + 8, revealH)
        try {
            if (!passthrough) {
                g.fill(sx + 1, sy + 1, sx + sw - 1, sy + sh - 1, PanelTheme.PAPER_CANVAS)
            } else {
                g.fill(sx + 1, sy + 1, sx + sw - 1, sy + sh - 1, PanelTheme.withAlpha(PanelTheme.PAPER_CANVAS, 0.72f))
            }
            PanelTheme.drawIndustrialShellFrame(g, sx, sy, sw, sh)

            renderTopBar(g, sx + 2, sy + 2, sw - 4, topH, canFullscreen2D, mouseX, mouseY)
            PanelTheme.drawConstellationRibbon(g, sx + 2, sy + 2 + topH, sw - 4, PanelTheme.RIBBON_HEIGHT, motion.ageSeconds)

            val targets = viewModel.targets()
            if (!bodyLayout.compactMode) {
                targetListBounds = intArrayOf(0, 0, 0, 0)
                val tl = bodyLayout.targetListRect!!
                renderTargetListPane(g, tl.x, tl.y, tl.w, tl.h, targets, activeTarget?.targetId, mouseX, mouseY)
                if (activeTarget != null) {
                    val values = viewModel.snapshotValues(activeTarget)
                    val subSlideX = motion.currentSubViewSlideX().roundToInt()
                    val insp = bodyLayout.inspectorRect!!
                    val prev = bodyLayout.previewRect!!
                    scissorStack.pushRect(g, insp.x, insp.y, prev.right - insp.x, insp.h)
                    try {
                        renderInspectorPane(g, insp.x + subSlideX, insp.y, insp.w, insp.h, activeTarget, values, mouseX, mouseY)
                        previewCanvas.render(g, this.font, activeTarget, values, prev.x + subSlideX, prev.y, prev.w, prev.h, mouseX, mouseY)
                    } finally {
                        g.flush()
                        scissorStack.pop(g)
                    }
                }
            } else {
                targetListBounds = intArrayOf(0, 0, 0, 0)
                renderCompactSwitcherBar(g, bodyLayout, targets, activeTarget, mouseX, mouseY)
                if (activeTarget != null) {
                    val values = viewModel.snapshotValues(activeTarget)
                    val subSlideX = motion.currentSubViewSlideX().roundToInt()
                    val insp = bodyLayout.inspectorRect
                    val prev = bodyLayout.previewRect
                    if (insp != null) {
                        scissorStack.pushRect(g, insp.x, insp.y, insp.w, insp.h)
                        try {
                            renderInspectorPane(g, insp.x + subSlideX, insp.y, insp.w, insp.h, activeTarget, values, mouseX, mouseY)
                        } finally {
                            g.flush()
                            scissorStack.pop(g)
                        }
                    } else if (prev != null) {
                        inspectorBounds = intArrayOf(0, 0, 0, 0)
                        scissorStack.pushRect(g, prev.x, prev.y, prev.w, prev.h)
                        try {
                            previewCanvas.render(g, this.font, activeTarget, values, prev.x + subSlideX, prev.y, prev.w, prev.h, mouseX, mouseY)
                        } finally {
                            g.flush()
                            scissorStack.pop(g)
                        }
                    }
                }
            }

            val expBar = bodyLayout.exportBarRect
            renderExportBottomBar(g, expBar.x, expBar.y, expBar.w, expBar.h, mouseX, mouseY)
            PanelIndustrialWidgets.IndustrialBootTransition.drawScanLeadingEdge(g = g, sx = sx, sy = sy, sw = sw, revealH = revealH, openProgress = openProgress)
            g.flush()
        } finally {
            scissorStack.pop(g)
        }

        g.pose().withPose {
            translate(0.0, 0.0, 260.0)
            Surface2DClientEngine.renderStudioPreviewOverlay(g)
            g.flush()
        }

        renderFeedbackBannerIfActive(g, sx, sy + topH + PanelTheme.RIBBON_HEIGHT + 8, sw)

        if (viewModel.activeModal != StudioViewModel.ModalState.None) {
            hitBoxes.clear()
            activeDropdown = null
            g.flush()
            g.pose().withPose {
                translate(0.0, 0.0, 300.0)
                when (viewModel.activeModal) {
                    is StudioViewModel.ModalState.ColorPicker -> activeColorPicker?.render(g, this@EpiphyStudioScreen.font, this@EpiphyStudioScreen.width, this@EpiphyStudioScreen.height, mouseX, mouseY)
                    is StudioViewModel.ModalState.BlockItemPicker -> activeBlockItemPicker?.render(g, this@EpiphyStudioScreen.font, this@EpiphyStudioScreen.width, this@EpiphyStudioScreen.height, mouseX, mouseY)
                    is StudioViewModel.ModalState.AudioBrowser -> activeAudioBrowser?.render(g, this@EpiphyStudioScreen.font, this@EpiphyStudioScreen.width, this@EpiphyStudioScreen.height, mouseX, mouseY)
                    StudioViewModel.ModalState.DraftDrawer -> renderDraftDrawerModal(g, mouseX, mouseY)
                    StudioViewModel.ModalState.ImportDiffConfirm -> renderImportDiffConfirmModal(g, mouseX, mouseY)
                    StudioViewModel.ModalState.UnsavedCloseConfirm -> renderUnsavedCloseConfirmModal(g, mouseX, mouseY)
                    StudioViewModel.ModalState.None -> {}
                }
                g.flush()
            }
        } else if (activeDropdown != null) {
            g.flush()
            g.pose().withPose {
                translate(0.0, 0.0, 360.0)
                activeDropdown?.render(g, this@EpiphyStudioScreen.font, motion, scissorStack, this@EpiphyStudioScreen.width, this@EpiphyStudioScreen.height, mouseX, mouseY)
                g.flush()
            }
        } else if (!motion.isClosing && openProgress > 0.85f) {
            renderHoveredTooltip(g, mouseX, mouseY, sy + topH + PanelTheme.RIBBON_HEIGHT + 4)
        }
        g.flush()
    }

    private fun renderCompactSwitcherBar(
        g: GuiGraphics,
        layout: StudioResponsiveLayout.WorkspaceBodyLayout,
        targets: List<StudioTargetDescriptor>,
        activeTarget: StudioTargetDescriptor?,
        mouseX: Int,
        mouseY: Int
    ) {
        val selRect = layout.compactTargetSelectorRect ?: return
        val paramsRect = layout.compactParamsTabRect ?: return
        val prevRect = layout.compactPreviewTabRect ?: return
        val curLabel = if (activeTarget != null) {
            "${tr(activeTarget.titleKey)} ▾"
        } else {
            "${tr("epiphy_surface2d.studio.targetsHeader")} ▾"
        }
        drawBtn(
            g, "cmp.target", curLabel, selRect.x, selRect.y, selRect.w, selRect.h,
            primary = false, active = false, enabled = targets.isNotEmpty(), mouseX = mouseX, mouseY = mouseY
        ) {
            commitPendingNumericEditIfAny()
            val opts = targets.map { it.targetId to "${tr(it.titleKey)} (${it.targetId})" }
            activeDropdown = PanelIndustrialWidgets.PanelDropdownOverlay(
                anchorX = selRect.x,
                anchorY = selRect.bottom + 2,
                anchorW = max(180, selRect.w),
                options = opts,
                selectedId = activeTarget?.targetId.orEmpty(),
                onSelect = { chosen ->
                    if (viewModel.activeTargetId != chosen) {
                        motion.triggerSubViewTransition(1)
                    }
                    focusedEditor = null
                    activeDropdown = null
                    viewModel.selectTarget(chosen)
                    textEditor.reset(viewModel.currentDraftTitle, 64)
                    inspectorScrollY = 0
                },
                onDismiss = { activeDropdown = null }
            )
        }

        val onParams = compactWorkspaceTab == StudioResponsiveLayout.CompactWorkspaceTab.PARAMS
        drawBtn(
            g, "cmp.tab.params", tr("epiphy_surface2d.studio.compact.tabParams"),
            paramsRect.x, paramsRect.y, paramsRect.w, paramsRect.h,
            primary = onParams, active = onParams, enabled = true, mouseX = mouseX, mouseY = mouseY
        ) {
            if (!onParams) {
                commitPendingNumericEditIfAny()
                compactWorkspaceTab = StudioResponsiveLayout.CompactWorkspaceTab.PARAMS
                motion.triggerSubViewTransition(-1)
            }
        }
        drawBtn(
            g, "cmp.tab.preview", tr("epiphy_surface2d.studio.compact.tabPreview"),
            prevRect.x, prevRect.y, prevRect.w, prevRect.h,
            primary = !onParams, active = !onParams, enabled = true, mouseX = mouseX, mouseY = mouseY
        ) {
            if (onParams) {
                commitPendingNumericEditIfAny()
                compactWorkspaceTab = StudioResponsiveLayout.CompactWorkspaceTab.PREVIEW
                motion.triggerSubViewTransition(1)
            }
        }
    }

    private fun renderFullscreen2DTopBar(
        g: GuiGraphics,
        mouseX: Int,
        mouseY: Int
    ) {
        val barW = min(this.width - 20, 520)
        val barH = 26
        val barX = (this.width - barW) / 2
        val barY = 8
        PanelTheme.drawChamferedBox(g, barX, barY, barW, barH, chamferBottomRight = 5, fillColor = PanelTheme.FULLSCREEN_BAR_BG, outlineColor = PanelTheme.ACCENT_ORANGE)

        var cx = barX + 6
        val exitLbl = tr("epiphy_surface2d.studio.preview.exitFullscreenBtn")
        val exitW = this.font.width(exitLbl) + 14
        drawBtn(g, "fs.exit", exitLbl, cx, barY + 4, exitW, 18, primary = true, active = true, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            fullscreen2DPreview = false
        }
        cx += exitW + 5

        val safeLbl = tr(if (fullscreenSafeZone) "epiphy_surface2d.studio.preview.safeZoneOn" else "epiphy_surface2d.studio.preview.safeZoneOff")
        val safeW = this.font.width(safeLbl) + 14
        if (cx + safeW <= barX + barW - 4) {
            drawBtn(g, "fs.safe", safeLbl, cx, barY + 4, safeW, 18, primary = fullscreenSafeZone, active = fullscreenSafeZone, enabled = true, mouseX = mouseX, mouseY = mouseY) {
                fullscreenSafeZone = !fullscreenSafeZone
            }
            cx += safeW + 5
        }

        val liveLbl = tr("epiphy_surface2d.studio.preview.liveBtn")
        val liveW = this.font.width(liveLbl) + 14
        if (cx + liveW <= barX + barW - 4) {
            drawBtn(g, "fs.live", liveLbl, cx, barY + 4, liveW, 18, primary = true, active = false, enabled = !viewModel.isReadOnlyLocked, mouseX = mouseX, mouseY = mouseY) {
                viewModel.triggerActivePreview()
            }
            cx += liveW + 5
        }

        val stopLbl = tr("epiphy_surface2d.studio.preview.stopBtn")
        val stopW = this.font.width(stopLbl) + 14
        if (cx + stopW <= barX + barW - 4) {
            drawBtn(g, "fs.stop", stopLbl, cx, barY + 4, stopW, 18, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
                viewModel.stopActivePreview()
            }
            cx += stopW + 5
        }

        val resetLbl = tr("epiphy_surface2d.studio.resetBtn")
        val resetW = this.font.width(resetLbl) + 12
        if (cx + resetW <= barX + barW - 4) {
            drawBtn(g, "fs.reset", resetLbl, cx, barY + 4, resetW, 18, primary = false, active = false, enabled = !viewModel.isReadOnlyLocked, mouseX = mouseX, mouseY = mouseY) {
                viewModel.resetActiveTarget()
            }
        }
    }

    private fun refreshDraftSummariesCache() {
        cachedDraftSummaries = StudioDraftStorage.listDraftSummaries()
        val maxScroll = max(0, cachedDraftSummaries.size - draftDrawerVisibleRows)
        draftDrawerScrollRow = draftDrawerScrollRow.coerceIn(0, maxScroll)
    }

    private fun getOrUpdateExportBundle(): StudioExportBundle? {
        val targetId = viewModel.activeTargetId
        val rev = viewModel.stateRevision
        if (targetId != cachedExportTargetId || rev != cachedExportRevision) {
            cachedExportTargetId = targetId
            cachedExportRevision = rev
            cachedExportBundle = viewModel.exportActiveBundle()
            viewModel.ensureValidExportTabSelected(cachedExportBundle)
            exportPreviewScrollLine = 0
        }
        return cachedExportBundle
    }

    private fun renderTopBar(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, canFullscreen2D: Boolean, mouseX: Int, mouseY: Int) {
        g.fill(x, y, x + w, y + h, PanelTheme.INK_CONSOLE)
        val locked = viewModel.isReadOnlyLocked
        val backLbl = tr("epiphy_surface2d.studio.backBtn")
        val backW = this.font.width(backLbl) + 12

        val targetTag = viewModel.currentTarget()?.targetId ?: "-"
        val titleBlockW = max(this.font.width("EPIPHY STUDIO"), this.font.width(targetTag))

        val passLbl = tr(if (viewModel.passthroughWorldMode) "epiphy_surface2d.studio.passthroughOn" else "epiphy_surface2d.studio.passthroughOff")
        val impModeLbl = tr(
            if (viewModel.importApplyMode == StudioViewModel.ImportApplyMode.REPLACE)
                "epiphy_surface2d.studio.importModeReplace"
            else
                "epiphy_surface2d.studio.importModeMerge"
        )
        val impLbl = tr("epiphy_surface2d.studio.importBtn")
        val draftLbl = tr("epiphy_surface2d.studio.draftsBtn")
        val resetLbl = tr("epiphy_surface2d.studio.resetBtn")
        val moreLbl = tr("epiphy_surface2d.studio.moreBtn")

        val actionCallbacks = LinkedHashMap<String, Pair<Boolean, () -> Unit>>()
        val specs = ArrayList<StudioResponsiveLayout.TopActionSpec>(6)

        fun addAction(id: String, label: String, active: Boolean, enabled: Boolean, cb: () -> Unit) {
            specs.add(StudioResponsiveLayout.TopActionSpec(id, label, active, this.font.width(label) + 12))
            actionCallbacks[id] = enabled to cb
        }

        if (canFullscreen2D) {
            val fsLbl = tr("epiphy_surface2d.studio.preview.fullscreenBtn")
            addAction("top.fs2d", fsLbl, true, true) {
                commitPendingNumericEditIfAny()
                activeDropdown = null
                fullscreen2DPreview = true
            }
        }
        addAction("top.pass", passLbl, viewModel.passthroughWorldMode, true) {
            viewModel.togglePassthroughMode()
        }
        addAction("top.impmode", impModeLbl, viewModel.importApplyMode == StudioViewModel.ImportApplyMode.MERGE, !locked) {
            viewModel.toggleImportApplyMode()
        }
        addAction("top.imp", impLbl, viewModel.activeModal is StudioViewModel.ModalState.ImportDiffConfirm, !locked) {
            commitPendingNumericEditIfAny()
            focusedEditor = null
            importDiffScrollRow = 0
            val clip = Minecraft.getInstance().keyboardHandler.clipboard
            viewModel.beginClipboardImportInteractive(clip)
        }
        addAction("top.draft", draftLbl, viewModel.activeModal is StudioViewModel.ModalState.DraftDrawer, true) {
            commitPendingNumericEditIfAny()
            refreshDraftSummariesCache()
            draftDrawerScrollRow = 0
            textEditor.reset(viewModel.currentDraftTitle, 64)
            viewModel.openModal(StudioViewModel.ModalState.DraftDrawer)
        }
        addAction("top.reset", resetLbl, false, !locked) {
            commitPendingNumericEditIfAny()
            focusedEditor = null
            viewModel.resetActiveTarget()
        }

        val topLayout = StudioResponsiveLayout.computeTopBarLayout(
            barX = x,
            barY = y,
            barW = w,
            backButtonWidth = backW,
            titleBlockWidth = titleBlockW,
            actions = specs,
            overflowButtonWidth = max(36, this.font.width(moreLbl) + 12)
        )

        drawBtn(
            g, "top.back", backLbl,
            topLayout.backRect.x, topLayout.backRect.y, topLayout.backRect.w, topLayout.backRect.h,
            primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY
        ) {
            onClose()
        }

        val maxTitleW = max(44, ((topLayout.visibleActions.lastOrNull()?.rect?.x ?: topLayout.overflowButtonRect?.x ?: (x + w - 8)) - topLayout.titleX - 6))
        val studioHeader = if (viewModel.hasUnsavedChanges) "EPIPHY STUDIO *" else "EPIPHY STUDIO"
        g.drawString(this.font, ellipsize(studioHeader, maxTitleW), topLayout.titleX, y + 6, PanelTheme.ACCENT_ORANGE, false)
        g.drawString(this.font, ellipsize(targetTag, maxTitleW), topLayout.titleX, y + 16, PanelTheme.TEXT_ON_DARK_DIM, false)

        if (locked) {
            val lockLbl = tr("epiphy_surface2d.panel.modeShort.quarantined")
            val lockX = topLayout.titleX + min(maxTitleW, max(this.font.width(studioHeader), this.font.width(targetTag))) + 8
            val lockW = this.font.width(lockLbl) + 10
            val actionsLeft = topLayout.visibleActions.lastOrNull()?.rect?.x ?: topLayout.overflowButtonRect?.x ?: (x + w - 8)
            if (lockX + lockW < actionsLeft - 6) {
                PanelTheme.drawChamferedBox(g, lockX, y + 7, lockW, 16, chamferBottomRight = 3, fillColor = PanelTheme.STATE_DANGER)
                g.drawString(this.font, lockLbl, lockX + 5, y + 11, PanelTheme.TEXT_ON_DARK, false)
            }
        }

        for (placed in topLayout.visibleActions) {
            val (en, cb) = actionCallbacks.getValue(placed.spec.id)
            drawBtn(
                g, placed.spec.id, placed.spec.label,
                placed.rect.x, placed.rect.y, placed.rect.w, placed.rect.h,
                primary = placed.spec.active, active = placed.spec.active, enabled = en,
                mouseX = mouseX, mouseY = mouseY, onClick = cb
            )
        }

        val ovRect = topLayout.overflowButtonRect
        if (ovRect != null && topLayout.overflowActions.isNotEmpty()) {
            drawBtn(
                g, "top.more", moreLbl,
                ovRect.x, ovRect.y, ovRect.w, ovRect.h,
                primary = activeDropdown != null, active = activeDropdown != null, enabled = true,
                mouseX = mouseX, mouseY = mouseY
            ) {
                val dropOpts = topLayout.overflowActions.map { it.id to it.label }
                val menuW = max(144, topLayout.overflowActions.maxOf { this.font.width(it.label) + 26 })
                activeDropdown = PanelIndustrialWidgets.PanelDropdownOverlay(
                    anchorX = max(x + 4, ovRect.right - menuW),
                    anchorY = ovRect.bottom + 2,
                    anchorW = menuW,
                    options = dropOpts,
                    selectedId = "",
                    onSelect = { chosenId ->
                        activeDropdown = null
                        val (en, cb) = actionCallbacks[chosenId] ?: return@PanelDropdownOverlay
                        if (en) cb() else if (viewModel.isReadOnlyLocked) {
                            viewModel.postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
                        }
                    },
                    onDismiss = { activeDropdown = null }
                )
            }
        }
    }

    private fun renderTargetListPane(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        targets: List<StudioTargetDescriptor>,
        selectedId: String?,
        mouseX: Int,
        mouseY: Int
    ) {
        targetListBounds = intArrayOf(x, y, w, h)
        PanelTheme.drawEditorialSheet(g, x, y, w, h, anchorColor = PanelTheme.INK_CONSOLE)
        g.drawString(this.font, ellipsize(tr("epiphy_surface2d.studio.targetsHeader"), w - 16), x + 8, y + 8, PanelTheme.TEXT_INK, false)

        val listY = y + 22
        val listH = max(20, h - 26)
        targetListViewportH = listH
        val innerW = w - 10
        scissorStack.pushRect(g, x + 2, listY, innerW, listH)
        try {
            var cy = listY - targetListScrollY
            var lastModule = ""
            var totalH = 0
            for (t in targets) {
                if (t.moduleId != lastModule) {
                    lastModule = t.moduleId
                    val modKey = ControlPanelRegistry.resolveModuleShortLabelKey(t.moduleId)
                    val modTxt = if (modKey != null) tr(modKey) else t.moduleId
                    g.drawString(this.font, ellipsize(modTxt, innerW - 12), x + 8, cy + 2, PanelTheme.TEXT_CAPTION, false)
                    cy += 14
                    totalH += 14
                }
                val sel = t.targetId == selectedId
                val hv = mouseX in (x + 4) until (x + innerW) && mouseY in cy until (cy + 22) && mouseY in listY until (listY + listH)
                val snapHv = motion.widgetSnapHover("tgt.${t.targetId}", hv)
                val bg = when {
                    sel -> PanelTheme.INK_CONSOLE
                    else -> PanelTheme.lerpArgb(PanelTheme.PAPER_SUBPANEL, PanelTheme.PAPER_CARD_HOVER, snapHv)
                }
                val border = if (sel) PanelTheme.ACCENT_ORANGE else PanelTheme.lerpArgb(PanelTheme.LINE_CARD_BORDER, PanelTheme.ACCENT_ORANGE, snapHv * 0.6f)
                PanelTheme.drawChamferedBox(g, x + 6, cy, innerW - 8, 22, chamferBottomRight = 4, fillColor = bg, outlineColor = border)
                val shiftX = PanelIndustrialWidgets.drawSnapDropBar(
                    g = g, barX = x + 6, barY = cy, barMaxH = 22,
                    snapProgress = snapHv, selected = sel, hoverColor = PanelTheme.ACCENT_ORANGE, maxShiftPx = 3f
                )
                val fg = if (sel) PanelTheme.TEXT_ON_DARK else PanelTheme.TEXT_INK
                val subFg = if (sel) PanelTheme.ACCENT_ORANGE else PanelTheme.TEXT_CAPTION
                val targetTitleTxt = if (viewModel.isTargetDirty(t.targetId)) "${tr(t.titleKey)} *" else tr(t.titleKey)
                g.drawString(this.font, ellipsize(targetTitleTxt, innerW - 18 - shiftX), x + 10 + shiftX, cy + 3, fg, false)
                g.drawString(this.font, ellipsize(t.targetId, innerW - 18 - shiftX), x + 10 + shiftX, cy + 12, subFg, false)
                registerHit(x + 6, cy, innerW - 8, 22, enabled = true, tooltipKey = t.subtitleKey) {
                    commitPendingNumericEditIfAny()
                    if (viewModel.activeTargetId != t.targetId) {
                        motion.triggerSubViewTransition(1)
                    }
                    focusedEditor = null
                    activeDropdown = null
                    viewModel.selectTarget(t.targetId)
                    textEditor.reset(viewModel.currentDraftTitle, 64)
                    inspectorScrollY = 0
                }
                cy += 25
                totalH += 25
            }
            targetListContentH = max(listH, totalH)
            targetListMaxScrollY = max(0, totalH - listH)
            targetListScrollY = targetListScrollY.coerceIn(0, targetListMaxScrollY)
        } finally {
            g.flush()
            scissorStack.pop(g)
        }
        targetListScrollbar.render(
            g = g, x = x + w - 8, y = listY, trackH = listH,
            viewportH = targetListViewportH, contentH = targetListContentH,
            scrollY = targetListScrollY.toDouble(), mouseX = mouseX, mouseY = mouseY
        )
    }

    private fun renderInspectorPane(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        target: StudioTargetDescriptor,
        values: Map<String, Any>,
        mouseX: Int,
        mouseY: Int
    ) {
        inspectorBounds = intArrayOf(x, y, w, h)
        val locked = viewModel.isReadOnlyLocked
        PanelTheme.drawEditorialSheet(g, x, y, w, h, anchorColor = PanelTheme.ACCENT_ORANGE)
        g.drawString(this.font, ellipsize(tr(target.titleKey), w - 20), x + 10, y + 8, PanelTheme.TEXT_INK, false)
        g.drawString(this.font, ellipsize(tr(target.subtitleKey), w - 20), x + 10, y + 19, PanelTheme.TEXT_CAPTION, false)

        val bodyY = y + 32
        val bodyH = max(20, h - 38)
        inspectorViewportH = bodyH
        val innerW = w - 10
        scissorStack.pushRect(g, x + 2, bodyY, innerW, bodyH)
        try {
            var py = bodyY - inspectorScrollY
            var totalH = 0
            val labelW = min(132, max(68, (innerW * 0.35f).roundToInt()))
            val ctrlX = x + 10 + labelW
            val ctrlW = max(72, innerW - 14 - labelW)

            val allSpecs = target.buildParams()
            val visibleGroupIds = allSpecs
                .filter { it !is StudioParamSpec.GroupHeader && target.isParamVisible(it, values) }
                .map { it.groupId }
                .toSet()

            for (spec in allSpecs) {
                if (spec is StudioParamSpec.GroupHeader) {
                    if (spec.groupId !in visibleGroupIds) continue
                    val exp = viewModel.isGroupExpanded(target.targetId, spec.groupId)
                    val hv = scissorStack.containsPoint(mouseX, mouseY) &&
                        mouseX in (x + 8) until (x + innerW - 8) && mouseY in py until (py + 17)
                    val snapHv = motion.widgetSnapHover("grp.${target.targetId}.${spec.groupId}", hv)
                    val hdrBg = PanelTheme.lerpArgb(PanelTheme.PAPER_SUBPANEL, PanelTheme.PAPER_CARD_HOVER, snapHv)
                    PanelTheme.drawChamferedBox(g, x + 8, py, innerW - 14, 17, chamferBottomRight = 3, fillColor = hdrBg, outlineColor = PanelTheme.LINE_HAIRLINE)
                    val shift = PanelIndustrialWidgets.drawSnapDropBar(g, x + 8, py, 17, snapHv, exp, PanelTheme.ACCENT_ORANGE, 3f)
                    val mark = if (exp) "▾ " else "▸ "
                    g.drawString(this.font, ellipsize(mark + tr(spec.labelKey), innerW - 24), x + 13 + shift, py + 5, PanelTheme.INK_CONSOLE, false)
                    registerHit(x + 8, py, innerW - 14, 17, true) {
                        viewModel.toggleGroupExpanded(target.targetId, spec.groupId)
                    }
                    py += 20
                    totalH += 20
                    continue
                }
                if (!viewModel.isGroupExpanded(target.targetId, spec.groupId)) continue
                if (!target.isParamVisible(spec, values)) continue

                val rowH = when (spec) {
                    is StudioParamSpec.PresetRef -> 34
                    is StudioParamSpec.Transform2D -> 44
                    else -> 22
                }
                val lblStr = tr(spec.labelKey)
                val showDot = !spec.tooltipKey.isNullOrBlank()
                g.drawString(this.font, ellipsize(lblStr, labelW - 8), x + 10, py + 5, PanelTheme.TEXT_BODY, false)
                if (showDot) {
                    g.fill(x + 10, py + 15, x + 10 + min(labelW - 8, this.font.width(lblStr)), py + 16, PanelTheme.LINE_HATCH)
                    registerHit(x + 8, py, labelW, 18, enabled = true, tooltipKey = spec.tooltipKey) {}
                }

                val curVal = viewModel.getParamValue(target.targetId, spec)
                val rowId = "${target.targetId}.${spec.paramId}"

                when (spec) {
                    is StudioParamSpec.Text -> {
                        val hasTargetPointPicker = target.targetId == "object_model" && spec.paramId == "targetPoint"
                        val pickerBtnW = if (hasTargetPointPicker) 18 else 0
                        val boxW = if (hasTargetPointPicker) max(48, ctrlW - pickerBtnW - 3) else ctrlW
                        val isFocused = (focusedEditor as? FocusedEditorTarget.TextParam)?.let {
                            it.targetId == target.targetId && it.spec.paramId == spec.paramId
                        } == true
                        val txt = curVal as? String ?: spec.defaultValue
                        if (isFocused) {
                            textEditor.syncExternalTextIfChanged(txt, spec.maxLength)
                        }
                        g.fill(ctrlX, py + 1, ctrlX + boxW, py + 17, if (locked) PanelTheme.PAPER_MUTED_BLOCK else PanelTheme.PAPER_INPUT)
                        PanelTheme.drawOutline(g, ctrlX, py + 1, boxW, 16, if (isFocused) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER)
                        val vis = if (isFocused) {
                            textEditor.buildVisibleDisplayText(this.font::width, max(8, boxW - 8))
                        } else {
                            ellipsize(txt, max(8, boxW - 8))
                        }
                        g.drawString(this.font, vis, ctrlX + 4, py + 5, if (locked) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_INK, false)
                        registerHit(ctrlX, py + 1, boxW, 16, !locked, tooltipKey = spec.tooltipKey) {
                            commitPendingNumericEditIfAny()
                            activeDropdown = null
                            focusedEditor = FocusedEditorTarget.TextParam(target.targetId, spec)
                            textEditor.reset(txt, spec.maxLength)
                        }
                        if (hasTargetPointPicker) {
                            val bx = ctrlX + boxW + 3
                            val dropOpen = activeDropdown != null
                            drawBtn(g, "tp.drop", "▾", bx, py + 1, pickerBtnW, 16, primary = dropOpen, active = dropOpen, enabled = !locked, mouseX = mouseX, mouseY = mouseY) {
                                commitPendingNumericEditIfAny()
                                val pts = ControlPanelRegistry.snapshotRegisteredTargetPoints().ifEmpty {
                                    listOf("minecraft.level_chunk.set_block_state")
                                }
                                val merged = (pts + txt).distinct().map { it to it }
                                activeDropdown = PanelIndustrialWidgets.PanelDropdownOverlay(
                                    anchorX = ctrlX,
                                    anchorY = py + 18,
                                    anchorW = max(160, ctrlW),
                                    options = merged,
                                    selectedId = txt,
                                    onSelect = { chosen ->
                                        viewModel.setParamValue(target.targetId, spec.paramId, chosen)
                                        activeDropdown = null
                                    },
                                    onDismiss = { activeDropdown = null }
                                )
                            }
                        }
                    }
                    is StudioParamSpec.Toggle -> {
                        val bVal = (curVal as? Boolean) ?: spec.defaultValue
                        val hv = !locked && scissorStack.containsPoint(mouseX, mouseY) &&
                            mouseX in ctrlX until (ctrlX + 40) && mouseY in (py + 2) until (py + 17)
                        PanelIndustrialWidgets.drawAnimatedRectToggle(g, motion, rowId, ctrlX, py + 2, 40, 15, bVal, enabled = !locked, hovered = hv)
                        val lbl = tr(if (bVal) "epiphy.config.value.on" else "epiphy.config.value.off")
                        g.drawString(this.font, lbl, ctrlX + 46, py + 5, if (bVal && !locked) PanelTheme.ACCENT_ORANGE else PanelTheme.TEXT_CAPTION, false)
                        registerHit(ctrlX, py + 2, 40 + this.font.width(lbl) + 8, 15, !locked, tooltipKey = spec.tooltipKey) {
                            commitPendingNumericEditIfAny()
                            viewModel.setParamValue(target.targetId, spec.paramId, !bVal)
                        }
                    }
                    is StudioParamSpec.Choice -> {
                        val curId = (curVal as? String) ?: spec.defaultOptionId
                        val opts = spec.options
                        val selIdx = opts.indexOfFirst { it.optionId == curId }.coerceAtLeast(0)
                        if (opts.size <= 3 && ctrlW >= opts.size * 44) {
                            val labels = opts.map { tr(it.labelKey) }
                            PanelIndustrialWidgets.drawSegmentedCellsBackgroundAndSlide(
                                g = g, font = this.font, motion = motion, controlId = rowId,
                                x = ctrlX, y = py + 2, w = ctrlW, h = 16,
                                labels = labels, selectedIndex = selIdx, enabled = !locked,
                                mouseX = mouseX, mouseY = mouseY
                            ) { idx, cx, cy, cw, ch ->
                                val opt = opts[idx]
                                registerHit(cx, cy, cw, ch, !locked, tooltipKey = spec.tooltipKey) {
                                    commitPendingNumericEditIfAny()
                                    viewModel.setParamValue(target.targetId, spec.paramId, opt.optionId)
                                }
                            }
                        } else {
                            val activeOpt = opts.getOrNull(selIdx)
                            val disp = if (activeOpt != null) tr(activeOpt.labelKey) else curId
                            drawBtn(
                                g, "ch.$rowId", "${ellipsize(disp, max(20, ctrlW - 22))} ▾",
                                ctrlX, py + 1, ctrlW, 16,
                                primary = false, active = false, enabled = !locked && opts.isNotEmpty(),
                                mouseX = mouseX, mouseY = mouseY, tooltipKey = spec.tooltipKey
                            ) {
                                commitPendingNumericEditIfAny()
                                val pairs = opts.map { it.optionId to tr(it.labelKey) }
                                activeDropdown = PanelIndustrialWidgets.PanelDropdownOverlay(
                                    anchorX = ctrlX,
                                    anchorY = py + 18,
                                    anchorW = max(130, ctrlW),
                                    options = pairs,
                                    selectedId = curId,
                                    onSelect = { chosen ->
                                        viewModel.setParamValue(target.targetId, spec.paramId, chosen)
                                        activeDropdown = null
                                    },
                                    onDismiss = { activeDropdown = null }
                                )
                            }
                        }
                    }
                    is StudioParamSpec.Range -> {
                        val dVal = (curVal as? Number)?.toDouble() ?: spec.defaultValue
                        val numBoxW = min(52, max(38, (ctrlW * 0.34f).roundToInt()))
                        val trackW = max(32, ctrlW - numBoxW - 6)
                        val fmtNum = when {
                            spec.step >= 1.0 -> String.format(Locale.ROOT, "%.0f", dVal)
                            spec.step >= 0.1 -> String.format(Locale.ROOT, "%.1f", dVal)
                            else -> String.format(Locale.ROOT, "%.2f", dVal)
                        }
                        val isEditingNum = (focusedEditor as? FocusedEditorTarget.RangeDirect)?.let {
                            it.targetId == target.targetId && it.spec.paramId == spec.paramId
                        } == true
                        val isDragging = activeRangeDrag?.first == target.targetId && activeRangeDrag?.second?.paramId == spec.paramId
                        PanelIndustrialWidgets.drawPrecisionSlider(
                            g = g, font = this.font, motion = motion, sliderId = rowId,
                            x = ctrlX, y = py + 6, w = trackW,
                            value = dVal, minVal = spec.minValue, maxVal = spec.maxValue,
                            dragging = isDragging, valueText = ""
                        )
                        registerHit(ctrlX - 2, py + 1, trackW + 4, 16, !locked, tooltipKey = spec.tooltipKey) {
                            commitPendingNumericEditIfAny()
                            activeRangeDrag = Triple(target.targetId, spec, intArrayOf(ctrlX, trackW))
                        }

                        val numX = ctrlX + trackW + 6
                        g.fill(numX, py + 1, numX + numBoxW, py + 17, if (isEditingNum) PanelTheme.PAPER_INPUT else PanelTheme.PAPER_SUBPANEL)
                        PanelTheme.drawOutline(g, numX, py + 1, numBoxW, 16, if (isEditingNum) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_HAIRLINE)
                        val dispNum = if (isEditingNum) {
                            textEditor.buildVisibleDisplayText(this.font::width, numBoxW - 6)
                        } else {
                            ellipsize(fmtNum + spec.unitSuffix.trimEnd(), numBoxW - 6)
                        }
                        g.drawString(this.font, dispNum, numX + 3, py + 5, if (locked) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_INK, false)
                        registerHit(numX, py + 1, numBoxW, 16, !locked, tooltipKey = "epiphy_surface2d.studio.rangeDirectInputTip") {
                            commitPendingNumericEditIfAny()
                            activeDropdown = null
                            focusedEditor = FocusedEditorTarget.RangeDirect(target.targetId, spec, dVal)
                            textEditor.reset(fmtNum, 20, selectAllOnFocus = true)
                        }
                    }
                    is StudioParamSpec.Color -> {
                        val hexStr = (curVal as? String) ?: spec.defaultHex
                        val parsedArgb = PanelTheme.parseHexColor(hexStr, spec.allowAlpha, PanelTheme.ACCENT_ORANGE)
                        PanelTheme.drawCheckerboardRect(g, ctrlX, py + 1, 22, 16, 4)
                        g.fill(ctrlX, py + 1, ctrlX + 22, py + 17, parsedArgb)
                        PanelTheme.drawOutline(g, ctrlX, py + 1, 22, 16, PanelTheme.INK_CONSOLE)
                        drawBtn(g, "col.$rowId", hexStr, ctrlX + 26, py + 1, max(36, ctrlW - 26), 16, primary = false, active = false, enabled = !locked, mouseX = mouseX, mouseY = mouseY, tooltipKey = spec.tooltipKey) {
                            commitPendingNumericEditIfAny()
                            activeDropdown = null
                            activeColorPicker = ColorPickerWidget(
                                initialArgb = parsedArgb,
                                allowAlpha = spec.allowAlpha,
                                onConfirm = { outHex, _ ->
                                    viewModel.setParamValue(target.targetId, spec.paramId, outHex)
                                    viewModel.closeModal()
                                },
                                onCancel = { viewModel.closeModal() }
                            )
                            viewModel.openModal(StudioViewModel.ModalState.ColorPicker(target.targetId, spec.paramId, spec.allowAlpha, parsedArgb))
                        }
                    }
                    is StudioParamSpec.BlockRef, is StudioParamSpec.ItemRef -> {
                        val pickBlocks = spec is StudioParamSpec.BlockRef
                        val idVal = (curVal as? String) ?: if (pickBlocks) (spec as StudioParamSpec.BlockRef).defaultBlockId else (spec as StudioParamSpec.ItemRef).defaultItemId
                        val stack = resolveDisplayStack(idVal, pickBlocks)
                        g.fill(ctrlX, py + 1, ctrlX + 18, py + 19, PanelTheme.PAPER_TOPO_CANVAS)
                        PanelTheme.drawOutline(g, ctrlX, py + 1, 18, 18, PanelTheme.LINE_CARD_BORDER)
                        if (!stack.isEmpty) {
                            g.renderItem(stack, ctrlX + 1, py + 2)
                        }
                        drawBtn(g, "ref.$rowId", idVal, ctrlX + 22, py + 1, max(36, ctrlW - 22), 17, primary = false, active = false, enabled = !locked, mouseX = mouseX, mouseY = mouseY, tooltipKey = spec.tooltipKey) {
                            commitPendingNumericEditIfAny()
                            activeDropdown = null
                            activeBlockItemPicker = BlockItemPickerModal(
                                pickBlocks = pickBlocks,
                                initialId = idVal,
                                scissorStack = scissorStack,
                                onSelect = { picked ->
                                    viewModel.setParamValue(target.targetId, spec.paramId, picked)
                                    viewModel.closeModal()
                                },
                                onCancel = { viewModel.closeModal() }
                            )
                            viewModel.openModal(StudioViewModel.ModalState.BlockItemPicker(target.targetId, spec.paramId, pickBlocks, idVal))
                        }
                    }
                    is StudioParamSpec.SoundRef -> {
                        val soundVal = (curVal as? String) ?: spec.defaultSoundId
                        drawBtn(g, "snd.$rowId", soundVal, ctrlX, py + 1, ctrlW, 17, primary = false, active = false, enabled = !locked, mouseX = mouseX, mouseY = mouseY, tooltipKey = spec.tooltipKey) {
                            commitPendingNumericEditIfAny()
                            activeDropdown = null
                            activeAudioBrowser = AudioBrowserModal(
                                initialSoundId = soundVal,
                                scissorStack = scissorStack,
                                readOnlyLocked = viewModel.isReadOnlyLocked,
                                onSelect = { picked ->
                                    viewModel.setParamValue(target.targetId, spec.paramId, picked)
                                    viewModel.closeModal()
                                },
                                onCancel = { viewModel.closeModal() }
                            )
                            viewModel.openModal(StudioViewModel.ModalState.AudioBrowser(target.targetId, spec.paramId, soundVal))
                        }
                    }
                    is StudioParamSpec.Transform2D -> {
                        val tf = (curVal as? StudioTransform2D) ?: spec.defaultTransform
                        val padSize = 39
                        val padX = ctrlX + max(0, ctrlW - padSize)
                        val padY = py + 2
                        val summaryW = max(32, padX - ctrlX - 6)
                        val summary = String.format(Locale.ROOT, "%s (%.2f,%.2f)", tf.anchor, tf.x, tf.y)
                        val metricsStr = String.format(Locale.ROOT, "%.2fx · %.0f°", tf.scale, tf.angle)
                        g.drawString(this.font, ellipsize(summary, summaryW), ctrlX, py + 3, PanelTheme.TEXT_INK, false)
                        g.drawString(this.font, ellipsize(metricsStr, summaryW), ctrlX, py + 14, PanelTheme.ACCENT_ORANGE, false)
                        g.drawString(this.font, ellipsize(tr("epiphy_surface2d.studio.transform.dragHint"), summaryW), ctrlX, py + 25, PanelTheme.TEXT_CAPTION, false)

                        g.fill(padX - 1, padY - 1, padX + padSize + 1, padY + padSize + 1, PanelTheme.PAPER_SUBPANEL)
                        PanelTheme.drawOutline(g, padX - 1, padY - 1, padSize + 2, padSize + 2, PanelTheme.LINE_CARD_BORDER)
                        val cell = 11
                        val gap = 2
                        for ((idx, anchor) in StudioCanvasProjection.NINE_ANCHORS.withIndex()) {
                            val gx = padX + 1 + (idx % 3) * (cell + gap)
                            val gy = padY + 1 + (idx / 3) * (cell + gap)
                            val sel = anchor.id == tf.anchor
                            val hov = !locked && mouseX in gx until (gx + cell) && mouseY in gy until (gy + cell)
                            val cBg = when {
                                sel -> PanelTheme.ACCENT_ORANGE
                                hov -> PanelTheme.INK_CONSOLE_HOVER
                                else -> PanelTheme.PAPER_CARD
                            }
                            g.fill(gx, gy, gx + cell, gy + cell, cBg)
                            PanelTheme.drawOutline(g, gx, gy, cell, cell, if (sel) PanelTheme.INK_CONSOLE else PanelTheme.LINE_HAIRLINE)
                            registerHit(gx, gy, cell, cell, !locked, rawTooltipText = anchor.id) {
                                commitPendingNumericEditIfAny()
                                viewModel.setParamValue(
                                    target.targetId,
                                    spec.paramId,
                                    tf.copy(x = anchor.normX, y = anchor.normY, anchor = anchor.id)
                                )
                            }
                        }
                    }
                    is StudioParamSpec.PresetRef -> {
                        val curPreset = (curVal as? String) ?: spec.defaultPresetId
                        val opts: List<StudioPresetOption> = runCatching { spec.optionsSupplier() }.getOrDefault(emptyList())
                        val idx = opts.indexOfFirst { it.presetId == curPreset }.coerceAtLeast(0)
                        val activeOpt = opts.getOrNull(idx)
                        val btnLbl = if (activeOpt != null) {
                            if (activeOpt.labelKey.isNotEmpty()) tr(activeOpt.labelKey) else activeOpt.rawLabel.ifBlank { activeOpt.presetId }
                        } else {
                            curPreset.ifBlank { tr("epiphy_surface2d.studio.preset.none") }
                        }
                        drawBtn(
                            g, "pr.$rowId", "${ellipsize(btnLbl, max(20, ctrlW - 22))} ▾",
                            ctrlX, py + 1, ctrlW, 16,
                            primary = false, active = false, enabled = !locked && opts.isNotEmpty(),
                            mouseX = mouseX, mouseY = mouseY, tooltipKey = spec.tooltipKey
                        ) {
                            commitPendingNumericEditIfAny()
                            if (opts.isNotEmpty()) {
                                val pairs = opts.map { opt ->
                                    val lbl = if (opt.labelKey.isNotEmpty()) tr(opt.labelKey) else opt.rawLabel.ifBlank { opt.presetId }
                                    opt.presetId to lbl
                                }
                                activeDropdown = PanelIndustrialWidgets.PanelDropdownOverlay(
                                    anchorX = ctrlX,
                                    anchorY = py + 18,
                                    anchorW = max(130, ctrlW),
                                    options = pairs,
                                    selectedId = curPreset,
                                    onSelect = { chosen ->
                                        viewModel.setParamValue(target.targetId, spec.paramId, chosen)
                                        activeDropdown = null
                                    },
                                    onDismiss = { activeDropdown = null }
                                )
                            }
                        }
                        val desc = activeOpt?.let {
                            if (it.summaryKey.isNotEmpty()) tr(it.summaryKey) else it.rawSummary
                        }.orEmpty()
                        if (desc.isNotBlank()) {
                            g.drawString(this.font, ellipsize(desc, ctrlW), ctrlX, py + 20, PanelTheme.TEXT_CAPTION, false)
                        }
                    }
                    is StudioParamSpec.GroupHeader -> {}
                }
                py += rowH
                totalH += rowH
            }
            inspectorContentH = max(bodyH, totalH)
            inspectorMaxScrollY = max(0, totalH - bodyH)
            inspectorScrollY = inspectorScrollY.coerceIn(0, inspectorMaxScrollY)
        } finally {
            g.flush()
            scissorStack.pop(g)
        }
        inspectorScrollbar.render(
            g = g, x = x + w - 8, y = bodyY, trackH = bodyH,
            viewportH = inspectorViewportH, contentH = inspectorContentH,
            scrollY = inspectorScrollY.toDouble(), mouseX = mouseX, mouseY = mouseY
        )
    }

    private fun renderExportBottomBar(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, mouseX: Int, mouseY: Int) {
        PanelTheme.drawEditorialSheet(g, x, y, w, h, anchorColor = PanelTheme.INK_CONSOLE)
        val bundle = getOrUpdateExportBundle()

        val activeContent = viewModel.formatContentFor(bundle, viewModel.activeExportTab)
        val copyAvailable = activeContent.isNotBlank()
        val copyLbl = tr("epiphy_surface2d.studio.export.copyActiveBtn")
        val copyW = min(max(52, w / 4), this.font.width(copyLbl) + 14)
        val copyX = x + w - copyW - 8
        drawBtn(g, "exp.copy", copyLbl, copyX, y + 6, copyW, 16, primary = copyAvailable, active = false, enabled = copyAvailable, mouseX = mouseX, mouseY = mouseY) {
            if (copyAvailable) {
                Minecraft.getInstance().keyboardHandler.clipboard = activeContent
                viewModel.postFeedback(true, "epiphy_surface2d.panel.toast.copiedClipboard")
            } else {
                val reason = viewModel.explainUnsupportedExport(viewModel.activeExportTab)
                if (reason != null) {
                    viewModel.postFeedback(false, reason.first, reason.second)
                }
            }
        }

        val expLbl = tr(if (exportExpanded) "epiphy_surface2d.studio.export.collapseBtn" else "epiphy_surface2d.studio.export.expandBtn")
        val expW = this.font.width(expLbl) + 12
        val expX = copyX - expW - 4
        val showExpand = expX >= x + 168
        if (showExpand) {
            drawBtn(g, "exp.expand", expLbl, expX, y + 6, expW, 16, primary = exportExpanded, active = exportExpanded, enabled = true, mouseX = mouseX, mouseY = mouseY) {
                exportExpanded = !exportExpanded
            }
        }

        val tabsRightLimit = (if (showExpand) expX else copyX) - 6
        val availTabsW = max(100, tabsRightLimit - (x + 8))
        val formats = listOf(
            StudioViewModel.ExportFormatTab.V7_JSON to tr("epiphy_surface2d.studio.export.tabV7"),
            StudioViewModel.ExportFormatTab.DEFINE_PRESET to tr("epiphy_surface2d.studio.export.tabDefine"),
            StudioViewModel.ExportFormatTab.FLAT_COMMAND to tr("epiphy_surface2d.studio.export.tabCmd"),
            StudioViewModel.ExportFormatTab.KUBEJS to tr("epiphy_surface2d.studio.export.tabKjs")
        )
        val maxSingleTabW = max(28, (availTabsW - 9) / 4)
        var tx = x + 8
        for ((fmt, lbl) in formats) {
            val txt = viewModel.formatContentFor(bundle, fmt)
            val available = txt.isNotBlank()
            val sel = viewModel.activeExportTab == fmt
            val bw = min(maxSingleTabW, this.font.width(lbl) + 12)
            if (tx + bw > tabsRightLimit + 2) break
            // 允许点击不可用标签以在下方预览框查看该格式不可用的具体原因（U03）
            drawBtn(
                g, "exp.tab.${fmt.name}", lbl, tx, y + 6, bw, 16,
                primary = sel && available, active = sel, enabled = true,
                mouseX = mouseX, mouseY = mouseY
            ) {
                viewModel.selectExportTab(fmt)
                exportPreviewScrollLine = 0
                motion.triggerSubViewTransition(1)
            }
            tx += bw + 3
        }

        val previewBoxX = x + 8
        val previewBoxY = y + 26
        val previewBoxW = w - 16
        val previewBoxH = max(22, h - 32)
        exportPreviewBounds = intArrayOf(previewBoxX, previewBoxY, previewBoxW, previewBoxH)
        g.fill(previewBoxX, previewBoxY, previewBoxX + previewBoxW, previewBoxY + previewBoxH, PanelTheme.PAPER_TOPO_CANVAS)
        PanelTheme.drawOutline(g, previewBoxX, previewBoxY, previewBoxW, previewBoxH, PanelTheme.LINE_HAIRLINE)

        val visibleLines = max(1, (previewBoxH - 6) / 10)
        if (!copyAvailable) {
            exportPreviewMaxScrollLine = 0
            val explanation = if (bundle == null) {
                tr("epiphy_surface2d.panel.studio.invalidInput")
            } else {
                val (rk, ra) = viewModel.explainUnsupportedExport(viewModel.activeExportTab)
                    ?: ("epiphy_surface2d.panel.studio.unsupportedFormat" to emptyList())
                tr(rk, *ra.toTypedArray())
            }
            val wrapped = this.font.split(Component.literal(explanation), max(60, previewBoxW - 14))
            var wy = previewBoxY + 5
            for (line in wrapped.take(visibleLines)) {
                g.drawString(this.font, line, previewBoxX + 6, wy, PanelTheme.TEXT_CAPTION, false)
                wy += 10
            }
        } else {
            val allLines = activeContent.lines()
            exportPreviewMaxScrollLine = max(0, allLines.size - visibleLines)
            exportPreviewScrollLine = exportPreviewScrollLine.coerceIn(0, exportPreviewMaxScrollLine)
            scissorStack.pushRect(g, previewBoxX + 1, previewBoxY + 1, previewBoxW - 10, previewBoxH - 2)
            try {
                val endLine = min(allLines.size, exportPreviewScrollLine + visibleLines)
                for (idx in exportPreviewScrollLine until endLine) {
                    val ln = allLines[idx]
                    val dy = (idx - exportPreviewScrollLine) * 10
                    g.drawString(this.font, ellipsize(ln, previewBoxW - 20), previewBoxX + 6, previewBoxY + 4 + dy, PanelTheme.TEXT_BODY, false)
                }
            } finally {
                g.flush()
                scissorStack.pop(g)
            }
            exportScrollbar.render(
                g = g, x = previewBoxX + previewBoxW - 8, y = previewBoxY + 2,
                trackH = previewBoxH - 4, viewportH = visibleLines, contentH = max(visibleLines, allLines.size),
                scrollY = exportPreviewScrollLine.toDouble(), mouseX = mouseX, mouseY = mouseY
            )
        }
    }

    private fun renderDraftDrawerModal(g: GuiGraphics, mouseX: Int, mouseY: Int) {
        val mw = min(max(260, this.width - 16), 384)
        val mh = min(max(196, this.height - 16), 252)
        val mx = (this.width - mw) / 2
        val my = (this.height - mh) / 2
        draftModalBounds = intArrayOf(mx, my, mw, mh)
        val locked = viewModel.isReadOnlyLocked

        g.fill(0, 0, this.width, this.height, PanelTheme.BG_SCREEN_SCRIM)
        PanelTheme.drawEditorialSheet(g, mx, my, mw, mh, anchorColor = PanelTheme.ACCENT_ORANGE)
        g.drawString(this.font, ellipsize(tr("epiphy_surface2d.studio.drafts.title"), mw - 36), mx + 10, my + 8, PanelTheme.TEXT_INK, false)

        drawBtn(g, "drf.x", "×", mx + mw - 24, my + 5, 16, 16, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            focusedEditor = null
            viewModel.closeModal()
        }

        val inpX = mx + 10
        val inpY = my + 24
        val saveAsLbl = tr("epiphy_surface2d.studio.drafts.saveAsBtn")
        val saveLbl = tr("epiphy_surface2d.studio.drafts.saveBtn")
        val saveAsW = max(44, this.font.width(saveAsLbl) + 10)
        val saveBtnW = max(50, this.font.width(saveLbl) + 10)
        val inpW = max(72, mw - 20 - saveBtnW - saveAsW - 8)
        val isDraftFocused = focusedEditor is FocusedEditorTarget.DraftTitle
        if (!isDraftFocused) {
            textEditor.syncExternalTextIfChanged(viewModel.currentDraftTitle, 64)
        }

        g.fill(inpX, inpY, inpX + inpW, inpY + 16, if (locked) PanelTheme.PAPER_MUTED_BLOCK else PanelTheme.PAPER_INPUT)
        PanelTheme.drawOutline(g, inpX, inpY, inpW, 16, if (isDraftFocused) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER)
        val inpVis = if (isDraftFocused) {
            textEditor.buildVisibleDisplayText(this.font::width, inpW - 8)
        } else {
            ellipsize(viewModel.currentDraftTitle, inpW - 8)
        }
        g.drawString(this.font, inpVis, inpX + 4, inpY + 4, PanelTheme.TEXT_INK, false)
        hitBoxes.add(HitBox(inpX, inpY, inpW, 16, !locked) {
            focusedEditor = FocusedEditorTarget.DraftTitle
            textEditor.reset(viewModel.currentDraftTitle, 64)
        })

        val saveX = inpX + inpW + 4
        drawBtn(g, "drf.save", saveLbl, saveX, inpY, saveBtnW, 16, primary = true, active = false, enabled = !locked, mouseX = mouseX, mouseY = mouseY) {
            if (viewModel.requestSaveDraftInteractive(viewModel.currentDraftTitle)) {
                refreshDraftSummariesCache()
            }
        }
        drawBtn(g, "drf.saveas", saveAsLbl, saveX + saveBtnW + 4, inpY, saveAsW, 16, primary = false, active = false, enabled = !locked, mouseX = mouseX, mouseY = mouseY) {
            if (viewModel.saveDraftAsCopy(viewModel.currentDraftTitle)) {
                textEditor.reset(viewModel.currentDraftTitle, 64)
                refreshDraftSummariesCache()
            }
        }

        var listTopY = my + 44
        val pendingOw = viewModel.pendingOverwriteDraftTitle
        if (pendingOw != null) {
            PanelTheme.drawChamferedBox(g, mx + 10, listTopY, mw - 20, 20, chamferBottomRight = 3, fillColor = PanelTheme.PAPER_SUBPANEL, outlineColor = PanelTheme.STATE_DANGER)
            val owConfirmLbl = tr("epiphy_surface2d.studio.drafts.overwriteConfirmBtn")
            val owAbortLbl = tr("epiphy_surface2d.panel.confirm.abortBtn")
            val cW = this.font.width(owConfirmLbl) + 10
            val aW = this.font.width(owAbortLbl) + 10
            val promptMaxW = max(50, mw - 36 - cW - aW)
            g.drawString(this.font, ellipsize(tr("epiphy_surface2d.studio.drafts.overwritePrompt", pendingOw), promptMaxW), mx + 14, listTopY + 6, PanelTheme.STATE_DANGER, false)
            val aX = mx + mw - 14 - aW
            val cX = aX - 4 - cW
            drawBtn(g, "drf.ow.ok", owConfirmLbl, cX, listTopY + 2, cW, 16, primary = true, active = true, enabled = !locked, mouseX = mouseX, mouseY = mouseY) {
                if (viewModel.confirmOverwriteDraft()) {
                    refreshDraftSummariesCache()
                }
            }
            drawBtn(g, "drf.ow.no", owAbortLbl, aX, listTopY + 2, aW, 16, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
                viewModel.cancelOverwriteDraft()
            }
            listTopY += 23
        } else if (StudioDraftStorage.canRestoreLastDeleted()) {
            val delTitle = StudioDraftStorage.lastDeletedDisplayTitle().orEmpty()
            val undoLbl = tr("epiphy_surface2d.studio.drafts.undoDeleteBtn", delTitle)
            drawBtn(g, "drf.undodel", undoLbl, mx + 10, listTopY, mw - 20, 17, primary = false, active = true, enabled = !locked, mouseX = mouseX, mouseY = mouseY) {
                if (viewModel.restoreLastDeletedDraft()) {
                    refreshDraftSummariesCache()
                }
            }
            listTopY += 21
        }

        val summaries = cachedDraftSummaries
        val availRows = max(2, min(draftDrawerVisibleRows, (my + mh - 28 - listTopY) / 22))
        if (summaries.isEmpty()) {
            g.drawString(this.font, ellipsize(tr("epiphy_surface2d.studio.drafts.empty"), mw - 20), mx + 10, listTopY + 6, PanelTheme.TEXT_CAPTION, false)
        } else {
            val maxScr = max(0, summaries.size - availRows)
            draftDrawerScrollRow = draftDrawerScrollRow.coerceIn(0, maxScr)
            val endIdx = min(summaries.size, draftDrawerScrollRow + availRows)
            var ry = listTopY
            val btnLoadW = 42
            val btnDelW = 42
            val rowRightW = max(80, mw - 28 - btnLoadW - btnDelW)
            for (idx in draftDrawerScrollRow until endIdx) {
                val item = summaries[idx]
                val isCurrentLoaded = item.fileSlug == viewModel.loadedDraftSlug
                g.fill(mx + 10, ry, mx + 10 + rowRightW, ry + 20, PanelTheme.PAPER_CARD)
                PanelTheme.drawOutline(g, mx + 10, ry, rowRightW, 20, if (isCurrentLoaded) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_HAIRLINE)
                g.drawString(this.font, ellipsize(item.displayTitle, rowRightW - 8), mx + 14, ry + 2, PanelTheme.TEXT_INK, false)
                val metaLine = "${item.targetId} · ${item.fileSlug}.json"
                g.drawString(this.font, ellipsize(metaLine, rowRightW - 8), mx + 14, ry + 11, PanelTheme.TEXT_CAPTION, false)

                val ldX = mx + 12 + rowRightW
                drawBtn(g, "drf.ld.$idx", tr("epiphy_surface2d.studio.drafts.loadBtn"), ldX, ry + 1, btnLoadW, 18, primary = isCurrentLoaded, active = isCurrentLoaded, enabled = !locked, mouseX = mouseX, mouseY = mouseY) {
                    if (viewModel.loadDraft(item.fileSlug)) {
                        focusedEditor = null
                        textEditor.reset(viewModel.currentDraftTitle, 64)
                    }
                }
                drawBtn(g, "drf.dl.$idx", tr("epiphy_surface2d.studio.drafts.deleteBtn"), ldX + btnLoadW + 3, ry + 1, btnDelW, 18, primary = false, active = false, enabled = !locked, mouseX = mouseX, mouseY = mouseY) {
                    viewModel.deleteDraft(item.fileSlug, item.revisionToken)
                    refreshDraftSummariesCache()
                }
                ry += 22
            }
            draftScrollbar.render(
                g = g, x = mx + mw - 12, y = listTopY, trackH = availRows * 22 - 2,
                viewportH = availRows, contentH = max(availRows, summaries.size),
                scrollY = draftDrawerScrollRow.toDouble(), mouseX = mouseX, mouseY = mouseY
            )
        }

        drawBtn(g, "drf.close", tr("epiphy_surface2d.panel.closeBtn"), mx + mw - 76, my + mh - 22, 66, 16, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            focusedEditor = null
            viewModel.closeModal()
        }
    }

    private fun renderImportDiffConfirmModal(g: GuiGraphics, mouseX: Int, mouseY: Int) {
        val pending = viewModel.pendingClipboardImport ?: run {
            viewModel.closeModal()
            return
        }
        val mw = min(max(264, this.width - 16), 396)
        val mh = min(max(196, this.height - 16), 248)
        val mx = (this.width - mw) / 2
        val my = (this.height - mh) / 2
        importModalBounds = intArrayOf(mx, my, mw, mh)
        val locked = viewModel.isReadOnlyLocked

        g.fill(0, 0, this.width, this.height, PanelTheme.BG_SCREEN_SCRIM)
        PanelTheme.drawEditorialSheet(g, mx, my, mw, mh, anchorColor = PanelTheme.ACCENT_ORANGE)
        g.drawString(
            this.font,
            ellipsize(tr("epiphy_surface2d.studio.importPreview.title"), mw - 36),
            mx + 10,
            my + 8,
            PanelTheme.TEXT_INK,
            false
        )
        drawBtn(g, "imp.x", "×", mx + mw - 24, my + 5, 16, 16, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            viewModel.cancelPendingClipboardImport()
        }

        val modeLbl = tr(
            if (viewModel.importApplyMode == StudioViewModel.ImportApplyMode.REPLACE)
                "epiphy_surface2d.studio.importModeReplace"
            else
                "epiphy_surface2d.studio.importModeMerge"
        )
        val modeBtnW = max(58, this.font.width(modeLbl) + 12)
        val modeBtnX = mx + mw - 10 - modeBtnW
        drawBtn(
            g,
            "imp.mode",
            modeLbl,
            modeBtnX,
            my + 23,
            modeBtnW,
            16,
            primary = viewModel.importApplyMode == StudioViewModel.ImportApplyMode.MERGE,
            active = viewModel.importApplyMode == StudioViewModel.ImportApplyMode.MERGE,
            enabled = !locked,
            mouseX = mouseX,
            mouseY = mouseY
        ) {
            viewModel.toggleImportModeInPreview()
            importDiffScrollRow = 0
        }

        val summaryStr = tr(
            "epiphy_surface2d.studio.importPreview.targetSummary",
            pending.targetId,
            pending.diff.changedFields.size,
            pending.diff.resetToDefaultFields.size
        )
        g.drawString(
            this.font,
            ellipsize(summaryStr, max(64, modeBtnX - (mx + 10) - 6)),
            mx + 10,
            my + 27,
            PanelTheme.ACCENT_ORANGE,
            false
        )

        val listTopY = my + 44
        val changes = pending.fieldChanges
        val availRows = max(2, min(importDiffVisibleRows, (my + mh - 28 - listTopY) / 22))
        if (changes.isEmpty()) {
            g.drawString(
                this.font,
                ellipsize(tr("epiphy_surface2d.studio.importPreview.noDiff"), mw - 20),
                mx + 10,
                listTopY + 8,
                PanelTheme.TEXT_CAPTION,
                false
            )
        } else {
            val maxScr = max(0, changes.size - availRows)
            importDiffScrollRow = importDiffScrollRow.coerceIn(0, maxScr)
            val endIdx = min(changes.size, importDiffScrollRow + availRows)
            var ry = listTopY
            val rowW = mw - 26
            for (idx in importDiffScrollRow until endIdx) {
                val chg = changes[idx]
                g.fill(mx + 10, ry, mx + 10 + rowW, ry + 20, PanelTheme.PAPER_CARD)
                val borderCol = if (chg.isResetToDefault) PanelTheme.LINE_HAIRLINE else PanelTheme.ACCENT_ORANGE
                PanelTheme.drawOutline(g, mx + 10, ry, rowW, 20, borderCol)
                val headerTxt = if (chg.isResetToDefault) {
                    "${tr("epiphy_surface2d.studio.importPreview.resetBadge")} ${tr(chg.labelKey)} (${chg.paramId})"
                } else {
                    "${tr(chg.labelKey)} (${chg.paramId})"
                }
                val diffLine = "${chg.beforeText}  ->  ${chg.afterText}"
                g.drawString(this.font, ellipsize(headerTxt, rowW - 8), mx + 14, ry + 2, PanelTheme.TEXT_INK, false)
                val valCol = if (chg.isResetToDefault) PanelTheme.TEXT_CAPTION else PanelTheme.ACCENT_ORANGE
                g.drawString(this.font, ellipsize(diffLine, rowW - 8), mx + 14, ry + 11, valCol, false)
                ry += 22
            }
            importDiffScrollbar.render(
                g = g,
                x = mx + mw - 12,
                y = listTopY,
                trackH = availRows * 22 - 2,
                viewportH = availRows,
                contentH = max(availRows, changes.size),
                scrollY = importDiffScrollRow.toDouble(),
                mouseX = mouseX,
                mouseY = mouseY
            )
        }

        val cancelLbl = tr("epiphy_surface2d.panel.footer.cancelBtn")
        val applyLbl = tr("epiphy_surface2d.studio.importPreview.applyBtn")
        val cancelW = max(56, this.font.width(cancelLbl) + 14)
        val applyW = max(78, this.font.width(applyLbl) + 14)
        val btnY = my + mh - 22
        val cancelX = mx + mw - 10 - cancelW
        val applyX = cancelX - 6 - applyW
        drawBtn(g, "imp.apply", applyLbl, applyX, btnY, applyW, 16, primary = true, active = true, enabled = !locked, mouseX = mouseX, mouseY = mouseY) {
            if (viewModel.confirmPendingClipboardImport()) {
                focusedEditor = null
                inspectorScrollY = 0
                textEditor.reset(viewModel.currentDraftTitle, 64)
            }
        }
        drawBtn(g, "imp.cancel", cancelLbl, cancelX, btnY, cancelW, 16, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            viewModel.cancelPendingClipboardImport()
        }
    }

    private fun renderUnsavedCloseConfirmModal(g: GuiGraphics, mouseX: Int, mouseY: Int) {
        val mw = min(max(248, this.width - 20), 356)
        val mh = 112
        val mx = (this.width - mw) / 2
        val my = (this.height - mh) / 2
        unsavedModalBounds = intArrayOf(mx, my, mw, mh)

        g.fill(0, 0, this.width, this.height, PanelTheme.BG_SCREEN_SCRIM)
        PanelTheme.drawEditorialSheet(g, mx, my, mw, mh, anchorColor = PanelTheme.ACCENT_ORANGE)
        g.drawString(this.font, ellipsize(tr("epiphy_surface2d.studio.unsaved.title"), mw - 20), mx + 10, my + 10, PanelTheme.ACCENT_ORANGE, false)

        val dirtyIds = viewModel.dirtyTargetIds()
        val desc = if (dirtyIds.size > 1) {
            val summary = dirtyIds.joinToString(", ") { "$it -> '${viewModel.draftTitleForTarget(it)}'" }
            tr("epiphy_surface2d.studio.unsaved.multiDesc", dirtyIds.size, summary)
        } else {
            val singleTid = dirtyIds.firstOrNull() ?: viewModel.activeTargetId.orEmpty()
            val title = if (singleTid.isNotEmpty()) viewModel.draftTitleForTarget(singleTid) else viewModel.currentDraftTitle
            tr("epiphy_surface2d.studio.unsaved.desc", title)
        }
        val lines = this.font.split(Component.literal(desc), mw - 20)
        var ly = my + 25
        for (ln in lines.take(4)) {
            g.drawString(this.font, ln, mx + 10, ly, PanelTheme.TEXT_BODY, false)
            ly += 10
        }

        val btnY = my + mh - 24
        val gap = 4
        val btnW = max(56, (mw - 20 - gap * 2) / 3)
        drawBtn(g, "uns.save", tr("epiphy_surface2d.studio.unsaved.saveExitBtn"), mx + 10, btnY, btnW, 18, primary = true, active = true, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            when (viewModel.requestSaveDirtySessionsForExit()) {
                StudioViewModel.ExitSaveOutcome.AllSavedAndReadyToClose -> {
                    viewModel.closeModal()
                    viewModel.stopActivePreview()
                    motion.triggerScreenExit()
                }
                is StudioViewModel.ExitSaveOutcome.ConflictRequiresResolution,
                StudioViewModel.ExitSaveOutcome.Failed -> {
                    focusedEditor = null
                    refreshDraftSummariesCache()
                    textEditor.reset(viewModel.currentDraftTitle, 64)
                }
            }
        }
        drawBtn(g, "uns.discard", tr("epiphy_surface2d.studio.unsaved.discardExitBtn"), mx + 10 + btnW + gap, btnY, btnW, 18, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            viewModel.discardChangesAndAllowClose()
            viewModel.stopActivePreview()
            motion.triggerScreenExit()
        }
        drawBtn(g, "uns.stay", tr("epiphy_surface2d.studio.unsaved.stayBtn"), mx + 10 + (btnW + gap) * 2, btnY, btnW, 18, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            viewModel.closeModal()
        }
    }

    private fun renderFeedbackBannerIfActive(g: GuiGraphics, sx: Int, baseY: Int, sw: Int) {
        val activeFb = viewModel.feedbackBanner
        if (activeFb != null) {
            lastDisplayedFeedback = activeFb
        }
        val reveal = motion.currentToastReveal()
        val fb = activeFb ?: if (reveal > 0.02f) lastDisplayedFeedback else null
        if (fb == null || reveal <= 0.02f) return

        val msg = tr(fb.messageKey, *fb.args.toTypedArray())
        val boxW = min(sw - 20, max(150, this.font.width(msg) + 24))
        val boxX = sx + sw - boxW - 10
        val y = baseY - ((1f - reveal) * 8f).roundToInt()

        g.flush()
        g.pose().withPose {
            translate(0.0, 0.0, 290.0)
            PanelTheme.drawChamferedBox(
                g, boxX, y, boxW, 20,
                chamferBottomRight = 4,
                fillColor = PanelTheme.withAlpha(PanelTheme.INK_CONSOLE, reveal)
            )
            val col = if (fb.ok) PanelTheme.ACCENT_ORANGE else PanelTheme.STATE_DANGER
            g.fill(boxX, y, boxX + 4, y + 20, PanelTheme.withAlpha(col, reveal))
            g.drawString(
                this@EpiphyStudioScreen.font,
                ellipsize(msg, boxW - 16),
                boxX + 10,
                y + 6,
                PanelTheme.withAlpha(PanelTheme.TEXT_ON_DARK, reveal),
                false
            )
            g.flush()
        }
    }

    private fun renderHoveredTooltip(g: GuiGraphics, mouseX: Int, mouseY: Int, topBoundaryY: Int) {
        if (activeRangeDrag != null) {
            hoveredTooltipKeyId = ""
            return
        }
        val hoveredHit = hitBoxes.asReversed().firstOrNull {
            mouseX in it.x until (it.x + it.w) && mouseY in it.y until (it.y + it.h)
        }
        val text = when {
            hoveredHit == null -> null
            hoveredHit.rawTooltipText != null -> hoveredHit.rawTooltipText
            hoveredHit.tooltipKey != null -> {
                val resolved = tr(hoveredHit.tooltipKey)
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

        g.flush()
        g.pose().withPose {
            translate(0.0, 0.0, 450.0)
            PanelIndustrialWidgets.drawIndustrialTooltip(g, this@EpiphyStudioScreen.font, this@EpiphyStudioScreen.width, this@EpiphyStudioScreen.height, topBoundaryY, mouseX, mouseY, text, fadeAlpha)
            g.flush()
        }
    }

    private fun registerHit(
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        enabled: Boolean,
        tooltipKey: String? = null,
        rawTooltipText: String? = null,
        onClick: () -> Unit
    ) {
        if (!scissorStack.clipRectToActive(x, y, w, h, clipScratch)) return
        hitBoxes.add(HitBox(clipScratch[0], clipScratch[1], clipScratch[2], clipScratch[3], enabled, tooltipKey, rawTooltipText, onClick))
    }

    private fun drawBtn(
        g: GuiGraphics,
        id: String,
        label: String,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        primary: Boolean,
        active: Boolean,
        enabled: Boolean,
        mouseX: Int,
        mouseY: Int,
        tooltipKey: String? = null,
        onClick: () -> Unit
    ) {
        val hov = enabled && scissorStack.containsPoint(mouseX, mouseY) &&
            mouseX in x until (x + w) && mouseY in y until (y + h)
        PanelIndustrialWidgets.drawChamferButton(
            g = g, font = this.font, motion = motion, wipeSpanScratch = wipeScratch,
            id = id, label = ellipsize(label, max(8, w - 8)),
            x = x, y = y, w = w, h = h,
            hovered = hov, primary = primary, accentHighlight = active, enabled = enabled
        )
        if (viewModel.activeModal == StudioViewModel.ModalState.DraftDrawer ||
            viewModel.activeModal == StudioViewModel.ModalState.ImportDiffConfirm ||
            viewModel.activeModal == StudioViewModel.ModalState.UnsavedCloseConfirm
        ) {
            hitBoxes.add(HitBox(x, y, w, h, enabled, tooltipKey, null, onClick))
        } else {
            registerHit(x, y, w, h, enabled, tooltipKey = tooltipKey, onClick = onClick)
        }
    }

    private fun resolveDisplayStack(rawId: String, isBlock: Boolean): ItemStack {
        val rl = ResourceLocation.tryParse(rawId.trim()) ?: return ItemStack.EMPTY
        return if (isBlock) {
            val blk = ForgeRegistries.BLOCKS.getValue(rl)
            val item = blk?.asItem() ?: Items.AIR
            if (item == Items.AIR) ItemStack.EMPTY else ItemStack(item)
        } else {
            val item = ForgeRegistries.ITEMS.getValue(rl)
            if (item == null || item == Items.AIR) ItemStack.EMPTY else ItemStack(item)
        }
    }

    private fun commitPendingNumericEditIfAny() {
        val numFocus = focusedEditor as? FocusedEditorTarget.RangeDirect ?: return
        val parsed = textEditor.text.trim().toDoubleOrNull()
        if (parsed != null && parsed.isFinite()) {
            val clamped = parsed.coerceIn(numFocus.spec.minValue, numFocus.spec.maxValue)
            viewModel.setParamValue(numFocus.targetId, numFocus.spec.paramId, clamped)
        }
        focusedEditor = null
    }

    private fun syncActiveEditorToModel() {
        when (val focus = focusedEditor) {
            is FocusedEditorTarget.TextParam -> {
                viewModel.setParamValue(focus.targetId, focus.spec.paramId, textEditor.text)
            }
            is FocusedEditorTarget.DraftTitle -> {
                viewModel.updateDraftTitleInput(textEditor.text)
            }
            is FocusedEditorTarget.RangeDirect, null -> {}
        }
    }

    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (motion.isClosing) return true
        when (viewModel.activeModal) {
            is StudioViewModel.ModalState.ColorPicker -> return activeColorPicker?.mouseClicked(mouseX, mouseY, button) ?: true
            is StudioViewModel.ModalState.BlockItemPicker -> return activeBlockItemPicker?.mouseClicked(mouseX, mouseY, button) ?: true
            is StudioViewModel.ModalState.AudioBrowser -> return activeAudioBrowser?.mouseClicked(mouseX, mouseY, button) ?: true
            StudioViewModel.ModalState.DraftDrawer -> {
                if (draftScrollbar.mouseClicked(mouseX, mouseY, draftDrawerScrollRow.toDouble()) { next ->
                        val maxScr = max(0, cachedDraftSummaries.size - draftDrawerVisibleRows)
                        draftDrawerScrollRow = next.roundToInt().coerceIn(0, maxScr)
                    }
                ) {
                    return true
                }
                if (button == 0) {
                    val modalHit = hitBoxes.asReversed().firstOrNull {
                        mouseX >= it.x && mouseX < it.x + it.w && mouseY >= it.y && mouseY < it.y + it.h
                    }
                    if (modalHit != null) {
                        if (focusedEditor is FocusedEditorTarget.DraftTitle) {
                            focusedEditor = null
                        }
                        if (modalHit.enabled) modalHit.onClick() else if (viewModel.isReadOnlyLocked) {
                            viewModel.postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
                        }
                        return true
                    }
                    focusedEditor = null
                    val db = draftModalBounds
                    if (db[2] > 0 && (mouseX < db[0] - 6 || mouseX > db[0] + db[2] + 6 || mouseY < db[1] - 6 || mouseY > db[1] + db[3] + 6)) {
                        viewModel.closeModal()
                    }
                }
                return true
            }
            StudioViewModel.ModalState.ImportDiffConfirm -> {
                val totalChanges = viewModel.pendingClipboardImport?.fieldChanges?.size ?: 0
                if (importDiffScrollbar.mouseClicked(mouseX, mouseY, importDiffScrollRow.toDouble()) { next ->
                        val maxScr = max(0, totalChanges - importDiffVisibleRows)
                        importDiffScrollRow = next.roundToInt().coerceIn(0, maxScr)
                    }
                ) {
                    return true
                }
                if (button == 0) {
                    val modalHit = hitBoxes.asReversed().firstOrNull {
                        mouseX >= it.x && mouseX < it.x + it.w && mouseY >= it.y && mouseY < it.y + it.h
                    }
                    if (modalHit != null) {
                        if (modalHit.enabled) modalHit.onClick() else if (viewModel.isReadOnlyLocked) {
                            viewModel.postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
                        }
                        return true
                    }
                    val ib = importModalBounds
                    if (ib[2] > 0 && (mouseX < ib[0] - 6 || mouseX > ib[0] + ib[2] + 6 || mouseY < ib[1] - 6 || mouseY > ib[1] + ib[3] + 6)) {
                        viewModel.cancelPendingClipboardImport()
                    }
                }
                return true
            }
            StudioViewModel.ModalState.UnsavedCloseConfirm -> {
                if (button == 0) {
                    val modalHit = hitBoxes.asReversed().firstOrNull {
                        mouseX >= it.x && mouseX < it.x + it.w && mouseY >= it.y && mouseY < it.y + it.h
                    }
                    if (modalHit != null && modalHit.enabled) {
                        modalHit.onClick()
                    }
                }
                return true
            }
            StudioViewModel.ModalState.None -> {}
        }
        val dd = activeDropdown
        if (dd != null) {
            return dd.mouseClicked(mouseX, mouseY, button)
        }

        if (button == 0) {
            commitPendingNumericEditIfAny()
            focusedEditor = null
            activeRangeDrag = null

            if (fullscreen2DPreview) {
                val topHit = hitBoxes.asReversed().firstOrNull {
                    mouseX >= it.x && mouseX < it.x + it.w && mouseY >= it.y && mouseY < it.y + it.h
                }
                if (topHit != null) {
                    if (topHit.enabled) topHit.onClick() else if (viewModel.isReadOnlyLocked) {
                        viewModel.postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
                    }
                    return true
                }
                val cur = viewModel.currentTarget()
                if (cur != null && previewCanvas.fullscreen2DMouseClicked(cur, this.width, this.height, mouseX, mouseY, button)) {
                    return true
                }
                return true
            }

            if (targetListBounds[2] > 0 && targetListScrollbar.mouseClicked(mouseX, mouseY, targetListScrollY.toDouble()) { next ->
                    targetListScrollY = next.roundToInt().coerceIn(0, targetListMaxScrollY)
                }
            ) {
                return true
            }
            if (inspectorBounds[2] > 0 && inspectorScrollbar.mouseClicked(mouseX, mouseY, inspectorScrollY.toDouble()) { next ->
                    inspectorScrollY = next.roundToInt().coerceIn(0, inspectorMaxScrollY)
                    activeDropdown = null
                }
            ) {
                return true
            }
            if (exportScrollbar.mouseClicked(mouseX, mouseY, exportPreviewScrollLine.toDouble()) { next ->
                    exportPreviewScrollLine = next.roundToInt().coerceIn(0, exportPreviewMaxScrollLine)
                }
            ) {
                return true
            }

            val cur = viewModel.currentTarget()
            if (viewModel.activeModal == StudioViewModel.ModalState.None && cur != null &&
                previewCanvas.mouseClicked(cur, mouseX, mouseY, button)
            ) {
                return true
            }

            val hit = hitBoxes.asReversed().firstOrNull {
                mouseX >= it.x && mouseX < it.x + it.w && mouseY >= it.y && mouseY < it.y + it.h
            }
            if (hit != null) {
                if (hit.enabled) {
                    hit.onClick()
                    activeRangeDrag?.let { applyRangeFromMouse(mouseX, it) }
                } else if (viewModel.isReadOnlyLocked) {
                    viewModel.postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
                }
                return true
            }
        }
        return super.mouseClicked(mouseX, mouseY, button)
    }

    override fun mouseDragged(mouseX: Double, mouseY: Double, button: Int, dragX: Double, dragY: Double): Boolean {
        when (viewModel.activeModal) {
            is StudioViewModel.ModalState.ColorPicker -> return activeColorPicker?.mouseDragged(mouseX, mouseY, button) ?: true
            is StudioViewModel.ModalState.BlockItemPicker -> return activeBlockItemPicker?.mouseDragged(mouseX, mouseY, button) ?: true
            is StudioViewModel.ModalState.AudioBrowser -> return activeAudioBrowser?.mouseDragged(mouseX, mouseY, button) ?: true
            StudioViewModel.ModalState.DraftDrawer -> {
                if (button == 0 && draftScrollbar.dragging) {
                    draftScrollbar.mouseDragged(mouseY) { next ->
                        val maxScr = max(0, cachedDraftSummaries.size - draftDrawerVisibleRows)
                        draftDrawerScrollRow = next.roundToInt().coerceIn(0, maxScr)
                    }
                }
                return true
            }
            StudioViewModel.ModalState.ImportDiffConfirm -> {
                if (button == 0 && importDiffScrollbar.dragging) {
                    val totalChanges = viewModel.pendingClipboardImport?.fieldChanges?.size ?: 0
                    importDiffScrollbar.mouseDragged(mouseY) { next ->
                        val maxScr = max(0, totalChanges - importDiffVisibleRows)
                        importDiffScrollRow = next.roundToInt().coerceIn(0, maxScr)
                    }
                }
                return true
            }
            StudioViewModel.ModalState.UnsavedCloseConfirm -> return true
            StudioViewModel.ModalState.None -> {}
        }
        val dd = activeDropdown
        if (dd != null && button == 0) {
            return dd.mouseDragged(mouseY)
        }
        if (fullscreen2DPreview && button == 0) {
            val cur = viewModel.currentTarget()
            if (cur != null && previewCanvas.fullscreen2DMouseDragged(cur, this.width, this.height, mouseX, mouseY)) {
                return true
            }
            return true
        }
        if (button == 0) {
            if (targetListScrollbar.dragging) {
                targetListScrollbar.mouseDragged(mouseY) { next ->
                    targetListScrollY = next.roundToInt().coerceIn(0, targetListMaxScrollY)
                }
                return true
            }
            if (inspectorScrollbar.dragging) {
                inspectorScrollbar.mouseDragged(mouseY) { next ->
                    inspectorScrollY = next.roundToInt().coerceIn(0, inspectorMaxScrollY)
                    activeDropdown = null
                }
                return true
            }
            if (exportScrollbar.dragging) {
                exportScrollbar.mouseDragged(mouseY) { next ->
                    exportPreviewScrollLine = next.roundToInt().coerceIn(0, exportPreviewMaxScrollLine)
                }
                return true
            }
        }
        val dragRange = activeRangeDrag
        if (button == 0 && dragRange != null) {
            applyRangeFromMouse(mouseX, dragRange)
            return true
        }
        val cur = viewModel.currentTarget()
        if (viewModel.activeModal == StudioViewModel.ModalState.None && cur != null &&
            previewCanvas.mouseDragged(cur, mouseX, mouseY, dragX, dragY)
        ) {
            return true
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY)
    }

    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        when (viewModel.activeModal) {
            is StudioViewModel.ModalState.ColorPicker -> {
                activeColorPicker?.mouseReleased(); return true
            }
            is StudioViewModel.ModalState.BlockItemPicker -> {
                activeBlockItemPicker?.mouseReleased(); return true
            }
            is StudioViewModel.ModalState.AudioBrowser -> {
                activeAudioBrowser?.mouseReleased(); return true
            }
            StudioViewModel.ModalState.DraftDrawer -> {
                draftScrollbar.mouseReleased(); return true
            }
            StudioViewModel.ModalState.ImportDiffConfirm -> {
                importDiffScrollbar.mouseReleased(); return true
            }
            StudioViewModel.ModalState.UnsavedCloseConfirm -> return true
            StudioViewModel.ModalState.None -> {}
        }
        val dd = activeDropdown
        if (dd != null) {
            dd.mouseReleased()
            return true
        }
        targetListScrollbar.mouseReleased()
        inspectorScrollbar.mouseReleased()
        exportScrollbar.mouseReleased()
        activeRangeDrag = null
        previewCanvas.mouseReleased()
        return super.mouseReleased(mouseX, mouseY, button)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, delta: Double): Boolean {
        when (viewModel.activeModal) {
            is StudioViewModel.ModalState.BlockItemPicker -> return activeBlockItemPicker?.mouseScrolled(delta, mouseX, mouseY) ?: true
            is StudioViewModel.ModalState.AudioBrowser -> return activeAudioBrowser?.mouseScrolled(delta) ?: true
            is StudioViewModel.ModalState.ColorPicker -> return true
            StudioViewModel.ModalState.DraftDrawer -> {
                val maxScroll = max(0, cachedDraftSummaries.size - draftDrawerVisibleRows)
                val step = if (delta > 0.0) -1 else 1
                draftDrawerScrollRow = (draftDrawerScrollRow + step).coerceIn(0, maxScroll)
                return true
            }
            StudioViewModel.ModalState.ImportDiffConfirm -> {
                val totalChanges = viewModel.pendingClipboardImport?.fieldChanges?.size ?: 0
                val maxScroll = max(0, totalChanges - importDiffVisibleRows)
                val step = if (delta > 0.0) -1 else 1
                importDiffScrollRow = (importDiffScrollRow + step).coerceIn(0, maxScroll)
                return true
            }
            StudioViewModel.ModalState.UnsavedCloseConfirm -> return true
            StudioViewModel.ModalState.None -> {}
        }
        val dd = activeDropdown
        if (dd != null) {
            return dd.mouseScrolled(delta)
        }
        if (fullscreen2DPreview) return true

        val cur = viewModel.currentTarget()
        if (cur != null && previewCanvas.mouseScrolled(cur, mouseX, mouseY, delta)) {
            return true
        }

        val eb = exportPreviewBounds
        if (mouseX >= eb[0] && mouseX < eb[0] + eb[2] && mouseY >= eb[1] && mouseY < eb[1] + eb[3]) {
            val lineStep = if (delta > 0.0) -1 else 1
            exportPreviewScrollLine = (exportPreviewScrollLine + lineStep).coerceIn(0, exportPreviewMaxScrollLine)
            return true
        }
        val step = if (delta > 0.0) -20 else 20
        val tb = targetListBounds
        if (tb[2] > 0 && mouseX >= tb[0] && mouseX < tb[0] + tb[2] && mouseY >= tb[1] && mouseY < tb[1] + tb[3]) {
            targetListScrollY = (targetListScrollY + step).coerceIn(0, targetListMaxScrollY)
            return true
        }
        val ib = inspectorBounds
        if (ib[2] > 0 && mouseX >= ib[0] && mouseX < ib[0] + ib[2] && mouseY >= ib[1] && mouseY < ib[1] + ib[3]) {
            inspectorScrollY = (inspectorScrollY + step).coerceIn(0, inspectorMaxScrollY)
            activeDropdown = null
            return true
        }
        return super.mouseScrolled(mouseX, mouseY, delta)
    }

    override fun charTyped(codePoint: Char, modifiers: Int): Boolean {
        when (viewModel.activeModal) {
            is StudioViewModel.ModalState.ColorPicker -> return activeColorPicker?.charTyped(codePoint) ?: true
            is StudioViewModel.ModalState.BlockItemPicker -> return activeBlockItemPicker?.charTyped(codePoint) ?: true
            is StudioViewModel.ModalState.AudioBrowser -> return activeAudioBrowser?.charTyped(codePoint) ?: true
            StudioViewModel.ModalState.ImportDiffConfirm,
            StudioViewModel.ModalState.UnsavedCloseConfirm -> return true
            StudioViewModel.ModalState.DraftDrawer, StudioViewModel.ModalState.None -> {}
        }
        val focus = focusedEditor
        if (focus != null && !viewModel.isReadOnlyLocked) {
            val allowed = when (focus) {
                is FocusedEditorTarget.RangeDirect -> codePoint.isDigit() || codePoint == '.' || codePoint == '-' || codePoint == '+'
                else -> SharedConstants.isAllowedChatCharacter(codePoint)
            }
            if (allowed && textEditor.insertText(codePoint.toString(), SharedConstants::isAllowedChatCharacter)) {
                syncActiveEditorToModel()
                return true
            }
        }
        return super.charTyped(codePoint, modifiers)
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        when (viewModel.activeModal) {
            is StudioViewModel.ModalState.ColorPicker -> return activeColorPicker?.keyPressed(keyCode) ?: true
            is StudioViewModel.ModalState.BlockItemPicker -> return activeBlockItemPicker?.keyPressed(keyCode) ?: true
            is StudioViewModel.ModalState.AudioBrowser -> return activeAudioBrowser?.keyPressed(keyCode) ?: true
            StudioViewModel.ModalState.ImportDiffConfirm -> {
                if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                    viewModel.cancelPendingClipboardImport()
                    return true
                }
                if ((keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) && !viewModel.isReadOnlyLocked) {
                    if (viewModel.confirmPendingClipboardImport()) {
                        focusedEditor = null
                        inspectorScrollY = 0
                        textEditor.reset(viewModel.currentDraftTitle, 64)
                    }
                    return true
                }
                return true
            }
            StudioViewModel.ModalState.UnsavedCloseConfirm -> {
                if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                    viewModel.closeModal()
                    return true
                }
                return true
            }
            StudioViewModel.ModalState.DraftDrawer -> {
                if (focusedEditor is FocusedEditorTarget.DraftTitle && handleFocusedEditorKey(keyCode, modifiers)) {
                    return true
                }
                if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                    focusedEditor = null
                    viewModel.closeModal()
                    return true
                }
                return true
            }
            StudioViewModel.ModalState.None -> {}
        }
        if (activeDropdown != null && keyCode == GLFW.GLFW_KEY_ESCAPE) {
            activeDropdown = null
            return true
        }
        if (focusedEditor != null && handleFocusedEditorKey(keyCode, modifiers)) {
            return true
        }
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            onClose()
            return true
        }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    private fun handleFocusedEditorKey(keyCode: Int, modifiers: Int): Boolean {
        val focus = focusedEditor ?: return false
        val shiftHeld = (modifiers and GLFW.GLFW_MOD_SHIFT) != 0 || Screen.hasShiftDown()
        val ctrlHeld = (modifiers and GLFW.GLFW_MOD_CONTROL) != 0 || Screen.hasControlDown()

        when {
            keyCode == GLFW.GLFW_KEY_ESCAPE -> {
                if (focus is FocusedEditorTarget.RangeDirect) {
                    viewModel.setParamValue(focus.targetId, focus.spec.paramId, focus.originalValue)
                }
                focusedEditor = null
                return true
            }
            keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER -> {
                when (focus) {
                    is FocusedEditorTarget.RangeDirect -> commitPendingNumericEditIfAny()
                    is FocusedEditorTarget.DraftTitle -> {
                        if (!viewModel.isReadOnlyLocked && viewModel.requestSaveDraftInteractive(viewModel.currentDraftTitle)) {
                            refreshDraftSummariesCache()
                        }
                        focusedEditor = null
                    }
                    is FocusedEditorTarget.TextParam -> focusedEditor = null
                }
                return true
            }
            keyCode == GLFW.GLFW_KEY_LEFT -> {
                textEditor.moveLeft(shiftHeld)
                return true
            }
            keyCode == GLFW.GLFW_KEY_RIGHT -> {
                textEditor.moveRight(shiftHeld)
                return true
            }
            keyCode == GLFW.GLFW_KEY_HOME -> {
                textEditor.moveHome(shiftHeld)
                return true
            }
            keyCode == GLFW.GLFW_KEY_END -> {
                textEditor.moveEnd(shiftHeld)
                return true
            }
            keyCode == GLFW.GLFW_KEY_BACKSPACE -> {
                if (textEditor.backspace()) syncActiveEditorToModel()
                return true
            }
            keyCode == GLFW.GLFW_KEY_DELETE -> {
                if (textEditor.deleteForward()) syncActiveEditorToModel()
                return true
            }
            isSelectAll(keyCode) -> {
                textEditor.selectAll()
                return true
            }
            isCopy(keyCode) -> {
                textEditor.copy()?.let { Minecraft.getInstance().keyboardHandler.clipboard = it }
                return true
            }
            isCut(keyCode) -> {
                textEditor.cut()?.let {
                    Minecraft.getInstance().keyboardHandler.clipboard = it
                    syncActiveEditorToModel()
                }
                return true
            }
            isPaste(keyCode) -> {
                val clip = Minecraft.getInstance().keyboardHandler.clipboard
                val filter: (Char) -> Boolean = if (focus is FocusedEditorTarget.RangeDirect) {
                    { ch -> ch.isDigit() || ch == '.' || ch == '-' || ch == '+' }
                } else {
                    SharedConstants::isAllowedChatCharacter
                }
                if (textEditor.insertText(clip, filter)) syncActiveEditorToModel()
                return true
            }
            ctrlHeld && keyCode == GLFW.GLFW_KEY_Z -> {
                if (textEditor.undo()) syncActiveEditorToModel()
                return true
            }
        }
        return false
    }

    private fun applyRangeFromMouse(mouseX: Double, info: Triple<String, StudioParamSpec.Range, IntArray>) {
        val (targetId, spec, bounds) = info
        val bx = bounds[0]
        val bw = bounds[1].coerceAtLeast(2)
        val norm = ((mouseX - bx) / bw.toDouble()).coerceIn(0.0, 1.0)
        val span = (spec.maxValue - spec.minValue).coerceAtLeast(1e-6)
        val raw = spec.minValue + norm * span
        val snapped = if (spec.step > 0.0) {
            (kotlin.math.round((raw - spec.minValue) / spec.step) * spec.step + spec.minValue).coerceIn(spec.minValue, spec.maxValue)
        } else {
            raw.coerceIn(spec.minValue, spec.maxValue)
        }
        viewModel.setParamValue(targetId, spec.paramId, snapped)
    }

    override fun removed() {
        viewModel.stopActivePreview()
        activeDropdown = null
        activeColorPicker = null
        activeBlockItemPicker = null
        activeAudioBrowser = null
        focusedEditor = null
        super.removed()
    }

    private fun finishCloseNow() {
        viewModel.stopActivePreview()
        activeDropdown = null
        activeColorPicker = null
        activeBlockItemPicker = null
        activeAudioBrowser = null
        focusedEditor = null
        this.minecraft?.setScreen(parent)
    }

    override fun onClose() {
        commitPendingNumericEditIfAny()
        if (fullscreen2DPreview) {
            fullscreen2DPreview = false
            return
        }
        if (!viewModel.requestCloseStudio()) {
            return
        }
        viewModel.stopActivePreview()
        motion.triggerScreenExit()
    }

    private fun ellipsize(text: String, maxWidth: Int): String =
        PanelIndustrialWidgets.ellipsize(this.font, text, maxWidth)
}
