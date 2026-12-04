// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelDiagnosticsContributor
import dev.epiphy.api.panel.PanelDomainStatus
import dev.epiphy.api.panel.PanelHealthRow
import dev.epiphy.api.panel.PanelLatencyRow
import dev.epiphy.api.panel.PanelOnboardingStep
import dev.epiphy.api.panel.PanelOverviewStat
import dev.epiphy.api.panel.PanelSectionContributor
import dev.epiphy.api.panel.PanelTopologyContributor
import dev.epiphy.api.panel.PanelTopologyGraphView
import dev.epiphy.api.panel.PanelTopologyPivotLink
import dev.epiphy.api.panel.PanelTopologyTargetEntry
import dev.epiphy.api.panel.PanelTopologyViewMode
import dev.epiphy.api.panel.PanelWorkspaceTab
import dev.epiphy.api.v7.V7CanonicalExporter
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.api.v7.V7UnitContext
import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.PI

/**
 * 通用 GUI 控制面板无头视图状态机（纯基座实现：完全面向 `:epiphy-api` 的 [ControlPanelRegistry] 契约读取各模块贡献项，
 * 零直接耦合 EOM、Mixin 或其他业务模块内部类，支持纯 JUnit 环境无头验证）。
 *
 * 工作机制与已知边界：
 * 1. 统一协调四大工作区（[PanelWorkspaceTab]）、已注册概览统计、模块配置分区草稿脏状态、可插拔 [PanelTopologyContributor]
 *    四视图模式（清单列表 / 整体结构全景 / 单点聚焦链 / Mod 改动足迹）与 IDE 式面包屑导航历史栈；
 * 2. 严格执行 [BusOperatingMode.FAULT_QUARANTINED] 故障只读锁：当底座处于隔离态时，拒绝一切草稿写回与拓扑开关变更；
 * 3. 已知边界：本状态机仅管理当前打开会话内的草稿与选区状态，导航历史栈上限保留最近 24 条记录。
 */
class ControlPanelViewModel(
    private val modeProvider: () -> BusOperatingMode = {
        ControlBusHolder.currentOrNull()?.mode ?: BusOperatingMode.PASSTHROUGH_CORE_LITE
    }
) {

    data class TopologyNavFrame(
        val providerId: String,
        val viewMode: PanelTopologyViewMode,
        val targetId: String?,
        val modId: String?,
        val nodeId: String?
    )

    var activeTab: PanelWorkspaceTab = PanelWorkspaceTab.OVERVIEW_GUIDE
        private set

    var onboardingIndex: Int = 0
        private set

    var activeSections: List<PanelSectionContributor> = emptyList()
        private set

    var selectedSectionId: String? = null
        private set

    var hasUnsavedDrafts: Boolean = false
        private set

    var activeTopologyProviders: List<PanelTopologyContributor> = emptyList()
        private set

    var selectedTopologyProviderId: String? = null
        private set

    var topologyViewMode: PanelTopologyViewMode = PanelTopologyViewMode.GLOBAL_GRAPH
        private set

    var topologyFilterQuery: String = ""
        private set

    var selectedTopologyTargetId: String? = null
        private set

    var selectedTopologyModId: String? = null
        private set

    var selectedTopologyNodeId: String? = null
        private set

    private val topologyHistory = ArrayDeque<TopologyNavFrame>(24)
    private var topologyRevision: Int = 0
    private var cachedTargetsKey: String = ""
    private var cachedTargetsList: List<PanelTopologyTargetEntry> = emptyList()
    private var cachedGraphKey: String = ""
    private var cachedGraphView: PanelTopologyGraphView? = null

    // --- Surface2D 模块实时动效预览台参数 ---
    var sandboxPresetIndex: Int = 0
        private set
    var sandboxScale: Double = 1.15
        private set
    var sandboxAngleDeg: Double = 0.0
        private set
    var sandboxShakeMode: String = "decay"
        private set
    var sandboxStayMs: Int = 3600
        private set
    var sandboxTypewriter: Boolean = true
        private set

    data class ToastBanner(
        val ok: Boolean,
        val messageKey: String,
        val args: List<Any>,
        val createdAtMs: Long
    )

    var activeToast: ToastBanner? = null
        private set

    val operatingMode: BusOperatingMode
        get() = modeProvider()

    val isReadOnlyLocked: Boolean
        get() = ControlPanelRegistry.isWriteLocked(operatingMode)

    fun initializeSession(initialFocusSectionId: String? = null, initialTab: PanelWorkspaceTab? = null) {
        val mode = operatingMode
        activeSections = ControlPanelRegistry.snapshotSectionsForMode(mode)
        for (sec in activeSections) {
            runCatching { sec.loadDrafts() }
        }
        hasUnsavedDrafts = false

        val matchedFocus = initialFocusSectionId?.trim()?.takeIf { id ->
            id.isNotEmpty() && activeSections.any { it.sectionId.equals(id, ignoreCase = true) }
        }
        selectedSectionId = matchedFocus ?: activeSections.firstOrNull()?.sectionId

        activeTab = when {
            initialTab != null -> initialTab
            matchedFocus != null -> PanelWorkspaceTab.MODULE_CONTROLS
            else -> PanelWorkspaceTab.OVERVIEW_GUIDE
        }

        val steps = onboardingSteps()
        onboardingIndex = if (steps.isEmpty()) 0 else onboardingIndex.coerceIn(0, steps.lastIndex)

        // 按需惰性加载：仅同步提供器列表引用，打开概览/设置页时不触发全包拓扑与 Mixin 扫描
        syncTopologyProviderListOnly()
        if (activeTab == PanelWorkspaceTab.EOM_TOPOLOGY) {
            refreshTopologyProviders()
        }
        refreshDiagnostics()
    }

    private fun syncTopologyProviderListOnly() {
        activeTopologyProviders = ControlPanelRegistry.snapshotTopologyContributorsForMode(operatingMode)
        if (selectedTopologyProviderId == null || activeTopologyProviders.none { it.providerId == selectedTopologyProviderId }) {
            selectedTopologyProviderId = activeTopologyProviders.firstOrNull()?.providerId
        }
    }

    fun overviewStats(): List<PanelOverviewStat> =
        ControlPanelRegistry.snapshotOverviewStatsSorted()

    fun domainStatuses(): List<PanelDomainStatus> =
        ControlPanelRegistry.snapshotDomainStatusesSorted()

    fun onboardingSteps(): List<PanelOnboardingStep> =
        ControlPanelRegistry.snapshotOnboardingSteps()

    fun currentOnboardingStep(): PanelOnboardingStep? {
        val steps = onboardingSteps()
        if (steps.isEmpty()) return null
        return steps[onboardingIndex.coerceIn(0, steps.lastIndex)]
    }

    fun onboardingProgressRatio(): Double {
        val steps = onboardingSteps()
        if (steps.isEmpty()) return 1.0
        return (onboardingIndex + 1).toDouble() / steps.size.toDouble()
    }

    fun stepOnboarding(delta: Int) {
        val steps = onboardingSteps()
        if (steps.isEmpty()) return
        onboardingIndex = (onboardingIndex + delta).coerceIn(0, steps.lastIndex)
    }

    fun jumpFromCurrentOnboardingStep() {
        val step = currentOnboardingStep() ?: return
        if (step.targetSectionId != null && activeSections.any { it.sectionId.equals(step.targetSectionId, ignoreCase = true) }) {
            selectedSectionId = step.targetSectionId
        }
        switchTab(step.targetTab)
    }

    fun switchTab(tab: PanelWorkspaceTab) {
        activeTab = tab
        if (tab == PanelWorkspaceTab.EOM_TOPOLOGY) {
            refreshTopologyProviders()
        } else if (tab == PanelWorkspaceTab.DEBUG_WORKBENCH || tab == PanelWorkspaceTab.OVERVIEW_GUIDE) {
            refreshDiagnostics()
        }
    }

    fun selectSection(sectionId: String) {
        if (activeSections.any { it.sectionId.equals(sectionId, ignoreCase = true) }) {
            selectedSectionId = sectionId
            activeTab = PanelWorkspaceTab.MODULE_CONTROLS
        }
    }

    fun currentSection(): PanelSectionContributor? {
        val id = selectedSectionId ?: return activeSections.firstOrNull()
        return activeSections.firstOrNull { it.sectionId.equals(id, ignoreCase = true) } ?: activeSections.firstOrNull()
    }

    fun markDraftMutated(): Boolean {
        if (isReadOnlyLocked) {
            postToast(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        hasUnsavedDrafts = true
        return true
    }

    fun resetActiveSectionDrafts(): Boolean {
        if (isReadOnlyLocked) {
            postToast(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val cur = currentSection() ?: return false
        runCatching { cur.resetDraftsToDefault() }
        hasUnsavedDrafts = true
        postToast(true, "epiphy_surface2d.panel.toast.sectionReset")
        return true
    }

    fun commitAllDrafts(): Boolean {
        if (isReadOnlyLocked) {
            postToast(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        var saved = true
        for (sec in activeSections) {
            if (runCatching { sec.commitAndSave() }.isFailure) {
                saved = false
            }
        }
        if (!saved) {
            hasUnsavedDrafts = true
            postToast(false, "epiphy_surface2d.panel.toast.saveFailed")
            return false
        }
        hasUnsavedDrafts = false
        postToast(true, "epiphy_surface2d.panel.toast.savedAndApplied")
        return true
    }

    // --- 可插拔拓扑提供器调度、四视图切换与导航历史栈 ---

    fun refreshTopologyProviders() {
        topologyRevision++
        cachedTargetsKey = ""
        cachedGraphKey = ""
        activeTopologyProviders = ControlPanelRegistry.snapshotTopologyContributorsForMode(operatingMode)
        for (p in activeTopologyProviders) {
            runCatching { p.refreshSnapshot() }
        }
        if (selectedTopologyProviderId == null || activeTopologyProviders.none { it.providerId == selectedTopologyProviderId }) {
            selectedTopologyProviderId = activeTopologyProviders.firstOrNull()?.providerId
        }
        ensureTopologySelectionValid()
    }

    fun selectTopologyProviderByIndex(index: Int) {
        val chosen = activeTopologyProviders.getOrNull(index) ?: return
        if (chosen.providerId == selectedTopologyProviderId) return
        pushCurrentNavFrame()
        selectedTopologyProviderId = chosen.providerId
        selectedTopologyTargetId = null
        selectedTopologyModId = null
        selectedTopologyNodeId = null
        if (topologyViewMode == PanelTopologyViewMode.MOD_FOOTPRINT) {
            topologyViewMode = PanelTopologyViewMode.GLOBAL_GRAPH
        }
        ensureTopologySelectionValid()
    }

    fun setTopologyViewMode(mode: PanelTopologyViewMode, recordHistory: Boolean = true) {
        if (topologyViewMode == mode) return
        if (recordHistory) {
            pushCurrentNavFrame()
        }
        topologyViewMode = mode
        selectedTopologyNodeId = null
        ensureTopologySelectionValid()
    }

    fun openFocusedTarget(targetId: String) {
        pushCurrentNavFrame()
        selectedTopologyTargetId = targetId
        selectedTopologyNodeId = null
        topologyViewMode = PanelTopologyViewMode.FOCUSED_CHAIN
        ensureTopologySelectionValid()
    }

    fun openModFootprint(modId: String, providerIdOverride: String? = null) {
        if (modId.isBlank()) return
        pushCurrentNavFrame()
        if (providerIdOverride != null && activeTopologyProviders.any { it.providerId == providerIdOverride }) {
            selectedTopologyProviderId = providerIdOverride
        }
        selectedTopologyModId = modId
        selectedTopologyNodeId = null
        topologyViewMode = PanelTopologyViewMode.MOD_FOOTPRINT
    }

    /**
     * 执行四维枢轴交叉跳转（支持跨提供器在 Mod 足迹 / 整体结构 / 单点聚焦链之间跳转并记录返回历史）。
     */
    fun navigateToPivot(link: PanelTopologyPivotLink): Boolean {
        val targetProvId = link.targetProviderId ?: selectedTopologyProviderId
        val resolvedProv = activeTopologyProviders.firstOrNull { it.providerId == targetProvId }
            ?: currentTopologyProvider()
            ?: return false

        pushCurrentNavFrame()
        selectedTopologyProviderId = resolvedProv.providerId
        selectedTopologyNodeId = null

        when (link.targetViewMode) {
            PanelTopologyViewMode.MOD_FOOTPRINT -> {
                selectedTopologyModId = link.targetEntityId
                topologyViewMode = PanelTopologyViewMode.MOD_FOOTPRINT
            }
            PanelTopologyViewMode.FOCUSED_CHAIN -> {
                selectedTopologyTargetId = link.targetEntityId
                topologyViewMode = PanelTopologyViewMode.FOCUSED_CHAIN
                if (topologyFilterQuery.isNotBlank() && filteredTopologyTargets().none { it.targetId == link.targetEntityId }) {
                    topologyFilterQuery = ""
                    cachedTargetsKey = ""
                }
                ensureTopologySelectionValid()
            }
            PanelTopologyViewMode.GLOBAL_GRAPH -> {
                topologyViewMode = PanelTopologyViewMode.GLOBAL_GRAPH
            }
            PanelTopologyViewMode.LIST_LEDGER -> {
                topologyViewMode = PanelTopologyViewMode.LIST_LEDGER
            }
        }
        return true
    }

    fun canNavigateBack(): Boolean = topologyHistory.isNotEmpty()

    fun navigateBack(): Boolean {
        val prev = topologyHistory.pollLast() ?: return false
        if (activeTopologyProviders.any { it.providerId == prev.providerId }) {
            selectedTopologyProviderId = prev.providerId
        }
        topologyViewMode = prev.viewMode
        selectedTopologyTargetId = prev.targetId
        selectedTopologyModId = prev.modId
        selectedTopologyNodeId = prev.nodeId
        ensureTopologySelectionValid()
        return true
    }

    fun selectAdjacentTarget(delta: Int) {
        val targets = filteredTopologyTargets()
        if (targets.isEmpty()) return
        val curIdx = targets.indexOfFirst { it.targetId == selectedTopologyTargetId }.coerceAtLeast(0)
        val nextIdx = (curIdx + delta).mod(targets.size)
        selectedTopologyTargetId = targets[nextIdx].targetId
        selectedTopologyNodeId = null
    }

    private fun pushCurrentNavFrame() {
        val provId = selectedTopologyProviderId ?: activeTopologyProviders.firstOrNull()?.providerId ?: return
        val frame = TopologyNavFrame(
            providerId = provId,
            viewMode = topologyViewMode,
            targetId = selectedTopologyTargetId,
            modId = selectedTopologyModId,
            nodeId = selectedTopologyNodeId
        )
        if (topologyHistory.peekLast() == frame) return
        if (topologyHistory.size >= 24) {
            topologyHistory.pollFirst()
        }
        topologyHistory.addLast(frame)
    }

    fun currentTopologyProvider(): PanelTopologyContributor? {
        val id = selectedTopologyProviderId ?: return activeTopologyProviders.firstOrNull()
        return activeTopologyProviders.firstOrNull { it.providerId == id } ?: activeTopologyProviders.firstOrNull()
    }

    fun updateTopologyFilter(query: String) {
        topologyFilterQuery = query.take(64)
        ensureTopologySelectionValid()
    }

    fun filteredTopologyTargets(): List<PanelTopologyTargetEntry> {
        val provider = currentTopologyProvider() ?: return emptyList()
        val locked = isReadOnlyLocked
        val q = topologyFilterQuery.trim().lowercase(Locale.ROOT)
        val key = "$topologyRevision|${provider.snapshotVersion()}|${provider.providerId}|$locked|$q"
        if (key == cachedTargetsKey && cachedTargetsList.isNotEmpty()) {
            return cachedTargetsList
        }
        val all = runCatching { provider.listTargets(locked) }.getOrDefault(emptyList())
        val filtered = if (q.isEmpty()) {
            all
        } else {
            all.filter { entry ->
                entry.targetId.lowercase(Locale.ROOT).contains(q) ||
                    entry.fallbackTitle.lowercase(Locale.ROOT).contains(q) ||
                    entry.subtitle.lowercase(Locale.ROOT).contains(q) ||
                    entry.ownerModId.lowercase(Locale.ROOT).contains(q) ||
                    entry.ownerModLabel.lowercase(Locale.ROOT).contains(q) ||
                    entry.searchKeywords.any { kw -> kw.lowercase(Locale.ROOT).contains(q) }
            }
        }
        cachedTargetsKey = key
        cachedTargetsList = filtered
        return filtered
    }

    fun selectTopologyTarget(targetId: String) {
        selectedTopologyTargetId = targetId
        selectedTopologyNodeId = null
        ensureTopologySelectionValid()
    }

    fun selectTopologyNode(nodeId: String) {
        selectedTopologyNodeId = nodeId
    }

    private fun ensureTopologySelectionValid() {
        val targets = filteredTopologyTargets()
        if (targets.isEmpty()) {
            selectedTopologyTargetId = null
            selectedTopologyNodeId = null
            return
        }
        val activeTarget = targets.firstOrNull { it.targetId == selectedTopologyTargetId } ?: targets.first()
        selectedTopologyTargetId = activeTarget.targetId
    }

    fun buildActiveTopologyGraph(): PanelTopologyGraphView? {
        val provider = currentTopologyProvider() ?: return null
        if (topologyViewMode == PanelTopologyViewMode.LIST_LEDGER) return null
        val locked = isReadOnlyLocked
        val pVer = provider.snapshotVersion()
        val key = "$topologyRevision|$pVer|${provider.providerId}|$topologyViewMode|$selectedTopologyTargetId|$selectedTopologyModId|$selectedTopologyNodeId|$locked"
        if (key == cachedGraphKey && cachedGraphView != null) {
            return cachedGraphView
        }
        val built = when (topologyViewMode) {
            PanelTopologyViewMode.GLOBAL_GRAPH -> {
                runCatching { provider.buildGlobalGraphView(selectedTopologyNodeId, locked) }.getOrNull()
                    ?: buildFocusedGraphFallback(provider)
            }
            PanelTopologyViewMode.MOD_FOOTPRINT -> {
                val mid = selectedTopologyModId ?: filteredTopologyTargets().firstOrNull()?.ownerModId.orEmpty()
                val modGraph = if (mid.isNotEmpty()) {
                    runCatching { provider.buildModFootprintView(mid, selectedTopologyNodeId, locked) }.getOrNull()
                } else {
                    null
                }
                if (modGraph != null) {
                    modGraph
                } else {
                    // 目标 Mod 无改动记录时同步回退视图模式，防止面包屑与画布内容分裂
                    topologyViewMode = PanelTopologyViewMode.GLOBAL_GRAPH
                    runCatching { provider.buildGlobalGraphView(selectedTopologyNodeId, locked) }.getOrNull()
                        ?: buildFocusedGraphFallback(provider)
                }
            }
            PanelTopologyViewMode.FOCUSED_CHAIN -> buildFocusedGraphFallback(provider)
            PanelTopologyViewMode.LIST_LEDGER -> null
        }
        cachedGraphKey = "$topologyRevision|$pVer|${provider.providerId}|$topologyViewMode|$selectedTopologyTargetId|$selectedTopologyModId|$selectedTopologyNodeId|$locked"
        cachedGraphView = built
        return built
    }

    private fun buildFocusedGraphFallback(provider: PanelTopologyContributor): PanelTopologyGraphView? {
        val targetId = selectedTopologyTargetId ?: filteredTopologyTargets().firstOrNull()?.targetId ?: return null
        return runCatching {
            provider.buildGraphView(targetId, selectedTopologyNodeId, isReadOnlyLocked)
        }.getOrNull()
    }

    // --- 可插拔诊断与健康自检调度 ---

    fun diagnosticsContributors(): List<PanelDiagnosticsContributor> =
        ControlPanelRegistry.snapshotDiagnosticsContributorsSorted()

    fun refreshDiagnostics() {
        for (c in diagnosticsContributors()) {
            runCatching { c.refreshHealthChecks() }
        }
    }

    fun collectAllLatencyRows(): List<PanelLatencyRow> =
        diagnosticsContributors().flatMap { c -> runCatching { c.captureLatencyRows() }.getOrDefault(emptyList()) }

    fun collectAllHealthRows(): List<PanelHealthRow> {
        val contributors = diagnosticsContributors()
        if (contributors.isEmpty()) return emptyList()
        if (contributors.size == 1) {
            return runCatching { contributors[0].captureHealthRows() }.getOrDefault(emptyList())
        }
        val out = ArrayList<PanelHealthRow>(16)
        for (c in contributors) {
            out.addAll(runCatching { c.captureHealthRows() }.getOrDefault(emptyList()))
        }
        return out
    }

    fun resetAllRegisteredCircuitBreakers() {
        for (c in diagnosticsContributors()) {
            runCatching { c.resetCircuitBreakers() }
        }
    }

    // --- Surface2D 动效预览与 V7 规范化导出 ---

    fun selectSandboxPreset(index: Int) {
        sandboxPresetIndex = index.mod(3)
    }

    fun updateSandboxScale(value: Double) {
        sandboxScale = value.coerceIn(0.6, 2.0)
    }

    fun updateSandboxAngle(deg: Double) {
        sandboxAngleDeg = deg.coerceIn(-30.0, 30.0)
    }

    fun selectSandboxShakeMode(mode: String) {
        if (mode in listOf("decay", "pulse", "per_char", "none")) {
            sandboxShakeMode = mode
        }
    }

    fun sandboxAccentColorArgb(): Int = when (sandboxPresetIndex % 3) {
        0 -> PanelTheme.ACCENT_ORANGE
        1 -> PanelTheme.INK_CONSOLE
        else -> PanelTheme.TECH_NAVY
    }

    private fun buildSandboxTypedParams(): Pair<Map<String, V7TypedValue>, Map<String, V7TypedValue>> {
        val defaults = linkedMapOf<String, V7TypedValue>(
            "pos" to V7TypedValue.Text("center"),
            "scale" to V7TypedValue.Scalar(1.0),
            "angle" to V7TypedValue.Angle(0.0),
            "stay" to V7TypedValue.Duration(4000.0),
            "shakeMode" to V7TypedValue.Text("none"),
            "outlineMode" to V7TypedValue.Text("glow"),
            "typewriter" to V7TypedValue.Flag(false)
        )
        val current = linkedMapOf<String, V7TypedValue>(
            "pos" to V7TypedValue.Text("above_hotbar"),
            "scale" to V7TypedValue.Scalar(sandboxScale),
            "angle" to V7TypedValue.Angle(sandboxAngleDeg * PI / 180.0),
            "color" to V7TypedValue.Color(sandboxAccentColorArgb()),
            "stay" to V7TypedValue.Duration(sandboxStayMs.toDouble()),
            "shakeMode" to V7TypedValue.Text(sandboxShakeMode),
            "outlineMode" to V7TypedValue.Text("glow"),
            "typewriter" to V7TypedValue.Flag(sandboxTypewriter)
        )
        return current to defaults
    }

    fun exportSandboxFlatCommand(): String {
        val (current, defaults) = buildSandboxTypedParams()
        val unitCtx = V7UnitContext(
            angleUnit = V7UnitContext.AngleUnit.DEG,
            durationUnit = V7UnitContext.DurationUnit.MS
        )
        return V7CanonicalExporter.exportFlatCommand(
            commandPrefix = "/epiphy surface2d self",
            freeText = "&6[EPIPHY-2D]|&7ORBITAL_TELEMETRY",
            params = current,
            defaults = defaults,
            unitCtx = unitCtx
        )
    }

    fun exportSandboxStepJson(): String {
        val (current, defaults) = buildSandboxTypedParams()
        val unitCtx = V7UnitContext(
            angleUnit = V7UnitContext.AngleUnit.DEG,
            durationUnit = V7UnitContext.DurationUnit.MS
        )
        return V7CanonicalExporter.exportStepJson(
            capability = "surface2d.hud",
            op = "push",
            params = current,
            defaults = defaults,
            unitCtx = unitCtx,
            includeDefaults = false
        )
    }

    // --- 跨模块声明式能力导出台（Stage S3.5-C / StudioTargetDescriptor 纯基座驱动） ---
    private val studioValuesByTarget = HashMap<String, MutableMap<String, Any>>()

    var selectedStudioTargetId: String? = null
        private set

    fun studioTargets(): List<dev.epiphy.api.panel.StudioTargetDescriptor> =
        ControlPanelRegistry.snapshotStudioTargetsSorted()

    fun currentStudioTarget(): dev.epiphy.api.panel.StudioTargetDescriptor? {
        val all = studioTargets()
        if (all.isEmpty()) return null
        val cur = selectedStudioTargetId
        val found = if (cur != null) all.firstOrNull { it.targetId == cur } else null
        val chosen = found ?: all.first()
        selectedStudioTargetId = chosen.targetId
        return chosen
    }

    fun selectStudioTargetByIndex(index: Int) {
        val chosen = studioTargets().getOrNull(index) ?: return
        selectedStudioTargetId = chosen.targetId
    }

    fun studioParamValue(targetId: String, spec: dev.epiphy.api.panel.StudioParamSpec): Any {
        val bucket = studioValuesByTarget.computeIfAbsent(targetId) { HashMap() }
        return bucket.computeIfAbsent(spec.paramId) {
            when (spec) {
                is dev.epiphy.api.panel.StudioParamSpec.Text -> spec.defaultValue
                is dev.epiphy.api.panel.StudioParamSpec.Toggle -> spec.defaultValue
                is dev.epiphy.api.panel.StudioParamSpec.Choice -> spec.defaultOptionId
                is dev.epiphy.api.panel.StudioParamSpec.Range -> spec.defaultValue
            }
        }
    }

    fun updateStudioParam(targetId: String, paramId: String, value: Any) {
        studioValuesByTarget.computeIfAbsent(targetId) { HashMap() }[paramId] = value
    }

    fun exportActiveStudioBundle(): dev.epiphy.api.panel.StudioExportBundle? {
        val target = currentStudioTarget() ?: return null
        val map = LinkedHashMap<String, Any>()
        for (p in target.buildParams()) {
            map[p.paramId] = studioParamValue(target.targetId, p)
        }
        return runCatching { target.exportAll(map) }.getOrNull()
    }

    fun postFeedback(feedback: PanelActionFeedback) {
        postToast(feedback.ok, feedback.messageKey, feedback.args)
    }

    fun postToast(ok: Boolean, messageKey: String, args: List<Any> = emptyList(), nowMs: Long = System.currentTimeMillis()) {
        activeToast = ToastBanner(ok, messageKey, args, nowMs)
    }

    fun expireToastIfElapsed(nowMs: Long = System.currentTimeMillis(), ttlMs: Long = 4200L): Boolean {
        val t = activeToast ?: return false
        if (nowMs - t.createdAtMs >= ttlMs) {
            activeToast = null
            return true
        }
        return false
    }
}
