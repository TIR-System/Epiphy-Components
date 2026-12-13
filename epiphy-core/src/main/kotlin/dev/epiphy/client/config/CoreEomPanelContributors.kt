// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client.config

import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelDiagnosticsContributor
import dev.epiphy.api.panel.PanelDomainStatus
import dev.epiphy.api.panel.PanelHealthRow
import dev.epiphy.api.panel.PanelLatencyRow
import dev.epiphy.api.panel.PanelManagedHookEntry
import dev.epiphy.api.panel.PanelMetricTone
import dev.epiphy.api.panel.PanelOverviewStat
import dev.epiphy.api.panel.PanelTopologyActionControl
import dev.epiphy.api.panel.PanelTopologyContributor
import dev.epiphy.api.panel.PanelTopologyDetailRow
import dev.epiphy.api.panel.PanelTopologyEdge
import dev.epiphy.api.panel.PanelTopologyGraphView
import dev.epiphy.api.panel.PanelTopologyNode
import dev.epiphy.api.panel.PanelTopologyPivotLink
import dev.epiphy.api.panel.PanelTopologyTargetEntry
import dev.epiphy.api.panel.PanelTopologyToggleControl
import dev.epiphy.api.panel.PanelTopologyViewMode
import dev.epiphy.client.debug.EpiphyRenderPerfReporter
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.storage.AtomicJsonStore
import dev.epiphy.objectmodel.inspect.EomInspectionJsonExporter
import dev.epiphy.objectmodel.inspect.EomInspectionSnapshot
import dev.epiphy.objectmodel.runtime.EomFastGate

/**
 * `epiphy-core` 自身向通用 GUI 基座（[ControlPanelRegistry]）注入的概览指标、EOM 受管注入链（清单/整体全景/单链/Mod足迹）与五元组健康诊断贡献器。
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
        ControlPanelRegistry.registerStudioTarget(ObjectModelStudioTarget)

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
        private var cachedHealthRows: List<PanelHealthRow> = emptyList()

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
            return cachedHealthRows
        }

        override fun refreshHealthChecks() {
            healthInitialized = true
            val raw = runCatching {
                EpiphyRuntime.ensureInitialized()
                EpiphyRuntime.debugHub.collectAllHealthChecks()
            }.getOrDefault(emptyList())
            cachedHealthRows = raw.map { hc ->
                PanelHealthRow(
                    id = "${hc.providerId}.${hc.checkName}",
                    groupId = hc.providerId,
                    checkName = hc.checkName,
                    passed = hc.ok,
                    detail = hc.detail
                )
            }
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
            ControlPanelRegistry.registerManagedHookLookup { mixinCls ->
                latestSnapshot.managedHooks().filter { it.mixinClassName() == mixinCls }.map { hook ->
                    PanelManagedHookEntry(
                        unitId = hook.unitId(),
                        owner = hook.owner(),
                        targetPoint = hook.targetPoint(),
                        sourceMethodName = hook.sourceMethodName(),
                        sourceMethodDescriptor = hook.sourceMethodDescriptor(),
                        injectorKind = hook.injectorKind(),
                        slotId = hook.slotId(),
                        slotActive = hook.slotActive(),
                        faultCount = hook.faultCount(),
                        faultThreshold = hook.faultThreshold()
                    )
                }
            }
        }

        private object EomChainTopologyContributor : PanelTopologyContributor {
            override val providerId: String = "eom.managed_chain"
            override val moduleId: String = "epiphy"
            override val sortOrder: Int = 10
            override val tabLabelKey: String = "epiphy.panel.eom.tabTitle"

            override fun refreshSnapshot() {
                latestSnapshot = runCatching { EomInspectionSnapshot.captureLive() }.getOrDefault(latestSnapshot)
            }

            override fun listTargets(): List<PanelTopologyTargetEntry> = listTargets(writeLocked = false)

            override fun listTargets(writeLocked: Boolean): List<PanelTopologyTargetEntry> {
                return latestSnapshot.targetPoints().map { tp ->
                    val rawTp = tp.targetPoint()
                    val registeredKey = ControlPanelRegistry.resolveTargetPointTitleKey(rawTp)
                    val admitted = tp.admittedNodes()
                    val anyTripped = admitted.any { it.isFaultTripped }
                    val anyActive = admitted.any { it.slotActive() }
                    val tone = when {
                        anyTripped -> PanelMetricTone.FAULT_CRIMSON
                        anyActive -> PanelMetricTone.HEALTHY_MINT
                        else -> PanelMetricTone.NEUTRAL
                    }
                    val primaryNode = admitted.firstOrNull()
                    val ownerMod = primaryNode?.owner().orEmpty()
                    val slotId = primaryNode?.fastGateSlotId() ?: -1
                    val slotSummary = if (slotId > 0) {
                        val faults = primaryNode?.faultCount() ?: 0
                        val thresh = primaryNode?.faultThreshold() ?: 3
                        "#$slotId · $faults/$thresh"
                    } else {
                        "${admitted.size}"
                    }
                    val quickToggle = if (!writeLocked && slotId > 0 && primaryNode != null) {
                        PanelTopologyToggleControl(
                            controlId = "eom.list.slot.$slotId.$rawTp",
                            labelKey = "epiphy.panel.eom.toggleSlotLabel",
                            active = primaryNode.slotActive(),
                            onToggle = { toggleSlotNow(slotId, primaryNode.slotActive()) }
                        )
                    } else {
                        null
                    }
                    val keywords = ArrayList<String>(8)
                    keywords.add(rawTp)
                    admitted.forEach { n ->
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
                        badgeText = "${admitted.size}",
                        statusTone = tone,
                        searchKeywords = keywords,
                        ownerModId = ownerMod,
                        ownerModLabel = ownerMod,
                        slotSummary = slotSummary,
                        quickToggle = quickToggle
                    )
                }
            }

            /**
             * 构建 EOM 三列整体结构全景图（Col 0 贡献模块 ➔ Col 1 宿主目标点簇 ➔ Col 2 共享 FastGate 门禁槽）。
             */
            override fun buildGlobalGraphView(selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView? {
                val reports = latestSnapshot.targetPoints()
                if (reports.isEmpty()) return null

                val nodes = ArrayList<PanelTopologyNode>(reports.size * 2 + 8)
                val edges = ArrayList<PanelTopologyEdge>(reports.size * 3 + 8)

                val allOwners = LinkedHashSet<String>()
                val allSlots = LinkedHashMap<Int, EomInspectionSnapshot.NodeReport>()
                for (tp in reports) {
                    for (n in tp.admittedNodes()) {
                        allOwners.add(n.owner())
                        if (n.fastGateSlotId() > 0 && !allSlots.containsKey(n.fastGateSlotId())) {
                            allSlots[n.fastGateSlotId()] = n
                        }
                    }
                }

                // Col 0: 贡献模块节点（支持双击或检视栏直达该 Mod 的改动足迹视图）
                var ownerRow = 0
                for (owner in allOwners) {
                    val ownNodeId = "gmod:$owner"
                    val isSel = selectedNodeId == ownNodeId
                    val countTargets = reports.count { tp -> tp.admittedNodes().any { it.owner() == owner } }
                    val pivotMod = PanelTopologyPivotLink(
                        targetProviderId = providerId,
                        targetViewMode = PanelTopologyViewMode.MOD_FOOTPRINT,
                        targetEntityId = owner,
                        labelKey = "epiphy.panel.eom.pivotModFootprint",
                        labelArgs = listOf(owner)
                    )
                    val labelKey = ControlPanelRegistry.resolveModuleShortLabelKey(owner)
                    nodes.add(
                        PanelTopologyNode(
                            nodeId = ownNodeId,
                            columnIndex = 0,
                            rowOrder = ownerRow++,
                            headerKey = "epiphy.panel.eom.globalColMod",
                            primaryText = labelKey ?: owner,
                            primaryIsKey = labelKey != null,
                            secondaryText = "epiphy.panel.eom.modTargetCount",
                            secondaryIsKey = true,
                            secondaryArgs = listOf(owner, countTargets),
                            tone = PanelMetricTone.ACCENT_CYAN,
                            selectable = true,
                            selected = isSel,
                            rawTooltip = owner,
                            pivotLinks = listOf(pivotMod),
                            doubleClickPivot = pivotMod
                        )
                    )
                }

                // Col 1: 宿主目标点簇（支持双击一键下钻单点聚焦链）
                for ((tIdx, tp) in reports.withIndex()) {
                    val rawTp = tp.targetPoint()
                    val tpNodeId = "gtp:$rawTp"
                    val isSel = selectedNodeId == tpNodeId
                    val regKey = ControlPanelRegistry.resolveTargetPointTitleKey(rawTp)
                    val anyTripped = tp.admittedNodes().any { it.isFaultTripped }
                    val anyActive = tp.admittedNodes().any { it.slotActive() }
                    val tone = when {
                        anyTripped -> PanelMetricTone.FAULT_CRIMSON
                        anyActive -> PanelMetricTone.HEALTHY_MINT
                        else -> PanelMetricTone.NEUTRAL
                    }
                    val pivotChain = PanelTopologyPivotLink(
                        targetProviderId = providerId,
                        targetViewMode = PanelTopologyViewMode.FOCUSED_CHAIN,
                        targetEntityId = rawTp,
                        labelKey = "epiphy.panel.eom.pivotFocusedChain"
                    )
                    nodes.add(
                        PanelTopologyNode(
                            nodeId = tpNodeId,
                            columnIndex = 1,
                            rowOrder = tIdx,
                            headerKey = null,
                            primaryText = regKey ?: formatCleanTargetFallback(rawTp),
                            primaryIsKey = regKey != null,
                            secondaryText = rawTp.removePrefix("minecraft."),
                            tone = tone,
                            selectable = true,
                            selected = isSel,
                            rawTooltip = rawTp,
                            pivotLinks = listOf(pivotChain),
                            doubleClickPivot = pivotChain
                        )
                    )

                    val ownersForTp = tp.admittedNodes().map { it.owner() }.distinct()
                    for (ow in ownersForTp) {
                        edges.add(
                            PanelTopologyEdge(
                                fromNodeId = "gmod:$ow",
                                toNodeId = tpNodeId,
                                tone = if (anyActive) PanelMetricTone.ACCENT_CYAN else PanelMetricTone.NEUTRAL,
                                dashed = !anyActive,
                                animatedFlow = anyActive
                            )
                        )
                    }
                    val slotsForTp = tp.admittedNodes().map { it.fastGateSlotId() }.filter { it > 0 }.distinct()
                    for (sid in slotsForTp) {
                        edges.add(
                            PanelTopologyEdge(
                                fromNodeId = tpNodeId,
                                toNodeId = "gslot:$sid",
                                tone = tone,
                                dashed = !anyActive,
                                animatedFlow = anyActive
                            )
                        )
                    }
                }

                // Col 2: 共享 FastGate 整数槽
                var slotRow = 0
                for ((slotId, rep) in allSlots) {
                    val slotNodeId = "gslot:$slotId"
                    val isSel = selectedNodeId == slotNodeId
                    val active = rep.slotActive()
                    val tripped = rep.isFaultTripped
                    val sharedCount = countSharingSlot(slotId)
                    val tone = when {
                        tripped -> PanelMetricTone.FAULT_CRIMSON
                        active -> PanelMetricTone.HEALTHY_MINT
                        else -> PanelMetricTone.NEUTRAL
                    }
                    val stateKey = when {
                        tripped -> "epiphy.panel.eom.slotState.tripped"
                        active -> "epiphy.panel.eom.slotState.active"
                        else -> "epiphy.panel.eom.slotState.bypassed"
                    }
                    val sharingTargets = findTargetsSharingSlot(slotId)
                    val pivots = sharingTargets.take(3).map { stp ->
                        PanelTopologyPivotLink(
                            targetProviderId = providerId,
                            targetViewMode = PanelTopologyViewMode.FOCUSED_CHAIN,
                            targetEntityId = stp,
                            labelKey = "epiphy.panel.eom.pivotOpenTarget",
                            labelArgs = listOf(formatCleanTargetFallback(stp))
                        )
                    }
                    nodes.add(
                        PanelTopologyNode(
                            nodeId = slotNodeId,
                            columnIndex = 2,
                            rowOrder = slotRow++,
                            headerKey = "epiphy.panel.eom.gateSlotHeader",
                            headerArgs = listOf(slotId),
                            primaryText = stateKey,
                            primaryIsKey = true,
                            secondaryText = "epiphy.panel.eom.sharedHooks",
                            secondaryIsKey = true,
                            secondaryArgs = listOf(sharedCount),
                            tone = tone,
                            selectable = true,
                            selected = isSel,
                            pivotLinks = pivots,
                            doubleClickPivot = pivots.firstOrNull()
                        )
                    )
                }

                val sel = nodes.firstOrNull { it.selected } ?: nodes.firstOrNull()
                return PanelTopologyGraphView(
                    canvasHeaderKey = "epiphy.panel.eom.globalCanvasHeader",
                    totalColumns = 3,
                    nodes = nodes,
                    edges = edges,
                    inspectorPrimaryKey = "epiphy.panel.eom.globalInspectorSummary",
                    inspectorPrimaryArgs = listOf(allOwners.size, reports.size, allSlots.size),
                    inspectorSecondaryRaw = sel?.rawTooltip ?: sel?.nodeId.orEmpty(),
                    inspectorPivots = sel?.pivotLinks.orEmpty(),
                    interactiveCamera = true
                )
            }

            /**
             * 构建以指定来源 Mod (`modId`) 为中心的改动足迹视图（Col 0 来源 Mod ➔ Col 1 该 Mod 挂载的全部目标点 ➔ Col 2 关联门禁槽）。
             */
            override fun buildModFootprintView(modId: String, selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView? {
                val reports = latestSnapshot.targetPoints().filter { tp ->
                    tp.admittedNodes().any { it.owner().equals(modId, ignoreCase = true) }
                }
                if (reports.isEmpty()) return null

                val nodes = ArrayList<PanelTopologyNode>(reports.size * 2 + 2)
                val edges = ArrayList<PanelTopologyEdge>(reports.size * 3)

                val rootId = "fpmod:$modId"
                val modLabelKey = ControlPanelRegistry.resolveModuleShortLabelKey(modId)
                nodes.add(
                    PanelTopologyNode(
                        nodeId = rootId,
                        columnIndex = 0,
                        rowOrder = 0,
                        headerKey = "epiphy.panel.eom.footprintModHeader",
                        primaryText = modLabelKey ?: modId,
                        primaryIsKey = modLabelKey != null,
                        secondaryText = "epiphy.panel.eom.modTargetCount",
                        secondaryIsKey = true,
                        secondaryArgs = listOf(modId, reports.size),
                        tone = PanelMetricTone.ACCENT_CYAN,
                        selectable = true,
                        selected = selectedNodeId == rootId,
                        rawTooltip = modId
                    )
                )

                val seenSlots = LinkedHashMap<Int, EomInspectionSnapshot.NodeReport>()
                for ((idx, tp) in reports.withIndex()) {
                    val rawTp = tp.targetPoint()
                    val tpId = "fptp:$rawTp"
                    val regKey = ControlPanelRegistry.resolveTargetPointTitleKey(rawTp)
                    val ownNodes = tp.admittedNodes().filter { it.owner().equals(modId, ignoreCase = true) }
                    val anyActive = ownNodes.any { it.slotActive() && !it.isFaultTripped }
                    val anyTripped = ownNodes.any { it.isFaultTripped }
                    val tone = when {
                        anyTripped -> PanelMetricTone.FAULT_CRIMSON
                        anyActive -> PanelMetricTone.HEALTHY_MINT
                        else -> PanelMetricTone.NEUTRAL
                    }
                    val pivotChain = PanelTopologyPivotLink(
                        targetProviderId = providerId,
                        targetViewMode = PanelTopologyViewMode.FOCUSED_CHAIN,
                        targetEntityId = rawTp,
                        labelKey = "epiphy.panel.eom.pivotFocusedChain"
                    )
                    nodes.add(
                        PanelTopologyNode(
                            nodeId = tpId,
                            columnIndex = 1,
                            rowOrder = idx,
                            primaryText = regKey ?: formatCleanTargetFallback(rawTp),
                            primaryIsKey = regKey != null,
                            secondaryText = ownNodes.joinToString(", ") { it.intrusiveness() },
                            tone = tone,
                            selectable = true,
                            selected = selectedNodeId == tpId || (selectedNodeId == null && idx == 0),
                            rawTooltip = rawTp,
                            pivotLinks = listOf(pivotChain),
                            doubleClickPivot = pivotChain
                        )
                    )
                    edges.add(
                        PanelTopologyEdge(
                            fromNodeId = rootId,
                            toNodeId = tpId,
                            tone = tone,
                            dashed = !anyActive,
                            animatedFlow = anyActive
                        )
                    )
                    val seenTargetSlots = HashSet<Int>(4)
                    for (n in ownNodes) {
                        val sid = n.fastGateSlotId()
                        if (sid > 0) {
                            seenSlots.putIfAbsent(sid, n)
                            if (seenTargetSlots.add(sid)) {
                                edges.add(
                                    PanelTopologyEdge(
                                        fromNodeId = tpId,
                                        toNodeId = "fpslot:$sid",
                                        tone = tone,
                                        dashed = !n.slotActive(),
                                        animatedFlow = n.slotActive() && !n.isFaultTripped
                                    )
                                )
                            }
                        }
                    }
                }

                var slotRow = 0
                for ((sid, rep) in seenSlots) {
                    val active = rep.slotActive()
                    val tripped = rep.isFaultTripped
                    val gateTone = when {
                        tripped -> PanelMetricTone.FAULT_CRIMSON
                        active -> PanelMetricTone.HEALTHY_MINT
                        else -> PanelMetricTone.NEUTRAL
                    }
                    val stateKey = when {
                        tripped -> "epiphy.panel.eom.slotState.tripped"
                        active -> "epiphy.panel.eom.slotState.active"
                        else -> "epiphy.panel.eom.slotState.bypassed"
                    }
                    nodes.add(
                        PanelTopologyNode(
                            nodeId = "fpslot:$sid",
                            columnIndex = 2,
                            rowOrder = slotRow++,
                            headerKey = "epiphy.panel.eom.gateSlotHeader",
                            headerArgs = listOf(sid),
                            primaryText = stateKey,
                            primaryIsKey = true,
                            secondaryText = "epiphy.panel.eom.slotFaults",
                            secondaryIsKey = true,
                            secondaryArgs = listOf(rep.faultCount(), rep.faultThreshold()),
                            tone = gateTone,
                            directClickAction = if (writeLocked) null else ({ toggleSlotNow(sid, active) })
                        )
                    )
                }

                val sel = nodes.firstOrNull { it.selected } ?: nodes.firstOrNull()
                return PanelTopologyGraphView(
                    canvasHeaderKey = "epiphy.panel.eom.footprintCanvasHeader",
                    totalColumns = 3,
                    nodes = nodes,
                    edges = edges,
                    inspectorPrimaryKey = "epiphy.panel.eom.footprintInspector",
                    inspectorPrimaryArgs = listOf(modId, reports.size, seenSlots.size),
                    inspectorSecondaryRaw = sel?.rawTooltip ?: modId,
                    inspectorPivots = sel?.pivotLinks.orEmpty(),
                    interactiveCamera = true
                )
            }

            override fun buildGraphView(
                targetId: String,
                selectedNodeId: String?,
                writeLocked: Boolean
            ): PanelTopologyGraphView? {
                val report = latestSnapshot.targetPoints().firstOrNull { it.targetPoint() == targetId } ?: return null
                val admitted = report.admittedNodes()
                val rejected = report.rejectedNodes()
                val selRejected = rejected.firstOrNull {
                    selectedNodeId == "rejected:${it.unitId()}" || selectedNodeId == it.unitId()
                } ?: if (selectedNodeId == null && admitted.isEmpty()) {
                    rejected.firstOrNull { (EomFastGate.slotIdForUnit(it.unitId()) ?: -1) > 0 } ?: rejected.firstOrNull()
                } else {
                    null
                }
                val selAdmitted = if (selRejected != null) {
                    null
                } else {
                    admitted.firstOrNull { it.unitId() == selectedNodeId } ?: admitted.firstOrNull()
                }

                val nodes = ArrayList<PanelTopologyNode>(10)
                val edges = ArrayList<PanelTopologyEdge>(12)

                // Col 0: 宿主注入锚点（支持一键穿透至外部 Mixin 宿主共存图）
                val hostId = "host:${report.targetPoint()}"
                val regKey = ControlPanelRegistry.resolveTargetPointTitleKey(report.targetPoint())
                val hostSub = selAdmitted?.let {
                    val shortCls = it.mixinClassName().substringAfterLast('.').substringAfterLast('$')
                    "$shortCls#${it.methodName()}"
                } ?: report.targetPoint().removePrefix("minecraft.")
                val hostPivots = listOf(
                    PanelTopologyPivotLink(
                        targetProviderId = "bus.mixin_coexistence",
                        targetViewMode = PanelTopologyViewMode.GLOBAL_GRAPH,
                        targetEntityId = report.targetPoint(),
                        labelKey = "epiphy.panel.eom.pivotHostCoexistence"
                    )
                )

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
                        selectable = true,
                        selected = selectedNodeId == hostId,
                        rawTooltip = report.targetPoint(),
                        pivotLinks = hostPivots,
                        doubleClickPivot = hostPivots.first()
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
                    val visibleRejected = rejected
                    for ((rIdx, rej) in visibleRejected.withIndex()) {
                        val rejNodeId = "rejected:${rej.unitId()}"
                        val isRejSelected = selRejected?.unitId() == rej.unitId()
                        val rejSlotId = EomFastGate.slotIdForUnit(rej.unitId()) ?: -1
                        val rejFaults = if (rejSlotId > 0) EomFastGate.faultCountForSlot(rejSlotId) else 0
                        val rejThreshold = if (rejSlotId > 0) EomFastGate.faultThresholdForSlot(rejSlotId) else 3
                        val rejPivotMod = PanelTopologyPivotLink(
                            targetProviderId = providerId,
                            targetViewMode = PanelTopologyViewMode.MOD_FOOTPRINT,
                            targetEntityId = rej.owner(),
                            labelKey = "epiphy.panel.eom.pivotModFootprint",
                            labelArgs = listOf(rej.owner())
                        )
                        val shortRejUnit = rej.unitId().substringAfterLast('/').substringAfterLast(':')
                        val tooltipSuffix = if (rejSlotId > 0) " [slot#$rejSlotId $rejFaults/$rejThreshold]" else ""
                        nodes.add(
                            PanelTopologyNode(
                                nodeId = rejNodeId,
                                columnIndex = 1,
                                rowOrder = rIdx + 1,
                                headerKey = if (rIdx == 0) "epiphy.panel.eom.rejectedBadge" else null,
                                headerArgs = if (rIdx == 0) listOf(rejected.size) else emptyList(),
                                primaryText = shortRejUnit,
                                secondaryText = "${rej.reasonCode()} · ${rej.owner()}",
                                tone = PanelMetricTone.FAULT_CRIMSON,
                                selectable = true,
                                selected = isRejSelected,
                                rawTooltip = "${rej.unitId()} (${rej.reasonCode()}): ${rej.detail()}$tooltipSuffix",
                                pivotLinks = listOf(rejPivotMod),
                                doubleClickPivot = rejPivotMod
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
                }

                // Col 2: 阶段 B 拓扑执行链节点（支持一键跳转「查看此 Mod 全部改动」）
                val visibleNodes = admitted
                var prevChainNodeId: String? = null
                for ((idx, n) in visibleNodes.withIndex()) {
                    val isSelected = selectedNodeId == n.unitId() || (selectedNodeId == null && n.unitId() == selAdmitted?.unitId())
                    val tripped = n.isFaultTripped
                    val active = n.slotActive() && !tripped
                    val shortUnit = n.unitId().substringAfterLast('/').substringAfterLast(':')
                    val nodeTone = when {
                        tripped -> PanelMetricTone.FAULT_CRIMSON
                        isSelected -> PanelMetricTone.WARNING_AMBER
                        active -> PanelMetricTone.HEALTHY_MINT
                        else -> PanelMetricTone.NEUTRAL
                    }
                    val pivotMod = PanelTopologyPivotLink(
                        targetProviderId = providerId,
                        targetViewMode = PanelTopologyViewMode.MOD_FOOTPRINT,
                        targetEntityId = n.owner(),
                        labelKey = "epiphy.panel.eom.pivotModFootprint",
                        labelArgs = listOf(n.owner())
                    )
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
                            rawTooltip = "${n.unitId()}\nMixin: ${n.mixinClassName()}#${n.methodName()}",
                            pivotLinks = listOf(pivotMod),
                            doubleClickPivot = pivotMod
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

                // Col 3: FastGate 硬件整数槽 + 共享门禁槽联动节点（支持点击穿透至联动目标点）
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
                            selected = selectedNodeId == gateNodeId,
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

                    val sharingTargets = findTargetsSharingSlot(slotId)
                    if (sharingTargets.size > 1) {
                        val shareId = "shared:$slotId"
                        val peerPivots = sharingTargets.filter { it != report.targetPoint() }.take(3).map { peerTp ->
                            PanelTopologyPivotLink(
                                targetProviderId = providerId,
                                targetViewMode = PanelTopologyViewMode.FOCUSED_CHAIN,
                                targetEntityId = peerTp,
                                labelKey = "epiphy.panel.eom.pivotOpenTarget",
                                labelArgs = listOf(formatCleanTargetFallback(peerTp))
                            )
                        }
                        nodes.add(
                            PanelTopologyNode(
                                nodeId = shareId,
                                columnIndex = 3,
                                rowOrder = sIdx * 2 + 1,
                                headerKey = null,
                                primaryText = "epiphy.panel.eom.sharedHooks",
                                primaryIsKey = true,
                                primaryArgs = listOf(sharingTargets.size),
                                secondaryText = rep.faultGroup().ifEmpty { "slot#$slotId" },
                                tone = PanelMetricTone.ACCENT_CYAN,
                                selectable = true,
                                selected = selectedNodeId == shareId,
                                rawTooltip = sharingTargets.joinToString("\n"),
                                pivotLinks = peerPivots,
                                doubleClickPivot = peerPivots.firstOrNull()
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

                // 底部检视器属性、交叉枢轴按钮与槽位操作（writeLocked 下严禁暴露写回调）
                val activeSelectedVisual = nodes.firstOrNull { it.selected }
                val inspectorPivots = activeSelectedVisual?.pivotLinks.orEmpty()
                val explicitNonAdmitted = activeSelectedVisual != null &&
                    (activeSelectedVisual.nodeId.startsWith("host:") ||
                        activeSelectedVisual.nodeId.startsWith("shared:") ||
                        activeSelectedVisual.nodeId.startsWith("rejected:"))
                val secondaryDisplay = if (explicitNonAdmitted && !activeSelectedVisual?.rawTooltip.isNullOrBlank()) {
                    activeSelectedVisual!!.rawTooltip!!.replace('\n', ' ')
                } else {
                    selAdmitted?.let {
                        "${it.mixinClassName().substringAfterLast('.')}#${it.methodName()}  (${it.unitId()})"
                    }.orEmpty()
                }
                val selRejectedSlotId = selRejected?.let { EomFastGate.slotIdForUnit(it.unitId()) } ?: -1
                val selRejectedFaults = if (selRejectedSlotId > 0) EomFastGate.faultCountForSlot(selRejectedSlotId) else 0
                val selRejectedThreshold = if (selRejectedSlotId > 0) EomFastGate.faultThresholdForSlot(selRejectedSlotId) else 3
                val selRejectedTripped = selRejectedSlotId > 0 && EomFastGate.isSlotFaultTripped(selRejectedSlotId)
                val toggleCtrl = if (writeLocked) {
                    null
                } else {
                    selAdmitted?.takeIf { it.fastGateSlotId() > 0 }?.let { sn ->
                        val sid = sn.fastGateSlotId()
                        PanelTopologyToggleControl(
                            controlId = "eom.slot.$sid",
                            labelKey = "epiphy.panel.eom.toggleSlotLabel",
                            active = sn.slotActive(),
                            onToggle = { toggleSlotNow(sid, sn.slotActive()) }
                        )
                    }
                }
                val resetTargetSlotId = when {
                    writeLocked -> -1
                    selAdmitted != null && selAdmitted.fastGateSlotId() > 0 &&
                        (selAdmitted.faultCount() > 0 || selAdmitted.isFaultTripped) -> selAdmitted.fastGateSlotId()
                    selRejected != null && selRejectedSlotId > 0 &&
                        selRejectedTripped -> selRejectedSlotId
                    else -> -1
                }
                val resetCtrl = if (resetTargetSlotId > 0) {
                    val sid = resetTargetSlotId
                    PanelTopologyActionControl(
                        actionId = "eom.rst.$sid",
                        labelKey = "epiphy.panel.eom.resetFaultBtn",
                        dangerous = true,
                        confirmPromptSupplier = {
                            PanelActionFeedback(true, "epiphy.panel.eom.confirmResetFault", listOf(sid))
                        },
                        onInvoke = {
                            val ok = EomFastGate.resetSlotFaultAndSetActive(sid, true)
                            refreshSnapshot()
                            PanelActionFeedback(ok, if (ok) "epiphy.panel.eom.toastSlotReset" else "epiphy.panel.eom.toastSlotResetDenied", listOf(sid))
                        }
                    )
                } else {
                    null
                }

                val eomDetailRows = ArrayList<PanelTopologyDetailRow>(admitted.size + rejected.size)
                for ((idx, adm) in admitted.withIndex()) {
                    val sid = adm.fastGateSlotId()
                    val tripped = adm.isFaultTripped
                    val active = adm.slotActive() && !tripped
                    val shortCls = adm.mixinClassName().substringAfterLast('.')
                    eomDetailRows.add(
                        PanelTopologyDetailRow(
                            badgeText = "",
                            badgeKey = "epiphy.panel.eom.detail.slot",
                            badgeArgs = listOf(idx + 1, sid),
                            primaryText = "${adm.unitId()}  <-  $shortCls#${adm.methodName()}",
                            secondaryKey = when {
                                tripped -> "epiphy.panel.eom.detail.tripped"
                                active -> "epiphy.panel.eom.detail.active"
                                else -> "epiphy.panel.eom.detail.bypassed"
                            },
                            secondaryArgs = listOf(adm.owner(), adm.intrusiveness(), adm.scope(), adm.faultCount(), adm.faultThreshold()),
                            tone = if (tripped) PanelMetricTone.FAULT_CRIMSON else if (active) PanelMetricTone.HEALTHY_MINT else PanelMetricTone.NEUTRAL,
                            copyPayload = "${adm.unitId()} (${adm.mixinClassName()}#${adm.methodName()}, slot=#$sid)"
                        )
                    )
                }
                for (rej in rejected) {
                    val rSlot = EomFastGate.slotIdForUnit(rej.unitId()) ?: -1
                    eomDetailRows.add(
                        PanelTopologyDetailRow(
                            badgeText = "",
                            badgeKey = "epiphy.panel.eom.detail.rejected",
                            primaryText = "${rej.unitId()}  [${rej.reasonCode()}]",
                            secondaryKey = "epiphy.panel.eom.detail.rejection",
                            secondaryArgs = listOf(rej.owner(), rej.stage(), rSlot, rej.detail()),
                            tone = PanelMetricTone.FAULT_CRIMSON,
                            copyPayload = "${rej.unitId()} [${rej.reasonCode()}]: ${rej.detail()}"
                        )
                    )
                }

                return PanelTopologyGraphView(
                    canvasHeaderKey = "epiphy.panel.eom.canvasHeader",
                    totalColumns = 4,
                    nodes = nodes,
                    edges = edges,
                    inspectorPrimaryKey = when {
                        selAdmitted != null -> "epiphy.panel.eom.inspectorMeta"
                        selRejected != null -> "epiphy.panel.eom.inspectorMeta"
                        else -> null
                    },
                    inspectorPrimaryArgs = when {
                        selAdmitted != null -> listOf(
                            selAdmitted.owner(),
                            intrusivenessKeyOrRaw(selAdmitted.intrusiveness()),
                            selAdmitted.scope(),
                            selAdmitted.fastGateSlotId(),
                            selAdmitted.faultCount(),
                            selAdmitted.faultThreshold()
                        )
                        selRejected != null -> listOf(
                            selRejected.owner(),
                            selRejected.reasonCode(),
                            selRejected.stage(),
                            selRejectedSlotId.coerceAtLeast(0),
                            selRejectedFaults,
                            selRejectedThreshold
                        )
                        else -> emptyList()
                    },
                    inspectorSecondaryRaw = secondaryDisplay,
                    inspectorToggle = toggleCtrl,
                    inspectorAction = resetCtrl,
                    inspectorPivots = inspectorPivots,
                    inspectorDetailRows = eomDetailRows,
                    interactiveCamera = visibleNodes.size > 3 || rejected.size > 1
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

            private fun findTargetsSharingSlot(slotId: Int): List<String> {
                val out = ArrayList<String>(4)
                for (tp in latestSnapshot.targetPoints()) {
                    if (tp.admittedNodes().any { it.fastGateSlotId() == slotId }) {
                        out.add(tp.targetPoint())
                    }
                }
                return out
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
