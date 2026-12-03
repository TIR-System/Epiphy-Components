// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelOnboardingStep
import dev.epiphy.api.panel.PanelSectionContributor
import dev.epiphy.api.panel.PanelWorkspaceTab
import dev.epiphy.api.v7.V7CanonicalExporter
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.api.v7.V7UnitContext
import dev.epiphy.objectmodel.inspect.EomInspectionJsonExporter
import dev.epiphy.objectmodel.inspect.EomInspectionSnapshot
import dev.epiphy.objectmodel.runtime.EomFastGate
import java.util.Locale
import kotlin.math.PI

/**
 * 控制面板无头视图状态机（不依赖 `Minecraft` 单例或图形上下文，支持在纯 JUnit 环境下直接驱动状态转换测试）。
 *
 * 工作机制与已知边界：
 * 1. 统一协调四大工作区（[PanelWorkspaceTab]）、分步新手引导流、模块分区草稿脏状态、纯 Java [EomInspectionSnapshot] 拓扑过滤及 2D 动效沙盒参数；
 * 2. 严格执行 [BusOperatingMode.FAULT_QUARANTINED] 故障只读锁：当底座处于隔离态时，拒绝一切草稿保存、重置与 `EomFastGate` 槽位变更请求；
 * 3. 已知边界：本状态机仅管理当前打开会话内的视图与草稿状态，外部持久化写入（如导出诊断报告）由上层命令或按钮事件显式调用。
 */
class ControlPanelViewModel(
    private val modeProvider: () -> BusOperatingMode = {
        ControlBusHolder.currentOrNull()?.mode ?: BusOperatingMode.PASSTHROUGH_CORE_LITE
    },
    private val eomSnapshotProvider: () -> EomInspectionSnapshot = {
        EomInspectionSnapshot.captureLive()
    }
) {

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

    var eomSnapshot: EomInspectionSnapshot = EomInspectionSnapshot(
        EomInspectionSnapshot.SCHEMA_VERSION,
        0L,
        true,
        0,
        0,
        0,
        0,
        emptyList(),
        emptyMap(),
        emptyMap()
    )
        private set

    var eomFilterQuery: String = ""
        private set

    private val collapsedTargets = HashSet<String>()

    // --- 2D 动效沙盒状态 ---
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
        refreshEomSnapshot()
    }

    fun onboardingSteps(): List<PanelOnboardingStep> = ControlPanelRegistry.snapshotOnboardingSteps()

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

    fun selectOnboardingStep(index: Int) {
        val steps = onboardingSteps()
        if (steps.isEmpty()) return
        onboardingIndex = index.coerceIn(0, steps.lastIndex)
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
            refreshEomSnapshot()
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
        for (sec in activeSections) {
            runCatching { sec.commitAndSave() }
        }
        hasUnsavedDrafts = false
        postToast(true, "epiphy_surface2d.panel.toast.savedAndApplied")
        return true
    }

    fun refreshEomSnapshot() {
        eomSnapshot = runCatching { eomSnapshotProvider() }.getOrDefault(eomSnapshot)
    }

    fun updateEomFilter(query: String) {
        eomFilterQuery = query.take(64)
    }

    fun toggleTargetCollapsed(targetPoint: String) {
        if (!collapsedTargets.remove(targetPoint)) {
            collapsedTargets.add(targetPoint)
        }
    }

    fun isTargetCollapsed(targetPoint: String): Boolean = targetPoint in collapsedTargets

    fun filteredEomTargets(): List<EomInspectionSnapshot.TargetPointReport> {
        val q = eomFilterQuery.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return eomSnapshot.targetPoints()
        return eomSnapshot.targetPoints().filter { tp ->
            tp.targetPoint().lowercase(Locale.ROOT).contains(q) ||
                tp.admittedNodes().any { n ->
                    n.unitId().lowercase(Locale.ROOT).contains(q) ||
                        n.owner().lowercase(Locale.ROOT).contains(q) ||
                        n.mixinClassName().lowercase(Locale.ROOT).contains(q) ||
                        n.methodName().lowercase(Locale.ROOT).contains(q)
                } ||
                tp.rejectedNodes().any { r ->
                    r.unitId().lowercase(Locale.ROOT).contains(q) ||
                        r.reasonCode().lowercase(Locale.ROOT).contains(q)
                }
        }
    }

    fun toggleFastGateSlot(slotId: Int, currentActive: Boolean): Boolean {
        if (isReadOnlyLocked) {
            postToast(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        if (slotId <= 0) return false
        val next = !currentActive
        val ok = EomFastGate.resetSlotFaultAndSetActive(slotId, next)
        if (ok) {
            refreshEomSnapshot()
            postToast(
                true,
                if (next) "epiphy_surface2d.panel.toast.slotEnabled" else "epiphy_surface2d.panel.toast.slotBypassed",
                listOf(slotId)
            )
        }
        return ok
    }

    fun resetFastGateSlotFaults(slotId: Int): Boolean {
        if (isReadOnlyLocked) {
            postToast(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        if (slotId <= 0) return false
        val ok = EomFastGate.resetSlotFaultAndSetActive(slotId, true)
        if (ok) {
            refreshEomSnapshot()
            postToast(true, "epiphy_surface2d.panel.toast.slotReset", listOf(slotId))
        }
        return ok
    }

    fun exportEomSnapshotJson(): String =
        EomInspectionJsonExporter.toJson(eomSnapshot, true)

    // --- 2D 动效沙盒调节与 V7 规范化反向导出 ---

    fun cycleSandboxPreset() {
        sandboxPresetIndex = (sandboxPresetIndex + 1) % 3
    }

    fun updateSandboxScale(value: Double) {
        sandboxScale = value.coerceIn(0.6, 2.0)
    }

    fun updateSandboxAngle(deg: Double) {
        sandboxAngleDeg = deg.coerceIn(-30.0, 30.0)
    }

    fun cycleSandboxShakeMode() {
        val modes = listOf("decay", "pulse", "per_char", "none")
        val idx = modes.indexOf(sandboxShakeMode)
        sandboxShakeMode = modes[(if (idx < 0) 0 else idx + 1) % modes.size]
    }

    fun cycleSandboxStayMs() {
        val options = listOf(2400, 3600, 5000)
        val idx = options.indexOf(sandboxStayMs)
        sandboxStayMs = options[(if (idx < 0) 0 else idx + 1) % options.size]
    }

    fun toggleSandboxTypewriter() {
        sandboxTypewriter = !sandboxTypewriter
    }

    fun sandboxAccentColorArgb(): Int = when (sandboxPresetIndex % 3) {
        0 -> PanelTheme.ACCENT_CYAN
        1 -> PanelTheme.ACCENT_CORAL
        else -> PanelTheme.STATE_MINT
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
            freeText = "&b[EPIPHY-2D]|&7TELEMETRY_SIGNAL",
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
