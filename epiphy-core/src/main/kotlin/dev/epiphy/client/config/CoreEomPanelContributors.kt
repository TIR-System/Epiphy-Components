// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client.config

import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelDiagnosticsContributor
import dev.epiphy.api.panel.PanelDomainStatus
import dev.epiphy.api.panel.PanelHealthRow
import dev.epiphy.api.panel.PanelLatencyRow
import dev.epiphy.api.panel.PanelMetricTone
import dev.epiphy.api.panel.PanelOverviewStat
import dev.epiphy.api.panel.PanelTopologyActionControl
import dev.epiphy.api.panel.PanelTopologyContributor
import dev.epiphy.api.panel.PanelTopologyEdge
import dev.epiphy.api.panel.PanelTopologyGraphView
import dev.epiphy.api.panel.PanelTopologyNode
import dev.epiphy.api.panel.PanelTopologyTargetEntry
import dev.epiphy.api.panel.PanelTopologyToggleControl
import dev.epiphy.client.debug.EpiphyRenderPerfReporter
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.debug.HealthCheckItem
import dev.epiphy.core.storage.AtomicJsonStore
import dev.epiphy.objectmodel.inspect.EomInspectionJsonExporter
import dev.epiphy.objectmodel.inspect.EomInspectionSnapshot
import dev.epiphy.objectmodel.runtime.EomFastGate

/**
 * `epiphy-core` 自身向通用 GUI 基座（[ControlPanelRegistry]）注入的概览指标、EOM 受管注入链拓扑与五元组健康诊断贡献器。
 *
 * 职责边界与已知边界：
 * - 严格在 `epiphy-core` 内部封装 `EpiphyRuntime.debugHub`、[EpiphyRenderPerfReporter] 与可选在场的 `:epiphy-object-model` 检视模型，
 *   使下游 GUI 基座无需直接触碰上述内核或织入器类；
 * - 已知边界：若运行环境未加载 `:epiphy-object-model` 类，EOM 概览与拓扑贡献项会自动跳过注册。
 */
object CoreEomPanelContributors {

    fun registerAll() {
        ControlPanelRegistry.registerModuleShortLabelKey("epiphy", "epiphy.panel.moduleShort")
        ControlPanelRegistry.registerTargetPointTitleKey("minecraft.level_chunk.set_block_state", "epiphy.panel.hook.levelChunkBlockChange")
        ControlPanelRegistry.registerHealthGroupLabelKey("core", "epiphy.panel.health.group.core")
        ControlPanelRegistry.registerHealthCheckLabelKey("core", "async_log_backpressure", "epiphy.panel.health.check.asyncLogBackpressure")
        ControlPanelRegistry.registerHealthGroupLabelKey("block_tracker", "epiphy.panel.health.group.blockTracker")
        ControlPanelRegistry.registerHealthCheckLabelKey("block_tracker", "scan_queue_headroom", "epiphy.panel.health.check.scanQueueHeadroom")

        ControlPanelRegistry.registerOverviewStat(
            PanelOverviewStat(
                statId = "core.loaded_modules",
                moduleId = "epiphy",
                sortOrder = 10,
                labelKey = "epiphy.panel.stat.loadedModules",
                valueSupplier = { "${EpiphyModuleRegistry.snapshotAll().size}" }
            )
        )
        ControlPanelRegistry.registerDomainStatus(
            PanelDomainStatus(
                domainId = "core.infrastructure",
                moduleId = "epiphy",
                sortOrder = 10,
                titleKey = "epiphy.panel.domain.core",
                statusSupplier = { PanelActionFeedback(true, "epiphy.panel.domain.stateReady") }
            )
        )

        ControlPanelRegistry.registerDiagnosticsContributor(CoreDiagnosticsContributor)

        if (isEomRuntimePresent()) {
            EomPanelBridge.register()
        }
    }

    private fun isEomRuntimePresent(): Boolean =
        runCatching {
            Class.forName("dev.epiphy.objectmodel.inspect.EomInspectionSnapshot", false, CoreEomPanelContributors::class.java.classLoader)
            true
        }.getOrDefault(false)

    private object CoreDiagnosticsContributor : PanelDiagnosticsContributor {
        override val contributorId: String = "core.diagnostics"
        override val moduleId: String = "epiphy"
        override val sortOrder: Int = 10

        @Volatile
        private var cachedHealth: List<HealthCheckItem> = emptyList()

        @Volatile
        private var healthInitialized: Boolean = false

        override fun captureLatencyRows(): List<PanelLatencyRow> {
            return runCatching {
                EpiphyRenderPerfReporter.snapshotProvidersSorted().map { provider ->
                    val snap = provider.captureSnapshot()
                    PanelLatencyRow(
                        id = snap.subsystemId,
                        label = snap.displayLabel,
                        totalSamples = snap.totalCalls,
                        avgMs = snap.avgMs,
                        p95Ms = snap.p95Ms,
                        maxMs = snap.maxMs
                    )
                }
            }.getOrDefault(emptyList())
        }

        override fun captureHealthRows(): List<PanelHealthRow> {
            if (!healthInitialized) {
                refreshHealthChecks()
            }
            return cachedHealth.map { hc ->
                PanelHealthRow(
                    id = "${hc.providerId}.${hc.checkName}",
                    groupId = hc.providerId,
                    checkName = hc.checkName,
                    passed = hc.ok,
                    detail = hc.detail
                )
            }
        }

        override fun refreshHealthChecks() {
            healthInitialized = true
            cachedHealth = runCatching {
                EpiphyRuntime.ensureInitialized()
                EpiphyRuntime.debugHub.collectAllHealthChecks()
            }.getOrDefault(emptyList())
        }
    }

    /**
     * 独立内部类隔离对 `dev.epiphy.objectmodel.*` 的符号引用，确保 EOM 缺席时不触发类验证错误。
     */
    private object EomPanelBridge {
        @Volatile
        private var latestSnapshot: EomInspectionSnapshot = EomInspectionSnapshot.captureLive()

        fun register() {
            latestSnapshot = runCatching { EomInspectionSnapshot.captureLive() }.getOrDefault(latestSnapshot)

            ControlPanelRegistry.registerOverviewStat(
                PanelOverviewStat(
                    statId = "eom.active_slots",
                    moduleId = "epiphy",
                    sortOrder = 20,
                    labelKey = "epiphy.panel.stat.eomSlots",
                    valueSupplier = {
                        val s = latestSnapshot
                        "${s.activeSlotCount()}/${s.totalManagedNodes()}"
                    },
                    highlightWarnPredicate = { latestSnapshot.bypassedOrTrippedCount() > 0 }
                )
            )

            ControlPanelRegistry.registerDomainStatus(
                PanelDomainStatus(
                    domainId = "core.eom_kernel",
                    moduleId = "epiphy",
                    sortOrder = 20,
                    titleKey = "epiphy.panel.domain.eom",
                    statusSupplier = {
                        val s = latestSnapshot
                        PanelActionFeedback(
                            ok = s.bypassedOrTrippedCount() == 0,
                            messageKey = "epiphy.panel.domain.stateSlots",
                            args = listOf(s.activeSlotCount(), s.totalManagedNodes())
                        )
                    }
                )
            )

            ControlPanelRegistry.registerTopologyContributor(EomChainTopologyContributor)
        }

        private object EomChainTopologyContributor : PanelTopologyContributor {
            override val providerId: String = "eom.managed_chain"
            override val moduleId: String = "epiphy"
            override val sortOrder: Int = 10
            override val tabLabelKey: String = "epiphy.panel.eom.tabTitle"

            override fun refreshSnapshot() {
                latestSnapshot = runCatching { EomInspectionSnapshot.captureLive() }.getOrDefault(latestSnapshot)
            }

            override fun listTargets(): List<PanelTopologyTargetEntry> {
                return latestSnapshot.targetPoints().map { tp ->
                    val rawTp = tp.targetPoint()
                    val registeredKey = ControlPanelRegistry.resolveTargetPointTitleKey(rawTp)
                    val anyTripped = tp.admittedNodes().any { it.isFaultTripped }
                    val anyActive = tp.admittedNodes().any { it.slotActive() }
                    val tone = when {
                        anyTripped -> PanelMetricTone.FAULT_CRIMSON
                        anyActive -> PanelMetricTone.HEALTHY_MINT
                        else -> PanelMetricTone.NEUTRAL
                    }
                    val keywords = ArrayList<String>(8)
                    keywords.add(rawTp)
                    tp.admittedNodes().forEach { n ->
                        keywords.add(n.unitId())
                        keywords.add(n.owner())
                        keywords.add(n.mixinClassName())
                        keywords.add(n.methodName())
                    }
                    PanelTopologyTargetEntry(
                        targetId = rawTp,
                        titleKey = registeredKey,
                        fallbackTitle = formatCleanTargetFallback(rawTp),
                        subtitle = rawTp.removePrefix("minecraft."),
                        badgeText = "${tp.admittedNodes().size}",
                        statusTone = tone,
                        searchKeywords = keywords
                    )
                }
            }

            override fun buildGraphView(
                targetId: String,
                selectedNodeId: String?,
                writeLocked: Boolean
            ): PanelTopologyGraphView? {
                val report = latestSnapshot.targetPoints().firstOrNull { it.targetPoint() == targetId } ?: return null
                val admitted = report.admittedNodes()
                val rejected = report.rejectedNodes()
                val selNode = admitted.firstOrNull { it.unitId() == selectedNodeId } ?: admitted.firstOrNull()

                val nodes = ArrayList<PanelTopologyNode>(10)
                val edges = ArrayList<PanelTopologyEdge>(12)

                // Col 0: 宿主注入锚点
                val hostId = "host:${report.targetPoint()}"
                val regKey = ControlPanelRegistry.resolveTargetPointTitleKey(report.targetPoint())
                val hostSub = selNode?.let {
                    val shortCls = it.mixinClassName().substringAfterLast('.').substringAfterLast('$')
                    "$shortCls#${it.methodName()}"
                } ?: report.targetPoint().removePrefix("minecraft.")

                nodes.add(
                    PanelTopologyNode(
                        nodeId = hostId,
                        columnIndex = 0,
                        rowOrder = 0,
                        headerKey = "epiphy.panel.eom.stageHost",
                        primaryText = regKey ?: formatCleanTargetFallback(report.targetPoint()),
                        primaryIsKey = regKey != null,
                        secondaryText = hostSub,
                        tone = PanelMetricTone.NEUTRAL,
                        rawTooltip = report.targetPoint()
                    )
                )

                // Col 1: 阶段 A 准入裁决 + 淘汰分支
                val gateAId = "stageA:${report.targetPoint()}"
                val anyActive = admitted.any { it.slotActive() && !it.isFaultTripped }
                nodes.add(
                    PanelTopologyNode(
                        nodeId = gateAId,
                        columnIndex = 1,
                        rowOrder = 0,
                        headerKey = "epiphy.panel.eom.stageATitle",
                        primaryText = "epiphy.panel.eom.stageAPassCount",
                        primaryIsKey = true,
                        primaryArgs = listOf(admitted.size, rejected.size),
                        secondaryText = "epiphy.panel.eom.stageAEpoch",
                        secondaryIsKey = true,
                        secondaryArgs = listOf(report.epoch()),
                        tone = if (rejected.isEmpty()) PanelMetricTone.ACCENT_CYAN else PanelMetricTone.WARNING_AMBER
                    )
                )
                edges.add(
                    PanelTopologyEdge(
                        fromNodeId = hostId,
                        toNodeId = gateAId,
                        tone = if (anyActive) PanelMetricTone.NEUTRAL else PanelMetricTone.WARNING_AMBER,
                        dashed = !anyActive,
                        animatedFlow = anyActive
                    )
                )

                if (rejected.isNotEmpty()) {
                    val rejNodeId = "rejected:${report.targetPoint()}"
                    val firstRej = rejected.first()
                    nodes.add(
                        PanelTopologyNode(
                            nodeId = rejNodeId,
                            columnIndex = 1,
                            rowOrder = 1,
                            headerKey = null,
                            primaryText = "epiphy.panel.eom.rejectedBadge",
                            primaryIsKey = true,
                            primaryArgs = listOf(rejected.size),
                            secondaryText = firstRej.reasonCode(),
                            tone = PanelMetricTone.FAULT_CRIMSON,
                            rawTooltip = "${firstRej.unitId()}: ${firstRej.detail()}"
                        )
                    )
                    edges.add(
                        PanelTopologyEdge(
                            fromNodeId = gateAId,
                            toNodeId = rejNodeId,
                            tone = PanelMetricTone.FAULT_CRIMSON,
                            dashed = true,
                            animatedFlow = false,
                            verticalChain = true
                        )
                    )
                }

                // Col 2: 阶段 B 拓扑执行链节点
                val visibleNodes = admitted.take(3)
                var prevChainNodeId: String? = null
                for ((idx, n) in visibleNodes.withIndex()) {
                    val isSelected = n.unitId() == selNode?.unitId()
                    val tripped = n.isFaultTripped
                    val active = n.slotActive() && !tripped
                    val shortUnit = n.unitId().substringAfterLast('/').substringAfterLast(':')
                    val nodeTone = when {
                        tripped -> PanelMetricTone.FAULT_CRIMSON
                        isSelected -> PanelMetricTone.WARNING_AMBER
                        active -> PanelMetricTone.HEALTHY_MINT
                        else -> PanelMetricTone.NEUTRAL
                    }
                    nodes.add(
                        PanelTopologyNode(
                            nodeId = n.unitId(),
                            columnIndex = 2,
                            rowOrder = idx,
                            headerKey = if (visibleNodes.size == 1) "epiphy.panel.eom.stageBTitle" else null,
                            primaryText = "#${idx + 1} $shortUnit",
                            secondaryText = "${n.owner()} · ${n.intrusiveness()}",
                            tone = nodeTone,
                            selectable = true,
                            selected = isSelected,
                            rawTooltip = "${n.unitId()}\nMixin: ${n.mixinClassName()}#${n.methodName()}"
                        )
                    )
                    edges.add(
                        PanelTopologyEdge(
                            fromNodeId = gateAId,
                            toNodeId = n.unitId(),
                            tone = if (isSelected && active) PanelMetricTone.WARNING_AMBER else nodeTone,
                            dashed = !active,
                            animatedFlow = active
                        )
                    )
                    if (prevChainNodeId != null) {
                        edges.add(
                            PanelTopologyEdge(
                                fromNodeId = prevChainNodeId,
                                toNodeId = n.unitId(),
                                tone = PanelMetricTone.ACCENT_CYAN,
                                dashed = false,
                                animatedFlow = false,
                                verticalChain = true
                            )
                        )
                    }
                    prevChainNodeId = n.unitId()
                }

                // Col 3: FastGate 硬件整数槽 + 共享门禁槽联动节点
                val distinctSlots = visibleNodes.map { it.fastGateSlotId() }.filter { it > 0 }.distinct()
                for ((sIdx, slotId) in distinctSlots.withIndex()) {
                    val rep = visibleNodes.first { it.fastGateSlotId() == slotId }
                    val slotActive = rep.slotActive()
                    val tripped = rep.isFaultTripped
                    val gateNodeId = "slot:$slotId"
                    val stateKey = when {
                        tripped -> "epiphy.panel.eom.slotState.tripped"
                        slotActive -> "epiphy.panel.eom.slotState.active"
                        else -> "epiphy.panel.eom.slotState.bypassed"
                    }
                    val gateTone = when {
                        tripped -> PanelMetricTone.FAULT_CRIMSON
                        slotActive -> PanelMetricTone.HEALTHY_MINT
                        else -> PanelMetricTone.NEUTRAL
                    }
                    nodes.add(
                        PanelTopologyNode(
                            nodeId = gateNodeId,
                            columnIndex = 3,
                            rowOrder = sIdx * 2,
                            headerKey = "epiphy.panel.eom.gateSlotHeader",
                            headerArgs = listOf(slotId),
                            primaryText = stateKey,
                            primaryIsKey = true,
                            secondaryText = "epiphy.panel.eom.slotFaults",
                            secondaryIsKey = true,
                            secondaryArgs = listOf(rep.faultCount(), rep.faultThreshold()),
                            tone = gateTone,
                            selected = rep.unitId() == selNode?.unitId(),
                            directClickAction = if (writeLocked) null else ({
                                toggleSlotNow(slotId, slotActive)
                            })
                        )
                    )

                    for (n in visibleNodes.filter { it.fastGateSlotId() == slotId }) {
                        edges.add(
                            PanelTopologyEdge(
                                fromNodeId = n.unitId(),
                                toNodeId = gateNodeId,
                                tone = if (slotActive && !tripped) PanelMetricTone.WARNING_AMBER else gateTone,
                                dashed = !slotActive || tripped,
                                animatedFlow = slotActive && !tripped
                            )
                        )
                    }

                    val sharedCount = countSharingSlot(slotId)
                    if (sharedCount > 1) {
                        val shareId = "shared:$slotId"
                        nodes.add(
                            PanelTopologyNode(
                                nodeId = shareId,
                                columnIndex = 3,
                                rowOrder = sIdx * 2 + 1,
                                headerKey = null,
                                primaryText = "epiphy.panel.eom.sharedHooks",
                                primaryIsKey = true,
                                primaryArgs = listOf(sharedCount),
                                secondaryText = rep.faultGroup().ifEmpty { "slot#$slotId" },
                                tone = PanelMetricTone.ACCENT_CYAN
                            )
                        )
                        edges.add(
                            PanelTopologyEdge(
                                fromNodeId = gateNodeId,
                                toNodeId = shareId,
                                tone = PanelMetricTone.ACCENT_CYAN,
                                dashed = true,
                                animatedFlow = false,
                                verticalChain = true
                            )
                        )
                    }
                }

                // 底部检视器属性与槽位操作（故障隔离态 writeLocked 下严禁暴露写回调）
                val toggleCtrl = if (writeLocked) {
                    null
                } else {
                    selNode?.takeIf { it.fastGateSlotId() > 0 }?.let { sn ->
                        val sid = sn.fastGateSlotId()
                        PanelTopologyToggleControl(
                            controlId = "eom.slot.$sid",
                            labelKey = "epiphy.panel.eom.toggleSlotLabel",
                            active = sn.slotActive(),
                            onToggle = { toggleSlotNow(sid, sn.slotActive()) }
                        )
                    }
                }
                val resetCtrl = if (writeLocked) {
                    null
                } else {
                    selNode?.takeIf { it.fastGateSlotId() > 0 && (it.faultCount() > 0 || it.isFaultTripped) }?.let { sn ->
                        val sid = sn.fastGateSlotId()
                        PanelTopologyActionControl(
                            actionId = "eom.rst.$sid",
                            labelKey = "epiphy.panel.eom.resetFaultBtn",
                            dangerous = true,
                            onInvoke = {
                                val ok = EomFastGate.resetSlotFaultAndSetActive(sid, true)
                                refreshSnapshot()
                                PanelActionFeedback(ok, "epiphy.panel.eom.toastSlotReset", listOf(sid))
                            }
                        )
                    }
                }

                return PanelTopologyGraphView(
                    canvasHeaderKey = "epiphy.panel.eom.canvasHeader",
                    totalColumns = 4,
                    nodes = nodes,
                    edges = edges,
                    inspectorPrimaryKey = if (selNode != null) "epiphy.panel.eom.inspectorMeta" else null,
                    inspectorPrimaryArgs = if (selNode != null) {
                        listOf(
                            selNode.owner(),
                            intrusivenessKeyOrRaw(selNode.intrusiveness()),
                            selNode.scope(),
                            selNode.fastGateSlotId(),
                            selNode.faultCount(),
                            selNode.faultThreshold()
                        )
                    } else {
                        emptyList()
                    },
                    inspectorSecondaryRaw = selNode?.let {
                        "${it.mixinClassName().substringAfterLast('.')}#${it.methodName()}  (${it.unitId()})"
                    }.orEmpty(),
                    inspectorToggle = toggleCtrl,
                    inspectorAction = resetCtrl
                )
            }

            override fun toolbarActions(): List<PanelTopologyActionControl> = listOf(
                PanelTopologyActionControl(
                    actionId = "eom.export_json",
                    labelKey = "epiphy.panel.eom.exportBtn",
                    tooltipKey = "epiphy.panel.eom.exportBtn.tooltip",
                    onInvoke = {
                        val outPath = EpiphyRuntime.dataManager.dataRoot.resolve("diagnostics").resolve("eom-inspection-snapshot.json")
                        val jsonText = EomInspectionJsonExporter.toJson(latestSnapshot, true)
                        val ok = runCatching {
                            AtomicJsonStore.writeRawStringAtomically(outPath, jsonText, rotateBackup = true)
                        }.isSuccess
                        PanelActionFeedback(ok, if (ok) "epiphy.panel.eom.toastExported" else "epiphy.config.button.exportFailed")
                    }
                )
            )

            override val supportsClipboardExport: Boolean = true

            override fun exportClipboardText(): String =
                EomInspectionJsonExporter.toJson(latestSnapshot, true)

            private fun toggleSlotNow(slotId: Int, currentActive: Boolean): PanelActionFeedback {
                val next = !currentActive
                val ok = EomFastGate.resetSlotFaultAndSetActive(slotId, next)
                refreshSnapshot()
                val msgKey = if (next) "epiphy.panel.eom.toastSlotEnabled" else "epiphy.panel.eom.toastSlotBypassed"
                return PanelActionFeedback(ok, msgKey, listOf(slotId))
            }

            private fun countSharingSlot(slotId: Int): Int {
                var c = 0
                for (tp in latestSnapshot.targetPoints()) {
                    for (n in tp.admittedNodes()) {
                        if (n.fastGateSlotId() == slotId) c++
                    }
                }
                return c
            }

            private fun formatCleanTargetFallback(rawTp: String): String {
                val clean = rawTp.removePrefix("minecraft.")
                val parts = clean.split('.', '/', ':').filter { it.isNotBlank() }
                if (parts.size >= 2) {
                    val clsPart = parts[parts.size - 2].split('_')
                        .joinToString("") { seg -> seg.replaceFirstChar { ch -> ch.uppercaseChar() } }
                    return "$clsPart · ${parts.last()}"
                }
                return clean
            }

            private fun intrusivenessKeyOrRaw(raw: String): String = raw.uppercase()
        }
    }
}
