// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.panel.StudioPresetOption
import dev.epiphy.api.panel.StudioTransform2D
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.surface2d.client.panel.PanelTheme
import dev.epiphy.surface2d.client.panel.ScissorStack
import dev.epiphy.surface2d.client.panel.SmoothVectorRenderer
import dev.epiphy.surface2d.client.panel.tr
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
 * 独立可视化创作与声明式能力编排窗口（`EpiphyStudioScreen`，不占用控制台顶栏第 5 页签）。
 *
 * 架构与已知边界：
 * 1. 纯 GUI 基座实现：仅消费 `:epiphy-api` 契约与 `ControlPanelRegistry` 登记的跨模块 `StudioTargetDescriptor`，
 *    零横向引用 `epiphy-fx3d` / `epiphy-audio` / `epiphy-worldops` / `epiphy-bus`；
 * 2. 所有 8 位 ARGB 颜色与色板均由 [PanelTheme] 提供；所有裁剪通过 [ScissorStack] 配对管理；
 * 3. `render(...)` 循环严格无文件写盘或网络发包；关闭界面（`onClose()`）无条件停止沙盒预览与音频试听；
 * 4. 已知边界：在 [BusOperatingMode.FAULT_QUARANTINED] 故障隔离态下自动锁定草稿写盘与实时试播触发，仅保留只读检视与代码导出。
 */
class EpiphyStudioScreen @JvmOverloads constructor(
    private val parent: Screen? = null,
    private val initialTargetId: String? = null
) : Screen(BusMessages.ui("epiphy_surface2d.studio.screen.title")) {

    private val viewModel = StudioViewModel()
    private val scissorStack = ScissorStack()
    private val previewCanvas = StudioPreviewCanvas(viewModel, scissorStack)

    private var activeColorPicker: ColorPickerWidget? = null
    private var activeBlockItemPicker: BlockItemPickerModal? = null
    private var activeAudioBrowser: AudioBrowserModal? = null

    private var cachedDraftNames: List<String> = emptyList()
    private var draftDrawerScrollRow: Int = 0
    private val draftDrawerVisibleRows: Int = 6
    private var cachedExportTargetId: String? = null
    private var cachedExportRevision: Long = -1L
    private var cachedExportBundle: dev.epiphy.api.panel.StudioExportBundle? = null
    private var exportPreviewScrollLine: Int = 0
    private var exportPreviewMaxScrollLine: Int = 0
    private var exportPreviewBounds = intArrayOf(0, 0, 0, 0)

    private var inspectorScrollY = 0
    private var inspectorMaxScrollY = 0
    private var targetListScrollY = 0
    private var targetListMaxScrollY = 0

    private var activeTextParam: Pair<String, StudioParamSpec.Text>? = null
    private var textSelectAll = false
    private var activeRangeDrag: Triple<String, StudioParamSpec.Range, IntArray>? = null // (targetId, spec, [x, w])

    private var draftNameInput: String = "studio_draft_01"
    private var draftInputFocused: Boolean = false

    private data class HitBox(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val enabled: Boolean = true,
        val onClick: () -> Unit
    )
    private val hitBoxes = ArrayList<HitBox>(128)
    private val clipScratch = IntArray(4)
    private var inspectorBounds = intArrayOf(0, 0, 0, 0)
    private var targetListBounds = intArrayOf(0, 0, 0, 0)

    override fun init() {
        super.init()
        viewModel.initialize(initialTargetId)
    }

    override fun isPauseScreen(): Boolean = false

    override fun render(g: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        SmoothVectorRenderer.refreshFrameFeatherCache()
        viewModel.expireFeedbackIfElapsed()
        hitBoxes.clear()

        val passthrough = viewModel.passthroughWorldMode
        val scrim = if (passthrough) PanelTheme.BG_STUDIO_PASSTHROUGH_SCRIM else PanelTheme.BG_SCREEN_SCRIM
        g.fill(0, 0, this.width, this.height, scrim)

        val sx = 8
        val sy = 8
        val sw = max(320, this.width - 16)
        val sh = max(220, this.height - 16)

        if (!passthrough) {
            g.fill(sx + 1, sy + 1, sx + sw - 1, sy + sh - 1, PanelTheme.PAPER_CANVAS)
        } else {
            g.fill(sx + 1, sy + 1, sx + sw - 1, sy + sh - 1, PanelTheme.withAlpha(PanelTheme.PAPER_CANVAS, 0.72f))
        }
        PanelTheme.drawIndustrialShellFrame(g, sx, sy, sw, sh)

        val topH = 30
        renderTopBar(g, sx + 2, sy + 2, sw - 4, topH, mouseX, mouseY)
        PanelTheme.drawConstellationRibbon(g, sx + 2, sy + 2 + topH, sw - 4, PanelTheme.RIBBON_HEIGHT, 0.0)

        val bodyY = sy + 2 + topH + PanelTheme.RIBBON_HEIGHT + 6
        val bottomBarH = 74
        val bodyH = max(90, (sy + sh - 6 - bottomBarH) - bodyY)

        val targets = viewModel.targets()
        val activeTarget = viewModel.currentTarget()

        val leftW = (sw * 0.22f).roundToInt().coerceIn(124, 180)
        val rightW = (sw * 0.36f).roundToInt().coerceIn(170, 320)
        val centerW = max(140, sw - leftW - rightW - 24)

        val leftX = sx + 8
        val centerX = leftX + leftW + 8
        val rightX = centerX + centerW + 8

        renderTargetListPane(g, leftX, bodyY, leftW, bodyH, targets, activeTarget?.targetId, mouseX, mouseY)
        if (activeTarget != null) {
            val values = viewModel.snapshotValues(activeTarget)
            renderInspectorPane(g, centerX, bodyY, centerW, bodyH, activeTarget, values, mouseX, mouseY)
            previewCanvas.render(g, this.font, activeTarget, values, rightX, bodyY, rightW, bodyH, mouseX, mouseY)
        }

        renderExportBottomBar(g, sx + 8, bodyY + bodyH + 6, sw - 16, bottomBarH - 6, mouseX, mouseY)
        renderFeedbackBannerIfActive(g, sx, sy + sh - bottomBarH - 22, sw)

        // 活跃模态遮罩弹窗（渲染弹窗前清空底板热区，彻底阻止穿透点击）
        if (viewModel.activeModal != StudioViewModel.ModalState.None) {
            hitBoxes.clear()
        }
        when (viewModel.activeModal) {
            is StudioViewModel.ModalState.ColorPicker -> activeColorPicker?.render(g, this.font, this.width, this.height, mouseX, mouseY)
            is StudioViewModel.ModalState.BlockItemPicker -> activeBlockItemPicker?.render(g, this.font, this.width, this.height, mouseX, mouseY)
            is StudioViewModel.ModalState.AudioBrowser -> activeAudioBrowser?.render(g, this.font, this.width, this.height, mouseX, mouseY)
            StudioViewModel.ModalState.DraftDrawer -> renderDraftDrawerModal(g, mouseX, mouseY)
            StudioViewModel.ModalState.None -> {}
        }
        g.flush()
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
                "bind" -> id != "anchorMode"
                else -> id != "bindBlock"
            }
            "object_model" -> if (op == "revoke") id == "op" || id == "target" else true
            else -> true
        }
    }

    private fun renderTopBar(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, mouseX: Int, mouseY: Int) {
        g.fill(x, y, x + w, y + h, PanelTheme.INK_CONSOLE)
        val backLbl = tr("epiphy_surface2d.studio.backBtn")
        val backW = this.font.width(backLbl) + 14
        drawBtn(g, x + 8, y + 6, backW, 18, backLbl, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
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

        // 右侧工具按钮：重置 / 草稿箱 / 剪贴板导入 / 穿透世界
        val passLbl = tr(if (viewModel.passthroughWorldMode) "epiphy_surface2d.studio.passthroughOn" else "epiphy_surface2d.studio.passthroughOff")
        val impLbl = tr("epiphy_surface2d.studio.importBtn")
        val draftLbl = tr("epiphy_surface2d.studio.draftsBtn")
        val resetLbl = tr("epiphy_surface2d.studio.resetBtn")

        val buttons = listOf(
            Triple(passLbl, viewModel.passthroughWorldMode) { viewModel.togglePassthroughMode(); Unit },
            Triple(impLbl, false) {
                val clip = Minecraft.getInstance().keyboardHandler.clipboard
                viewModel.importFromClipboardText(clip)
                Unit
            },
            Triple(draftLbl, viewModel.activeModal is StudioViewModel.ModalState.DraftDrawer) {
                refreshDraftNamesCache()
                draftDrawerScrollRow = 0
                viewModel.openModal(StudioViewModel.ModalState.DraftDrawer)
            },
            Triple(resetLbl, false) { viewModel.resetActiveTarget() }
        )
        var cursorR = x + w - 8
        for ((lbl, active, act) in buttons) {
            val bw = this.font.width(lbl) + 14
            cursorR -= bw
            if (cursorR <= titleX + 90) break
            drawBtn(g, cursorR, y + 6, bw, 18, lbl, primary = active, active = active, enabled = true, mouseX = mouseX, mouseY = mouseY, onClick = act)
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
        scissorStack.pushRect(g, x + 2, listY, w - 4, listH)
        try {
            var cy = listY - targetListScrollY
            var lastModule = ""
            var totalH = 0
            for (t in targets) {
                if (t.moduleId != lastModule) {
                    lastModule = t.moduleId
                    val modKey = dev.epiphy.api.panel.ControlPanelRegistry.resolveModuleShortLabelKey(t.moduleId)
                    val modTxt = if (modKey != null) tr(modKey) else t.moduleId
                    g.drawString(this.font, modTxt, x + 8, cy + 2, PanelTheme.TEXT_CAPTION, false)
                    cy += 14
                    totalH += 14
                }
                val sel = t.targetId == selectedId
                val hv = mouseX in (x + 4) until (x + w - 4) && mouseY in cy until (cy + 24)
                val bg = when {
                    sel -> PanelTheme.INK_CONSOLE
                    hv -> PanelTheme.PAPER_CARD_HOVER
                    else -> PanelTheme.PAPER_SUBPANEL
                }
                val fg = if (sel) PanelTheme.TEXT_ON_DARK else PanelTheme.TEXT_INK
                val subFg = if (sel) PanelTheme.ACCENT_ORANGE else PanelTheme.TEXT_CAPTION
                PanelTheme.drawChamferedBox(
                    g,
                    x + 6,
                    cy,
                    w - 12,
                    22,
                    chamferBottomRight = 4,
                    fillColor = bg,
                    outlineColor = if (sel) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER
                )
                g.drawString(this.font, ellipsize(tr(t.titleKey), w - 22), x + 10, cy + 3, fg, false)
                g.drawString(this.font, ellipsize(t.targetId, w - 22), x + 10, cy + 12, subFg, false)
                registerHit(x + 6, cy, w - 12, 22, enabled = true) {
                    activeTextParam = null
                    viewModel.selectTarget(t.targetId)
                    inspectorScrollY = 0
                }
                cy += 25
                totalH += 25
            }
            targetListMaxScrollY = max(0, totalH - listH)
            targetListScrollY = targetListScrollY.coerceIn(0, targetListMaxScrollY)
        } finally {
            scissorStack.pop(g)
        }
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
        scissorStack.pushRect(g, x + 2, bodyY, w - 4, bodyH)
        try {
            var py = bodyY - inspectorScrollY
            var totalH = 0
            val labelW = min(130, (w * 0.36f).roundToInt())
            val ctrlX = x + 10 + labelW
            val ctrlW = max(80, w - 22 - labelW)

            val allSpecs = target.buildParams()
            val visibleGroupIds = allSpecs
                .filter { it !is StudioParamSpec.GroupHeader && isParamRelevantForActiveState(target.targetId, it, values) }
                .map { it.groupId }
                .toSet()

            for (spec in allSpecs) {
                if (spec is StudioParamSpec.GroupHeader) {
                    if (spec.groupId !in visibleGroupIds) continue
                    val exp = viewModel.isGroupExpanded(target.targetId, spec.groupId)
                    val hdrBg = PanelTheme.PAPER_SUBPANEL
                    PanelTheme.drawChamferedBox(g, x + 8, py, w - 16, 17, chamferBottomRight = 3, fillColor = hdrBg, outlineColor = PanelTheme.LINE_HAIRLINE)
                    val mark = if (exp) "▾ " else "▸ "
                    g.drawString(this.font, mark + tr(spec.labelKey), x + 13, py + 5, PanelTheme.INK_CONSOLE, false)
                    registerHit(x + 8, py, w - 16, 17, true) {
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
                    is StudioParamSpec.Transform2D -> 30
                    else -> 22
                }
                g.drawString(this.font, ellipsize(tr(spec.labelKey), labelW - 6), x + 10, py + 5, PanelTheme.TEXT_BODY, false)
                val curVal = viewModel.getParamValue(target.targetId, spec)

                when (spec) {
                    is StudioParamSpec.Text -> {
                        val focused = activeTextParam?.first == target.targetId && activeTextParam?.second?.paramId == spec.paramId
                        val txt = curVal as? String ?: spec.defaultValue
                        g.fill(ctrlX, py + 1, ctrlX + ctrlW, py + 17, PanelTheme.PAPER_INPUT)
                        PanelTheme.drawOutline(g, ctrlX, py + 1, ctrlW, 16, if (focused) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER)
                        val vis = this.font.plainSubstrByWidth(txt, max(8, ctrlW - 10), focused)
                        g.drawString(this.font, vis + if (focused) "|" else "", ctrlX + 4, py + 5, PanelTheme.TEXT_INK, false)
                        registerHit(ctrlX, py + 1, ctrlW, 16, true) {
                            activeTextParam = target.targetId to spec
                            textSelectAll = false
                        }
                    }
                    is StudioParamSpec.Toggle -> {
                        val bVal = (curVal as? Boolean) ?: spec.defaultValue
                        val bg = if (bVal) PanelTheme.ACCENT_ORANGE else PanelTheme.PAPER_MUTED_BLOCK
                        val lbl = tr(if (bVal) "epiphy.config.value.on" else "epiphy.config.value.off")
                        val fg = if (bVal) PanelTheme.TEXT_ON_DARK else PanelTheme.TEXT_INK
                        PanelTheme.drawChamferedBox(g, ctrlX, py + 2, 46, 15, chamferBottomRight = 3, fillColor = bg, outlineColor = PanelTheme.INK_CONSOLE)
                        g.drawString(this.font, lbl, ctrlX + (46 - this.font.width(lbl)) / 2, py + 5, fg, false)
                        registerHit(ctrlX, py + 2, 46, 15, true) {
                            viewModel.setParamValue(target.targetId, spec.paramId, !bVal)
                        }
                    }
                    is StudioParamSpec.Choice -> {
                        val curId = (curVal as? String) ?: spec.defaultOptionId
                        val opts = spec.options
                        val selIdx = opts.indexOfFirst { it.optionId == curId }.coerceAtLeast(0)
                        if (opts.size <= 3 && ctrlW >= opts.size * 44) {
                            val cellW = ctrlW / max(1, opts.size)
                            for ((idx, opt) in opts.withIndex()) {
                                val cx = ctrlX + idx * cellW
                                val sel = idx == selIdx
                                val bg = if (sel) PanelTheme.INK_CONSOLE else PanelTheme.PAPER_SUBPANEL
                                val fg = if (sel) PanelTheme.TEXT_ON_DARK else PanelTheme.TEXT_INK
                                g.fill(cx, py + 2, cx + cellW - 2, py + 17, bg)
                                PanelTheme.drawOutline(g, cx, py + 2, cellW - 2, 15, PanelTheme.LINE_CARD_BORDER)
                                g.drawString(this.font, ellipsize(tr(opt.labelKey), cellW - 8), cx + 4, py + 5, fg, false)
                                registerHit(cx, py + 2, cellW - 2, 15, true) {
                                    viewModel.setParamValue(target.targetId, spec.paramId, opt.optionId)
                                }
                            }
                        } else {
                            val activeOpt = opts.getOrNull(selIdx)
                            val disp = if (activeOpt != null) tr(activeOpt.labelKey) else curId
                            drawBtn(g, ctrlX, py + 1, ctrlW, 16, "◂ $disp ▸", primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
                                val nextOpt = opts[(selIdx + 1) % max(1, opts.size)]
                                viewModel.setParamValue(target.targetId, spec.paramId, nextOpt.optionId)
                            }
                        }
                    }
                    is StudioParamSpec.Range -> {
                        val dVal = (curVal as? Number)?.toDouble() ?: spec.defaultValue
                        val span = (spec.maxValue - spec.minValue).coerceAtLeast(1e-6)
                        val norm = ((dVal - spec.minValue) / span).coerceIn(0.0, 1.0)
                        val trackW = max(44, ctrlW - 48)
                        val fillW = (trackW * norm).roundToInt()
                        g.fill(ctrlX, py + 6, ctrlX + trackW, py + 12, PanelTheme.PAPER_SUBPANEL)
                        PanelTheme.drawOutline(g, ctrlX, py + 6, trackW, 6, PanelTheme.LINE_CARD_BORDER)
                        if (fillW > 0) {
                            g.fill(ctrlX, py + 6, ctrlX + fillW, py + 12, PanelTheme.ACCENT_ORANGE)
                        }
                        val fmt = when {
                            spec.step >= 1.0 -> "%.0f%s"
                            spec.step >= 0.1 -> "%.1f%s"
                            else -> "%.2f%s"
                        }
                        val valStr = String.format(Locale.ROOT, fmt, dVal, spec.unitSuffix)
                        g.drawString(this.font, valStr, ctrlX + trackW + 5, py + 5, PanelTheme.TEXT_INK, false)
                        registerHit(ctrlX, py + 2, trackW, 14, true) {
                            activeRangeDrag = Triple(target.targetId, spec, intArrayOf(ctrlX, trackW))
                        }
                    }
                    is StudioParamSpec.Color -> {
                        val hexStr = (curVal as? String) ?: spec.defaultHex
                        val parsedArgb = PanelTheme.parseHexColor(hexStr, spec.allowAlpha, PanelTheme.ACCENT_ORANGE)
                        PanelTheme.drawCheckerboardRect(g, ctrlX, py + 1, 22, 16, 4)
                        g.fill(ctrlX, py + 1, ctrlX + 22, py + 17, parsedArgb)
                        PanelTheme.drawOutline(g, ctrlX, py + 1, 22, 16, PanelTheme.INK_CONSOLE)
                        drawBtn(g, ctrlX + 26, py + 1, ctrlW - 26, 16, hexStr, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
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
                        drawBtn(g, ctrlX + 22, py + 1, ctrlW - 22, 17, idVal, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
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
                        drawBtn(g, ctrlX, py + 1, ctrlW, 17, soundVal, primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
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
                        val summary = String.format(Locale.ROOT, "%s (%.2f,%.2f) %.2fx %.0f°", tf.anchor, tf.x, tf.y, tf.scale, tf.angle)
                        g.drawString(this.font, ellipsize(summary, ctrlW), ctrlX, py + 3, PanelTheme.TEXT_INK, false)
                        g.drawString(this.font, ellipsize(tr("epiphy_surface2d.studio.transform.dragHint"), ctrlW), ctrlX, py + 14, PanelTheme.TEXT_CAPTION, false)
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
                        drawBtn(g, ctrlX, py + 1, ctrlW, 16, btnLbl, primary = false, active = false, enabled = opts.isNotEmpty(), mouseX = mouseX, mouseY = mouseY) {
                            if (opts.isNotEmpty()) {
                                val nextOpt = opts[(idx + 1) % opts.size]
                                viewModel.setParamValue(target.targetId, spec.paramId, nextOpt.presetId)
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
            inspectorMaxScrollY = max(0, totalH - bodyH)
            inspectorScrollY = inspectorScrollY.coerceIn(0, inspectorMaxScrollY)
        } finally {
            scissorStack.pop(g)
        }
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
            drawBtn(g, tx, y + 6, bw, 16, lbl, primary = sel, active = sel, enabled = available || sel, mouseX = mouseX, mouseY = mouseY) {
                viewModel.selectExportTab(fmt)
                exportPreviewScrollLine = 0
            }
            tx += bw + 4
        }

        val activeContent = viewModel.formatContentFor(bundle, viewModel.activeExportTab)
        val copyAvailable = activeContent.isNotBlank()
        val copyLbl = tr("epiphy_surface2d.studio.export.copyActiveBtn")
        val copyW = this.font.width(copyLbl) + 18
        drawBtn(g, x + w - copyW - 8, y + 6, copyW, 16, copyLbl, primary = copyAvailable, active = false, enabled = copyAvailable, mouseX = mouseX, mouseY = mouseY) {
            if (copyAvailable) {
                Minecraft.getInstance().keyboardHandler.clipboard = activeContent
                viewModel.postFeedback(true, "epiphy_surface2d.panel.toast.copiedClipboard")
            } else {
                viewModel.postFeedback(false, "epiphy_surface2d.panel.studio.unsupportedFormat")
            }
        }

        val previewBoxX = x + 8
        val previewBoxY = y + 26
        val previewBoxW = w - 16
        val previewBoxH = max(24, h - 32)
        exportPreviewBounds = intArrayOf(previewBoxX, previewBoxY, previewBoxW, previewBoxH)
        g.fill(previewBoxX, previewBoxY, previewBoxX + previewBoxW, previewBoxY + previewBoxH, PanelTheme.PAPER_TOPO_CANVAS)
        PanelTheme.drawOutline(g, previewBoxX, previewBoxY, previewBoxW, previewBoxH, PanelTheme.LINE_HAIRLINE)

        if (!copyAvailable) {
            exportPreviewMaxScrollLine = 0
            val msgKey = if (bundle == null) "epiphy_surface2d.panel.studio.invalidInput" else "epiphy_surface2d.panel.studio.unsupportedFormat"
            g.drawString(this.font, tr(msgKey), previewBoxX + 6, previewBoxY + 6, PanelTheme.TEXT_CAPTION, false)
        } else {
            val allLines = activeContent.lines()
            val visibleLines = max(1, (previewBoxH - 6) / 10)
            exportPreviewMaxScrollLine = max(0, allLines.size - visibleLines)
            exportPreviewScrollLine = exportPreviewScrollLine.coerceIn(0, exportPreviewMaxScrollLine)
            val endLine = min(allLines.size, exportPreviewScrollLine + visibleLines)
            for (idx in exportPreviewScrollLine until endLine) {
                val ln = allLines[idx]
                val dy = (idx - exportPreviewScrollLine) * 10
                g.drawString(this.font, ellipsize(ln, previewBoxW - 12), previewBoxX + 6, previewBoxY + 4 + dy, PanelTheme.TEXT_BODY, false)
            }
        }
    }

    private fun renderDraftDrawerModal(g: GuiGraphics, mouseX: Int, mouseY: Int) {
        val mw = min(this.width - 28, 360)
        val mh = min(this.height - 28, 240)
        val mx = (this.width - mw) / 2
        val my = (this.height - mh) / 2
        g.fill(0, 0, this.width, this.height, PanelTheme.BG_SCREEN_SCRIM)
        PanelTheme.drawEditorialSheet(g, mx, my, mw, mh, anchorColor = PanelTheme.ACCENT_ORANGE)
        g.drawString(this.font, tr("epiphy_surface2d.studio.drafts.title"), mx + 10, my + 8, PanelTheme.TEXT_INK, false)

        // 名称输入框 + 保存按钮
        val inpX = mx + 10
        val inpY = my + 24
        val saveBtnW = 68
        val inpW = mw - 20 - saveBtnW - 6
        g.fill(inpX, inpY, inpX + inpW, inpY + 16, PanelTheme.PAPER_INPUT)
        PanelTheme.drawOutline(g, inpX, inpY, inpW, 16, if (draftInputFocused) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER)
        g.drawString(this.font, ellipsize(draftNameInput + if (draftInputFocused) "|" else "", inpW - 8), inpX + 4, inpY + 4, PanelTheme.TEXT_INK, false)
        hitBoxes.add(HitBox(inpX, inpY, inpW, 16, true) { draftInputFocused = true })

        drawBtn(g, inpX + inpW + 6, inpY, saveBtnW, 16, tr("epiphy_surface2d.studio.drafts.saveBtn"), primary = true, active = false, enabled = !viewModel.isReadOnlyLocked, mouseX = mouseX, mouseY = mouseY) {
            if (viewModel.saveDraft(draftNameInput)) {
                refreshDraftNamesCache()
            }
        }

        // 已存草稿列表（严格使用内存缓存 + 滚轮分页，禁止在 render 内扫盘）
        val listY = my + 48
        val names = cachedDraftNames
        if (names.isEmpty()) {
            g.drawString(this.font, tr("epiphy_surface2d.studio.drafts.empty"), mx + 10, listY + 6, PanelTheme.TEXT_CAPTION, false)
        } else {
            val endIdx = min(names.size, draftDrawerScrollRow + draftDrawerVisibleRows)
            var ry = listY
            for (idx in draftDrawerScrollRow until endIdx) {
                val name = names[idx]
                g.fill(mx + 10, ry, mx + mw - 120, ry + 18, PanelTheme.PAPER_CARD)
                PanelTheme.drawOutline(g, mx + 10, ry, mw - 130, 18, PanelTheme.LINE_HAIRLINE)
                g.drawString(this.font, ellipsize(name, mw - 140), mx + 14, ry + 5, PanelTheme.TEXT_INK, false)
                drawBtn(g, mx + mw - 116, ry, 50, 18, tr("epiphy_surface2d.studio.drafts.loadBtn"), primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
                    viewModel.loadDraft(name)
                }
                drawBtn(g, mx + mw - 62, ry, 52, 18, tr("epiphy_surface2d.studio.drafts.deleteBtn"), primary = false, active = false, enabled = !viewModel.isReadOnlyLocked, mouseX = mouseX, mouseY = mouseY) {
                    if (viewModel.deleteDraft(name)) {
                        refreshDraftNamesCache()
                    }
                }
                ry += 20
            }
        }

        drawBtn(g, mx + mw - 78, my + mh - 24, 68, 16, tr("epiphy_surface2d.panel.closeBtn"), primary = false, active = false, enabled = true, mouseX = mouseX, mouseY = mouseY) {
            draftInputFocused = false
            viewModel.closeModal()
        }
    }

    private fun renderFeedbackBannerIfActive(g: GuiGraphics, sx: Int, y: Int, sw: Int) {
        val fb = viewModel.feedbackBanner ?: return
        val msg = tr(fb.messageKey, *fb.args.toTypedArray())
        val boxW = min(sw - 32, max(160, this.font.width(msg) + 28))
        val boxX = sx + (sw - boxW) / 2
        PanelTheme.drawChamferedBox(g, boxX, y, boxW, 20, chamferBottomRight = 4, fillColor = PanelTheme.INK_CONSOLE)
        val col = if (fb.ok) PanelTheme.ACCENT_ORANGE else PanelTheme.STATE_DANGER
        g.fill(boxX, y, boxX + 4, y + 20, col)
        g.drawString(this.font, ellipsize(msg, boxW - 16), boxX + 10, y + 6, PanelTheme.TEXT_ON_DARK, false)
    }

    private fun registerHit(x: Int, y: Int, w: Int, h: Int, enabled: Boolean, onClick: () -> Unit) {
        if (!scissorStack.clipRectToActive(x, y, w, h, clipScratch)) return
        hitBoxes.add(HitBox(clipScratch[0], clipScratch[1], clipScratch[2], clipScratch[3], enabled, onClick))
    }

    private fun drawBtn(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        label: String,
        primary: Boolean,
        active: Boolean,
        enabled: Boolean,
        mouseX: Int,
        mouseY: Int,
        onClick: () -> Unit
    ) {
        StudioUiPrimitives.drawStudioButton(g, this.font, x, y, w, h, label, primary, active, enabled, mouseX, mouseY)
        registerHit(x, y, w, h, enabled, onClick)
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
        when (viewModel.activeModal) {
            is StudioViewModel.ModalState.ColorPicker -> return activeColorPicker?.mouseClicked(mouseX, mouseY, button) ?: true
            is StudioViewModel.ModalState.BlockItemPicker -> return activeBlockItemPicker?.mouseClicked(mouseX, mouseY, button) ?: true
            is StudioViewModel.ModalState.AudioBrowser -> return activeAudioBrowser?.mouseClicked(mouseX, mouseY, button) ?: true
            else -> {}
        }
        if (button == 0) {
            activeTextParam = null
            draftInputFocused = false
            activeRangeDrag = null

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
            else -> {}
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
        if (viewModel.activeModal is StudioViewModel.ModalState.ColorPicker) {
            activeColorPicker?.mouseReleased()
            return true
        }
        activeRangeDrag = null
        previewCanvas.mouseReleased()
        return super.mouseReleased(mouseX, mouseY, button)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, delta: Double): Boolean {
        when (viewModel.activeModal) {
            is StudioViewModel.ModalState.BlockItemPicker -> return activeBlockItemPicker?.mouseScrolled(delta) ?: true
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
                    draftNameInput = (draftNameInput + codePoint).take(48)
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
                    viewModel.closeModal()
                    return true
                }
                if (draftInputFocused && keyCode == GLFW.GLFW_KEY_BACKSPACE) {
                    draftNameInput = draftNameInput.dropLast(1)
                    return true
                }
                return true
            }
            StudioViewModel.ModalState.None -> {}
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
        activeColorPicker = null
        activeBlockItemPicker = null
        activeAudioBrowser = null
        activeTextParam = null
        super.removed()
    }

    override fun onClose() {
        viewModel.stopActivePreview()
        activeColorPicker = null
        activeBlockItemPicker = null
        activeAudioBrowser = null
        activeTextParam = null
        this.minecraft?.setScreen(parent)
    }

    private fun ellipsize(text: String, maxWidth: Int): String =
        StudioUiPrimitives.ellipsize(this.font, text, maxWidth)
}
