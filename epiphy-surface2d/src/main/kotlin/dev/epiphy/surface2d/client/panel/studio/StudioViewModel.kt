// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.StudioExportBundle
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.panel.StudioTransform2D
import java.util.Locale

/**
 * 独立 Studio 创作台无头视图状态机（面向 `ControlPanelRegistry` 消费跨模块 [StudioTargetDescriptor]，零兄弟模块引用）。
 *
 * 工作机制与已知边界：
 * 1. 管理当前选中的能力目标、参数草稿值、折叠分组、4 格式导出状态（空串表示不支持，UI 自动禁用复制）、
 *    剪贴板文本双向解析回填、半透明穿透模式开关与磁盘草稿箱读写；
 * 2. 严格遵守 [BusOperatingMode.FAULT_QUARANTINED] 故障只读隔离：隔离态下拒绝写磁盘草稿与触发实时试播预览；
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

    enum class ExportFormatTab {
        V7_JSON,
        DEFINE_PRESET,
        FLAT_COMMAND,
        KUBEJS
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
        selectTarget(chosen.targetId)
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
        for (spec in found.buildParams()) {
            if (spec is StudioParamSpec.GroupHeader) {
                expandedGroups.putIfAbsent("${found.targetId}::${spec.groupId}", spec.defaultExpanded)
            } else {
                getParamValue(found.targetId, spec)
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

    fun selectExportTab(tab: ExportFormatTab) {
        activeExportTab = tab
    }

    fun openModal(modal: ModalState) {
        activeModal = modal
    }

    fun closeModal() {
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
            is StudioParamSpec.PresetRef -> {
                val clean = rawValue.toString().trim().replace('\r', ' ').replace('\n', ' ').take(96)
                clean
            }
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

    fun setParamValue(targetId: String, paramId: String, value: Any) {
        val bucket = valuesByTarget.computeIfAbsent(targetId) { LinkedHashMap() }
        val prev = bucket.put(paramId, value)
        if (prev == value) return
        val target = targets().firstOrNull { it.targetId == targetId }
        if (target != null) {
            val derived = runCatching { target.onParamMutated(paramId, value, snapshotValues(target)) }.getOrDefault(emptyMap())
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
        stateRevision++
        if (previewActive && targetId == activeTargetId) {
            livePreviewDirty = true
        }
    }

    fun resetActiveTarget() {
        val target = currentTarget() ?: return
        val bucket = valuesByTarget.computeIfAbsent(target.targetId) { LinkedHashMap() }
        bucket.clear()
        for (spec in target.buildParams()) {
            if (spec !is StudioParamSpec.GroupHeader) {
                bucket[spec.paramId] = defaultValueFor(spec)
            }
        }
        stateRevision++
        if (previewActive) {
            livePreviewDirty = true
        }
        postFeedback(true, "epiphy_surface2d.studio.toast.reset")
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
     * 当 `previewActive == true` 且用户在表单或画布上修改了参数时，按 60ms 节流窗口把最新快照同步到活跃的实景预览或试播声道：
     * - 音频声场目标优先通过 [ControlPanelRegistry.studioMediaHost] 原位热调制音量、音高、半径与衰减曲线，零断流响应拖拽；
     * - 2D HUD / 3D 世界空间预览目标直接推送更新包刷新当前预览槽位，无需手动再次点击“实景试播”。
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

    fun importFromClipboardText(rawText: String): Boolean {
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
        for (candidate in ordered) {
            val parsed = runCatching { candidate.importFromText(trimmed) }.getOrNull()
            if (parsed != null && parsed.isNotEmpty()) {
                selectTarget(candidate.targetId)
                val validSpecs = candidate.buildParams().associateBy { it.paramId }
                for ((k, v) in parsed) {
                    val spec = validSpecs[k] ?: continue
                    if (spec is StudioParamSpec.GroupHeader) continue
                    setParamValue(candidate.targetId, k, coerceParamValue(spec, v))
                }
                postFeedback(true, "epiphy_surface2d.studio.toast.imported", listOf(candidate.targetId))
                return true
            }
        }
        postFeedback(false, "epiphy_surface2d.studio.toast.importFailed")
        return false
    }

    fun saveDraft(rawName: String): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        val target = currentTarget() ?: return false
        val ok = StudioDraftStorage.saveDraft(rawName, target.targetId, snapshotValues(target))
        postFeedback(
            ok,
            if (ok) "epiphy_surface2d.studio.toast.draftSaved" else "epiphy_surface2d.studio.toast.draftFailed"
        )
        return ok
    }

    fun loadDraft(rawName: String): Boolean {
        val loaded = StudioDraftStorage.loadDraft(rawName)
        if (loaded == null) {
            postFeedback(false, "epiphy_surface2d.studio.toast.draftFailed")
            return false
        }
        val target = targets().firstOrNull { it.targetId.equals(loaded.targetId, ignoreCase = true) }
        if (target == null) {
            postFeedback(false, "epiphy_surface2d.studio.toast.draftFailed")
            return false
        }
        selectTarget(target.targetId)
        val specsById = target.buildParams().associateBy { it.paramId }
        for ((k, v) in loaded.values) {
            val spec = specsById[k] ?: continue
            if (spec is StudioParamSpec.GroupHeader) continue
            setParamValue(target.targetId, k, coerceParamValue(spec, v))
        }
        activeModal = ModalState.None
        postFeedback(true, "epiphy_surface2d.studio.toast.draftLoaded", listOf(loaded.name))
        return true
    }

    fun deleteDraft(rawName: String): Boolean {
        if (isReadOnlyLocked) {
            postFeedback(false, "epiphy_surface2d.panel.toast.quarantineLocked")
            return false
        }
        return StudioDraftStorage.deleteDraft(rawName)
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
