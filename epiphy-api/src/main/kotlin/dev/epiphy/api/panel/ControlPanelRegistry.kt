// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.panel

import dev.epiphy.api.bus.BusOperatingMode
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 无宿主依赖的跨模块控制面板分区与新手引导注册表。
 *
 * 工作机制与已知边界：
 * - 任意模块可向本注册表登记 [PanelSectionContributor] 与 [PanelOnboardingStep]，无需反向依赖 `epiphy-surface2d`；
 * - [snapshotSectionsForMode] 根据传入的 [BusOperatingMode] 自动剔除不满足前置条件（如 `core-lite` 下的 `REQUIRE_GOVERNED_BUS`）的分区；
 * - 已知边界：注册表仅维护进程内描述符列表，不执行跨网络同步；当 [isWriteLocked] 为 `true`（`FAULT_QUARANTINED` 故障隔离态）时，上层视图必须禁止一切参数写回与动作触发。
 */
object ControlPanelRegistry {

    private val sections = CopyOnWriteArrayList<PanelSectionContributor>()
    private val onboardingSteps = CopyOnWriteArrayList<PanelOnboardingStep>()

    fun registerSection(contributor: PanelSectionContributor) {
        require(contributor.sectionId.isNotBlank()) { "Panel sectionId must not be blank" }
        sections.removeIf { it.sectionId.equals(contributor.sectionId, ignoreCase = true) }
        sections.add(contributor)
    }

    fun unregisterSection(sectionId: String): Boolean =
        sections.removeIf { it.sectionId.equals(sectionId.trim(), ignoreCase = true) }

    fun snapshotAllSectionsSorted(): List<PanelSectionContributor> =
        sections.sortedWith(compareBy<PanelSectionContributor> { it.sortOrder }.thenBy { it.sectionId })

    fun snapshotSectionsForMode(mode: BusOperatingMode): List<PanelSectionContributor> {
        val sorted = snapshotAllSectionsSorted()
        if (mode == BusOperatingMode.GOVERNED_CORE_BUS) {
            return sorted
        }
        return sorted.filter { it.modeRequirement == PanelModeRequirement.ANY }
    }

    fun registerOnboardingStep(step: PanelOnboardingStep) {
        require(step.stepId.isNotBlank()) { "Onboarding stepId must not be blank" }
        onboardingSteps.removeIf { it.stepId.equals(step.stepId, ignoreCase = true) }
        onboardingSteps.add(step)
    }

    fun clearOnboardingSteps() {
        onboardingSteps.clear()
    }

    fun snapshotOnboardingSteps(): List<PanelOnboardingStep> = ArrayList(onboardingSteps)

    /**
     * 判定在给定底座运行模式下控制面板是否处于强制只读锁定状态。
     */
    fun isWriteLocked(mode: BusOperatingMode): Boolean =
        mode == BusOperatingMode.FAULT_QUARANTINED

    fun clearAllForTest() {
        sections.clear()
        onboardingSteps.clear()
    }
}
