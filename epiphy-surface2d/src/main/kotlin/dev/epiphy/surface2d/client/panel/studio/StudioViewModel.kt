// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.StudioExportBundle
import dev.epiphy.api.panel.StudioImportOutcome
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.panel.StudioTransform2D
import java.util.Locale

/**
 * 独立 Studio 创作台无头视图状态机（面向 `ControlPanelRegistry` 消费跨模块 [StudioTargetDescriptor]，零兄弟模块引用）。
 *
 * 工作机制与已知边界：
 * 1. 管理当前选中的能力目标、参数草稿值、折叠分组、4 格式导出状态（自动切换有效格式并解释不可用原因）、
 *    剪贴板文本原子校验与替换/合并回填、半透明穿透模式开关与磁盘草稿箱读写；
 * 2. 严格遵守 [BusOperatingMode.FAULT_QUARANTINED] 故障只读隔离策略（`S02`）：
 *    - **允许**：切换浏览 8 个能力目标、切换查看导出格式、复制现有导出代码、只读打开草稿列表；
 *    - **禁止**：一切临时表单参数修改、重置、剪贴板导入、草稿载入回填、磁盘草稿保存/删除/恢复以及运行期试播投射；
 * 3. 已知边界：草稿写入统一委托 [StudioDraftStorage]，仅限 `<gameDir>/epiphy-data/studio-drafts/`。
 */
class StudioViewModel(
    private val modeProvider: () -> BusOperatingMode = {
        ControlBusHolder.currentOrNull()?.mode ?: BusOperatingMode.PASSTHROUGH_CORE_LITE
    },
    private val targetsSupplier: () -> List<StudioTargetDescriptor> = {
        ControlPanelRegistry.snapshotStudioTargetsSorted()
    }
) {

    enum class ExportFormatTab(val formatId: String) {
        V7_JSON("v7"),
        DEFINE_PRESET("define"),
        FLAT_COMMAND("cmd"),
        KUBEJS("kjs")
    }

    enum class ImportApplyMode {
        /** 默认替换模式：先将目标参数重置为默认值再写入导入字段，杜绝上一轮编辑残留旧值。 */
        REPLACE,
        /** 合并模式：保留当前目标未在导入文本中声明的参数值，仅覆盖导入命中的字段。 */
        MERGE
    }

    data class ImportDiffSummary(
        val targetId: String,
        val mode: ImportApplyMode,
        val changedFields: List<String>,
        val resetToDefaultFields: List<String>
    )

    sealed class ModalState {
        data object None : ModalState()
        data class ColorPicker(
            val targetId: String,
            val paramId: String,
            val allowAlpha: Boolean,
            val initialArgb: Int
        ) : ModalState()

        data class BlockItemPicker(
            val targetId: String,
            val paramId: String,
            val pickBlocks: Boolean,
            val initialId: String
        ) : ModalState()

        data class AudioBrowser(
            val targetId: String,
            val paramId: String,
            val initialSoundId: String
        ) : ModalState()

        data object DraftDrawer : ModalState()
        data object UnsavedCloseConfirm : ModalState()
    }

    data class FeedbackBanner(
        val ok: Boolean,
        val messageKey: String,
        val args: List<Any> = emptyList(),
        val createdAtMs: Long = System.currentTimeMillis()
    )

    private val valuesByTarget = HashMap<String, MutableMap<String, Any>>()
    private val expandedGroups = HashMap<String, Boolean>()

    var activeTargetId: String? = null
        private set

    var passthroughWorldMode: Boolean = false
        private set

    var activeExportTab: ExportFormatTab = ExportFormatTab.V7_JSON
        private set

    var importApplyMode: ImportApplyMode = ImportApplyMode.REPLACE
        private set

    var lastImportDiff: ImportDiffSummary? = null
        private set

    var currentDraftTitle: String = "studio_draft_01"
        private set

    var loadedDraftSlug: String? = null
        private set

    var pendingOverwriteDraftTitle: String? = null
        private set

    var hasUnsavedChanges: Boolean = false
        private set

    var previewActive: Boolean = false
        private set

    var activeModal: ModalState = ModalState.None
        private set

    var feedbackBanner: FeedbackBanner? = null
        private set

    var stateRevision: Long = 0L
        private set

    private var livePreviewDirty: Boolean = false
    private var lastLivePreviewSyncMs: Long = 0L
    private var lastSyncedAudioSoundId: String? = null

    val operatingMode: BusOperatingMode
        get() = modeProvider()

    val isReadOnlyLocked: Boolean
        get() = ControlPanelRegistry.isWriteLocked(operatingMode)

    fun targets(): List<StudioTargetDescriptor> = targetsSupplier()

    fun initialize(initialTargetId: String? = null) {
        val list = targets()
        if (list.isEmpty()) {
            activeTargetId = null
            return
        }
        val clean = initialTargetId?.trim().orEmpty()
        val chosen = if (clean.isNotEmpty()) {
            list.firstOrNull { it.targetId.equals(clean, ignoreCase = true) } ?: list.first()
        } else {
            val prev = activeTargetId
            (if (prev != null) list.firstOrNull { it.targetId == prev } else null) ?: list.first()
        }
        val firstInit = activeTargetId == null
        selectTarget(chosen.targetId)
        if (firstInit) {
            hasUnsavedChanges = false
        }
    }

    fun currentTarget(): StudioTargetDescriptor? {
        val list = targets()
        if (list.isEmpty()) return null
        val cur = activeTargetId
        val found = if (cur != null) list.firstOrNull { it.targetId == cur } else null
        val chosen = found ?: list.first()
        activeTargetId = chosen.targetId
        return chosen
    }

    fun selectTarget(targetId: String) {
        val list = targets()
        val found = list.firstOrNull { it.targetId.equals(targetId, ignoreCase = true) } ?: return
        if (activeTargetId != null && activeTargetId != found.targetId && previewActive) {
            stopActivePreview()
        }
        activeTargetId = found.targetId
        activeModal = ModalState.None
        pendingOverwriteDraftTitle = null
        ensureTargetDefaultsPopulated(found)
        ensureValidExportTabSelected()
    }

    private fun ensureTargetDefaultsPopulated(target: StudioTargetDescriptor) {
        val bucket = valuesByTarget.computeIfAbsent(target.targetId) { LinkedHashMap() }
        for (spec in target.buildParams()) {
            if (spec is StudioParamSpec.GroupHeader) {
                expandedGroups.putIfAbsent("${target.targetId}::${spec.groupId}", spec.defaultExpanded)
            } else {
                bucket.computeIfAbsent(spec.paramId) { defaultValueFor(spec) }
            }
        }
    }

    fun isGroupExpanded(targetId: String, groupId: String): Boolean =
        expandedGroups["$targetId::$groupId"] ?: true

    fun toggleGroupExpanded(targetId: String, groupId: String) {
        val key = "$targetId::$groupId"
        expandedGroups[key] = !(expandedGroups[key] ?: true)
    }

    fun togglePassthroughMode(): Boolean {
        passthroughWorldMode = !passthroughWorldMode
        return passthroughWorldMode
    }

    fun toggleImportApplyMode(): ImportApplyMode {
        importApplyMode = if (importApplyMode == ImportApplyMode.REPLACE) ImportApplyMode.MERGE else ImportApplyMode.REPLACE
        return importApplyMode
    }

    fun setImportApplyMode(mode: ImportApplyMode) {
        importApplyMode = mode
    }

    fun updateDraftTitleInput(rawInput: String) {
        currentDraftTitle = rawInput.replace('\r', ' ').replace('\n', ' ').take(64)
        if (pendingOverwriteDraftTitle != null && pendingOverwriteDraftTitle != currentDraftTitle.trim()) {
            pendingOverwriteDraftTitle = null
        }
    }

    fun selectExportTab(tab: ExportFormatTab) {
        activeExportTab = tab
    }

    /**
     * 当切换目标或切换 `op` 导致当前导出格式页为空时，自动选中第一个有内容的有效格式页。
     */
    fun ensureValidExportTabSelected(bundleOverride: StudioExportBundle? = null): ExportFormatTab {
        val bundle = bundleOverride ?: exportActiveBundle() ?: return activeExportTab
        if (formatContentFor(bundle, activeExportTab).isNotBlank()) {
            return activeExportTab
        }
        val firstAvailable = ExportFormatTab.entries.firstOrNull { formatContentFor(bundle, it).isNotBlank() }
        if (firstAvailable != null) {
            activeExportTab = firstAvailable
        }
        return activeExportTab
    }

    fun explainUnsupportedExport(tab: ExportFormatTab = activeExportTab): Pair<String, List<Any>>? {
        val target = currentTarget() ?: return null
        val custom = runCatching { target.unsupportedExportReason(tab.formatId, snapshotValues(target)) }.getOrNull()
        return custom ?: ("epiphy_surface2d.panel.studio.unsupportedFormat" to emptyList())
    }

    fun openModal(modal: ModalState) {
        if (isReadOnlyLocked && (modal is ModalState.ColorPicker || modal is ModalState.BlockItemPicker || modal is ModalState.AudioBrowser)) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return
        }
        activeModal = modal
    }

    fun closeModal() {
        pendingOverwriteDraftTitle = null
        activeModal = ModalState.None
    }

    fun getParamValue(targetId: String, spec: StudioParamSpec): Any {
        val bucket = valuesByTarget.computeIfAbsent(targetId) { LinkedHashMap() }
        return bucket.computeIfAbsent(spec.paramId) { defaultValueFor(spec) }
    }

    fun defaultValueFor(spec: StudioParamSpec): Any = when (spec) {
        is StudioParamSpec.GroupHeader -> spec.defaultExpanded
        is StudioParamSpec.Text -> spec.defaultValue
        is StudioParamSpec.Toggle -> spec.defaultValue
        is StudioParamSpec.Choice -> spec.defaultOptionId
        is StudioParamSpec.Range -> spec.defaultValue
        is StudioParamSpec.Color -> spec.defaultHex
        is StudioParamSpec.BlockRef -> spec.defaultBlockId
        is StudioParamSpec.ItemRef -> spec.defaultItemId
        is StudioParamSpec.SoundRef -> spec.defaultSoundId
        is StudioParamSpec.Transform2D -> spec.defaultTransform
        is StudioParamSpec.PresetRef -> spec.defaultPresetId
    }

    /**
     * 对来自剪贴板或磁盘草稿箱的外部参数值执行强类型归一化与边界夹紧，杜绝类型异常或未消毒长文本流入导出拼装器。
     */
    fun coerceParamValue(spec: StudioParamSpec, rawValue: Any?): Any {
        if (rawValue == null) return defaultValueFor(spec)
        return when (spec) {
            is StudioParamSpec.GroupHeader -> (rawValue as? Boolean) ?: spec.defaultExpanded
            is StudioParamSpec.Toggle -> when (rawValue) {
                is Boolean -> rawValue
                is String -> rawValue.trim().equals("true", ignoreCase = true)
                else -> spec.defaultValue
            }
            is StudioParamSpec.Range -> {
                val num = when (rawValue) {
                    is Number -> rawValue.toDouble()
                    is String -> rawValue.trim().split(' ').firstOrNull()?.toDoubleOrNull()
                    else -> null
                }
                if (num != null && num.isFinite()) {
                    num.coerceIn(spec.minValue, spec.maxValue)
                } else {
                    spec.defaultValue
                }
            }
            is StudioParamSpec.Choice -> {
                val s = rawValue.toString().trim()
                spec.options.firstOrNull { it.optionId.equals(s, ignoreCase = true) }?.optionId ?: spec.defaultOptionId
            }
            is StudioParamSpec.Color -> {
                val s = rawValue.toString().trim().removePrefix("#").uppercase(Locale.ROOT)
                val clean = if (spec.allowAlpha && s.matches(Regex("^[0-9A-F]{8}$"))) {
                    "#$s"
                } else if (!spec.allowAlpha && s.matches(Regex("^[0-9A-F]{6}$"))) {
                    "#$s"
                } else if (spec.allowAlpha && s.matches(Regex("^[0-9A-F]{6}$"))) {
                    "#FF$s"
                } else if (!spec.allowAlpha && s.matches(Regex("^[0-9A-F]{8}$"))) {
                    "#${s.substring(2)}"
                } else {
                    null
                }
                clean ?: spec.defaultHex
            }
            is StudioParamSpec.Text -> rawValue.toString()
                .replace('\r', ' ')
                .replace('\n', ' ')
                .take(spec.maxLength.coerceAtLeast(1))
            is StudioParamSpec.Transform2D -> (rawValue as? StudioTransform2D) ?: spec.defaultTransform
            is StudioParamSpec.PresetRef -> rawValue.toString().trim().replace('\r', ' ').replace('\n', ' ').take(96)
            is StudioParamSpec.BlockRef -> {
                val clean = rawValue.toString().trim().lowercase(Locale.ROOT)
                if (clean.matches(Regex("""^[a-z0-9_.-]+:[a-z0-9_./-]+$"""))) clean.take(128) else spec.defaultBlockId
            }
            is StudioParamSpec.ItemRef -> {
                val clean = rawValue.toString().trim().lowercase(Locale.ROOT)
                if (clean.matches(Regex("""^[a-z0-9_.-]+:[a-z0-9_./-]+$"""))) clean.take(128) else spec.defaultItemId
            }
            is StudioParamSpec.SoundRef -> rawValue.toString()
                .trim()
                .replace('\r', ' ')
                .replace('\n', ' ')
                .take(160)
        }
    }

    fun setParamValue(targetId: String, paramId: String, value: Any): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        return applyParamMutationInternal(targetId, paramId, value, markUnsaved = true)
    }

    private fun applyParamMutationInternal(
        targetId: String,
        paramId: String,
        value: Any,
        markUnsaved: Boolean
    ): Boolean {
        val target = targets().firstOrNull { it.targetId == targetId }
        val spec = target?.buildParams()?.firstOrNull { it.paramId == paramId && it !is StudioParamSpec.GroupHeader }
        val normalized = if (spec != null) coerceParamValue(spec, value) else value
        val bucket = valuesByTarget.computeIfAbsent(targetId) { LinkedHashMap() }
        val prev = bucket.put(paramId, normalized)
        if (prev == normalized) return true

        if (target != null) {
            val derived = runCatching { target.onParamMutated(paramId, normalized, snapshotValues(target)) }.getOrDefault(emptyMap())
            if (derived.isNotEmpty()) {
                val specMap = target.buildParams().associateBy { it.paramId }
                for ((dk, dv) in derived) {
                    if (dk == paramId) continue
                    val dSpec = specMap[dk] ?: continue
                    if (dSpec is StudioParamSpec.GroupHeader) continue
                    bucket[dk] = coerceParamValue(dSpec, dv)
                }
            }
        }
        if (markUnsaved) {
            hasUnsavedChanges = true
        }
        stateRevision++
        if (targetId == activeTargetId && paramId == "op") {
            ensureValidExportTabSelected()
        }
        if (previewActive && targetId == activeTargetId) {
            livePreviewDirty = true
        }
        return true
    }

    fun resetActiveTarget(): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val target = currentTarget() ?: return false
        val bucket = valuesByTarget.computeIfAbsent(target.targetId) { LinkedHashMap() }
        bucket.clear()
        for (spec in target.buildParams()) {
            if (spec !is StudioParamSpec.GroupHeader) {
                bucket[spec.paramId] = defaultValueFor(spec)
            }
        }
        hasUnsavedChanges = true
        stateRevision++
        ensureValidExportTabSelected()
        if (previewActive) {
            livePreviewDirty = true
        }
        postFeedback(true, "epiphy_surface2d.studio.toast.reset")
        return true
    }

    fun snapshotValues(target: StudioTargetDescriptor): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for (spec in target.buildParams()) {
            if (spec is StudioParamSpec.GroupHeader) continue
            out[spec.paramId] = getParamValue(target.targetId, spec)
        }
        return out
    }

    fun exportActiveBundle(): StudioExportBundle? {
        val target = currentTarget() ?: return null
        return runCatching { target.exportAll(snapshotValues(target)) }.getOrNull()
    }

    fun formatContentFor(bundle: StudioExportBundle?, tab: ExportFormatTab): String {
        if (bundle == null) return ""
        return when (tab) {
            ExportFormatTab.V7_JSON -> bundle.v7StepJson
            ExportFormatTab.DEFINE_PRESET -> bundle.definePresetJson
            ExportFormatTab.FLAT_COMMAND -> bundle.flatCommand
            ExportFormatTab.KUBEJS -> bundle.kubeJsSnippet
        }
    }

    fun triggerActivePreview(): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val target = currentTarget() ?: return false
        val snap = snapshotValues(target)
        val fb = runCatching { target.triggerPreview(snap) }
            .getOrElse { PanelActionFeedback(false, "epiphy_surface2d.panel.toast.actionFailed") }
        previewActive = fb.ok
        livePreviewDirty = false
        lastLivePreviewSyncMs = System.currentTimeMillis()
        lastSyncedAudioSoundId = (snap["sound"] as? String)?.trim()
        postFeedback(fb.ok, fb.messageKey, fb.args)
        return fb.ok
    }

    fun stopActivePreview() {
        val target = currentTarget()
        if (target != null) {
            runCatching { target.stopPreview() }
        }
        runCatching { ControlPanelRegistry.studioMediaHost()?.stopAudition() }
        previewActive = false
        livePreviewDirty = false
        lastSyncedAudioSoundId = null
    }

    /**
     * 按 60ms 节流窗口同步活跃实景预览或试播声道（建议在 Screen `tick()` 或独立更新周期驱动，不耦合 `render` 副作用）。
     */
    fun syncLivePreview(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!previewActive || !livePreviewDirty || isReadOnlyLocked) return false
        if (nowMs - lastLivePreviewSyncMs < 60L) return false
        val target = currentTarget() ?: run {
            livePreviewDirty = false
            return false
        }
        livePreviewDirty = false
        lastLivePreviewSyncMs = nowMs
        val snap = snapshotValues(target)

        if (dev.epiphy.api.panel.StudioPreviewCapability.AUDIO_AUDITION in target.previewCapabilities) {
            val host = ControlPanelRegistry.studioMediaHost()
            val curSound = (snap["sound"] as? String)?.trim().orEmpty()
            val anchorMode = ((snap["anchorMode"] as? String) ?: "pos").trim().lowercase(Locale.ROOT)
            val falloff = ((snap["falloff"] as? String) ?: "smooth").trim().lowercase(Locale.ROOT)
            val curvePoints = ((snap["curvePoints"] as? String) ?: "0.0:1.0,0.35:0.85,0.7:0.35,1.0:0.0").trim()
            val wireFalloff = if (falloff == "custom") "custom:$curvePoints" else falloff
            val range = ((snap["range"] as? Number)?.toFloat() ?: 32.0f).coerceIn(4f, 128f)
            val volume = ((snap["volume"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0.1f, 2.0f)
            val pitch = ((snap["pitch"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0.5f, 2.0f)
            val spatial3D = (anchorMode != "global_2d" && falloff != "flat")
            if (host != null && curSound.isNotEmpty() && curSound == lastSyncedAudioSoundId) {
                val modulated = runCatching {
                    host.modulateAudition(volume, pitch, range, wireFalloff, spatial3D)
                }.getOrDefault(false)
                if (modulated) return true
            }
            val fb = runCatching { target.triggerPreview(snap) }.getOrNull()
            if (fb != null && fb.ok) {
                lastSyncedAudioSoundId = curSound
                return true
            }
            return false
        }

        if (dev.epiphy.api.panel.StudioPreviewCapability.WORLD_LIVE_PREVIEW in target.previewCapabilities) {
            val fb = runCatching { target.triggerPreview(snap) }.getOrNull()
            return fb?.ok == true
        }
        return false
    }

    private fun buildStagedValuesAndDiff(
        target: StudioTargetDescriptor,
        incoming: Map<String, Any>,
        mode: ImportApplyMode
    ): Pair<LinkedHashMap<String, Any>, ImportDiffSummary> {
        ensureTargetDefaultsPopulated(target)
        val beforeSnap = snapshotValues(target)
        val staged = LinkedHashMap<String, Any>()
        val editableSpecs = target.buildParams().filter { it !is StudioParamSpec.GroupHeader }
        val specsById = editableSpecs.associateBy { it.paramId }

        for (spec in editableSpecs) {
            staged[spec.paramId] = if (mode == ImportApplyMode.REPLACE) {
                defaultValueFor(spec)
            } else {
                beforeSnap[spec.paramId] ?: defaultValueFor(spec)
            }
        }
        for ((k, v) in incoming) {
            val spec = specsById[k] ?: continue
            val coerced = coerceParamValue(spec, v)
            staged[k] = coerced
            val derived = runCatching { target.onParamMutated(k, coerced, staged) }.getOrDefault(emptyMap())
            for ((dk, dv) in derived) {
                if (dk == k || dk in incoming) continue
                val dSpec = specsById[dk] ?: continue
                staged[dk] = coerceParamValue(dSpec, dv)
            }
        }

        val changed = ArrayList<String>()
        val resetFields = ArrayList<String>()
        for (spec in editableSpecs) {
            val pid = spec.paramId
            val oldV = beforeSnap[pid]
            val newV = staged[pid]
            if (oldV != newV) {
                if (pid in incoming) {
                    changed.add(pid)
                } else if (mode == ImportApplyMode.REPLACE) {
                    resetFields.add(pid)
                } else {
                    changed.add(pid)
                }
            }
        }
        return staged to ImportDiffSummary(target.targetId, mode, changed, resetFields)
    }

    /**
     * 无副作用预览剪贴板导入结果与字段差异（不会改动任何现有表单状态）。
     */
    fun previewClipboardImport(
        rawText: String,
        mode: ImportApplyMode = importApplyMode
    ): Pair<StudioImportOutcome, ImportDiffSummary?> {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) {
            return StudioImportOutcome.Unmatched to null
        }
        val ordered = ArrayList<StudioTargetDescriptor>()
        currentTarget()?.let { ordered.add(it) }
        for (t in targets()) {
            if (t.targetId != activeTargetId) ordered.add(t)
        }
        var firstRejection: StudioImportOutcome.Rejected? = null
        for (candidate in ordered) {
            val outcome = runCatching { candidate.parseImport(trimmed) }.getOrDefault(StudioImportOutcome.Unmatched)
            when (outcome) {
                is StudioImportOutcome.Accepted -> {
                    if (outcome.values.isNotEmpty()) {
                        val (_, diff) = buildStagedValuesAndDiff(candidate, outcome.values, mode)
                        return outcome to diff
                    }
                }
                is StudioImportOutcome.Rejected -> {
                    if (firstRejection == null) firstRejection = outcome
                }
                StudioImportOutcome.Unmatched -> {}
            }
        }
        return (firstRejection ?: StudioImportOutcome.Unmatched) to null
    }

    fun importFromClipboardText(
        rawText: String,
        mode: ImportApplyMode = importApplyMode
    ): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) {
            postFeedback(false, "epiphy_surface2d.studio.toast.importFailed")
            return false
        }
        val ordered = ArrayList<StudioTargetDescriptor>()
        currentTarget()?.let { ordered.add(it) }
        for (t in targets()) {
            if (t.targetId != activeTargetId) ordered.add(t)
        }
        var firstRejection: StudioImportOutcome.Rejected? = null
        for (candidate in ordered) {
            val outcome = runCatching { candidate.parseImport(trimmed) }.getOrDefault(StudioImportOutcome.Unmatched)
            when (outcome) {
                is StudioImportOutcome.Accepted -> {
                    if (outcome.values.isNotEmpty()) {
                        val (staged, diff) = buildStagedValuesAndDiff(candidate, outcome.values, mode)
                        selectTarget(candidate.targetId)
                        val bucket = valuesByTarget.computeIfAbsent(candidate.targetId) { LinkedHashMap() }
                        bucket.clear()
                        bucket.putAll(staged)
                        lastImportDiff = diff
                        hasUnsavedChanges = true
                        stateRevision++
                        ensureValidExportTabSelected()
                        if (previewActive) livePreviewDirty = true
                        val modeLabel = if (mode == ImportApplyMode.REPLACE) "REPLACE" else "MERGE"
                        postFeedback(
                            true,
                            "epiphy_surface2d.studio.toast.importedWithDiff",
                            listOf(candidate.targetId, modeLabel, diff.changedFields.size, diff.resetToDefaultFields.size)
                        )
                        return true
                    }
                }
                is StudioImportOutcome.Rejected -> {
                    if (firstRejection == null) firstRejection = outcome
                }
                StudioImportOutcome.Unmatched -> {}
            }
        }
        if (firstRejection != null) {
            postFeedback(false, firstRejection.reasonKey, firstRejection.reasonArgs)
        } else {
            postFeedback(false, "epiphy_surface2d.studio.toast.importFailed")
        }
        return false
    }

    /**
     * 请求保存草稿：
     * - 当 `forceOverwrite == false` 且目标磁盘文件名已存在、又并非当前已载入草稿本身时，挂起同名覆盖确认，不直接静默覆盖；
     * - 当 `forceOverwrite == true` 或保存回当前正在编辑的草稿时，原子落盘并清除 [hasUnsavedChanges]。
     */
    fun saveDraft(rawNameOrTitle: String, forceOverwrite: Boolean = true): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val target = currentTarget() ?: return false
        val cleanTitle = StudioDraftStorage.sanitizeDisplayTitle(rawNameOrTitle)
        val slug = StudioDraftStorage.sanitizeDraftName(cleanTitle)
        if (cleanTitle == null || slug == null) {
            postFeedback(false, "epiphy_surface2d.studio.toast.draftFailed")
            return false
        }
        if (!forceOverwrite && slug != loadedDraftSlug && StudioDraftStorage.draftExists(cleanTitle)) {
            pendingOverwriteDraftTitle = cleanTitle
            postFeedback(true, "epiphy_surface2d.studio.toast.draftOverwriteConfirm", listOf(cleanTitle))
            return false
        }
        val ok = StudioDraftStorage.saveDraft(cleanTitle, target.targetId, snapshotValues(target))
        if (ok) {
            currentDraftTitle = cleanTitle
            loadedDraftSlug = slug
            pendingOverwriteDraftTitle = null
            hasUnsavedChanges = false
            postFeedback(true, "epiphy_surface2d.studio.toast.draftSavedNamed", listOf(cleanTitle, slug))
        } else {
            postFeedback(false, "epiphy_surface2d.studio.toast.draftFailed")
        }
        return ok
    }

    fun requestSaveDraftInteractive(rawNameOrTitle: String): Boolean =
        saveDraft(rawNameOrTitle, forceOverwrite = false)

    fun confirmOverwriteDraft(): Boolean {
        val pending = pendingOverwriteDraftTitle ?: return false
        return saveDraft(pending, forceOverwrite = true)
    }

    fun cancelOverwriteDraft() {
        pendingOverwriteDraftTitle = null
    }

    fun saveDraftAsCopy(rawNameOrTitle: String): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val copyTitle = StudioDraftStorage.suggestNonConflictingTitle(rawNameOrTitle)
        if (copyTitle == null) {
            postFeedback(false, "epiphy_surface2d.studio.toast.draftFailed")
            return false
        }
        return saveDraft(copyTitle, forceOverwrite = true)
    }

    fun loadDraft(rawNameOrSlug: String, mode: ImportApplyMode = ImportApplyMode.REPLACE): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val loaded = StudioDraftStorage.loadDraft(rawNameOrSlug)
        if (loaded == null) {
            postFeedback(false, "epiphy_surface2d.studio.toast.draftFailed")
            return false
        }
        val target = targets().firstOrNull { it.targetId.equals(loaded.targetId, ignoreCase = true) }
        if (target == null) {
            postFeedback(false, "epiphy_surface2d.studio.toast.draftFailed")
            return false
        }
        val (staged, diff) = buildStagedValuesAndDiff(target, loaded.values, mode)
        selectTarget(target.targetId)
        val bucket = valuesByTarget.computeIfAbsent(target.targetId) { LinkedHashMap() }
        bucket.clear()
        bucket.putAll(staged)
        lastImportDiff = diff
        currentDraftTitle = loaded.displayTitle
        loadedDraftSlug = loaded.fileSlug
        pendingOverwriteDraftTitle = null
        hasUnsavedChanges = false
        stateRevision++
        ensureValidExportTabSelected()
        activeModal = ModalState.None
        postFeedback(true, "epiphy_surface2d.studio.toast.draftLoaded", listOf(loaded.displayTitle))
        return true
    }

    fun deleteDraft(rawNameOrSlug: String): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val ok = StudioDraftStorage.deleteDraft(rawNameOrSlug)
        if (ok) {
            val slug = StudioDraftStorage.sanitizeDraftName(rawNameOrSlug)
            if (slug != null && slug == loadedDraftSlug) {
                loadedDraftSlug = null
            }
            val title = StudioDraftStorage.lastDeletedDisplayTitle() ?: rawNameOrSlug
            postFeedback(true, "epiphy_surface2d.studio.toast.draftDeletedCanUndo", listOf(title))
        }
        return ok
    }

    fun restoreLastDeletedDraft(): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val restored = StudioDraftStorage.restoreLastDeletedDraft() ?: return false
        postFeedback(true, "epiphy_surface2d.studio.toast.draftRestored", listOf(restored.displayTitle))
        return true
    }

    /**
     * 请求关闭 Studio：若当前存在未保存修改且尚未处于关闭确认弹窗，则打开确认模态框并返回 `false`。
     */
    fun requestCloseStudio(): Boolean {
        if (hasUnsavedChanges && !isReadOnlyLocked && activeModal != ModalState.UnsavedCloseConfirm) {
            activeModal = ModalState.UnsavedCloseConfirm
            return false
        }
        activeModal = ModalState.None
        return true
    }

    fun discardChangesAndAllowClose(): Boolean {
        hasUnsavedChanges = false
        pendingOverwriteDraftTitle = null
        activeModal = ModalState.None
        return true
    }

    fun postFeedback(ok: Boolean, key: String, args: List<Any> = emptyList()) {
        feedbackBanner = FeedbackBanner(ok, key, args, System.currentTimeMillis())
    }

    fun expireFeedbackIfElapsed(nowMs: Long = System.currentTimeMillis(), ttlMs: Long = 3800L) {
        val fb = feedbackBanner ?: return
        if (nowMs - fb.createdAtMs >= ttlMs) {
            feedbackBanner = null
        }
    }
}
