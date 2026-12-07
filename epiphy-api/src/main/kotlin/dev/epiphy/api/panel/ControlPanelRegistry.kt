// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.panel

import dev.epiphy.api.bus.BusOperatingMode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 无宿主依赖的跨模块通用 GUI 基座注册表。
 *
 * 工作机制与已知边界：
 * - `epiphy-surface2d` 仅作为通用 GUI 渲染基座读取本注册表中的抽象契约；
 * - 各模块（`epiphy-core`、`epiphy-bus`、`epiphy-surface2d` 及后续扩展模块）在各自模块内部向本注册表写入自身的概览指标、
 *   配置分区、注入点本地化标签、节点拓扑图提供器与诊断遥测提供器，通过接口实现松耦合可选依赖；
 * - 已知边界：注册表仅维护当前 JVM 进程内的贡献器引用，不执行跨网络同步；当 [isWriteLocked] 为 `true`（`FAULT_QUARANTINED` 故障隔离态）时，基座强制禁止一切参数写回。
 */
object ControlPanelRegistry {

    private val sections = CopyOnWriteArrayList<PanelSectionContributor>()
    private val onboardingSteps = CopyOnWriteArrayList<PanelOnboardingStep>()
    private val overviewStats = CopyOnWriteArrayList<PanelOverviewStat>()
    private val domainStatuses = CopyOnWriteArrayList<PanelDomainStatus>()
    private val topologyContributors = CopyOnWriteArrayList<PanelTopologyContributor>()
    private val diagnosticsContributors = CopyOnWriteArrayList<PanelDiagnosticsContributor>()
    private val studioTargets = CopyOnWriteArrayList<StudioTargetDescriptor>()

    @Volatile
    private var cachedSortedSections: List<PanelSectionContributor> = emptyList()

    @Volatile
    private var cachedOnboardingSteps: List<PanelOnboardingStep> = emptyList()

    @Volatile
    private var cachedSortedOverviewStats: List<PanelOverviewStat> = emptyList()

    @Volatile
    private var cachedSortedDomainStatuses: List<PanelDomainStatus> = emptyList()

    @Volatile
    private var cachedSortedTopology: List<PanelTopologyContributor> = emptyList()

    @Volatile
    private var cachedSortedDiagnostics: List<PanelDiagnosticsContributor> = emptyList()

    @Volatile
    private var cachedSortedStudioTargets: List<StudioTargetDescriptor> = emptyList()

    private val targetPointTitleKeys = ConcurrentHashMap<String, String>()
    private val moduleShortLabelKeys = ConcurrentHashMap<String, String>()
    private val healthGroupLabelKeys = ConcurrentHashMap<String, String>()
    private val healthCheckLabelKeys = ConcurrentHashMap<String, String>()

    @Volatile
    private var managedHookLookup: ((String) -> List<PanelManagedHookEntry>)? = null

    @Volatile
    private var studioMediaHostSpi: StudioMediaHostSpi? = null

    fun registerSection(contributor: PanelSectionContributor) {
        require(contributor.sectionId.isNotBlank()) { "Panel sectionId must not be blank" }
        sections.removeIf { it.sectionId.equals(contributor.sectionId, ignoreCase = true) }
        sections.add(contributor)
        cachedSortedSections = sections.sortedWith(compareBy<PanelSectionContributor> { it.sortOrder }.thenBy { it.sectionId })
    }

    fun unregisterSection(sectionId: String): Boolean {
        val removed = sections.removeIf { it.sectionId.equals(sectionId.trim(), ignoreCase = true) }
        if (removed) {
            cachedSortedSections = sections.sortedWith(compareBy<PanelSectionContributor> { it.sortOrder }.thenBy { it.sectionId })
        }
        return removed
    }

    fun snapshotAllSectionsSorted(): List<PanelSectionContributor> = cachedSortedSections

    fun snapshotSectionsForMode(mode: BusOperatingMode): List<PanelSectionContributor> {
        val sorted = cachedSortedSections
        if (mode == BusOperatingMode.GOVERNED_CORE_BUS) {
            return sorted
        }
        return sorted.filter { it.modeRequirement == PanelModeRequirement.ANY }
    }

    fun registerOnboardingStep(step: PanelOnboardingStep) {
        require(step.stepId.isNotBlank()) { "Onboarding stepId must not be blank" }
        onboardingSteps.removeIf { it.stepId.equals(step.stepId, ignoreCase = true) }
        onboardingSteps.add(step)
        cachedOnboardingSteps = ArrayList(onboardingSteps)
    }

    fun clearOnboardingSteps() {
        onboardingSteps.clear()
        cachedOnboardingSteps = emptyList()
    }

    fun snapshotOnboardingSteps(): List<PanelOnboardingStep> = cachedOnboardingSteps

    fun registerOverviewStat(stat: PanelOverviewStat) {
        require(stat.statId.isNotBlank()) { "statId must not be blank" }
        overviewStats.removeIf { it.statId.equals(stat.statId, ignoreCase = true) }
        overviewStats.add(stat)
        cachedSortedOverviewStats = overviewStats.sortedWith(compareBy<PanelOverviewStat> { it.sortOrder }.thenBy { it.statId })
    }

    fun snapshotOverviewStatsSorted(): List<PanelOverviewStat> = cachedSortedOverviewStats

    fun registerDomainStatus(status: PanelDomainStatus) {
        require(status.domainId.isNotBlank()) { "domainId must not be blank" }
        domainStatuses.removeIf { it.domainId.equals(status.domainId, ignoreCase = true) }
        domainStatuses.add(status)
        cachedSortedDomainStatuses = domainStatuses.sortedWith(compareBy<PanelDomainStatus> { it.sortOrder }.thenBy { it.domainId })
    }

    fun snapshotDomainStatusesSorted(): List<PanelDomainStatus> = cachedSortedDomainStatuses

    fun registerTopologyContributor(contributor: PanelTopologyContributor) {
        require(contributor.providerId.isNotBlank()) { "Topology providerId must not be blank" }
        topologyContributors.removeIf { it.providerId.equals(contributor.providerId, ignoreCase = true) }
        topologyContributors.add(contributor)
        cachedSortedTopology = topologyContributors.sortedWith(
            compareBy<PanelTopologyContributor> { it.sortOrder }.thenBy { it.providerId }
        )
    }

    fun snapshotTopologyContributorsForMode(mode: BusOperatingMode): List<PanelTopologyContributor> {
        val sorted = cachedSortedTopology
        if (mode == BusOperatingMode.GOVERNED_CORE_BUS) {
            return sorted
        }
        return sorted.filter { it.modeRequirement == PanelModeRequirement.ANY }
    }

    fun registerDiagnosticsContributor(contributor: PanelDiagnosticsContributor) {
        require(contributor.contributorId.isNotBlank()) { "Diagnostics contributorId must not be blank" }
        diagnosticsContributors.removeIf { it.contributorId.equals(contributor.contributorId, ignoreCase = true) }
        diagnosticsContributors.add(contributor)
        cachedSortedDiagnostics = diagnosticsContributors.sortedWith(
            compareBy<PanelDiagnosticsContributor> { it.sortOrder }.thenBy { it.contributorId }
        )
    }

    fun snapshotDiagnosticsContributorsSorted(): List<PanelDiagnosticsContributor> = cachedSortedDiagnostics

    /**
     * 注册跨模块声明式能力编排与导出目标（Stage S3.5-C / S5 标准扩展口）。
     */
    fun registerStudioTarget(descriptor: StudioTargetDescriptor) {
        require(descriptor.targetId.isNotBlank()) { "Studio targetId must not be blank" }
        studioTargets.removeIf { it.targetId.equals(descriptor.targetId, ignoreCase = true) }
        studioTargets.add(descriptor)
        cachedSortedStudioTargets = studioTargets.sortedWith(
            compareBy<StudioTargetDescriptor> { it.sortOrder }.thenBy { it.targetId }
        )
    }

    fun snapshotStudioTargetsSorted(): List<StudioTargetDescriptor> = cachedSortedStudioTargets

    /**
     * 由拥有具体注入点的模块在各自模块内部登记其目标点的本地化标题键（禁止在 GUI 基座中硬编码其他模块的目标点名称）。
     */
    fun registerTargetPointTitleKey(targetPoint: String, titleKey: String) {
        val cleanTp = targetPoint.trim()
        val cleanKey = titleKey.trim()
        if (cleanTp.isNotEmpty() && cleanKey.isNotEmpty()) {
            targetPointTitleKeys[cleanTp] = cleanKey
        }
    }

    fun resolveTargetPointTitleKey(targetPoint: String): String? =
        targetPointTitleKeys[targetPoint.trim()]

    fun snapshotRegisteredTargetPoints(): List<String> =
        targetPointTitleKeys.keys.sorted()

    /**
     * 由各模块自身登记其 `moduleId` 对应的简短本地化显示键。
     */
    fun registerModuleShortLabelKey(moduleId: String, labelKey: String) {
        val cleanId = moduleId.trim()
        val cleanKey = labelKey.trim()
        if (cleanId.isNotEmpty() && cleanKey.isNotEmpty()) {
            moduleShortLabelKeys[cleanId] = cleanKey
        }
    }

    fun resolveModuleShortLabelKey(moduleId: String): String? =
        moduleShortLabelKeys[moduleId.trim()]

    /**
     * 由各模块自身登记其健康自检分组（`providerId`）与检查项（`groupId.checkName`）的本地化显示键。
     */
    fun registerHealthGroupLabelKey(groupId: String, labelKey: String) {
        val cleanGroup = groupId.trim()
        val cleanKey = labelKey.trim()
        if (cleanGroup.isNotEmpty() && cleanKey.isNotEmpty()) {
            healthGroupLabelKeys[cleanGroup] = cleanKey
        }
    }

    fun resolveHealthGroupLabelKey(groupId: String): String? =
        healthGroupLabelKeys[groupId.trim()]

    fun registerHealthCheckLabelKey(groupId: String, checkName: String, labelKey: String) {
        val cleanGroup = groupId.trim()
        val cleanCheck = checkName.trim()
        val cleanKey = labelKey.trim()
        if (cleanGroup.isNotEmpty() && cleanCheck.isNotEmpty() && cleanKey.isNotEmpty()) {
            healthCheckLabelKeys["$cleanGroup.$cleanCheck"] = cleanKey
        }
    }

    fun resolveHealthCheckLabelKey(groupId: String, checkName: String): String? =
        healthCheckLabelKeys["${groupId.trim()}.${checkName.trim()}"]

    fun registerManagedHookLookup(lookup: ((String) -> List<PanelManagedHookEntry>)?) {
        managedHookLookup = lookup
    }

    fun lookupManagedHooksForMixin(mixinClassName: String): List<PanelManagedHookEntry> {
        val fn = managedHookLookup ?: return emptyList()
        return runCatching { fn(mixinClassName) }.getOrDefault(emptyList())
    }

    fun registerStudioMediaHost(spi: StudioMediaHostSpi?) {
        studioMediaHostSpi = spi
    }

    fun studioMediaHost(): StudioMediaHostSpi? = studioMediaHostSpi

    fun isWriteLocked(mode: BusOperatingMode): Boolean =
        mode == BusOperatingMode.FAULT_QUARANTINED

    fun clearAllForTest() {
        sections.clear()
        onboardingSteps.clear()
        overviewStats.clear()
        domainStatuses.clear()
        topologyContributors.clear()
        diagnosticsContributors.clear()
        studioTargets.clear()
        cachedSortedSections = emptyList()
        cachedOnboardingSteps = emptyList()
        cachedSortedOverviewStats = emptyList()
        cachedSortedDomainStatuses = emptyList()
        cachedSortedTopology = emptyList()
        cachedSortedDiagnostics = emptyList()
        cachedSortedStudioTargets = emptyList()
        targetPointTitleKeys.clear()
        moduleShortLabelKeys.clear()
        healthGroupLabelKeys.clear()
        healthCheckLabelKeys.clear()
        managedHookLookup = null
        studioMediaHostSpi = null
    }
}
