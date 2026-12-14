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
 * 1. 采用**按能力目标隔离的编辑会话模型（[TargetEditSession]）**：每个 `targetId` 独立持有自身参数表、草稿显示标题、
 *    已关联磁盘草稿标识（`loadedDraftSlug`）与未保存脏标记（`dirty`），杜绝跨目标切换后保存覆盖错草稿或误清其他目标脏状态；
 * 2. 统一普通保存与退出保存的覆盖冲突语义（[saveDraft] / [requestSaveDirtySessionsForExit]）：凡磁盘同名草稿不属于当前目标已载入会话、
 *    或磁盘草稿归属另一 `targetId`、或多个待保存会话指向同一磁盘文件名时，一律拦截并转入显式覆盖确认或另存为；
 * 3. 提供两阶段交互式剪贴板导入预览（[beginClipboardImportInteractive] -> [ModalState.ImportDiffConfirm] -> [confirmPendingClipboardImport]）：
 *    在真正回填修改会话前先展示目标匹配、逐字段 `旧值 -> 新值` 与默认重置清单，支持预览窗内实时切换替换/合并模式；
 * 4. 严格遵守 [BusOperatingMode.FAULT_QUARANTINED] 故障只读隔离策略（`S02`）；
 * 5. 已知边界：草稿写入统一委托 [StudioDraftStorage]，仅限 `<gameDir>/epiphy-data/studio-drafts/`。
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

    data class FieldChangePreview(
        val paramId: String,
        val labelKey: String,
        val beforeText: String,
        val afterText: String,
        val isResetToDefault: Boolean
    )

    data class PendingClipboardImport(
        val rawText: String,
        val targetId: String,
        val mode: ImportApplyMode,
        val incomingValues: Map<String, Any>,
        val stagedValues: LinkedHashMap<String, Any>,
        val diff: ImportDiffSummary,
        val fieldChanges: List<FieldChangePreview>
    )

    /**
     * 按 `targetId` 独立维护的编辑会话状态，保证参数修改、草稿归属与未保存标记粒度严格一致。
     */
    data class TargetEditSession(
        val targetId: String,
        val values: LinkedHashMap<String, Any> = LinkedHashMap(),
        var draftTitle: String = defaultDraftTitleFor(targetId),
        var loadedDraftSlug: String? = null,
        var loadedDraftRevision: String? = null,
        var dirty: Boolean = false
    )

    private sealed interface SaveDraftOutcome {
        data object Saved : SaveDraftOutcome
        data class ConflictRequiresConfirmation(val cleanTitle: String) : SaveDraftOutcome
        data object Failed : SaveDraftOutcome
    }

    sealed interface ExitSaveOutcome {
        data object AllSavedAndReadyToClose : ExitSaveOutcome
        data class ConflictRequiresResolution(
            val conflictTargetId: String,
            val draftTitle: String
        ) : ExitSaveOutcome
        data object Failed : ExitSaveOutcome
    }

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
        data object ImportDiffConfirm : ModalState()
        data object UnsavedCloseConfirm : ModalState()
    }

    data class FeedbackBanner(
        val ok: Boolean,
        val messageKey: String,
        val args: List<Any> = emptyList(),
        val createdAtMs: Long = System.currentTimeMillis()
    )

    companion object {
        fun defaultDraftTitleFor(targetId: String): String {
            val sanitized = targetId.trim()
                .lowercase(Locale.ROOT)
                .map { ch -> if (ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '-') ch else '_' }
                .joinToString("")
                .replace(Regex("_+"), "_")
                .trim('_')
                .ifEmpty { "studio" }
            return "${sanitized}_draft".take(56)
        }

        internal fun formatPreviewValue(raw: Any?): String = when (raw) {
            null -> "-"
            is StudioTransform2D -> String.format(
                Locale.ROOT,
                "%s(%.2f,%.2f,%.2fx,%.0f°)",
                raw.anchor,
                raw.x,
                raw.y,
                raw.scale,
                raw.angle
            )
            is Double -> if (raw == raw.toLong().toDouble()) {
                String.format(Locale.ROOT, "%.1f", raw)
            } else {
                String.format(Locale.ROOT, "%.2f", raw)
            }
            is Float -> String.format(Locale.ROOT, "%.2f", raw)
            else -> raw.toString()
        }
    }

    private val sessionsByTarget = LinkedHashMap<String, TargetEditSession>()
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

    private data class Overwrite(val target: String, val title: String, val revision: String?)
    private var pending: Overwrite? = null
    val pendingOverwriteDraftTitle: String? get() = pending?.title

    private fun requestConfirmation(target: String, title: String) {
        pending = Overwrite(target, title, StudioDraftStorage.readDraftRevisionToken(title))
    }

    var pendingClipboardImport: PendingClipboardImport? = null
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

    /** 当前激活目标所属编辑会话的草稿显示标题。 */
    val currentDraftTitle: String
        get() {
            val tid = currentTarget()?.targetId ?: activeTargetId ?: return "studio_draft"
            return sessionFor(tid).draftTitle
        }

    /** 当前激活目标所属编辑会话已关联的磁盘草稿文件名（未载入/未保存过时为 `null`）。 */
    val loadedDraftSlug: String?
        get() {
            val tid = currentTarget()?.targetId ?: activeTargetId ?: return null
            return sessionFor(tid).loadedDraftSlug
        }

    /** 当前激活目标自身是否存在未保存修改。 */
    val isActiveTargetDirty: Boolean
        get() {
            val tid = currentTarget()?.targetId ?: activeTargetId ?: return false
            return sessionFor(tid).dirty
        }

    /** 任意目标编辑会话存在未保存修改时即为 `true`。 */
    val hasUnsavedChanges: Boolean
        get() = sessionsByTarget.values.any { it.dirty }

    private fun sessionFor(targetId: String): TargetEditSession =
        sessionsByTarget.getOrPut(targetId) { TargetEditSession(targetId = targetId) }

    fun draftTitleForTarget(targetId: String): String =
        sessionFor(targetId).draftTitle

    fun loadedDraftSlugForTarget(targetId: String): String? =
        sessionFor(targetId).loadedDraftSlug

    fun isTargetDirty(targetId: String): Boolean =
        sessionsByTarget[targetId]?.dirty == true

    /**
     * 按已注册目标顺序返回所有处于 `dirty == true` 的能力目标 ID 列表。
     */
    fun dirtyTargetIds(): List<String> {
        val ordered = LinkedHashSet<String>()
        for (t in targets()) {
            if (sessionsByTarget[t.targetId]?.dirty == true) {
                ordered.add(t.targetId)
            }
        }
        for ((tid, session) in sessionsByTarget) {
            if (session.dirty) {
                ordered.add(tid)
            }
        }
        return ordered.toList()
    }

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
            for (s in sessionsByTarget.values) {
                s.dirty = false
            }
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
        pending = null
        pendingClipboardImport = null
        ensureTargetDefaultsPopulated(found)
        ensureValidExportTabSelected()
    }

    private fun ensureTargetDefaultsPopulated(target: StudioTargetDescriptor) {
        val bucket = sessionFor(target.targetId).values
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
        refreshPendingClipboardImportForCurrentMode()
        return importApplyMode
    }

    fun setImportApplyMode(mode: ImportApplyMode) {
        importApplyMode = mode
        refreshPendingClipboardImportForCurrentMode()
    }

    /**
     * 在导入差异预览弹窗内切换「替换 / 合并」模式并实时重算字段差异清单。
     */
    fun toggleImportModeInPreview(): ImportApplyMode = toggleImportApplyMode()

    fun updateDraftTitleInput(rawInput: String) {
        val tid = currentTarget()?.targetId ?: activeTargetId ?: return
        val session = sessionFor(tid)
        session.draftTitle = rawInput.replace('\r', ' ').replace('\n', ' ').take(64)
        if (pendingOverwriteDraftTitle != null && pendingOverwriteDraftTitle != session.draftTitle.trim()) {
            pending = null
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
        if (isReadOnlyLocked && (
                modal is ModalState.ColorPicker ||
                    modal is ModalState.BlockItemPicker ||
                    modal is ModalState.AudioBrowser ||
                    modal is ModalState.ImportDiffConfirm
                )
        ) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return
        }
        activeModal = modal
    }

    fun closeModal() {
        pending = null
        pendingClipboardImport = null
        activeModal = ModalState.None
    }

    fun getParamValue(targetId: String, spec: StudioParamSpec): Any {
        val bucket = sessionFor(targetId).values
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
        val session = sessionFor(targetId)
        val bucket = session.values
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
            session.dirty = true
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
        val session = sessionFor(target.targetId)
        val bucket = session.values
        bucket.clear()
        for (spec in target.buildParams()) {
            if (spec !is StudioParamSpec.GroupHeader) {
                bucket[spec.paramId] = defaultValueFor(spec)
            }
        }
        session.dirty = true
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

    private fun buildStagedImportPlan(
        target: StudioTargetDescriptor,
        rawText: String,
        incoming: Map<String, Any>,
        mode: ImportApplyMode
    ): PendingClipboardImport {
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
        val fieldChanges = ArrayList<FieldChangePreview>()
        for (spec in editableSpecs) {
            val pid = spec.paramId
            val oldV = beforeSnap[pid]
            val newV = staged[pid]
            if (oldV != newV) {
                val isReset = pid !in incoming && mode == ImportApplyMode.REPLACE
                if (isReset) {
                    resetFields.add(pid)
                } else {
                    changed.add(pid)
                }
                fieldChanges.add(
                    FieldChangePreview(
                        paramId = pid,
                        labelKey = spec.labelKey,
                        beforeText = formatPreviewValue(oldV),
                        afterText = formatPreviewValue(newV),
                        isResetToDefault = isReset
                    )
                )
            }
        }
        val diff = ImportDiffSummary(target.targetId, mode, changed, resetFields)
        return PendingClipboardImport(
            rawText = rawText,
            targetId = target.targetId,
            mode = mode,
            incomingValues = LinkedHashMap(incoming),
            stagedValues = staged,
            diff = diff,
            fieldChanges = fieldChanges
        )
    }

    private fun refreshPendingClipboardImportForCurrentMode() {
        val current = pendingClipboardImport ?: return
        val target = targets().firstOrNull { it.targetId == current.targetId } ?: return
        pendingClipboardImport = buildStagedImportPlan(target, current.rawText, current.incomingValues, importApplyMode)
    }

    private fun resolveImportCandidate(
        rawText: String
    ): Pair<StudioTargetDescriptor?, StudioImportOutcome> {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) {
            return null to StudioImportOutcome.Unmatched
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
                        return candidate to outcome
                    }
                }
                is StudioImportOutcome.Rejected -> {
                    if (firstRejection == null) firstRejection = outcome
                }
                StudioImportOutcome.Unmatched -> {}
            }
        }
        return null to (firstRejection ?: StudioImportOutcome.Unmatched)
    }

    /**
     * 无副作用预览剪贴板导入结果与字段差异（不会改动任何现有表单状态）。
     */
    fun previewClipboardImport(
        rawText: String,
        mode: ImportApplyMode = importApplyMode
    ): Pair<StudioImportOutcome, ImportDiffSummary?> {
        val (candidate, outcome) = resolveImportCandidate(rawText)
        if (candidate != null && outcome is StudioImportOutcome.Accepted) {
            val plan = buildStagedImportPlan(candidate, rawText.trim(), outcome.values, mode)
            return outcome to plan.diff
        }
        return outcome to null
    }

    /**
     * GUI 交互式导入第一阶段：校验并计算逐字段差异后打开 [ModalState.ImportDiffConfirm] 模态预览窗，
     * 在用户确认前**绝不修改**任何目标会话参数或激活目标。
     */
    fun beginClipboardImportInteractive(rawText: String): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) {
            postFeedback(false, "epiphy_surface2d.studio.toast.importFailed")
            return false
        }
        val (candidate, outcome) = resolveImportCandidate(trimmed)
        if (candidate != null && outcome is StudioImportOutcome.Accepted) {
            pendingClipboardImport = buildStagedImportPlan(candidate, trimmed, outcome.values, importApplyMode)
            activeModal = ModalState.ImportDiffConfirm
            return true
        }
        if (outcome is StudioImportOutcome.Rejected) {
            postFeedback(false, outcome.reasonKey, outcome.reasonArgs)
        } else {
            postFeedback(false, "epiphy_surface2d.studio.toast.importFailed")
        }
        return false
    }

    /**
     * GUI 交互式导入第二阶段：用户检查完差异清单后确认应用回填。
     */
    fun confirmPendingClipboardImport(): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val pending = pendingClipboardImport ?: return false
        val target = targets().firstOrNull { it.targetId == pending.targetId } ?: run {
            pendingClipboardImport = null
            activeModal = ModalState.None
            return false
        }
        commitStagedImportPlan(target, pending)
        return true
    }

    /**
     * 取消挂起的剪贴板导入预览，保持原编辑会话零改动。
     */
    fun cancelPendingClipboardImport() {
        pendingClipboardImport = null
        if (activeModal == ModalState.ImportDiffConfirm) {
            activeModal = ModalState.None
        }
    }

    private fun commitStagedImportPlan(target: StudioTargetDescriptor, plan: PendingClipboardImport) {
        selectTarget(target.targetId)
        val session = sessionFor(target.targetId)
        session.values.clear()
        session.values.putAll(plan.stagedValues)
        session.dirty = true
        lastImportDiff = plan.diff
        pendingClipboardImport = null
        activeModal = ModalState.None
        stateRevision++
        ensureValidExportTabSelected()
        if (previewActive) livePreviewDirty = true
        val modeLabel = if (plan.mode == ImportApplyMode.REPLACE) "REPLACE" else "MERGE"
        postFeedback(
            true,
            "epiphy_surface2d.studio.toast.importedWithDiff",
            listOf(target.targetId, modeLabel, plan.diff.changedFields.size, plan.diff.resetToDefaultFields.size)
        )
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
        val (candidate, outcome) = resolveImportCandidate(trimmed)
        if (candidate != null && outcome is StudioImportOutcome.Accepted) {
            val plan = buildStagedImportPlan(candidate, trimmed, outcome.values, mode)
            commitStagedImportPlan(candidate, plan)
            return true
        }
        if (outcome is StudioImportOutcome.Rejected) {
            postFeedback(false, outcome.reasonKey, outcome.reasonArgs)
        } else {
            postFeedback(false, "epiphy_surface2d.studio.toast.importFailed")
        }
        return false
    }

    /**
     * 判断目标会话向指定草稿标题保存时是否需要用户显式确认覆盖：
     * 1. 磁盘尚无同名文件 -> 无需确认；
     * 2. 磁盘已有同名文件，但该文件记录的 `targetId` 与当前会话 `targetId` 不同 -> **必须确认**（阻断跨目标误覆盖）；
     * 3. 磁盘已有同名文件，且该 `slug` 并非当前目标会话自身关联的 `loadedDraftSlug` -> **必须确认**。
     */
    private fun needsOverwriteConfirmation(
        session: TargetEditSession,
        cleanTitle: String,
        slug: String
    ): Boolean {
        if (!StudioDraftStorage.draftExists(cleanTitle)) {
            return false
        }
        val existingOnDisk = StudioDraftStorage.loadDraft(slug)
        if (existingOnDisk != null && !existingOnDisk.targetId.equals(session.targetId, ignoreCase = true)) {
            return true
        }
        if (slug != session.loadedDraftSlug) {
            return true
        }
        // 已加载草稿的身份绑定到磁盘版本指纹：若外部删除并重建或篡改了同名文件，必须要求覆盖确认
        val expectedRev = session.loadedDraftRevision
        if (existingOnDisk != null && (expectedRev.isNullOrBlank() || existingOnDisk.revisionToken != expectedRev)) {
            return true
        }
        return false
    }

    private fun saveDraftForTargetInternal(
        target: StudioTargetDescriptor,
        rawNameOrTitle: String,
        allowConfirmedOverwrite: Boolean
    ): SaveDraftOutcome {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return SaveDraftOutcome.Failed
        }
        val cleanTitle = StudioDraftStorage.sanitizeDisplayTitle(rawNameOrTitle)
        val slug = StudioDraftStorage.sanitizeDraftName(cleanTitle)
        if (cleanTitle == null || slug == null) {
            postFeedback(false, "epiphy_surface2d.studio.toast.draftFailed")
            return SaveDraftOutcome.Failed
        }
        val session = sessionFor(target.targetId)
        fun promptOverwriteConflict(): SaveDraftOutcome {
            if (activeTargetId != target.targetId) {
                selectTarget(target.targetId)
            }
            session.draftTitle = cleanTitle
            requestConfirmation(target.targetId, cleanTitle)
            postFeedback(true, "epiphy_surface2d.studio.toast.draftOverwriteConfirm", listOf(cleanTitle))
            return SaveDraftOutcome.ConflictRequiresConfirmation(cleanTitle)
        }

        if (!allowConfirmedOverwrite && needsOverwriteConfirmation(session, cleanTitle, slug)) {
            return promptOverwriteConflict()
        }
        val expected = when {
            allowConfirmedOverwrite -> {
                val confirmation = pending ?: return SaveDraftOutcome.Failed
                if (confirmation.title != cleanTitle || confirmation.target != target.targetId) return SaveDraftOutcome.Failed
                pending = null
                confirmation.revision
            }
            session.loadedDraftSlug == slug -> session.loadedDraftRevision
            else -> null
        }
        val values = snapshotValues(target)
        val newRevisionToken = if (expected == null) {
            val result = StudioDraftStorage.publishDraft(cleanTitle, target.targetId, values)
            if (result.status == StudioDraftStorage.ExclusiveCreateStatus.ALREADY_EXISTS) return promptOverwriteConflict()
            result.receipt?.revisionToken
        } else {
            when (val result = StudioDraftStorage.saveDraftIfRevisionMatches(cleanTitle, target.targetId, values, expected)) {
                is StudioDraftStorage.ConditionalSaveResult.Saved -> result.revisionToken
                StudioDraftStorage.ConditionalSaveResult.RevisionConflict -> return promptOverwriteConflict()
                StudioDraftStorage.ConditionalSaveResult.Failed -> null
            }
        }
        if (newRevisionToken != null) {
            session.draftTitle = cleanTitle
            session.loadedDraftSlug = slug
            session.loadedDraftRevision = newRevisionToken
            session.dirty = false
            for ((otherId, otherSession) in sessionsByTarget) {
                if (otherId != target.targetId && otherSession.loadedDraftSlug == slug) {
                    otherSession.loadedDraftSlug = null
                    otherSession.loadedDraftRevision = null
                }
            }
            pending = null
            postFeedback(true, "epiphy_surface2d.studio.toast.draftSavedNamed", listOf(cleanTitle, slug))
            return SaveDraftOutcome.Saved
        } else {
            postFeedback(false, "epiphy_surface2d.studio.toast.draftFailed")
            return SaveDraftOutcome.Failed
        }
    }

    /**
     * 保存当前激活目标的草稿：默认遵循同名与跨目标覆盖保护（`allowConfirmedOverwrite = false`），
     * 仅在用户点击确认覆盖（[confirmOverwriteDraft]）或另存为不冲突副本（[saveDraftAsCopy]）时显式放行。
     */
    fun saveDraft(rawNameOrTitle: String, allowConfirmedOverwrite: Boolean = false): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val target = currentTarget() ?: return false
        return saveDraftForTargetInternal(target, rawNameOrTitle, allowConfirmedOverwrite) is SaveDraftOutcome.Saved
    }

    fun requestSaveDraftInteractive(rawNameOrTitle: String = currentDraftTitle): Boolean =
        saveDraft(rawNameOrTitle, allowConfirmedOverwrite = false)

    fun confirmOverwriteDraft(): Boolean {
        val pending = pendingOverwriteDraftTitle ?: return false
        return saveDraft(pending, allowConfirmedOverwrite = true)
    }

    fun cancelOverwriteDraft() {
        pending = null
    }

    fun saveDraftAsCopy(rawNameOrTitle: String): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val target = currentTarget() ?: return false
        val session = sessionFor(target.targetId)
        val saved = StudioDraftStorage.saveDraftAsCopyExclusive(rawNameOrTitle, target.targetId, snapshotValues(target))
        if (saved == null) {
            postFeedback(false, "epiphy_surface2d.studio.toast.draftFailed")
            return false
        }
        session.draftTitle = saved.displayTitle
        session.loadedDraftSlug = saved.fileSlug
        session.loadedDraftRevision = saved.revisionToken
        session.dirty = false
        pending = null
        postFeedback(true, "epiphy_surface2d.studio.toast.draftSavedNamed", listOf(saved.displayTitle, saved.fileSlug))
        return true
    }

    /**
     * 退出前统一保存所有存在未保存修改的目标会话：
     * - 与普通保存共享完全一致的冲突判定（绝不静默强制覆盖已有未关联草稿或跨目标草稿）；
     * - 若任意脏会话存在同名覆盖冲突或与其他待保存会话指向同一文件名，立即定位至该目标并打开草稿箱确认栏，
     *   保留其余未保存会话的脏状态。
     */
    fun requestSaveDirtySessionsForExit(): ExitSaveOutcome {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return ExitSaveOutcome.Failed
        }
        val dirtyIds = dirtyTargetIds()
        if (dirtyIds.isEmpty()) {
            closeModal()
            return ExitSaveOutcome.AllSavedAndReadyToClose
        }
        val targetsById = targets().associateBy { it.targetId }
        val claimedSlugsInBatch = HashSet<String>()
        val validatedBatch = ArrayList<Triple<StudioTargetDescriptor, String, String>>(dirtyIds.size)

        for (tid in dirtyIds) {
            val target = targetsById[tid] ?: continue
            val session = sessionFor(tid)
            val cleanTitle = StudioDraftStorage.sanitizeDisplayTitle(session.draftTitle)
            val slug = StudioDraftStorage.sanitizeDraftName(cleanTitle)
            if (cleanTitle == null || slug == null) {
                selectTarget(target.targetId)
                activeModal = ModalState.DraftDrawer
                postFeedback(false, "epiphy_surface2d.studio.toast.draftFailed")
                return ExitSaveOutcome.Failed
            }
            val batchSlugCollision = !claimedSlugsInBatch.add(slug)
            if (batchSlugCollision || needsOverwriteConfirmation(session, cleanTitle, slug)) {
                selectTarget(target.targetId)
                session.draftTitle = cleanTitle
                requestConfirmation(target.targetId, cleanTitle)
                activeModal = ModalState.DraftDrawer
                postFeedback(true, "epiphy_surface2d.studio.toast.draftOverwriteConfirm", listOf(cleanTitle))
                return ExitSaveOutcome.ConflictRequiresResolution(target.targetId, cleanTitle)
            }
            validatedBatch.add(Triple(target, cleanTitle, slug))
        }

        for ((target, cleanTitle, _) in validatedBatch) {
            when (val outcome = saveDraftForTargetInternal(target, cleanTitle, allowConfirmedOverwrite = false)) {
                SaveDraftOutcome.Saved -> Unit
                is SaveDraftOutcome.ConflictRequiresConfirmation -> {
                    // saveDraftForTargetInternal 已切换目标并设置 pendingOverwriteDraftTitle，此处严禁再次调用 selectTarget 清空确认状态
                    activeModal = ModalState.DraftDrawer
                    return ExitSaveOutcome.ConflictRequiresResolution(target.targetId, outcome.cleanTitle)
                }
                SaveDraftOutcome.Failed -> {
                    selectTarget(target.targetId)
                    activeModal = ModalState.DraftDrawer
                    return ExitSaveOutcome.Failed
                }
            }
        }
        closeModal()
        return ExitSaveOutcome.AllSavedAndReadyToClose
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
        val plan = buildStagedImportPlan(target, loaded.fileSlug, loaded.values, mode)
        selectTarget(target.targetId)
        val session = sessionFor(target.targetId)
        session.values.clear()
        session.values.putAll(plan.stagedValues)
        session.draftTitle = loaded.displayTitle
        session.loadedDraftSlug = loaded.fileSlug
        session.loadedDraftRevision = loaded.revisionToken
        session.dirty = false
        lastImportDiff = plan.diff
        pending = null
        stateRevision++
        ensureValidExportTabSelected()
        activeModal = ModalState.None
        postFeedback(true, "epiphy_surface2d.studio.toast.draftLoaded", listOf(loaded.displayTitle))
        return true
    }

    fun deleteDraft(rawNameOrSlug: String): Boolean {
        val slug = StudioDraftStorage.sanitizeDraftName(rawNameOrSlug) ?: return false
        val owner = sessionsByTarget.values.firstOrNull { it.loadedDraftSlug == slug }
        return deleteDraft(slug, if (owner != null) owner.loadedDraftRevision else StudioDraftStorage.readDraftRevisionToken(slug))
    }

    internal fun deleteDraft(rawNameOrSlug: String, revision: String?): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val ok = StudioDraftStorage.deleteDraft(rawNameOrSlug, revision)
        if (!ok) postFeedback(false, "epiphy_surface2d.studio.toast.draftDeleteConflict")
        if (ok) {
            val slug = StudioDraftStorage.sanitizeDraftName(rawNameOrSlug)
            if (slug != null) {
                for (session in sessionsByTarget.values) {
                    if (session.loadedDraftSlug == slug) {
                        session.loadedDraftSlug = null
                        session.loadedDraftRevision = null
                    }
                }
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
     * 请求关闭 Studio：若任意目标会话存在未保存修改且尚未处于关闭确认弹窗，则打开确认模态框并返回 `false`。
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
        for (session in sessionsByTarget.values) {
            session.dirty = false
        }
        pending = null
        pendingClipboardImport = null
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
