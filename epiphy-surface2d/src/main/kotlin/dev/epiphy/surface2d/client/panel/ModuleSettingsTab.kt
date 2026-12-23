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
 * 控制台「组件设置」子页渲染扩展（从 [EpiphyControlPanelScreen] 拆出：按模块分组渲染配置项、开关、分段器与精密滑块）。
 *
 * 已知边界：
 * - 所有配置修改均写入 [ControlPanelViewModel] 暂存草稿，不直接写盘；处于 FAULT_QUARANTINED 只读态时强制禁用写控件。
 */
internal fun EpiphyControlPanelScreen.renderModuleSettingsPage(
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
        g.drawString(panelFont, tr("epiphy_surface2d.panel.controls.empty"), x, cy + 12, PanelTheme.TEXT_BODY, false)
        return 60
    }

    val activeSec = viewModel.currentSection() ?: sections.first()
    val allControls = activeSec.buildControls()
    val statBadges = allControls.filterIsInstance<PanelControlItem.StatBadge>()
    val editableControls = allControls.filter { it !is PanelControlItem.StatBadge && it !is PanelControlItem.ActionTrigger }
    val actionControls = allControls.filterIsInstance<PanelControlItem.ActionTrigger>()

    g.drawString(panelFont, "// CONFIG", x, cy, PanelTheme.TEXT_CAPTION, false)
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
            val tw = panelFont.width(txt) + 12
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
            g.drawString(panelFont, txt, rx + 6, cy + 6, PanelTheme.TEXT_BODY, false)
            registerHitRegion(EpiphyControlPanelScreen.HitRegion(rx, cy + 2, tw, 18, tooltipKey = badge.tooltipKey) {})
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
            g.drawString(panelFont, ellipsize(tr(subKey), w), bodyX, cy, PanelTheme.TEXT_CAPTION, false)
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
                    val confirmW = max(56, panelFont.width(confirmLabel) + 14)
                    val abortW = max(44, panelFont.width(abortLabel) + 12)
                    val rightButtonsW = confirmW + abortW + 6
                    val maxLabelW = max(60, w - rightButtonsW - 28)
                    val promptText = tr(pendingConfirm.promptKey, *pendingConfirm.promptArgs.toTypedArray())
                    g.drawString(panelFont, ellipsize(tr(act.labelKey), maxLabelW), bodyX + 12, cy + stagger + 5, PanelTheme.STATE_DANGER, false)
                    g.drawString(panelFont, ellipsize(promptText, maxLabelW), bodyX + 12, cy + stagger + 19, PanelTheme.TEXT_INK, false)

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
                    val btnW = max(72, panelFont.width(btnText) + 20)
                    val maxLabelW = w - btnW - 28
                    if (descLine != null) {
                        g.drawString(panelFont, ellipsize(tr(act.labelKey), maxLabelW), bodyX + 12, cy + stagger + 5, PanelTheme.TEXT_INK, false)
                        g.drawString(panelFont, ellipsize(descLine, maxLabelW), bodyX + 12, cy + stagger + 17, PanelTheme.TEXT_CAPTION, false)
                    } else {
                        g.drawString(panelFont, ellipsize(tr(act.labelKey), maxLabelW), bodyX + 12, cy + stagger + 11, PanelTheme.TEXT_INK, false)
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

private fun EpiphyControlPanelScreen.renderSettingRow(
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
            val fitsInline = item.options.size <= 3 && labels.all { panelFont.width(it) + 10 <= segW / max(1, item.options.size) }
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
            val valW = max(44, panelFont.width(valStr) + 6)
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

