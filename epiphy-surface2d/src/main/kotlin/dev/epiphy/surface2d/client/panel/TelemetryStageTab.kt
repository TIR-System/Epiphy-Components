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
 * 控制台「调试遥测」子页渲染扩展（从 [EpiphyControlPanelScreen] 拆出：健康自检汇总、模块日志开关、渲染耗时遥测与本地预览触发）。
 *
 * 已知边界：
 * - 实时耗时与自检数据来自 ControlPanelRegistry 抽象快照，本文件不直接依赖任何兄弟模块实现类。
 */
internal fun EpiphyControlPanelScreen.renderTelemetryAndStagePage(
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
    g.drawString(panelFont, "// TELEMETRY & HEALTH", x, ly, PanelTheme.TEXT_CAPTION, false)
    ly += 12

    val latencyRows = viewModel.collectAllLatencyRows()
    val healthRows = viewModel.collectAllHealthRows()
    val perfRowsH = if (latencyRows.isEmpty() || latencyRows.all { it.totalSamples == 0L }) 26 else (latencyRows.size * 34 + 6)
    val checksH = max(24, healthRows.size * 16 + 10)
    val leftCardH = 34 + perfRowsH + 20 + checksH

    PanelTheme.drawEditorialSheet(g, x, ly, leftW, leftCardH)
    g.drawString(panelFont, tr("epiphy_surface2d.panel.debug.telemetryTitle"), x + 10, ly + 8, PanelTheme.TEXT_INK, false)

    val rstBrkLabel = tr("epiphy_surface2d.panel.debug.resetBreakersBtn")
    val runHcLabel = tr("epiphy_surface2d.panel.debug.runHealthBtn")
    val rstW = panelFont.width(rstBrkLabel) + 10
    val hcW = panelFont.width(runHcLabel) + 10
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
            panelFont,
            ellipsize(tr("epiphy_surface2d.panel.debug.noTelemetry"), leftW - 20),
            x + 10,
            py + 4,
            PanelTheme.TEXT_CAPTION,
            false
        )
        py += 26
    } else {
        for (row in latencyRows) {
            g.drawString(panelFont, ellipsize(row.label, leftW - 20), x + 10, py, PanelTheme.TEXT_INK, false)
            val statTxt = String.format(
                Locale.ROOT,
                "Avg %.3f ms · P95 %.3f ms · Max %.3f ms",
                row.avgMs,
                row.p95Ms,
                row.maxMs
            )
            g.drawString(panelFont, ellipsize(statTxt, leftW - 20), x + 10, py + 11, PanelTheme.TEXT_CAPTION, false)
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
            panelFont,
            txt,
            x + 18,
            py,
            if (hc.passed) PanelTheme.TEXT_BODY else PanelTheme.STATE_DANGER,
            false
        )
        registerHitRegion(EpiphyControlPanelScreen.HitRegion(x + 8, py - 1, leftW - 16, 13, rawTooltipText = "${hc.groupId}.${hc.checkName}\n${hc.detail}") {})
        py += 16
    }
    ly += leftCardH

    // 右栏：Surface2D 动效实时预览视口 + V7 导出
    var ry = if (twoCol) y else (ly + 12)
    g.drawString(panelFont, "// 2D MOTION STAGE", rightX, ry, PanelTheme.TEXT_CAPTION, false)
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
    g.drawString(panelFont, tr("epiphy_surface2d.panel.debug.sandboxTitle"), rightX + 10, ry + 8, PanelTheme.TEXT_INK, false)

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
            font = panelFont,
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
    g.drawString(panelFont, tr("epiphy_surface2d.panel.debug.presetLabel"), stageX, ctrlY + 5, PanelTheme.TEXT_BODY, false)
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
    g.drawString(panelFont, tr("epiphy_surface2d.panel.debug.shakeLabel"), stageX, ctrlY + 5, PanelTheme.TEXT_BODY, false)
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

    g.drawString(panelFont, tr("epiphy_surface2d.panel.debug.scaleLabel"), stageX, ctrlY, PanelTheme.TEXT_BODY, false)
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

    g.drawString(panelFont, tr("epiphy_surface2d.panel.debug.angleLabel"), stageX, ctrlY, PanelTheme.TEXT_BODY, false)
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

