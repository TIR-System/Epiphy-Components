// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.panel.StudioPresetOption
import dev.epiphy.api.panel.StudioPreviewCapability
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
 * 独立可视化创作与声明式能力编排窗口（`EpiphyStudioScreen`，通过右侧可收起底座接入主控制台）。
 *
 * 架构与已知边界：
 * 1. 纯 GUI 基座实现：仅消费 `:epiphy-api` 契约与 `ControlPanelRegistry` 登记的跨模块 `StudioTargetDescriptor`，
 *    零横向引用 `epiphy-fx3d` / `epiphy-audio` / `epiphy-worldops` / `epiphy-bus`；
 * 2. 全面接入 [PanelMotionController] 与 [PanelIndustrialWidgets]：提供与主控制台一致的开机自检扫描揭幕、切页微滑、
 *    滑块/开关动画、可拖拽滚动条、可滚动下拉选单浮层、3×3 锚点垫及独立 1:1 实屏 2D 预览模式；
 * 3. 所有弹出模态（`Z=300`）、下拉浮层（`Z=360`）与悬浮提示（`Z=450`）均先 `g.flush()` 再抬升层级渲染，避免底层渲染穿透；
 * 4. 已知边界：在 [BusOperatingMode.FAULT_QUARANTINED] 故障隔离态下自动锁定草稿写盘与实时试播触发，仅保留只读检视与代码导出。
 */
class EpiphyStudioScreen @JvmOverloads constructor(
    private val parent: Screen? = null,
    private val initialTargetId: String? = null
) : Screen(BusMessages.ui("epiphy_surface2d.studio.screen.title")) {

    private val viewModel = StudioViewModel()
    private val scissorStack = ScissorStack()
    private val previewCanvas = StudioPreviewCanvas(viewModel, scissorStack)
    private val motion = PanelMotionController()
    private val wipeScratch = FloatArray(2)

    private val targetListScrollbar = PanelIndustrialWidgets.PanelScrollbar()
    private val inspectorScrollbar = PanelIndustrialWidgets.PanelScrollbar()
    private val exportScrollbar = PanelIndustrialWidgets.PanelScrollbar()
    private val draftScrollbar = PanelIndustrialWidgets.PanelScrollbar()

    private var activeColorPicker: ColorPickerWidget? = null
    private var activeBlockItemPicker: BlockItemPickerModal? = null
    private var activeAudioBrowser: AudioBrowserModal? = null
    private var activeDropdown: PanelIndustrialWidgets.PanelDropdownOverlay? = null

    private var cachedDraftNames: List<String> = emptyList()
    private var draftDrawerScrollRow: Int = 0
    private val draftDrawerVisibleRows: Int = 6
    private var cachedExportTargetId: String? = null
    private var cachedExportRevision: Long = -1L
    private var cachedExportBundle: dev.epiphy.api.panel.StudioExportBundle? = null
    private var exportPreviewScrollLine: Int = 0
    private var exportPreviewMaxScrollLine: Int = 0
    private var exportPreviewBounds = intArrayOf(0, 0, 0, 0)
    private var exportExpanded: Boolean = false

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

    private var activeTextParam: Pair<String, StudioParamSpec.Text>? = null
    private var textSelectAll = false
    private var activeRangeDrag: Triple<String, StudioParamSpec.Range, IntArray>? = null // (targetId, spec, [x, w])

    private var draftNameInput: String = "studio_draft_01"
    private var draftInputFocused: Boolean = false

    private var hoveredTooltipKeyId: String = ""
    private var hoveredTooltipStartMs: Long = 0L
    private var lastDisplayedFeedback: StudioViewModel.FeedbackBanner? = null
    private var draftSelectAll: Boolean = false
    private var draftModalBounds = intArrayOf(0, 0, 0, 0)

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

    override fun isPauseScreen(): Boolean = false

    override fun render(g: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        SmoothVectorRenderer.refreshFrameFeatherCache()
        viewModel.expireFeedbackIfElapsed()
        viewModel.syncLivePreview()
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

        // 专属 1:1 实屏 2D 预览模式：卸载工作台三栏外壳，在真实世界画面之上呈现 1:1 屏幕坐标与顶部控制条
        if (fullscreen2DPreview && activeTarget != null) {
            val values = viewModel.snapshotValues(activeTarget)
            previewCanvas.renderFullscreen2DPreview(g, this.font, this.width, this.height, values, showSafeZone = fullscreenSafeZone)
            g.flush()
            g.pose().withPose {
                translate(0.0, 0.0, 260.0)
                Surface2DClientEngine.renderStudioPreviewOverlay(g)
                g.flush()
            }
            renderFullscreen2DTopBar(g, activeTarget, mouseX, mouseY)
            renderFeedbackBannerIfActive(g, 8, 42, max(320, this.width - 16))
            g.flush()
            return
        }

        val openProgress = motion.currentScreenOpen()
        val passthrough = viewModel.passthroughWorldMode
        val baseScrim = if (passthrough) PanelTheme.BG_STUDIO_PASSTHROUGH_SCRIM else PanelTheme.BG_SCREEN_SCRIM
        g.fill(0, 0, this.width, this.height, PanelTheme.withAlpha(baseScrim, openProgress))

        val sx = 8
        val sy = 8 + ((1f - openProgress) * 6f).roundToInt()
        val sw = max(320, this.width - 16)
        val sh = max(220, this.height - 16)
        val topH = 30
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

            val bottomBarH = if (exportExpanded) min(max(96, sh - 165), 178) else 74
            val bodyY = sy + 2 + topH + PanelTheme.RIBBON_HEIGHT + 6
            val bodyH = max(90, (sy + sh - 6 - bottomBarH) - bodyY)

            val targets = viewModel.targets()
            val leftW = (sw * 0.21f).roundToInt().coerceIn(120, 210)
            val rightW = (sw * 0.36f).roundToInt().coerceIn(170, 320)
            val centerW = max(140, sw - leftW - rightW - 24)

            val leftX = sx + 8
            val centerX = leftX + leftW + 8
            val rightX = centerX + centerW + 8

            renderTargetListPane(g, leftX, bodyY, leftW, bodyH, targets, activeTarget?.targetId, mouseX, mouseY)
            if (activeTarget != null) {
                val values = viewModel.snapshotValues(activeTarget)
                val subSlideX = motion.currentSubViewSlideX().roundToInt()
                scissorStack.pushRect(g, centerX, bodyY, centerW + rightW + 8, bodyH)
                try {
                    renderInspectorPane(g, centerX + subSlideX, bodyY, centerW, bodyH, activeTarget, values, mouseX, mouseY)
                    previewCanvas.render(g, this.font, activeTarget, values, rightX + subSlideX, bodyY, rightW, bodyH, mouseX, mouseY)
                } finally {
                    g.flush()
                    scissorStack.pop(g)
                }
            }

            renderExportBottomBar(g, sx + 8, bodyY + bodyH + 6, sw - 16, bottomBarH - 6, mouseX, mouseY)
            PanelIndustrialWidgets.IndustrialBootTransition.drawScanLeadingEdge(g = g, sx = sx, sy = sy, sw = sw, revealH = revealH, openProgress = openProgress)
            g.flush()
        } finally {
            scissorStack.pop(g)
        }

        // Studio 实景 2D 试播层（Z=260，工作台之上、弹窗之下实时叠加）
        g.pose().withPose {
            translate(0.0, 0.0, 260.0)
            Surface2DClientEngine.renderStudioPreviewOverlay(g)
            g.flush()
        }

        // 右上角带柔和下拉与淡入淡出的操作反馈横幅（不遮挡底部试播区与检查器）
        renderFeedbackBannerIfActive(g, sx, sy + topH + PanelTheme.RIBBON_HEIGHT + 8, sw)

        // 活跃模态遮罩弹窗（先冲刷底层 3D/RenderItem，再抬升至 Z=300 渲染并清空底板热区，避免 Z 穿透与透点）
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
                    StudioViewModel.ModalState.None -> {}
                }
                g.flush()
            }
        } else if (activeDropdown != null) {
            // 可滚动下拉选单浮层（抬升至 Z=360，优先拦截鼠标事件）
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

    private fun renderFullscreen2DTopBar(
        g: GuiGraphics,
        @Suppress("UNUSED_PARAMETER") target: dev.epiphy.api.panel.StudioTargetDescriptor,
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
        drawBtn(g, "fs.safe", safeLbl, cx, barY + 4, safeW, 18, primary = fullscreenSafeZone, active = fullscreenSafeZone, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            fullscreenSafeZone = !fullscreenSafeZone
        }
        cx += safeW + 5

        val liveLbl = tr("epiphy_surface2d.studio.preview.liveBtn")
        val liveW = this.font.width(liveLbl) + 14
        drawBtn(g, "fs.live", liveLbl, cx, barY + 4, liveW, 18, primary = true, active = false, enabled = !viewModel.isReadOnlyLocked, mouseX = mouseX, mouseY = mouseY) {
            viewModel.triggerActivePreview()
        }
        cx += liveW + 5

        val stopLbl = tr("epiphy_surface2d.studio.preview.stopBtn")
        val stopW = this.font.width(stopLbl) + 14
        drawBtn(g, "fs.stop", stopLbl, cx, barY + 4, stopW, 18, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            viewModel.stopActivePreview()
        }
        cx += stopW + 5

        val resetLbl = tr("epiphy_surface2d.studio.resetBtn")
        val resetW = this.font.width(resetLbl) + 12
        if (cx + resetW <= barX + barW - 4) {
            drawBtn(g, "fs.reset", resetLbl, cx, barY + 4, resetW, 18, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
                viewModel.resetActiveTarget()
            }
        }
    }

    private fun refreshDraftNamesCache() {
        cachedDraftNames = StudioDraftStorage.listDraftNames()
        val maxScroll = max(0, cachedDraftNames.size - draftDrawerVisibleRows)
        draftDrawerScrollRow = draftDrawerScrollRow.coerceIn(0, maxScroll)
    }

    private fun getOrUpdateExportBundle(): dev.epiphy.api.panel.StudioExportBundle? {
        val targetId = viewModel.activeTargetId
        val rev = viewModel.stateRevision
        if (targetId != cachedExportTargetId || rev != cachedExportRevision) {
            cachedExportTargetId = targetId
            cachedExportRevision = rev
            cachedExportBundle = viewModel.exportActiveBundle()
            exportPreviewScrollLine = 0
        }
        return cachedExportBundle
    }

    private fun isParamRelevantForActiveState(
        targetId: String,
        spec: StudioParamSpec,
        values: Map<String, Any>
    ): Boolean {
        val id = spec.paramId
        val op = (values["op"] as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when (targetId) {
            "world.ops" -> when (op) {
                "cancel", "undo" -> id == "op" || id == "jobId"
                "place_structure" -> id == "op" || id == "template" || id == "undo"
                "carve" -> id == "op" || id == "radius" || id == "depth" || id == "undo"
                "purge_fluid", "sweep_fluid" -> id == "op" || id == "radius" || id == "padding" || id == "undo"
                "replace_blocks", "surface_contour" -> id == "op" || id == "radius" || id == "block" || id == "undo"
                else -> id != "jobId"
            }
            "fx3d.world" -> when (op) {
                "stop" -> id == "op" || id == "slotId"
                "patch" -> id in setOf("op", "slotId", "radius", "color")
                else -> true
            }
            "fx3d.item" -> {
                if (op == "unbind") return id == "op" || id == "target"
                val style = (values["style"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "ribbon_ring"
                when (id) {
                    "spreadRadius", "count" -> style == "sprite_cluster"
                    "thicknessOffset" -> style == "surface_overlay"
                    else -> true
                }
            }
            "surface2d.hud" -> when (op) {
                "close" -> id == "op" || id == "slotId"
                "patch" -> id in setOf("op", "slotId", "title", "color", "transform", "layout", "content")
                else -> true
            }
            "surface2d.block" -> if (op == "unbind") id == "op" || id == "target" else true
            "audio.field" -> when (op) {
                "stop" -> id == "op"
                "unbind" -> id == "op" || id == "bindBlock"
                "bind" -> id != "anchorMode" && (id != "curvePoints" || ((values["falloff"] as? String)?.equals("custom", ignoreCase = true) == true))
                else -> id != "bindBlock" && (id != "curvePoints" || ((values["falloff"] as? String)?.equals("custom", ignoreCase = true) == true))
            }
            "object_model" -> if (op == "revoke") id == "op" || id == "target" else true
            else -> true
        }
    }

    private fun renderTopBar(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, canFullscreen2D: Boolean, mouseX: Int, mouseY: Int) {
        g.fill(x, y, x + w, y + h, PanelTheme.INK_CONSOLE)
        val backLbl = tr("epiphy_surface2d.studio.backBtn")
        val backW = this.font.width(backLbl) + 14
        drawBtn(g, "top.back", backLbl, x + 8, y + 6, backW, 18, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            onClose()
        }

        val titleX = x + 14 + backW
        g.drawString(this.font, "EPIPHY STUDIO", titleX, y + 6, PanelTheme.ACCENT_ORANGE, false)
        val targetTag = viewModel.currentTarget()?.targetId ?: "-"
        g.drawString(this.font, targetTag, titleX, y + 16, PanelTheme.TEXT_ON_DARK_DIM, false)

        if (viewModel.isReadOnlyLocked) {
            val lockLbl = tr("epiphy_surface2d.panel.modeShort.quarantined")
            val lockX = titleX + max(this.font.width("EPIPHY STUDIO"), this.font.width(targetTag)) + 12
            val lockW = this.font.width(lockLbl) + 12
            if (lockX + lockW < x + w - 260) {
                PanelTheme.drawChamferedBox(g, lockX, y + 7, lockW, 16, chamferBottomRight = 3, fillColor = PanelTheme.STATE_DANGER)
                g.drawString(this.font, lockLbl, lockX + 6, y + 11, PanelTheme.TEXT_ON_DARK, false)
            }
        }

        // 右侧工具按钮：1:1 预览(仅2D) / 穿透世界 / 剪贴板导入 / 草稿箱 / 重置
        val passLbl = tr(if (viewModel.passthroughWorldMode) "epiphy_surface2d.studio.passthroughOn" else "epiphy_surface2d.studio.passthroughOff")
        val impLbl = tr("epiphy_surface2d.studio.importBtn")
        val draftLbl = tr("epiphy_surface2d.studio.draftsBtn")
        val resetLbl = tr("epiphy_surface2d.studio.resetBtn")

        val buttons = ArrayList<Triple<String, Pair<String, Boolean>, () -> Unit>>(5)
        if (canFullscreen2D) {
            buttons.add(Triple("top.fs2d", tr("epiphy_surface2d.studio.preview.fullscreenBtn") to true) {
                activeDropdown = null
                fullscreen2DPreview = true
            })
        }
        buttons.add(Triple("top.pass", passLbl to viewModel.passthroughWorldMode) {
            viewModel.togglePassthroughMode()
        })
        buttons.add(Triple("top.imp", impLbl to false) {
            val clip = Minecraft.getInstance().keyboardHandler.clipboard
            viewModel.importFromClipboardText(clip)
        })
        buttons.add(Triple("top.draft", draftLbl to (viewModel.activeModal is StudioViewModel.ModalState.DraftDrawer)) {
            refreshDraftNamesCache()
            draftDrawerScrollRow = 0
            viewModel.openModal(StudioViewModel.ModalState.DraftDrawer)
        })
        buttons.add(Triple("top.reset", resetLbl to false) {
            viewModel.resetActiveTarget()
        })

        var cursorR = x + w - 8
        for ((btnId, pair, act) in buttons) {
            val (lbl, active) = pair
            val bw = this.font.width(lbl) + 14
            cursorR -= bw
            if (cursorR <= titleX + 86) break
            drawBtn(g, btnId, lbl, cursorR, y + 6, bw, 18, primary = active, active = active, enabled = true, mouseX = mouseX, mouseY = mouseY, onClick = act)
            cursorR -= 5
        }
    }

    private fun renderTargetListPane(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        targets: List<dev.epiphy.api.panel.StudioTargetDescriptor>,
        selectedId: String?,
        mouseX: Int,
        mouseY: Int
    ) {
        targetListBounds = intArrayOf(x, y, w, h)
        PanelTheme.drawEditorialSheet(g, x, y, w, h, anchorColor = PanelTheme.INK_CONSOLE)
        g.drawString(this.font, tr("epiphy_surface2d.studio.targetsHeader"), x + 8, y + 8, PanelTheme.TEXT_INK, false)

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
                    g.drawString(this.font, modTxt, x + 8, cy + 2, PanelTheme.TEXT_CAPTION, false)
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
                PanelTheme.drawChamferedBox(
                    g,
                    x + 6,
                    cy,
                    innerW - 8,
                    22,
                    chamferBottomRight = 4,
                    fillColor = bg,
                    outlineColor = border
                )
                val shiftX = PanelIndustrialWidgets.drawSnapDropBar(
                    g = g,
                    barX = x + 6,
                    barY = cy,
                    barMaxH = 22,
                    snapProgress = snapHv,
                    selected = sel,
                    hoverColor = PanelTheme.ACCENT_ORANGE,
                    maxShiftPx = 3f
                )
                val fg = if (sel) PanelTheme.TEXT_ON_DARK else PanelTheme.TEXT_INK
                val subFg = if (sel) PanelTheme.ACCENT_ORANGE else PanelTheme.TEXT_CAPTION
                g.drawString(this.font, ellipsize(tr(t.titleKey), innerW - 18 - shiftX), x + 10 + shiftX, cy + 3, fg, false)
                g.drawString(this.font, ellipsize(t.targetId, innerW - 18 - shiftX), x + 10 + shiftX, cy + 12, subFg, false)
                registerHit(x + 6, cy, innerW - 8, 22, enabled = true, tooltipKey = t.subtitleKey) {
                    if (viewModel.activeTargetId != t.targetId) {
                        motion.triggerSubViewTransition(1)
                    }
                    activeTextParam = null
                    activeDropdown = null
                    viewModel.selectTarget(t.targetId)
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
            g = g,
            x = x + w - 8,
            y = listY,
            trackH = listH,
            viewportH = targetListViewportH,
            contentH = targetListContentH,
            scrollY = targetListScrollY.toDouble(),
            mouseX = mouseX,
            mouseY = mouseY
        )
    }

    private fun renderInspectorPane(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        target: dev.epiphy.api.panel.StudioTargetDescriptor,
        values: Map<String, Any>,
        mouseX: Int,
        mouseY: Int
    ) {
        inspectorBounds = intArrayOf(x, y, w, h)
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
            val labelW = min(132, (innerW * 0.36f).roundToInt())
            val ctrlX = x + 10 + labelW
            val ctrlW = max(80, innerW - 14 - labelW)

            val allSpecs = target.buildParams()
            val visibleGroupIds = allSpecs
                .filter { it !is StudioParamSpec.GroupHeader && isParamRelevantForActiveState(target.targetId, it, values) }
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
                    g.drawString(this.font, mark + tr(spec.labelKey), x + 13 + shift, py + 5, PanelTheme.INK_CONSOLE, false)
                    registerHit(x + 8, py, innerW - 14, 17, true) {
                        viewModel.toggleGroupExpanded(target.targetId, spec.groupId)
                    }
                    py += 20
                    totalH += 20
                    continue
                }
                if (!viewModel.isGroupExpanded(target.targetId, spec.groupId)) continue
                if (!isParamRelevantForActiveState(target.targetId, spec, values)) continue

                val rowH = when (spec) {
                    is StudioParamSpec.PresetRef -> 34
                    is StudioParamSpec.Transform2D -> 44
                    else -> 22
                }
                val lblStr = tr(spec.labelKey)
                val showDot = !spec.tooltipKey.isNullOrBlank()
                g.drawString(this.font, ellipsize(lblStr, labelW - 10), x + 10, py + 5, PanelTheme.TEXT_BODY, false)
                if (showDot) {
                    g.fill(x + 10, py + 15, x + 10 + min(labelW - 10, this.font.width(lblStr)), py + 16, PanelTheme.LINE_HATCH)
                    registerHit(x + 8, py, labelW, 18, enabled = true, tooltipKey = spec.tooltipKey) {}
                }

                val curVal = viewModel.getParamValue(target.targetId, spec)
                val rowId = "${target.targetId}.${spec.paramId}"

                when (spec) {
                    is StudioParamSpec.Text -> {
                        val hasTargetPointPicker = target.targetId == "object_model" && spec.paramId == "targetPoint"
                        val pickerBtnW = if (hasTargetPointPicker) 18 else 0
                        val boxW = if (hasTargetPointPicker) (ctrlW - pickerBtnW - 3) else ctrlW
                        val focused = activeTextParam?.first == target.targetId && activeTextParam?.second?.paramId == spec.paramId
                        val txt = curVal as? String ?: spec.defaultValue
                        g.fill(ctrlX, py + 1, ctrlX + boxW, py + 17, PanelTheme.PAPER_INPUT)
                        PanelTheme.drawOutline(g, ctrlX, py + 1, boxW, 16, if (focused) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER)
                        val vis = this.font.plainSubstrByWidth(txt, max(8, boxW - 10), focused)
                        g.drawString(this.font, vis + if (focused) "|" else "", ctrlX + 4, py + 5, PanelTheme.TEXT_INK, false)
                        registerHit(ctrlX, py + 1, boxW, 16, true, tooltipKey = spec.tooltipKey) {
                            activeDropdown = null
                            activeTextParam = target.targetId to spec
                            textSelectAll = false
                        }
                        if (hasTargetPointPicker) {
                            val bx = ctrlX + boxW + 3
                            val dropOpen = activeDropdown != null
                            drawBtn(g, "tp.drop", "▾", bx, py + 1, pickerBtnW, 16, primary = dropOpen, active = dropOpen, enabled = true, mouseX = mouseX, mouseY = mouseY) {
                                val pts = ControlPanelRegistry.snapshotRegisteredTargetPoints().ifEmpty {
                                    listOf("minecraft.level_chunk.set_block_state")
                                }
                                val merged = (pts + txt).distinct().map { it to it }
                                activeDropdown = PanelIndustrialWidgets.PanelDropdownOverlay(
                                    anchorX = ctrlX,
                                    anchorY = py + 18,
                                    anchorW = max(180, ctrlW),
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
                        val hv = scissorStack.containsPoint(mouseX, mouseY) &&
                            mouseX in ctrlX until (ctrlX + 40) && mouseY in (py + 2) until (py + 17)
                        PanelIndustrialWidgets.drawAnimatedRectToggle(g, motion, rowId, ctrlX, py + 2, 40, 15, bVal, enabled = true, hovered = hv)
                        val lbl = tr(if (bVal) "epiphy.config.value.on" else "epiphy.config.value.off")
                        g.drawString(this.font, lbl, ctrlX + 46, py + 5, if (bVal) PanelTheme.ACCENT_ORANGE else PanelTheme.TEXT_CAPTION, false)
                        registerHit(ctrlX, py + 2, 40 + this.font.width(lbl) + 8, 15, true, tooltipKey = spec.tooltipKey) {
                            viewModel.setParamValue(target.targetId, spec.paramId, !bVal)
                        }
                    }
                    is StudioParamSpec.Choice -> {
                        val curId = (curVal as? String) ?: spec.defaultOptionId
                        val opts = spec.options
                        val selIdx = opts.indexOfFirst { it.optionId == curId }.coerceAtLeast(0)
                        if (opts.size <= 3 && ctrlW >= opts.size * 42) {
                            val labels = opts.map { tr(it.labelKey) }
                            PanelIndustrialWidgets.drawSegmentedCellsBackgroundAndSlide(
                                g = g,
                                font = this.font,
                                motion = motion,
                                controlId = rowId,
                                x = ctrlX,
                                y = py + 2,
                                w = ctrlW,
                                h = 16,
                                labels = labels,
                                selectedIndex = selIdx,
                                enabled = true,
                                mouseX = mouseX,
                                mouseY = mouseY
                            ) { idx, cx, cy, cw, ch ->
                                val opt = opts[idx]
                                registerHit(cx, cy, cw, ch, true, tooltipKey = spec.tooltipKey) {
                                    viewModel.setParamValue(target.targetId, spec.paramId, opt.optionId)
                                }
                            }
                        } else {
                            val activeOpt = opts.getOrNull(selIdx)
                            val disp = if (activeOpt != null) tr(activeOpt.labelKey) else curId
                            drawBtn(
                                g,
                                "ch.$rowId",
                                "${ellipsize(disp, max(20, ctrlW - 22))} ▾",
                                ctrlX,
                                py + 1,
                                ctrlW,
                                16,
                                primary = false,
                                active = false,
                                enabled = opts.isNotEmpty(),
                                mouseX = mouseX,
                                mouseY = mouseY,
                                tooltipKey = spec.tooltipKey
                            ) {
                                val pairs = opts.map { it.optionId to tr(it.labelKey) }
                                activeDropdown = PanelIndustrialWidgets.PanelDropdownOverlay(
                                    anchorX = ctrlX,
                                    anchorY = py + 18,
                                    anchorW = ctrlW,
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
                        val trackW = max(44, ctrlW - 50)
                        val fmt = when {
                            spec.step >= 1.0 -> "%.0f%s"
                            spec.step >= 0.1 -> "%.1f%s"
                            else -> "%.2f%s"
                        }
                        val valStr = String.format(Locale.ROOT, fmt, dVal, spec.unitSuffix)
                        val isDragging = activeRangeDrag?.first == target.targetId && activeRangeDrag?.second?.paramId == spec.paramId
                        PanelIndustrialWidgets.drawPrecisionSlider(
                            g = g,
                            font = this.font,
                            motion = motion,
                            sliderId = rowId,
                            x = ctrlX,
                            y = py + 6,
                            w = trackW,
                            value = dVal,
                            minVal = spec.minValue,
                            maxVal = spec.maxValue,
                            dragging = isDragging,
                            valueText = valStr
                        )
                        registerHit(ctrlX - 2, py + 1, trackW + 4, 16, true, tooltipKey = spec.tooltipKey) {
                            activeRangeDrag = Triple(target.targetId, spec, intArrayOf(ctrlX, trackW))
                        }
                    }
                    is StudioParamSpec.Color -> {
                        val hexStr = (curVal as? String) ?: spec.defaultHex
                        val parsedArgb = PanelTheme.parseHexColor(hexStr, spec.allowAlpha, PanelTheme.ACCENT_ORANGE)
                        PanelTheme.drawCheckerboardRect(g, ctrlX, py + 1, 22, 16, 4)
                        g.fill(ctrlX, py + 1, ctrlX + 22, py + 17, parsedArgb)
                        PanelTheme.drawOutline(g, ctrlX, py + 1, 22, 16, PanelTheme.INK_CONSOLE)
                        drawBtn(g, "col.$rowId", hexStr, ctrlX + 26, py + 1, ctrlW - 26, 16, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY, tooltipKey = spec.tooltipKey) {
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
                        drawBtn(g, "ref.$rowId", idVal, ctrlX + 22, py + 1, ctrlW - 22, 17, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY, tooltipKey = spec.tooltipKey) {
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
                        drawBtn(g, "snd.$rowId", soundVal, ctrlX, py + 1, ctrlW, 17, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY, tooltipKey = spec.tooltipKey) {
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
                        val summaryW = max(36, padX - ctrlX - 6)
                        val summary = String.format(Locale.ROOT, "%s (%.2f,%.2f)", tf.anchor, tf.x, tf.y)
                        val metricsStr = String.format(Locale.ROOT, "%.2fx · %.0f°", tf.scale, tf.angle)
                        g.drawString(this.font, ellipsize(summary, summaryW), ctrlX, py + 3, PanelTheme.TEXT_INK, false)
                        g.drawString(this.font, ellipsize(metricsStr, summaryW), ctrlX, py + 14, PanelTheme.ACCENT_ORANGE, false)
                        g.drawString(this.font, ellipsize(tr("epiphy_surface2d.studio.transform.dragHint"), summaryW), ctrlX, py + 25, PanelTheme.TEXT_CAPTION, false)

                        // 内联 3×3 九宫格快捷锚点垫
                        g.fill(padX - 1, padY - 1, padX + padSize + 1, padY + padSize + 1, PanelTheme.PAPER_SUBPANEL)
                        PanelTheme.drawOutline(g, padX - 1, padY - 1, padSize + 2, padSize + 2, PanelTheme.LINE_CARD_BORDER)
                        val cell = 11
                        val gap = 2
                        for ((idx, anchor) in StudioCanvasProjection.NINE_ANCHORS.withIndex()) {
                            val gx = padX + 1 + (idx % 3) * (cell + gap)
                            val gy = padY + 1 + (idx / 3) * (cell + gap)
                            val sel = anchor.id == tf.anchor
                            val hov = mouseX in gx until (gx + cell) && mouseY in gy until (gy + cell)
                            val cBg = when {
                                sel -> PanelTheme.ACCENT_ORANGE
                                hov -> PanelTheme.INK_CONSOLE_HOVER
                                else -> PanelTheme.PAPER_CARD
                            }
                            g.fill(gx, gy, gx + cell, gy + cell, cBg)
                            PanelTheme.drawOutline(g, gx, gy, cell, cell, if (sel) PanelTheme.INK_CONSOLE else PanelTheme.LINE_HAIRLINE)
                            registerHit(gx, gy, cell, cell, true, rawTooltipText = anchor.id) {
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
                            g,
                            "pr.$rowId",
                            "${ellipsize(btnLbl, max(20, ctrlW - 22))} ▾",
                            ctrlX,
                            py + 1,
                            ctrlW,
                            16,
                            primary = false,
                            active = false,
                            enabled = opts.isNotEmpty(),
                            mouseX = mouseX,
                            mouseY = mouseY,
                            tooltipKey = spec.tooltipKey
                        ) {
                            if (opts.isNotEmpty()) {
                                val pairs = opts.map { opt ->
                                    val lbl = if (opt.labelKey.isNotEmpty()) tr(opt.labelKey) else opt.rawLabel.ifBlank { opt.presetId }
                                    opt.presetId to lbl
                                }
                                activeDropdown = PanelIndustrialWidgets.PanelDropdownOverlay(
                                    anchorX = ctrlX,
                                    anchorY = py + 18,
                                    anchorW = ctrlW,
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
            g = g,
            x = x + w - 8,
            y = bodyY,
            trackH = bodyH,
            viewportH = inspectorViewportH,
            contentH = inspectorContentH,
            scrollY = inspectorScrollY.toDouble(),
            mouseX = mouseX,
            mouseY = mouseY
        )
    }

    private fun renderExportBottomBar(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, mouseX: Int, mouseY: Int) {
        PanelTheme.drawEditorialSheet(g, x, y, w, h, anchorColor = PanelTheme.INK_CONSOLE)
        val bundle = getOrUpdateExportBundle()
        val formats = listOf(
            StudioViewModel.ExportFormatTab.V7_JSON to tr("epiphy_surface2d.studio.export.tabV7"),
            StudioViewModel.ExportFormatTab.DEFINE_PRESET to tr("epiphy_surface2d.studio.export.tabDefine"),
            StudioViewModel.ExportFormatTab.FLAT_COMMAND to tr("epiphy_surface2d.studio.export.tabCmd"),
            StudioViewModel.ExportFormatTab.KUBEJS to tr("epiphy_surface2d.studio.export.tabKjs")
        )
        var tx = x + 8
        for ((fmt, lbl) in formats) {
            val txt = viewModel.formatContentFor(bundle, fmt)
            val available = txt.isNotBlank()
            val sel = viewModel.activeExportTab == fmt
            val bw = this.font.width(lbl) + 14
            drawBtn(g, "exp.tab.${fmt.name}", lbl, tx, y + 6, bw, 16, primary = sel, active = sel, enabled = available || sel, mouseX = mouseX, mouseY = mouseY) {
                viewModel.selectExportTab(fmt)
                exportPreviewScrollLine = 0
                motion.triggerSubViewTransition(1)
            }
            tx += bw + 4
        }

        val activeContent = viewModel.formatContentFor(bundle, viewModel.activeExportTab)
        val copyAvailable = activeContent.isNotBlank()
        val copyLbl = tr("epiphy_surface2d.studio.export.copyActiveBtn")
        val copyW = this.font.width(copyLbl) + 16
        val copyX = x + w - copyW - 8
        drawBtn(g, "exp.copy", copyLbl, copyX, y + 6, copyW, 16, primary = copyAvailable, active = false, enabled = copyAvailable, mouseX = mouseX, mouseY = mouseY) {
            if (copyAvailable) {
                Minecraft.getInstance().keyboardHandler.clipboard = activeContent
                viewModel.postFeedback(true, "epiphy_surface2d.panel.toast.copiedClipboard")
            } else {
                viewModel.postFeedback(false, "epiphy_surface2d.panel.studio.unsupportedFormat")
            }
        }

        val expLbl = tr(if (exportExpanded) "epiphy_surface2d.studio.export.collapseBtn" else "epiphy_surface2d.studio.export.expandBtn")
        val expW = this.font.width(expLbl) + 14
        val expX = copyX - expW - 5
        if (expX > tx + 4) {
            drawBtn(g, "exp.expand", expLbl, expX, y + 6, expW, 16, primary = exportExpanded, active = exportExpanded, enabled = true, mouseX = mouseX, mouseY = mouseY) {
                exportExpanded = !exportExpanded
            }
        }

        val previewBoxX = x + 8
        val previewBoxY = y + 26
        val previewBoxW = w - 16
        val previewBoxH = max(24, h - 32)
        exportPreviewBounds = intArrayOf(previewBoxX, previewBoxY, previewBoxW, previewBoxH)
        g.fill(previewBoxX, previewBoxY, previewBoxX + previewBoxW, previewBoxY + previewBoxH, PanelTheme.PAPER_TOPO_CANVAS)
        PanelTheme.drawOutline(g, previewBoxX, previewBoxY, previewBoxW, previewBoxH, PanelTheme.LINE_HAIRLINE)

        val visibleLines = max(1, (previewBoxH - 6) / 10)
        if (!copyAvailable) {
            exportPreviewMaxScrollLine = 0
            val msgKey = if (bundle == null) "epiphy_surface2d.panel.studio.invalidInput" else "epiphy_surface2d.panel.studio.unsupportedFormat"
            g.drawString(this.font, tr(msgKey), previewBoxX + 6, previewBoxY + 6, PanelTheme.TEXT_CAPTION, false)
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
                g = g,
                x = previewBoxX + previewBoxW - 8,
                y = previewBoxY + 2,
                trackH = previewBoxH - 4,
                viewportH = visibleLines,
                contentH = max(visibleLines, allLines.size),
                scrollY = exportPreviewScrollLine.toDouble(),
                mouseX = mouseX,
                mouseY = mouseY
            )
        }
    }

    private fun renderDraftDrawerModal(g: GuiGraphics, mouseX: Int, mouseY: Int) {
        val mw = min(this.width - 28, 360)
        val mh = min(this.height - 28, 240)
        val mx = (this.width - mw) / 2
        val my = (this.height - mh) / 2
        draftModalBounds = intArrayOf(mx, my, mw, mh)
        g.fill(0, 0, this.width, this.height, PanelTheme.BG_SCREEN_SCRIM)
        PanelTheme.drawEditorialSheet(g, mx, my, mw, mh, anchorColor = PanelTheme.ACCENT_ORANGE)
        g.drawString(this.font, ellipsize(tr("epiphy_surface2d.studio.drafts.title"), mw - 42), mx + 10, my + 8, PanelTheme.TEXT_INK, false)

        drawBtn(g, "drf.x", "×", mx + mw - 26, my + 5, 16, 16, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            draftInputFocused = false
            draftSelectAll = false
            viewModel.closeModal()
        }

        val inpX = mx + 10
        val inpY = my + 24
        val saveBtnW = 68
        val inpW = mw - 20 - saveBtnW - 6
        g.fill(inpX, inpY, inpX + inpW, inpY + 16, PanelTheme.PAPER_INPUT)
        PanelTheme.drawOutline(g, inpX, inpY, inpW, 16, if (draftInputFocused) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER)
        g.drawString(this.font, ellipsize(draftNameInput + if (draftInputFocused) "|" else "", inpW - 8), inpX + 4, inpY + 4, PanelTheme.TEXT_INK, false)
        hitBoxes.add(HitBox(inpX, inpY, inpW, 16, true) {
            draftInputFocused = true
            draftSelectAll = false
        })

        drawBtn(g, "drf.save", tr("epiphy_surface2d.studio.drafts.saveBtn"), inpX + inpW + 6, inpY, saveBtnW, 16, primary = true, active = false, enabled = !viewModel.isReadOnlyLocked, mouseX = mouseX, mouseY = mouseY) {
            if (viewModel.saveDraft(draftNameInput)) {
                refreshDraftNamesCache()
            }
        }

        val listY = my + 48
        val names = cachedDraftNames
        if (names.isEmpty()) {
            g.drawString(this.font, tr("epiphy_surface2d.studio.drafts.empty"), mx + 10, listY + 6, PanelTheme.TEXT_CAPTION, false)
        } else {
            val endIdx = min(names.size, draftDrawerScrollRow + draftDrawerVisibleRows)
            var ry = listY
            val rowRightW = mw - 140
            for (idx in draftDrawerScrollRow until endIdx) {
                val name = names[idx]
                g.fill(mx + 10, ry, mx + 10 + rowRightW, ry + 18, PanelTheme.PAPER_CARD)
                PanelTheme.drawOutline(g, mx + 10, ry, rowRightW, 18, PanelTheme.LINE_HAIRLINE)
                g.drawString(this.font, ellipsize(name, rowRightW - 10), mx + 14, ry + 5, PanelTheme.TEXT_INK, false)
                drawBtn(g, "drf.ld.$idx", tr("epiphy_surface2d.studio.drafts.loadBtn"), mx + mw - 124, ry, 48, 18, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
                    viewModel.loadDraft(name)
                }
                drawBtn(g, "drf.dl.$idx", tr("epiphy_surface2d.studio.drafts.deleteBtn"), mx + mw - 72, ry, 52, 18, primary = false, active = false, enabled = !viewModel.isReadOnlyLocked, mouseX = mouseX, mouseY = mouseY) {
                    if (viewModel.deleteDraft(name)) {
                        refreshDraftNamesCache()
                    }
                }
                ry += 20
            }
            draftScrollbar.render(
                g = g,
                x = mx + mw - 16,
                y = listY,
                trackH = draftDrawerVisibleRows * 20 - 2,
                viewportH = draftDrawerVisibleRows,
                contentH = max(draftDrawerVisibleRows, names.size),
                scrollY = draftDrawerScrollRow.toDouble(),
                mouseX = mouseX,
                mouseY = mouseY
            )
        }

        drawBtn(g, "drf.close", tr("epiphy_surface2d.panel.closeBtn"), mx + mw - 78, my + mh - 24, 68, 16, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            draftInputFocused = false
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
        val boxW = min(sw - 32, max(160, this.font.width(msg) + 28))
        val boxX = sx + sw - boxW - 10
        val y = baseY - ((1f - reveal) * 8f).roundToInt()

        g.flush()
        g.pose().withPose {
            translate(0.0, 0.0, 290.0)
            PanelTheme.drawChamferedBox(
                g,
                boxX,
                y,
                boxW,
                20,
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
            g = g,
            font = this.font,
            motion = motion,
            wipeSpanScratch = wipeScratch,
            id = id,
            label = ellipsize(label, max(8, w - 8)),
            x = x,
            y = y,
            w = w,
            h = h,
            hovered = hov,
            primary = primary,
            accentHighlight = active,
            enabled = enabled
        )
        registerHit(x, y, w, h, enabled, tooltipKey = tooltipKey, onClick = onClick)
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

    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (motion.isClosing) return true
        when (viewModel.activeModal) {
            is StudioViewModel.ModalState.ColorPicker -> return activeColorPicker?.mouseClicked(mouseX, mouseY, button) ?: true
            is StudioViewModel.ModalState.BlockItemPicker -> return activeBlockItemPicker?.mouseClicked(mouseX, mouseY, button) ?: true
            is StudioViewModel.ModalState.AudioBrowser -> return activeAudioBrowser?.mouseClicked(mouseX, mouseY, button) ?: true
            StudioViewModel.ModalState.DraftDrawer -> {
                if (draftScrollbar.mouseClicked(mouseX, mouseY, draftDrawerScrollRow.toDouble()) { next ->
                        val maxScr = max(0, cachedDraftNames.size - draftDrawerVisibleRows)
                        draftDrawerScrollRow = next.roundToInt().coerceIn(0, maxScr)
                    }
                ) {
                    return true
                }
                val db = draftModalBounds
                if (button == 0 && db[2] > 0 &&
                    (mouseX < db[0] - 6 || mouseX > db[0] + db[2] + 6 || mouseY < db[1] - 6 || mouseY > db[1] + db[3] + 6)
                ) {
                    draftInputFocused = false
                    draftSelectAll = false
                    viewModel.closeModal()
                    return true
                }
            }
            StudioViewModel.ModalState.None -> {}
        }
        val dd = activeDropdown
        if (dd != null) {
            return dd.mouseClicked(mouseX, mouseY, button)
        }

        if (button == 0) {
            activeTextParam = null
            draftInputFocused = false
            activeRangeDrag = null

            if (fullscreen2DPreview) {
                val topHit = hitBoxes.asReversed().firstOrNull {
                    mouseX >= it.x && mouseX < it.x + it.w && mouseY >= it.y && mouseY < it.y + it.h
                }
                if (topHit != null) {
                    if (topHit.enabled) {
                        topHit.onClick()
                    }
                    return true
                }
                val cur = viewModel.currentTarget()
                if (cur != null && previewCanvas.fullscreen2DMouseClicked(cur, this.width, this.height, mouseX, mouseY, button)) {
                    return true
                }
                return true
            }

            if (targetListScrollbar.mouseClicked(mouseX, mouseY, targetListScrollY.toDouble()) { next ->
                    targetListScrollY = next.roundToInt().coerceIn(0, targetListMaxScrollY)
                }
            ) {
                return true
            }
            if (inspectorScrollbar.mouseClicked(mouseX, mouseY, inspectorScrollY.toDouble()) { next ->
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
                        val maxScr = max(0, cachedDraftNames.size - draftDrawerVisibleRows)
                        draftDrawerScrollRow = next.roundToInt().coerceIn(0, maxScr)
                    }
                    return true
                }
                return true
            }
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
                activeColorPicker?.mouseReleased()
                return true
            }
            is StudioViewModel.ModalState.BlockItemPicker -> {
                activeBlockItemPicker?.mouseReleased()
                return true
            }
            is StudioViewModel.ModalState.AudioBrowser -> {
                activeAudioBrowser?.mouseReleased()
                return true
            }
            StudioViewModel.ModalState.DraftDrawer -> {
                draftScrollbar.mouseReleased()
                return true
            }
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
                val maxScroll = max(0, cachedDraftNames.size - draftDrawerVisibleRows)
                val step = if (delta > 0.0) -1 else 1
                draftDrawerScrollRow = (draftDrawerScrollRow + step).coerceIn(0, maxScroll)
                return true
            }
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
        if (mouseX >= tb[0] && mouseX < tb[0] + tb[2] && mouseY >= tb[1] && mouseY < tb[1] + tb[3]) {
            targetListScrollY = (targetListScrollY + step).coerceIn(0, targetListMaxScrollY)
            return true
        }
        val ib = inspectorBounds
        if (mouseX >= ib[0] && mouseX < ib[0] + ib[2] && mouseY >= ib[1] && mouseY < ib[1] + ib[3]) {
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
            StudioViewModel.ModalState.DraftDrawer -> {
                if (draftInputFocused && SharedConstants.isAllowedChatCharacter(codePoint)) {
                    val base = if (draftSelectAll) "" else draftNameInput
                    draftSelectAll = false
                    draftNameInput = (base + codePoint).take(48)
                }
                return true
            }
            StudioViewModel.ModalState.None -> {}
        }
        val field = activeTextParam
        if (field != null && SharedConstants.isAllowedChatCharacter(codePoint)) {
            val cur = viewModel.getParamValue(field.first, field.second) as? String ?: ""
            val prefix = if (textSelectAll) "" else cur
            textSelectAll = false
            viewModel.setParamValue(field.first, field.second.paramId, (prefix + codePoint).take(field.second.maxLength))
            return true
        }
        return super.charTyped(codePoint, modifiers)
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        when (viewModel.activeModal) {
            is StudioViewModel.ModalState.ColorPicker -> return activeColorPicker?.keyPressed(keyCode) ?: true
            is StudioViewModel.ModalState.BlockItemPicker -> return activeBlockItemPicker?.keyPressed(keyCode) ?: true
            is StudioViewModel.ModalState.AudioBrowser -> return activeAudioBrowser?.keyPressed(keyCode) ?: true
            StudioViewModel.ModalState.DraftDrawer -> {
                if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                    draftInputFocused = false
                    draftSelectAll = false
                    viewModel.closeModal()
                    return true
                }
                if (draftInputFocused) {
                    when {
                        keyCode == GLFW.GLFW_KEY_BACKSPACE -> {
                            draftNameInput = if (draftSelectAll) "" else draftNameInput.dropLast(1)
                            draftSelectAll = false
                        }
                        keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER -> {
                            if (!viewModel.isReadOnlyLocked && viewModel.saveDraft(draftNameInput)) {
                                refreshDraftNamesCache()
                            }
                        }
                        isSelectAll(keyCode) -> draftSelectAll = true
                        isPaste(keyCode) -> {
                            val pasted = Minecraft.getInstance().keyboardHandler.clipboard.filter(SharedConstants::isAllowedChatCharacter)
                            val base = if (draftSelectAll) "" else draftNameInput
                            draftSelectAll = false
                            draftNameInput = (base + pasted).take(48)
                        }
                    }
                }
                return true
            }
            StudioViewModel.ModalState.None -> {}
        }
        if (activeDropdown != null && keyCode == GLFW.GLFW_KEY_ESCAPE) {
            activeDropdown = null
            return true
        }
        val field = activeTextParam
        if (field != null) {
            val cur = viewModel.getParamValue(field.first, field.second) as? String ?: ""
            when {
                keyCode == GLFW.GLFW_KEY_ESCAPE || keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER -> {
                    activeTextParam = null
                }
                keyCode == GLFW.GLFW_KEY_BACKSPACE -> {
                    viewModel.setParamValue(field.first, field.second.paramId, if (textSelectAll) "" else cur.dropLast(1))
                    textSelectAll = false
                }
                isSelectAll(keyCode) -> textSelectAll = true
                isPaste(keyCode) -> {
                    val pasted = Minecraft.getInstance().keyboardHandler.clipboard.filter(SharedConstants::isAllowedChatCharacter)
                    val prefix = if (textSelectAll) "" else cur
                    viewModel.setParamValue(field.first, field.second.paramId, (prefix + pasted).take(field.second.maxLength))
                    textSelectAll = false
                }
            }
            return true
        }
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            onClose()
            return true
        }
        return super.keyPressed(keyCode, scanCode, modifiers)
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
        activeTextParam = null
        super.removed()
    }

    private fun finishCloseNow() {
        viewModel.stopActivePreview()
        activeDropdown = null
        activeColorPicker = null
        activeBlockItemPicker = null
        activeAudioBrowser = null
        activeTextParam = null
        this.minecraft?.setScreen(parent)
    }

    override fun onClose() {
        if (fullscreen2DPreview) {
            fullscreen2DPreview = false
            return
        }
        viewModel.stopActivePreview()
        motion.triggerScreenExit()
    }

    private fun ellipsize(text: String, maxWidth: Int): String =
        PanelIndustrialWidgets.ellipsize(this.font, text, maxWidth)
}
