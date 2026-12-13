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
import dev.epiphy.api.panel.PanelTopologyPivotLink
import dev.epiphy.api.panel.PanelTopologyTargetEntry
import dev.epiphy.api.panel.PanelTopologyToggleControl
import dev.epiphy.api.panel.PanelTopologyViewMode
import dev.epiphy.api.panel.PanelWorkspaceTab
import dev.epiphy.surface2d.client.panel.ControlPanelViewModel
import dev.epiphy.surface2d.client.panel.GraphCamera2D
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
    fun `a snapshot published during graph construction invalidates that graph`() {
        var version = 1
        ControlPanelRegistry.registerTopologyContributor(object : PanelTopologyContributor {
            override val providerId = "version_test"
            override val moduleId = "test"
            override val tabLabelKey = "test.title"
            override val sortOrder = 100
            override fun refreshSnapshot() {}
            override fun snapshotVersion(): Int = version
            override fun listTargets(): List<PanelTopologyTargetEntry> = emptyList()
            override fun buildGraphView(targetId: String, selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView? = null
            override fun buildGlobalGraphView(selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView {
                val capturedVersion = version
                version = 2
                return PanelTopologyGraphView(
                    canvasHeaderKey = "snapshot-$capturedVersion",
                    totalColumns = 1,
                    nodes = emptyList(),
                    edges = emptyList()
                )
            }
        })
        val vm = ControlPanelViewModel { BusOperatingMode.GOVERNED_CORE_BUS }
        vm.initializeSession()
        vm.setTopologyViewMode(PanelTopologyViewMode.GLOBAL_GRAPH)
        assertEquals("snapshot-1", vm.buildActiveTopologyGraph()?.canvasHeaderKey)
        assertEquals("snapshot-2", vm.buildActiveTopologyGraph()?.canvasHeaderKey)
    }

    @Test
    fun `failed settings commit preserves the draft and reports failure`() {
        var shouldFailWorldOpsDisk = true
        var coreInMemorySynced = false
        var coreDiskPersisted = 0
        var worldOpsInMemorySynced = false
        var worldOpsDiskPersisted = 0

        ControlPanelRegistry.registerSection(object : PanelSectionContributor {
            override val sectionId = "core_debug"
            override val moduleId = "epiphy"
            override val indexBadge = "01"
            override val sortOrder = 100
            override val titleKey = "core.title"
            override val subtitleKey = "core.subtitle"
            override fun loadDrafts() {}
            override fun resetDraftsToDefault() {}
            override fun buildControls(): List<PanelControlItem> = emptyList()
            override fun commitAndSave() {
                coreInMemorySynced = true
                coreDiskPersisted++
            }
        })
        ControlPanelRegistry.registerSection(object : PanelSectionContributor {
            override val sectionId = "worldops"
            override val moduleId = "epiphy_worldops"
            override val indexBadge = "02"
            override val sortOrder = 200
            override val titleKey = "wop.title"
            override val subtitleKey = "wop.subtitle"
            override fun loadDrafts() {}
            override fun resetDraftsToDefault() {}
            override fun buildControls(): List<PanelControlItem> = emptyList()
            override fun commitAndSave() {
                // 模拟 Config.saveAndSync() 先热同步内存镜像、再落盘时遇到磁盘 I/O 失败
                worldOpsInMemorySynced = true
                check(!shouldFailWorldOpsDisk) { "Read-only config file worldops-common.toml" }
                worldOpsDiskPersisted++
            }
        })

        val vm = ControlPanelViewModel { BusOperatingMode.GOVERNED_CORE_BUS }
        vm.initializeSession()
        assertTrue(vm.markDraftMutated())

        // P1-06: 单模块落盘失败时，内存运行态已应用，但必须保留未保存草稿状态、准确报告部分成功 (1/2) 与诊断原因
        assertFalse(vm.commitAllDrafts())
        assertTrue(coreInMemorySynced)
        assertTrue(worldOpsInMemorySynced)
        assertEquals(1, coreDiskPersisted)
        assertEquals(0, worldOpsDiskPersisted)
        assertTrue(vm.hasUnsavedDrafts)
        assertEquals(listOf("worldops"), vm.failedSaveSectionIds)
        assertEquals(1, vm.lastSavedSectionCount)
        assertEquals("epiphy_surface2d.panel.toast.savePartialFailed", vm.activeToast?.messageKey)
        assertEquals(listOf(1, 2, "worldops"), vm.activeToast?.args)
        assertTrue(vm.lastSaveSummary?.failureReasons?.get("worldops")?.contains("worldops-common.toml") == true)

        // 恢复磁盘可写后点击重试 -> 清空失败列表与未保存状态，报告重试完成
        shouldFailWorldOpsDisk = false
        assertTrue(vm.commitAllDrafts())
        assertFalse(vm.hasUnsavedDrafts)
        assertTrue(vm.failedSaveSectionIds.isEmpty())
        assertEquals(1, worldOpsDiskPersisted)
        assertEquals("epiphy_surface2d.panel.toast.saveRetrySucceeded", vm.activeToast?.messageKey)
    }

    @Test
    fun `S03 - dangerous actions require two-step confirmation with scope prompt and abort mutates zero state`() {
        val vm = ControlPanelViewModel { BusOperatingMode.GOVERNED_CORE_BUS }
        vm.initializeSession()

        var activeJobs = 5
        var invocations = 0

        // 1. 首次触发危险动作：仅挂起确认提示并上报影响范围与数量，零副作用
        val executedFirst = vm.triggerOrConfirmAction(
            actionId = "worldops.cancel_all",
            dangerous = true,
            confirmPromptSupplier = {
                PanelActionFeedback(true, "epiphy_worldops.panel.action.cancelAllConfirm", listOf(activeJobs))
            },
            nowMs = 1_000L
        ) {
            invocations++
            activeJobs = 0
            PanelActionFeedback(true, "epiphy_worldops.panel.action.cancelAllQueued", listOf(5))
        }
        assertFalse(executedFirst)
        assertEquals(0, invocations)
        assertEquals(5, activeJobs)
        assertEquals("worldops.cancel_all", vm.pendingDangerousAction?.actionId)
        assertEquals(listOf(5), vm.pendingDangerousAction?.promptArgs)

        // 2. 用户放弃确认：清除待确认状态，零状态变更
        assertTrue(vm.cancelDangerousConfirmation(nowMs = 1_500L))
        assertEquals(null, vm.pendingDangerousAction)
        assertEquals(0, invocations)
        assertEquals(5, activeJobs)
        assertEquals("epiphy_surface2d.panel.toast.confirmCancelled", vm.activeToast?.messageKey)

        // 3. 重新点击并二次确认：真正执行动作并反馈已投递/完成
        assertFalse(
            vm.triggerOrConfirmAction(
                actionId = "worldops.cancel_all",
                dangerous = true,
                confirmPromptSupplier = { PanelActionFeedback(true, "epiphy_worldops.panel.action.cancelAllConfirm", listOf(activeJobs)) },
                nowMs = 2_000L
            ) {
                invocations++
                activeJobs = 0
                PanelActionFeedback(true, "epiphy_worldops.panel.action.cancelAllDone", listOf(5))
            }
        )
        assertTrue(
            vm.triggerOrConfirmAction(
                actionId = "worldops.cancel_all",
                dangerous = true,
                nowMs = 3_000L
            ) {
                invocations++
                val cancelled = activeJobs
                activeJobs = 0
                PanelActionFeedback(true, "epiphy_worldops.panel.action.cancelAllDone", listOf(cancelled))
            }
        )
        assertEquals(1, invocations)
        assertEquals(0, activeJobs)
        assertEquals(null, vm.pendingDangerousAction)
        assertEquals("epiphy_worldops.panel.action.cancelAllDone", vm.activeToast?.messageKey)
        assertEquals(listOf(5), vm.activeToast?.args)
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

    @Test
    fun `four-view topology switching, pivot cross-navigation, history stack and camera work end-to-end`() {
        ControlPanelRegistry.registerTopologyContributor(object : PanelTopologyContributor {
            override val providerId: String = "mock_eom_chain"
            override val moduleId: String = "epiphy"
            override val sortOrder: Int = 10
            override val tabLabelKey: String = "epiphy.panel.topo.tab.eom"
            override fun refreshSnapshot() {}
            override fun listTargets(): List<PanelTopologyTargetEntry> = listOf(
                PanelTopologyTargetEntry(
                    targetId = "minecraft.gui_graphics.inner_blit_plain",
                    titleKey = null,
                    fallbackTitle = "inner_blit_plain",
                    subtitle = "gui_graphics",
                    statusTone = PanelMetricTone.HEALTHY_MINT,
                    ownerModId = "epiphy_surface2d",
                    ownerModLabel = "epiphy_surface2d",
                    slotSummary = "SLOT #1 · ACTIVE"
                ),
                PanelTopologyTargetEntry(
                    targetId = "minecraft.item_renderer.base_model",
                    titleKey = null,
                    fallbackTitle = "base_model",
                    subtitle = "item_renderer",
                    statusTone = PanelMetricTone.HEALTHY_MINT,
                    ownerModId = "epiphy_fx3d",
                    ownerModLabel = "epiphy_fx3d",
                    slotSummary = "SLOT #3 · ACTIVE"
                )
            )

            override fun buildGlobalGraphView(selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView =
                PanelTopologyGraphView(
                    canvasHeaderKey = "epiphy.panel.eom.globalHeader",
                    totalColumns = 3,
                    nodes = listOf(
                        PanelTopologyNode(
                            nodeId = "mod:epiphy_surface2d",
                            columnIndex = 0,
                            primaryText = "epiphy_surface2d",
                            secondaryText = "",
                            tone = PanelMetricTone.ACCENT_CYAN,
                            doubleClickPivot = PanelTopologyPivotLink(
                                targetProviderId = "mock_eom_chain",
                                targetViewMode = PanelTopologyViewMode.MOD_FOOTPRINT,
                                targetEntityId = "epiphy_surface2d",
                                labelKey = "epiphy.panel.eom.pivotModFootprint"
                            )
                        )
                    ),
                    edges = emptyList(),
                    interactiveCamera = true
                )

            override fun buildGraphView(targetId: String, selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView =
                PanelTopologyGraphView(
                    canvasHeaderKey = "epiphy.panel.eom.chainHeader",
                    totalColumns = 4,
                    nodes = listOf(
                        PanelTopologyNode(
                            nodeId = "host:$targetId",
                            columnIndex = 0,
                            primaryText = targetId,
                            secondaryText = "",
                            tone = PanelMetricTone.NEUTRAL
                        )
                    ),
                    edges = emptyList(),
                    inspectorPivots = listOf(
                        PanelTopologyPivotLink(
                            targetProviderId = "mock_bus_coex",
                            targetViewMode = PanelTopologyViewMode.MOD_FOOTPRINT,
                            targetEntityId = "modernui",
                            labelKey = "epiphy_bus.panel.mixin.pivotModFootprint"
                        )
                    )
                )

            override fun buildModFootprintView(modId: String, selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView =
                PanelTopologyGraphView(
                    canvasHeaderKey = "epiphy.panel.eom.modFootprintHeader",
                    totalColumns = 3,
                    nodes = listOf(
                        PanelTopologyNode(
                            nodeId = "mod_profile:$modId",
                            columnIndex = 0,
                            primaryText = modId,
                            secondaryText = "",
                            tone = PanelMetricTone.ACCENT_CYAN
                        )
                    ),
                    edges = emptyList()
                )
        })

        ControlPanelRegistry.registerTopologyContributor(object : PanelTopologyContributor {
            override val providerId: String = "mock_bus_coex"
            override val moduleId: String = "epiphy_bus"
            override val sortOrder: Int = 20
            override val tabLabelKey: String = "epiphy_bus.panel.mixin.tabTitle"
            override fun refreshSnapshot() {}
            override fun listTargets(): List<PanelTopologyTargetEntry> = emptyList()
            override fun buildGraphView(targetId: String, selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView? = null
            override fun buildModFootprintView(modId: String, selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView =
                PanelTopologyGraphView(
                    canvasHeaderKey = "epiphy_bus.panel.mixin.modFootprintHeader",
                    totalColumns = 3,
                    nodes = listOf(
                        PanelTopologyNode(
                            nodeId = "bus_mod:$modId",
                            columnIndex = 0,
                            primaryText = modId,
                            secondaryText = "",
                            tone = PanelMetricTone.WARNING_AMBER
                        )
                    ),
                    edges = emptyList()
                )
        })

        val vm = ControlPanelViewModel(modeProvider = { BusOperatingMode.GOVERNED_CORE_BUS })
        vm.initializeSession(initialTab = PanelWorkspaceTab.EOM_TOPOLOGY)

        assertEquals(PanelTopologyViewMode.GLOBAL_GRAPH, vm.topologyViewMode)
        val globalGraph = vm.buildActiveTopologyGraph()
        assertNotNull(globalGraph)
        assertTrue(globalGraph!!.interactiveCamera)
        assertEquals("epiphy.panel.eom.globalHeader", globalGraph.canvasHeaderKey)

        // 切至清单列表 -> 下钻单点聚焦链 -> 跨提供器跳至外部 Mod 足迹 -> 逐级回退历史栈
        vm.setTopologyViewMode(PanelTopologyViewMode.LIST_LEDGER)
        assertEquals(PanelTopologyViewMode.LIST_LEDGER, vm.topologyViewMode)
        assertTrue(vm.canNavigateBack())

        vm.openFocusedTarget("minecraft.item_renderer.base_model")
        assertEquals(PanelTopologyViewMode.FOCUSED_CHAIN, vm.topologyViewMode)
        assertEquals("minecraft.item_renderer.base_model", vm.selectedTopologyTargetId)

        val chainGraph = vm.buildActiveTopologyGraph()
        assertNotNull(chainGraph)
        val crossPivot = chainGraph!!.inspectorPivots.first()
        vm.navigateToPivot(crossPivot)
        assertEquals("mock_bus_coex", vm.selectedTopologyProviderId)
        assertEquals(PanelTopologyViewMode.MOD_FOOTPRINT, vm.topologyViewMode)
        assertEquals("modernui", vm.selectedTopologyModId)
        assertEquals("epiphy_bus.panel.mixin.modFootprintHeader", vm.buildActiveTopologyGraph()?.canvasHeaderKey)

        assertTrue(vm.navigateBack())
        assertEquals("mock_eom_chain", vm.selectedTopologyProviderId)
        assertEquals(PanelTopologyViewMode.FOCUSED_CHAIN, vm.topologyViewMode)
        assertEquals("minecraft.item_renderer.base_model", vm.selectedTopologyTargetId)

        assertTrue(vm.navigateBack())
        assertEquals(PanelTopologyViewMode.LIST_LEDGER, vm.topologyViewMode)

        // 验证 GraphCamera2D 平移、缩放钳制与阻尼推进
        val camera = GraphCamera2D()
        camera.panBy(40f, -20f)
        camera.zoomAt(100f, 80f, +10f)
        for (i in 0 until 20) {
            camera.step(0.05f)
        }
        assertTrue(camera.zoom in 0.30f..2.60f)
        assertTrue(camera.zoom > 1.0f)
        camera.dragNodeBy("mod:epiphy_surface2d", 36f, -18f)
        assertTrue(camera.hasCustomNodeOffsets())
        camera.hideNode("mod:epiphy_surface2d")
        assertTrue(camera.isNodeHidden("mod:epiphy_surface2d"))
        assertEquals(1, camera.hiddenCount())
        camera.reset()
        assertFalse(camera.hasCustomNodeOffsets())
        assertEquals(0, camera.hiddenCount())
        for (i in 0 until 25) {
            camera.step(0.05f)
        }
        assertEquals(1.0f, camera.zoom, 0.02f)

        // 验证完整淡入/淡出关闭动效与交错位移
        val motion = PanelMotionController()
        motion.triggerScreenEntrance()
        assertTrue(motion.cardStaggerOffsetY(2) >= motion.cardStaggerOffsetY(0))
        motion.stepFrame(1_000_000_000L, 0.0, 0.0, 0.0, toastVisible = false, inspectorVisible = false)
        for (stepIdx in 1..8) {
            motion.stepFrame(1_000_000_000L + stepIdx * 60_000_000L, 0.0, 0.0, 0.0, toastVisible = false, inspectorVisible = false)
        }
        assertTrue(motion.currentScreenOpen() > 0.95f)
        assertFalse(motion.isClosing)

        motion.triggerScreenExit()
        assertTrue(motion.isClosing)
        assertFalse(motion.isExitFinished())
        for (stepIdx in 1..8) {
            motion.stepFrame(1_480_000_000L + stepIdx * 60_000_000L, 0.0, 0.0, 0.0, toastVisible = false, inspectorVisible = false)
        }
        assertTrue(motion.isExitFinished())
        assertTrue(motion.currentScreenOpen() <= 0.03f)
    }

    @Test
    fun `pass-through button wipe exits rightward, idle channels GC cleanly and camera auto-fits tall bounds`() {
        val motion = PanelMotionController()
        val span = FloatArray(2)
        var t = 1_000_000_000L

        // 1. 悬停进入：从左向右 [0, right] 推进
        repeat(8) {
            t += 35_000_000L
            motion.stepFrame(t, 0.0, 0.0, 0.0, toastVisible = false)
            motion.computePassThroughWipe("btn.demo", hovered = true, span)
        }
        assertEquals(0.0f, span[0], 0.001f)
        assertTrue(span[1] > 0.90f, "Right edge should approach 1.0 on hover enter, got ${span[1]}")

        // 2. 穿出式退场：移开鼠标后，左边缘向右追赶（> 0），右边缘维持在右端（不原路倒放）
        t += 35_000_000L
        motion.stepFrame(t, 0.0, 0.0, 0.0, toastVisible = false)
        motion.computePassThroughWipe("btn.demo", hovered = false, span)
        assertTrue(span[0] > 0.05f, "Pass-through exit must advance left edge rightward, got ${span[0]}")
        assertEquals(1.0f, span[1], 0.02f)

        // 3. 动态通道自动回收：创建临时节点悬停通道后闲置超过 2.5s 并推进 >=120 帧后自动清理
        for (i in 0 until 20) {
            motion.widgetHover("topo.n.temp_$i", hovered = false)
        }
        val beforePruneCount = motion.tracks.channelCount()
        assertTrue(beforePruneCount >= 25)
        repeat(130) {
            t += 30_000_000L
            motion.stepFrame(t, 0.0, 0.0, 0.0, toastVisible = false)
        }
        assertTrue(motion.tracks.channelCount() < beforePruneCount, "Idle dynamic channels should be garbage-collected")

        // 4. 超高图自适应缩放可读下限保底（>= 0.45f，避免缩成不可辨识的细竖柱）与显式恢复节点
        val cam = GraphCamera2D()
        cam.updateContentFit(minLocalX = 12f, minLocalY = -600f, maxLocalX = 380f, maxLocalY = 800f, canvasW = 420, canvasH = 260)
        assertTrue(cam.zoom in 0.44f..0.55f, "Auto-fit on tall graph must clamp to readable floor (>=0.45f), got ${cam.zoom}")
        cam.hideNode("mxmod:some_mod")
        assertTrue(cam.isNodeHidden("mxmod:some_mod"))
        cam.pinNode("some_mod")
        assertFalse(cam.isNodeHidden("mxmod:some_mod"))
    }
    @Test
    fun `overview retains every low degree node and does not invalidate layout on camera movement`() {
        val origins = (1..58).map { PanelTopologyNode(nodeId = "origin-$it", columnIndex = 0, rowOrder = it, primaryText = "Origin $it", secondaryText = "") }
        val destination = PanelTopologyNode(nodeId = "destination", columnIndex = 1, rowOrder = 0, primaryText = "Destination", secondaryText = "")
        val links = origins.map { PanelTopologyEdge(fromNodeId = it.nodeId, toNodeId = destination.nodeId) }
        val graph = PanelTopologyGraphView(
            canvasHeaderKey = "panel.test",
            totalColumns = 2,
            nodes = origins + destination,
            edges = links,
            interactiveCamera = true
        )
        val camera = GraphCamera2D()
        val renderer = dev.epiphy.surface2d.client.panel.TopologyGraphRenderer
        val before = renderer.resolvePreparedTopology(graph, 2, camera)
        assertEquals(graph.nodes.map { it.nodeId }.toSet(), before.orderedNodesByCol.asList().flatten().map { it.nodeId }.toSet())
        assertEquals(links.toSet(), before.effectiveEdges.toSet())

        camera.panBy(10f, 5f)
        assertTrue(before === renderer.resolvePreparedTopology(graph, 2, camera))
        val changed = graph.copy(nodes = graph.nodes.map { if (it.nodeId == "origin-2") it.copy(primaryText = "Updated") else it })
        val refreshed = renderer.resolvePreparedTopology(changed, 2, camera)
        assertTrue(before !== refreshed)
        assertEquals("Updated", refreshed.orderedNodesByCol.asList().flatten().single { it.nodeId == "origin-2" }.primaryText)

        camera.hideNode("origin-2")
        val hidden = renderer.resolvePreparedTopology(changed, 2, camera)
        assertFalse(hidden.effectiveEdges.any { it.fromNodeId == "origin-2" })
        camera.snapReset()
        val restored = renderer.resolvePreparedTopology(changed, 2, camera)
        assertEquals(links.toSet(), restored.effectiveEdges.toSet())
        assertEquals(graph.nodes.size, restored.orderedNodesByCol.sumOf { it.size })
    }

}
