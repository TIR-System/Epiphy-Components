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
 * 控制台「概览控制中心」主页面渲染扩展（从 [EpiphyControlPanelScreen] 拆出：等高线衬底、天体测绘圆盘与 6 张状态仪表卡片）。
 *
 * 已知边界：
 * - 圆盘扇区命中回调与多深度视差参数由 [EpiphyControlPanelScreen] 统一维护；本文件仅在概览页签内生效，不向其余子页扩散等高线与视差。
 */
internal fun EpiphyControlPanelScreen.renderOverviewPage(
    g: GuiGraphics,
    x: Int,
    y: Int,
    w: Int,
    viewportH: Int,
    mouseX: Int,
    mouseY: Int,
    openProgress: Float
): Int {
    val screenFont = panelFont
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
    EpiphyControlPanelScreen.computeOverviewLayerOffset(overviewParallaxX, overviewParallaxY, pWeight, 0.22f, layerBuf)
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
        SectorMod("perf", "epiphy_surface2d.panel.overview.mod.perf", "PERF", EpiphyControlPanelScreen.ovShowPerf, PanelTheme.ACCENT_ORANGE) {
            EpiphyControlPanelScreen.ovShowPerf = !EpiphyControlPanelScreen.ovShowPerf
        },
        SectorMod("env", "epiphy_surface2d.panel.overview.mod.env", "ENV", EpiphyControlPanelScreen.ovShowEnv, PanelTheme.ACCENT_SKY) {
            EpiphyControlPanelScreen.ovShowEnv = !EpiphyControlPanelScreen.ovShowEnv
        },
        SectorMod(
            "health",
            "epiphy_surface2d.panel.overview.mod.health",
            "HEALTH",
            EpiphyControlPanelScreen.ovShowHealth,
            if (failedChecks == 0) PanelTheme.STATE_OK else PanelTheme.STATE_DANGER,
            hasAlert = failedChecks > 0
        ) {
            EpiphyControlPanelScreen.ovShowHealth = !EpiphyControlPanelScreen.ovShowHealth
        },
        SectorMod("domains", "epiphy_surface2d.panel.overview.mod.domains", "DOMAINS", EpiphyControlPanelScreen.ovShowDomains, PanelTheme.TECH_NAVY) {
            EpiphyControlPanelScreen.ovShowDomains = !EpiphyControlPanelScreen.ovShowDomains
        },
        SectorMod("session", "epiphy_surface2d.panel.overview.mod.session", "SESSION", EpiphyControlPanelScreen.ovShowSession, PanelTheme.INK_CONSOLE) {
            EpiphyControlPanelScreen.ovShowSession = !EpiphyControlPanelScreen.ovShowSession
        },
        SectorMod("metrics", "epiphy_surface2d.panel.overview.mod.metrics", "METRICS", EpiphyControlPanelScreen.ovShowMetrics, PanelTheme.ACCENT_SKY) {
            EpiphyControlPanelScreen.ovShowMetrics = !EpiphyControlPanelScreen.ovShowMetrics
        }
    )

    // 为 6 个功能块各自采样平滑展开/折叠进度（0f..1f），消除开关时的突兀跳变
    val pMetrics = motion.toggleProgress("ov.card.metrics", EpiphyControlPanelScreen.ovShowMetrics)
    val pSession = motion.toggleProgress("ov.card.session", EpiphyControlPanelScreen.ovShowSession)
    val pEnv = motion.toggleProgress("ov.card.env", EpiphyControlPanelScreen.ovShowEnv)
    val pDomains = motion.toggleProgress("ov.card.domains", EpiphyControlPanelScreen.ovShowDomains)
    val pPerf = motion.toggleProgress("ov.card.perf", EpiphyControlPanelScreen.ovShowPerf)
    val pHealth = motion.toggleProgress("ov.card.health", EpiphyControlPanelScreen.ovShowHealth)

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
    EpiphyControlPanelScreen.computeOverviewLayerOffset(overviewParallaxX, overviewParallaxY, pWeight, 0.26f, layerBuf)
    val railCx = baseHubCx + layerBuf[0]
    val railCy = baseHubCy + layerBuf[1]

    EpiphyControlPanelScreen.computeOverviewLayerOffset(overviewParallaxX, overviewParallaxY, pWeight, 0.62f, layerBuf)
    val cardDx = layerBuf[0].roundToInt()
    val cardDy = layerBuf[1].roundToInt()

    EpiphyControlPanelScreen.computeOverviewLayerOffset(overviewParallaxX, overviewParallaxY, pWeight, 1.12f, layerBuf)
    val dialCx = baseHubCx + layerBuf[0]
    val dialCy = baseHubCy + layerBuf[1]

    EpiphyControlPanelScreen.computeOverviewLayerOffset(overviewParallaxX, overviewParallaxY, pWeight, 1.68f, layerBuf)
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
        EpiphyControlPanelScreen.hitTestAnnularSector(mouseX.toDouble(), mouseY.toDouble(), dialCx, dialCy, rInner, rOuter + 2.5f, sectors.size, -90.0, 4.0)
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
        val tangentRotDeg = EpiphyControlPanelScreen.computeSectorLabelAngleDeg(centerDeg)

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
        EpiphyControlPanelScreen.HitRegion(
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
            val allOpen = EpiphyControlPanelScreen.ovShowMetrics && EpiphyControlPanelScreen.ovShowPerf && EpiphyControlPanelScreen.ovShowSession && EpiphyControlPanelScreen.ovShowEnv && EpiphyControlPanelScreen.ovShowHealth && EpiphyControlPanelScreen.ovShowDomains
            if (allOpen) {
                EpiphyControlPanelScreen.ovShowMetrics = true
                EpiphyControlPanelScreen.ovShowPerf = true
                EpiphyControlPanelScreen.ovShowSession = true
                EpiphyControlPanelScreen.ovShowEnv = true
                EpiphyControlPanelScreen.ovShowHealth = false
                EpiphyControlPanelScreen.ovShowDomains = false
            } else {
                EpiphyControlPanelScreen.ovShowMetrics = true
                EpiphyControlPanelScreen.ovShowPerf = true
                EpiphyControlPanelScreen.ovShowSession = true
                EpiphyControlPanelScreen.ovShowEnv = true
                EpiphyControlPanelScreen.ovShowHealth = true
                EpiphyControlPanelScreen.ovShowDomains = true
            }
            true
        } else {
            val hitIdx = EpiphyControlPanelScreen.hitTestAnnularSector(clickMx, clickMy, dialCx, dialCy, rInner, rOuter + 2.5f, sectors.size, -90.0, 4.0)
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

private fun EpiphyControlPanelScreen.renderOverviewMetricsCard(
    g: GuiGraphics,
    x: Int,
    y: Int,
    w: Int,
    stats: List<dev.epiphy.api.panel.PanelOverviewStat>
) {
    val screenFont = panelFont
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

private fun EpiphyControlPanelScreen.renderOverviewPerfCard(
    g: GuiGraphics,
    x: Int,
    y: Int,
    w: Int,
    snap: OverviewRuntimeSampler.OverviewRuntimeSnapshot,
    mouseX: Int,
    mouseY: Int
) {
    val screenFont = panelFont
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
        registerHitRegion(EpiphyControlPanelScreen.HitRegion(winBtnX, y + 6, bw, 12, widgetId = "ov.win.$sec") {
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

private fun EpiphyControlPanelScreen.renderOverviewSessionCard(
    g: GuiGraphics,
    x: Int,
    y: Int,
    w: Int,
    snap: OverviewRuntimeSampler.OverviewRuntimeSnapshot,
    mouseX: Int,
    mouseY: Int
) {
    val screenFont = panelFont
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

private fun EpiphyControlPanelScreen.renderOverviewEnvCard(
    g: GuiGraphics,
    x: Int,
    y: Int,
    w: Int,
    snap: OverviewRuntimeSampler.OverviewRuntimeSnapshot
) {
    val screenFont = panelFont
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

private fun EpiphyControlPanelScreen.renderOverviewHealthCard(
    g: GuiGraphics,
    x: Int,
    y: Int,
    w: Int,
    healthRows: List<PanelHealthRow>,
    failedChecks: Int,
    mouseX: Int,
    mouseY: Int
) {
    val screenFont = panelFont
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
        registerHitRegion(EpiphyControlPanelScreen.HitRegion(x + 8, checkY - 1, w - 16, 13, rawTooltipText = "${hc.groupId}.${hc.checkName}\n${hc.detail}") {})
        checkY += 15
    }
}

private fun EpiphyControlPanelScreen.renderOverviewDomainsCard(
    g: GuiGraphics,
    x: Int,
    y: Int,
    w: Int,
    domains: List<dev.epiphy.api.panel.PanelDomainStatus>
) {
    val screenFont = panelFont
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

