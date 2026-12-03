// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelOnboardingStep
import dev.epiphy.api.panel.PanelSectionContributor
import dev.epiphy.api.panel.PanelWorkspaceTab
import dev.epiphy.objectmodel.inspect.EomInspectionSnapshot
import dev.epiphy.objectmodel.runtime.EomFastGate
import dev.epiphy.surface2d.client.panel.ControlPanelViewModel
import dev.epiphy.surface2d.client.panel.PanelMotionController
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Properties

class ControlPanelViewModelTest {

    @BeforeEach
    fun setUp() {
        ControlPanelRegistry.clearAllForTest()
        EomFastGate.resetForTestOnly()
    }

    @AfterEach
    fun tearDown() {
        ControlPanelRegistry.clearAllForTest()
        EomFastGate.resetForTestOnly()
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
        ControlPanelRegistry.registerOnboardingStep(
            PanelOnboardingStep("s1", "01", "t1", "sum1", "det1", PanelWorkspaceTab.OVERVIEW_GUIDE)
        )
        ControlPanelRegistry.registerOnboardingStep(
            PanelOnboardingStep("s2", "02", "t2", "sum2", "det2", PanelWorkspaceTab.MODULE_CONTROLS, "surface2d")
        )

        var currentMode = BusOperatingMode.GOVERNED_CORE_BUS
        val vm = ControlPanelViewModel(modeProvider = { currentMode })
        vm.initializeSession()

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
    fun `EOM topology filtering, slot toggle and canonical V7 sandbox export work end-to-end`() {
        val props = Properties().apply {
            setProperty("owner", "test_addon")
            setProperty("programId", "demo_prog")
            setProperty("nodeId", "custom_hook")
            setProperty("unitId", "test_addon:demo_prog/custom_hook")
            setProperty("targetPoint", "test.custom.target")
            setProperty("mixinClass", "dev.epiphy.surface2d.mixin.client.DemoMixin")
            setProperty("sourceMethodName", "epiphy\$customHook")
        }
        val desc = EomFastGate.parseNodeDescriptorFromProperties(props)
        EomFastGate.registerNodeDescriptor(desc)

        val vm = ControlPanelViewModel(
            modeProvider = { BusOperatingMode.GOVERNED_CORE_BUS },
            eomSnapshotProvider = { EomInspectionSnapshot.captureLive() },
            mixinHostSnapshotProvider = {
                ControlPanelViewModel.MixinLiveTopologySnapshot(
                    totalConfigsCount = 5,
                    epiphyTargetsCount = 4,
                    foreignCoreHitsCount = 0,
                    targets = listOf(
                        ControlPanelViewModel.MixinTargetTopology(
                            targetClassName = "net.minecraft.client.gui.GuiGraphics",
                            shortClassName = "GuiGraphics",
                            appliedMixins = listOf(
                                ControlPanelViewModel.AppliedMixinEntry(
                                    configName = "epiphy_surface2d.mixins.json",
                                    mixinClassName = "dev.epiphy.surface2d.mixin.client.Surface2DGuiMixins\$GuiGraphicsMixin",
                                    priority = 1000,
                                    isEpiphyOwned = true
                                ),
                                ControlPanelViewModel.AppliedMixinEntry(
                                    configName = "modernui.mixins.json",
                                    mixinClassName = "icyllis.modernui.mc.mixin.MixinGuiGraphics",
                                    priority = 1100,
                                    isEpiphyOwned = false
                                )
                            ),
                            touchesEpiphy = true,
                            targetsProtectedCorePkg = false
                        )
                    )
                )
            }
        )
        vm.initializeSession(initialTab = PanelWorkspaceTab.EOM_TOPOLOGY)

        // 同时包含类路径中 epiphy-surface2d 自身真实的 @EomNode 目标点与本测试新增目标点
        assertTrue(vm.filteredEomTargets().size >= 2)
        vm.updateEomFilter("non_existent_target")
        assertTrue(vm.filteredEomTargets().isEmpty())
        vm.updateEomFilter("test.custom.target")
        assertEquals(1, vm.filteredEomTargets().size)
        assertEquals("test.custom.target", vm.currentSelectedEomTarget()?.targetPoint())
        assertTrue(vm.countNodesSharingSlot(desc.slotId) >= 1)

        // 切换至 Mixin 宿主共存拓扑视图并验证过滤与节点选中
        vm.updateEomFilter("")
        vm.switchTopologySubMode(ControlPanelViewModel.TopologySubMode.MIXIN_COEXISTENCE)
        assertEquals(1, vm.filteredMixinTargets().size)
        assertEquals("GuiGraphics", vm.currentSelectedMixinTarget()?.shortClassName)
        vm.selectMixinEntryIndex(1)
        assertEquals(1, vm.selectedMixinIndex)

        // 验证 FastGate 整数槽热旁路与重新启用
        assertTrue(EomFastGate.isSlotActive(desc.slotId))
        assertTrue(vm.toggleFastGateSlot(desc.slotId, true))
        assertFalse(EomFastGate.isSlotActive(desc.slotId))
        assertTrue(vm.toggleFastGateSlot(desc.slotId, false))
        assertTrue(EomFastGate.isSlotActive(desc.slotId))

        // 验证交互级动效控制器：方向性切页、聚焦脉冲、逐控件悬停与拨片插值推进（单帧 dt 上限 100ms，分多帧推进）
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

        // 验证沙盒 V7 导出格式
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
}
