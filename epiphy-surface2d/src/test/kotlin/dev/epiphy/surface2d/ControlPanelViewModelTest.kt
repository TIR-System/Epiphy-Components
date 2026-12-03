// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelDiagnosticsContributor
import dev.epiphy.api.panel.PanelHealthRow
import dev.epiphy.api.panel.PanelLatencyRow
import dev.epiphy.api.panel.PanelMetricTone
import dev.epiphy.api.panel.PanelModeRequirement
import dev.epiphy.api.panel.PanelOnboardingStep
import dev.epiphy.api.panel.PanelOverviewStat
import dev.epiphy.api.panel.PanelSectionContributor
import dev.epiphy.api.panel.PanelTopologyContributor
import dev.epiphy.api.panel.PanelTopologyEdge
import dev.epiphy.api.panel.PanelTopologyGraphView
import dev.epiphy.api.panel.PanelTopologyNode
import dev.epiphy.api.panel.PanelTopologyTargetEntry
import dev.epiphy.api.panel.PanelTopologyToggleControl
import dev.epiphy.api.panel.PanelWorkspaceTab
import dev.epiphy.surface2d.client.panel.ControlPanelViewModel
import dev.epiphy.surface2d.client.panel.PanelMotionController
import dev.epiphy.surface2d.client.panel.ScissorStack
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ControlPanelViewModelTest {

    @BeforeEach
    fun setUp() {
        ControlPanelRegistry.clearAllForTest()
    }

    @AfterEach
    fun tearDown() {
        ControlPanelRegistry.clearAllForTest()
    }

    @Test
    fun `onboarding guide steps navigate to target workspaces and respect quarantine write lock`() {
        var committed = 0
        ControlPanelRegistry.registerSection(object : PanelSectionContributor {
            override val sectionId: String = "surface2d"
            override val moduleId: String = "epiphy_surface2d"
            override val indexBadge: String = "S2D-01"
            override val sortOrder: Int = 100
            override val titleKey: String = "epiphy_surface2d.config.category"
            override val subtitleKey: String = "epiphy_surface2d.panel.card.s2d.sub"
            override fun loadDrafts() {}
            override fun resetDraftsToDefault() {}
            override fun buildControls(): List<PanelControlItem> = emptyList()
            override fun commitAndSave() { committed++ }
        })
        ControlPanelRegistry.registerOverviewStat(
            PanelOverviewStat(
                statId = "s2d.overlays",
                moduleId = "epiphy_surface2d",
                sortOrder = 30,
                labelKey = "epiphy_surface2d.panel.stat.overlays",
                valueSupplier = { "0" }
            )
        )
        ControlPanelRegistry.registerOnboardingStep(
            PanelOnboardingStep("s1", "01", "t1", "sum1", "det1", PanelWorkspaceTab.OVERVIEW_GUIDE)
        )
        ControlPanelRegistry.registerOnboardingStep(
            PanelOnboardingStep("s2", "02", "t2", "sum2", "det2", PanelWorkspaceTab.MODULE_CONTROLS, "surface2d")
        )

        var currentMode = BusOperatingMode.GOVERNED_CORE_BUS
        var topoRefreshCalls = 0
        ControlPanelRegistry.registerTopologyContributor(object : PanelTopologyContributor {
            override val providerId: String = "lazy_check_topo"
            override val moduleId: String = "epiphy"
            override val sortOrder: Int = 10
            override val tabLabelKey: String = "epiphy.panel.eom.tabTitle"
            override fun refreshSnapshot() { topoRefreshCalls++ }
            override fun listTargets(): List<PanelTopologyTargetEntry> = emptyList()
            override fun buildGraphView(targetId: String, selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView? = null
        })
        ControlPanelRegistry.registerHealthGroupLabelKey("core", "epiphy.panel.health.group.core")
        ControlPanelRegistry.registerHealthCheckLabelKey("core", "async_log_backpressure", "epiphy.panel.health.check.asyncLogBackpressure")

        val vm = ControlPanelViewModel(modeProvider = { currentMode })
        vm.initializeSession()

        // 打开默认 OVERVIEW_GUIDE 页时不应同步触发拓扑快照重扫描（防止 Num Lock 呼出卡顿）
        assertEquals(0, topoRefreshCalls)
        assertEquals("epiphy.panel.health.group.core", ControlPanelRegistry.resolveHealthGroupLabelKey("core"))
        assertEquals(
            "epiphy.panel.health.check.asyncLogBackpressure",
            ControlPanelRegistry.resolveHealthCheckLabelKey("core", "async_log_backpressure")
        )
        assertEquals(1, vm.overviewStats().size)
        assertEquals(PanelWorkspaceTab.OVERVIEW_GUIDE, vm.activeTab)
        assertEquals(0.5, vm.onboardingProgressRatio(), 1e-6)

        vm.stepOnboarding(1)
        assertEquals(1.0, vm.onboardingProgressRatio(), 1e-6)
        vm.jumpFromCurrentOnboardingStep()
        assertEquals(PanelWorkspaceTab.MODULE_CONTROLS, vm.activeTab)
        assertEquals("surface2d", vm.currentSection()?.sectionId)

        assertTrue(vm.markDraftMutated())
        assertTrue(vm.commitAllDrafts())
        assertEquals(1, committed)

        // 切入 FAULT_QUARANTINED 故障隔离态后，所有修改与保存必须被锁定拦截
        currentMode = BusOperatingMode.FAULT_QUARANTINED
        assertTrue(vm.isReadOnlyLocked)
        assertFalse(vm.markDraftMutated())
        assertFalse(vm.commitAllDrafts())
        assertEquals(1, committed)
    }

    @Test
    fun `pluggable SPI topology contributors, diagnostics and canonical V7 sandbox export work end-to-end`() {
        var slotActive = true
        var breakerResetCount = 0

        ControlPanelRegistry.registerTopologyContributor(object : PanelTopologyContributor {
            override val providerId: String = "mock_eom"
            override val moduleId: String = "epiphy"
            override val sortOrder: Int = 10
            override val tabLabelKey: String = "epiphy.panel.topo.tab.eom"
            override val modeRequirement: PanelModeRequirement = PanelModeRequirement.ANY
            override fun refreshSnapshot() {}
            override fun listTargets(): List<PanelTopologyTargetEntry> = listOf(
                PanelTopologyTargetEntry(
                    targetId = "minecraft.gui_graphics.inner_blit_plain",
                    titleKey = ControlPanelRegistry.resolveTargetPointTitleKey("minecraft.gui_graphics.inner_blit_plain"),
                    fallbackTitle = "inner_blit_plain",
                    subtitle = "gui_graphics.inner_blit_plain",
                    statusTone = if (slotActive) PanelMetricTone.HEALTHY_MINT else PanelMetricTone.WARNING_AMBER,
                    searchKeywords = listOf("epiphy_surface2d", "GuiGraphics")
                ),
                PanelTopologyTargetEntry(
                    targetId = "test.custom.target",
                    titleKey = null,
                    fallbackTitle = "custom_hook",
                    subtitle = "test.custom.target",
                    statusTone = PanelMetricTone.HEALTHY_MINT,
                    searchKeywords = listOf("test_addon")
                )
            )

            override fun buildGraphView(
                targetId: String,
                selectedNodeId: String?,
                writeLocked: Boolean
            ): PanelTopologyGraphView {
                val activeNode = selectedNodeId ?: "node_exec"
                return PanelTopologyGraphView(
                    canvasHeaderKey = "epiphy.panel.topo.canvas.eom",
                    totalColumns = 4,
                    nodes = listOf(
                        PanelTopologyNode(
                            nodeId = "node_hook",
                            columnIndex = 0,
                            primaryText = targetId,
                            secondaryText = "GuiGraphics",
                            tone = PanelMetricTone.NEUTRAL,
                            selected = activeNode == "node_hook"
                        ),
                        PanelTopologyNode(
                            nodeId = "node_exec",
                            columnIndex = 2,
                            primaryText = "inner_blit_plain",
                            secondaryText = "MODIFY",
                            tone = PanelMetricTone.HEALTHY_MINT,
                            selectable = true,
                            selected = activeNode == "node_exec"
                        )
                    ),
                    edges = listOf(PanelTopologyEdge("node_hook", "node_exec", PanelMetricTone.HEALTHY_MINT)),
                    inspectorPrimaryRaw = "epiphy_surface2d:gui_interception/inner_blit_plain",
                    inspectorSecondaryRaw = if (slotActive) "ACTIVE" else "BYPASSED",
                    inspectorToggle = if (writeLocked) null else PanelTopologyToggleControl(
                        controlId = "toggle_gate",
                        labelKey = "epiphy.panel.topo.btn.bypassGate",
                        active = slotActive
                    ) {
                        slotActive = !slotActive
                        PanelActionFeedback(true, "epiphy.panel.toast.slotToggled")
                    }
                )
            }
        })

        ControlPanelRegistry.registerTopologyContributor(object : PanelTopologyContributor {
            override val providerId: String = "mock_bus_mixin"
            override val moduleId: String = "epiphy_bus"
            override val sortOrder: Int = 20
            override val tabLabelKey: String = "epiphy_bus.panel.topo.tab.mixin"
            override val modeRequirement: PanelModeRequirement = PanelModeRequirement.REQUIRE_GOVERNED_BUS
            override fun refreshSnapshot() {}
            override fun listTargets(): List<PanelTopologyTargetEntry> = listOf(
                PanelTopologyTargetEntry(
                    targetId = "net.minecraft.client.gui.GuiGraphics",
                    titleKey = null,
                    fallbackTitle = "GuiGraphics",
                    subtitle = "Epiphy 1 · Foreign 1",
                    statusTone = PanelMetricTone.HEALTHY_MINT,
                    searchKeywords = listOf("modernui.mixins.json")
                )
            )
            override fun buildGraphView(targetId: String, selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView? = null
        })

        ControlPanelRegistry.registerDiagnosticsContributor(object : PanelDiagnosticsContributor {
            override val contributorId: String = "mock_diag"
            override val moduleId: String = "epiphy"
            override val sortOrder: Int = 10
            override fun captureLatencyRows(): List<PanelLatencyRow> = listOf(
                PanelLatencyRow("surface2d", "Surface2D HUD", 60L, 0.12, 0.25, 0.31)
            )
            override fun captureHealthRows(): List<PanelHealthRow> = listOf(
                PanelHealthRow("bus.mixin_audit", "bus", "mixin_audit_probe_non_empty", true, "ownBaselineTargets=4")
            )
            override fun resetCircuitBreakers() {
                breakerResetCount++
            }
        })

        var mode = BusOperatingMode.GOVERNED_CORE_BUS
        val vm = ControlPanelViewModel(modeProvider = { mode })
        vm.initializeSession(initialTab = PanelWorkspaceTab.EOM_TOPOLOGY)

        assertEquals(2, vm.activeTopologyProviders.size)
        assertEquals(2, vm.filteredTopologyTargets().size)

        vm.updateTopologyFilter("non_existent_target")
        assertTrue(vm.filteredTopologyTargets().isEmpty())

        vm.updateTopologyFilter("test.custom.target")
        assertEquals(1, vm.filteredTopologyTargets().size)
        assertEquals("test.custom.target", vm.selectedTopologyTargetId)

        vm.updateTopologyFilter("")
        val graph = vm.buildActiveTopologyGraph()
        assertNotNull(graph)
        val toggle = graph!!.inspectorToggle
        assertNotNull(toggle)
        val feedback = toggle!!.onToggle()
        assertTrue(feedback.ok)
        assertFalse(slotActive)

        // 切换至第二个受控总线拓扑提供器（Mixin 宿主共存视图）
        vm.selectTopologyProviderByIndex(1)
        assertEquals("mock_bus_mixin", vm.selectedTopologyProviderId)
        assertEquals(1, vm.filteredTopologyTargets().size)

        // 当切至无总线的 PASSTHROUGH_CORE_LITE 模式时，REQUIRE_GOVERNED_BUS 拓扑自动隐退，回退至通用拓扑
        mode = BusOperatingMode.PASSTHROUGH_CORE_LITE
        vm.refreshTopologyProviders()
        assertEquals(1, vm.activeTopologyProviders.size)
        assertEquals("mock_eom", vm.selectedTopologyProviderId)

        // 诊断聚合与熔断复位
        assertEquals(1, vm.collectAllLatencyRows().size)
        assertEquals(1, vm.collectAllHealthRows().size)
        vm.resetAllRegisteredCircuitBreakers()
        assertEquals(1, breakerResetCount)

        // 交互动效推进与 V7 规范化导出
        val motion = PanelMotionController()
        motion.triggerScreenEntrance()
        motion.triggerTabTransition(direction = 1)
        motion.triggerGuidedFocus("controls.card")
        motion.stepFrame(1_000_000_000L, 120.0, 68.0, 0.0, toastVisible = true, inspectorVisible = true)
        val initialHover = motion.widgetHover("btn.save", true)
        val initialToggle = motion.toggleProgress("s2d.enable", true)
        for (stepIdx in 1..4) {
            motion.stepFrame(1_000_000_000L + stepIdx * 80_000_000L, 120.0, 68.0, 0.0, toastVisible = true, inspectorVisible = true)
        }
        assertTrue(motion.widgetHover("btn.save", true) >= initialHover)
        assertTrue(motion.toggleProgress("s2d.enable", true) >= initialToggle)
        assertTrue(motion.currentScreenOpen() > 0.9f)

        vm.updateSandboxScale(1.4)
        vm.updateSandboxAngle(-12.0)
        val cmd = vm.exportSandboxFlatCommand()
        assertTrue(cmd.startsWith("/epiphy surface2d self &6[EPIPHY-2D]|&7ORBITAL_TELEMETRY"))
        assertTrue(cmd.contains("scale=1.4"))
        assertTrue(cmd.contains("angle=-12"))

        val json = vm.exportSandboxStepJson()
        assertTrue(json.contains("\"on\": \"surface2d.hud\""))
        assertTrue(json.contains("\"-12 deg\""))
    }

    @Test
    fun `scissor stack converts x y width height to inclusive-exclusive bounds and intersects nested viewports`() {
        val stack = ScissorStack()
        // 外层工作区视口：(x=16, y=44, width=668, height=312) -> [16, 44, 684, 356]
        assertTrue(stack.pushRect(null, 16, 44, 668, 312))
        assertArrayEquals(intArrayOf(16, 44, 684, 356), stack.peekBoundsForTest())

        // 内层右侧拓扑画布：(x=204, y=76, width=470, height=210) -> [204, 76, 674, 286]，绝不可误截断在 x1=470
        assertTrue(stack.pushRect(null, 204, 76, 470, 210))
        assertArrayEquals(intArrayOf(204, 76, 674, 286), stack.peekBoundsForTest())

        // 超出父视口右下角的子框自动与父视口求交集裁剪：[500, 200, 674, 286]
        assertTrue(stack.pushRect(null, 500, 200, 300, 200))
        assertArrayEquals(intArrayOf(500, 200, 674, 286), stack.peekBoundsForTest())

        // 完全落在父视口外的子框求交后面积为 0，返回 false，但仍保持栈深度配对
        assertFalse(stack.pushRect(null, 700, 300, 80, 40))
        assertEquals(4, stack.currentDepth())

        stack.pop(null)
        stack.pop(null)
        assertArrayEquals(intArrayOf(204, 76, 674, 286), stack.peekBoundsForTest())

        // 验证滚动视口热区裁剪：滚出顶栏上方的按钮被完全丢弃，半露在顶边的控件仅保留可见交集
        val clipped = IntArray(4)
        assertFalse(stack.clipRectToActive(210, 20, 80, 30, clipped))
        assertTrue(stack.clipRectToActive(210, 60, 80, 30, clipped))
        assertArrayEquals(intArrayOf(210, 76, 80, 14), clipped)

        stack.resetAll(null)
        assertEquals(0, stack.currentDepth())
    }
}
