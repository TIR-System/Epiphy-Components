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
import org.spongepowered.asm.mixin.Mixins
import org.spongepowered.asm.mixin.extensibility.IMixinConfig
import org.spongepowered.asm.mixin.extensibility.IMixinInfo
import java.util.Locale
import kotlin.math.PI

/**
 * 控制面板无头视图状态机（不依赖 `Minecraft` 单例或图形上下文，支持在纯 JUnit 环境下直接驱动状态转换测试）。
 *
 * 工作机制与已知边界：
 * 1. 统一协调四大工作区（[PanelWorkspaceTab]）、快捷向导跳转聚焦、模块分区草稿脏状态、纯 Java [EomInspectionSnapshot] 节点拓扑选区、
 *    基于公开 `IMixinConfig` / `IMixinInfo` 接口的宿主类 Mixin 共存拓扑快照及 2D 动效预览参数；
 * 2. 严格执行 [BusOperatingMode.FAULT_QUARANTINED] 故障只读锁：当底座处于隔离态时，拒绝一切草稿保存、重置与 `EomFastGate` 槽位变更请求；
 * 3. 已知边界：本状态机仅管理当前打开会话内的视图与草稿状态，外部持久化写入（如导出诊断报告）由上层交互回调显式调用。
 */
class ControlPanelViewModel(
    private val modeProvider: () -> BusOperatingMode = {
        ControlBusHolder.currentOrNull()?.mode ?: BusOperatingMode.PASSTHROUGH_CORE_LITE
    },
    private val eomSnapshotProvider: () -> EomInspectionSnapshot = {
        EomInspectionSnapshot.captureLive()
    },
    private val mixinHostSnapshotProvider: () -> MixinLiveTopologySnapshot = {
        captureLiveMixinTopology()
    }
) {

    enum class TopologySubMode {
        EOM_CHAIN,
        MIXIN_COEXISTENCE
    }

    data class AppliedMixinEntry(
        val configName: String,
        val mixinClassName: String,
        val priority: Int,
        val isEpiphyOwned: Boolean
    )

    data class MixinTargetTopology(
        val targetClassName: String,
        val shortClassName: String,
        val appliedMixins: List<AppliedMixinEntry>,
        val touchesEpiphy: Boolean,
        val targetsProtectedCorePkg: Boolean
    )

    data class MixinLiveTopologySnapshot(
        val totalConfigsCount: Int,
        val epiphyTargetsCount: Int,
        val foreignCoreHitsCount: Int,
        val targets: List<MixinTargetTopology>
    )

    companion object {
        private val PROTECTED_EPIPHY_SUBPACKAGES = setOf("core", "bus", "api", "objectmodel")

        private fun isEpiphyOwnedConfig(cfgName: String, mixinPkg: String): Boolean {
            if (mixinPkg.startsWith("dev.epiphy.")) return true
            val stem = cfgName.removeSuffix(".mixins.json")
            return stem != cfgName && (stem == "epiphy" || stem.startsWith("epiphy_"))
        }

        private fun targetsProtectedEpiphyPackage(dotTarget: String): Boolean {
            if (!dotTarget.startsWith("dev.epiphy.")) return false
            val subPkg = dotTarget.removePrefix("dev.epiphy.").substringBefore('.')
            return subPkg in PROTECTED_EPIPHY_SUBPACKAGES
        }

        /**
         * 通过公开导出的 Sponge Mixin `Mixins.getConfigs()` / `IMixinConfig` / `Mixins.getMixinsForClass` 采集宿主类织入拓扑，
         * 零私有反射、零跨模块内部包依赖。
         */
        fun captureLiveMixinTopology(): MixinLiveTopologySnapshot {
            return runCatching {
                val launcherCls = runCatching {
                    Class.forName("cpw.mods.modlauncher.Launcher", false, ControlPanelViewModel::class.java.classLoader)
                }.getOrNull()
                val launcherInstance = runCatching { launcherCls?.getField("INSTANCE")?.get(null) }.getOrNull()
                if (launcherInstance == null) {
                    return MixinLiveTopologySnapshot(0, 0, 0, emptyList())
                }

                val targetToEntries = LinkedHashMap<String, MutableList<AppliedMixinEntry>>()
                var totalConfigs = 0
                var epiphyTargetSetSize = 0
                var foreignCoreHits = 0

                val configs = Mixins.getConfigs()
                for (cfg in configs) {
                    val imCfg: IMixinConfig = runCatching { cfg.config }.getOrNull() ?: continue
                    val cfgName = (cfg.name ?: imCfg.name).orEmpty().trim()
                    if (cfgName.isEmpty()) continue
                    totalConfigs++
                    val fallbackPkg = runCatching { imCfg.mixinPackage }.getOrDefault("")
                    val owned = isEpiphyOwnedConfig(cfgName, fallbackPkg)
                    val rawTargets = runCatching { imCfg.targets }.getOrNull().orEmpty()
                    if (owned) {
                        epiphyTargetSetSize += rawTargets.size
                    }
                    var hitCore = false
                    for (rawT in rawTargets) {
                        if (rawT.isBlank()) continue
                        val dotTarget = rawT.replace('/', '.')
                        if (!owned && targetsProtectedEpiphyPackage(dotTarget)) {
                            hitCore = true
                        }
                        val bucket = targetToEntries.computeIfAbsent(dotTarget) { ArrayList() }
                        val appliedInfos: Set<IMixinInfo> = runCatching {
                            Mixins.getMixinsForClass(dotTarget)
                        }.getOrDefault(emptySet())
                        val matchingInfos = appliedInfos.filter { info ->
                            runCatching { info.config?.name == cfgName }.getOrDefault(false)
                        }
                        if (matchingInfos.isNotEmpty()) {
                            for (info in matchingInfos) {
                                val mCls = runCatching { info.className }.getOrDefault(info.name)
                                val prio = runCatching { info.priority }.getOrDefault(imCfg.priority)
                                if (bucket.none { it.configName == cfgName && it.mixinClassName == mCls }) {
                                    bucket.add(AppliedMixinEntry(cfgName, mCls, prio, owned))
                                }
                            }
                        } else if (bucket.none { it.configName == cfgName }) {
                            val prio = runCatching { imCfg.priority }.getOrDefault(1000)
                            bucket.add(
                                AppliedMixinEntry(
                                    configName = cfgName,
                                    mixinClassName = if (fallbackPkg.isNotEmpty()) "$fallbackPkg.*" else cfgName,
                                    priority = prio,
                                    isEpiphyOwned = owned
                                )
                            )
                        }
                    }
                    if (hitCore) foreignCoreHits++
                }

                val list = targetToEntries.entries.map { (targetCls, entries) ->
                    val sorted = entries.sortedWith(compareBy<AppliedMixinEntry> { it.priority }.thenBy { it.configName })
                    val touchesOwn = sorted.any { it.isEpiphyOwned }
                    val hitsProtected = targetsProtectedEpiphyPackage(targetCls)
                    val shortName = targetCls.substringAfterLast('.')
                    MixinTargetTopology(
                        targetClassName = targetCls,
                        shortClassName = shortName,
                        appliedMixins = sorted,
                        touchesEpiphy = touchesOwn,
                        targetsProtectedCorePkg = hitsProtected
                    )
                }.sortedWith(
                    compareByDescending<MixinTargetTopology> { it.targetsProtectedCorePkg }
                        .thenByDescending { it.touchesEpiphy }
                        .thenByDescending { it.appliedMixins.size }
                        .thenBy { it.shortClassName }
                )

                MixinLiveTopologySnapshot(
                    totalConfigsCount = totalConfigs,
                    epiphyTargetsCount = epiphyTargetSetSize,
                    foreignCoreHitsCount = foreignCoreHits,
                    targets = list
                )
            }.getOrElse {
                MixinLiveTopologySnapshot(0, 0, 0, emptyList())
            }
        }
    }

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

    var topologySubMode: TopologySubMode = TopologySubMode.EOM_CHAIN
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

    var mixinTopologySnapshot: MixinLiveTopologySnapshot = MixinLiveTopologySnapshot(0, 0, 0, emptyList())
        private set

    var eomFilterQuery: String = ""
        private set

    var selectedEomTargetPoint: String? = null
        private set

    var selectedEomNodeUnitId: String? = null
        private set

    var selectedMixinTargetClass: String? = null
        private set

    var selectedMixinIndex: Int = 0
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

    fun switchTopologySubMode(mode: TopologySubMode) {
        topologySubMode = mode
        ensureTopologySelectionValid()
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
        mixinTopologySnapshot = runCatching { mixinHostSnapshotProvider() }.getOrDefault(mixinTopologySnapshot)
        ensureTopologySelectionValid()
    }

    fun updateEomFilter(query: String) {
        eomFilterQuery = query.take(64)
        ensureTopologySelectionValid()
    }

    fun selectEomTarget(targetPoint: String) {
        selectedEomTargetPoint = targetPoint
        val tp = eomSnapshot.targetPoints().firstOrNull { it.targetPoint() == targetPoint }
        selectedEomNodeUnitId = tp?.admittedNodes()?.firstOrNull()?.unitId()
    }

    fun selectEomNode(unitId: String) {
        selectedEomNodeUnitId = unitId
    }

    fun selectMixinTarget(targetClassName: String) {
        selectedMixinTargetClass = targetClassName
        selectedMixinIndex = 0
    }

    fun selectMixinEntryIndex(index: Int) {
        selectedMixinIndex = index.coerceAtLeast(0)
    }

    private fun ensureTopologySelectionValid() {
        val eomList = filteredEomTargets()
        if (eomList.isEmpty()) {
            selectedEomTargetPoint = null
            selectedEomNodeUnitId = null
        } else {
            val activeTp = eomList.firstOrNull { it.targetPoint() == selectedEomTargetPoint } ?: eomList.first()
            selectedEomTargetPoint = activeTp.targetPoint()
            if (activeTp.admittedNodes().none { it.unitId() == selectedEomNodeUnitId }) {
                selectedEomNodeUnitId = activeTp.admittedNodes().firstOrNull()?.unitId()
            }
        }

        val mixinList = filteredMixinTargets()
        if (mixinList.isEmpty()) {
            selectedMixinTargetClass = null
            selectedMixinIndex = 0
        } else {
            val activeMx = mixinList.firstOrNull { it.targetClassName == selectedMixinTargetClass } ?: mixinList.first()
            selectedMixinTargetClass = activeMx.targetClassName
            if (selectedMixinIndex >= activeMx.appliedMixins.size) {
                selectedMixinIndex = 0
            }
        }
    }

    fun currentSelectedEomTarget(): EomInspectionSnapshot.TargetPointReport? {
        val list = filteredEomTargets()
        if (list.isEmpty()) return null
        return list.firstOrNull { it.targetPoint() == selectedEomTargetPoint } ?: list.first()
    }

    fun currentSelectedMixinTarget(): MixinTargetTopology? {
        val list = filteredMixinTargets()
        if (list.isEmpty()) return null
        return list.firstOrNull { it.targetClassName == selectedMixinTargetClass } ?: list.first()
    }

    /**
     * 统计共享同一 `EomFastGate` 整数槽的目标点数量，用于在拓扑图中绘制共享门禁槽联动提示。
     */
    fun countNodesSharingSlot(slotId: Int): Int {
        if (slotId <= 0) return 0
        var count = 0
        for (tp in eomSnapshot.targetPoints()) {
            for (n in tp.admittedNodes()) {
                if (n.fastGateSlotId() == slotId) count++
            }
        }
        return count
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

    fun filteredMixinTargets(): List<MixinTargetTopology> {
        val q = eomFilterQuery.trim().lowercase(Locale.ROOT)
        val all = mixinTopologySnapshot.targets
        if (q.isEmpty()) return all.take(80)
        return all.filter { item ->
            item.targetClassName.lowercase(Locale.ROOT).contains(q) ||
                item.shortClassName.lowercase(Locale.ROOT).contains(q) ||
                item.appliedMixins.any { m ->
                    m.configName.lowercase(Locale.ROOT).contains(q) ||
                        m.mixinClassName.lowercase(Locale.ROOT).contains(q)
                }
        }.take(80)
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

    fun selectSandboxPreset(index: Int) {
        sandboxPresetIndex = index.mod(3)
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

    fun selectSandboxShakeMode(mode: String) {
        if (mode in listOf("decay", "pulse", "per_char", "none")) {
            sandboxShakeMode = mode
        }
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
