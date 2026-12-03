// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus.audit

import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelDomainStatus
import dev.epiphy.api.panel.PanelMetricTone
import dev.epiphy.api.panel.PanelModeRequirement
import dev.epiphy.api.panel.PanelTopologyContributor
import dev.epiphy.api.panel.PanelTopologyEdge
import dev.epiphy.api.panel.PanelTopologyGraphView
import dev.epiphy.api.panel.PanelTopologyNode
import dev.epiphy.api.panel.PanelTopologyTargetEntry
import org.spongepowered.asm.mixin.Mixins
import org.spongepowered.asm.mixin.extensibility.IMixinConfig
import org.spongepowered.asm.mixin.extensibility.IMixinInfo
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `epiphy-bus` 在自身模块内部向通用 GUI 基座（[ControlPanelRegistry]）注入的「Mixin 宿主共存与反向审计拓扑」贡献器。
 *
 * 职责边界与已知边界：
 * - 本类双端运行安全（零 `net.minecraft.client.*` 或渲染类引用），仅面向 `:epiphy-api` 纯数据拓扑契约提供节点与连线描述；
 * - 标记 `modeRequirement = REQUIRE_GOVERNED_BUS`：当仅安装 `core-lite` 时自动缺省，安装 `core-bus` / `bundle` 时无缝挂载进控制台拓扑页。
 */
object BusMixinPanelContributor : PanelTopologyContributor {

    override val providerId: String = "bus.mixin_coexistence"
    override val moduleId: String = "epiphy_bus"
    override val sortOrder: Int = 20
    override val tabLabelKey: String = "epiphy_bus.panel.mixin.tabTitle"
    override val modeRequirement: PanelModeRequirement = PanelModeRequirement.REQUIRE_GOVERNED_BUS

    private data class AppliedMixinItem(
        val nodeId: String,
        val configName: String,
        val mixinClassName: String,
        val priority: Int,
        val ownedByEpiphy: Boolean
    )

    private data class HostTargetSnapshot(
        val targetClass: String,
        val shortClass: String,
        val items: List<AppliedMixinItem>,
        val touchesEpiphy: Boolean,
        val hitsProtectedPkg: Boolean
    )

    private val refreshInFlight = AtomicBoolean(false)

    @Volatile
    private var snapshotInitialized: Boolean = false

    @Volatile
    private var cachedTargets: List<HostTargetSnapshot> = emptyList()

    @Volatile
    private var totalConfigsCount: Int = 0

    @Volatile
    private var ownTargetsCount: Int = 0

    fun registerAll() {
        ControlPanelRegistry.registerModuleShortLabelKey("epiphy_bus", "epiphy_bus.panel.moduleShort")
        ControlPanelRegistry.registerHealthGroupLabelKey("bus", "epiphy_bus.panel.health.group.bus")
        ControlPanelRegistry.registerHealthCheckLabelKey("bus", "mixin_audit_probe_non_empty", "epiphy_bus.panel.health.check.mixinAuditProbeNonEmpty")
        ControlPanelRegistry.registerHealthCheckLabelKey("bus", "foreign_mixin_targets", "epiphy_bus.panel.health.check.foreignMixinTargets")
        ControlPanelRegistry.registerHealthCheckLabelKey("bus", "valve_declaration_stack_balanced", "epiphy_bus.panel.health.check.valveStackBalanced")
        ControlPanelRegistry.registerDomainStatus(
            PanelDomainStatus(
                domainId = "bus.governance",
                moduleId = "epiphy_bus",
                sortOrder = 15,
                titleKey = "epiphy_bus.panel.domainTitle",
                statusSupplier = {
                    val rep = ForeignMixinAuditor.latestReport
                    val ok = rep.probeReady && rep.unapprovedHits.isEmpty()
                    PanelActionFeedback(
                        ok = ok,
                        messageKey = if (ok) "epiphy_bus.panel.domainStateOk" else "epiphy_bus.panel.domainStateWarn"
                    )
                }
            )
        )
        ControlPanelRegistry.registerTopologyContributor(this)
    }

    override fun refreshSnapshot() {
        snapshotInitialized = true
        scheduleAsyncRefresh()
    }

    /**
     * 在独立后台守护线程执行全整合包 Mixin 配置与目标类快照采集，避免在打开控制面板或切换页签时阻塞渲染主线程。
     * 已知边界：类加载期 Mixin 织入在启动后基本保持静态，采集完成前界面保留上一份缓存快照（首次则短暂为空，完成后自动原子可见）。
     */
    private fun scheduleAsyncRefresh() {
        if (!refreshInFlight.compareAndSet(false, true)) {
            return
        }
        val worker = Thread({
            try {
                captureMixinSnapshotNow()
            } finally {
                refreshInFlight.set(false)
            }
        }, "Epiphy-MixinTopologySnapshot")
        worker.isDaemon = true
        worker.start()
    }

    private fun captureMixinSnapshotNow() {
        val launcherReady = runCatching {
            val cls = Class.forName("cpw.mods.modlauncher.Launcher", false, BusMixinPanelContributor::class.java.classLoader)
            cls.getField("INSTANCE").get(null) != null
        }.getOrDefault(false)
        if (!launcherReady) {
            cachedTargets = emptyList()
            totalConfigsCount = 0
            ownTargetsCount = 0
            return
        }

        runCatching {
            val map = LinkedHashMap<String, MutableList<AppliedMixinItem>>()
            var cfgTotal = 0
            var ownCount = 0

            for (cfg in Mixins.getConfigs()) {
                val imCfg: IMixinConfig = runCatching { cfg.config }.getOrNull() ?: continue
                val cfgName = (cfg.name ?: imCfg.name).orEmpty().trim()
                if (cfgName.isEmpty()) continue
                cfgTotal++
                val pkg = runCatching { imCfg.mixinPackage }.getOrDefault("")
                val owned = cfgName in ForeignMixinAuditor.OWN_MIXIN_CONFIGS || pkg.startsWith("dev.epiphy.")
                val rawTargets = ForeignMixinAuditor.extractTargetsFromMixinConfig(imCfg)
                if (owned) {
                    ownCount += rawTargets.size
                }
                for (rawT in rawTargets) {
                    if (rawT.isBlank()) continue
                    val dotTarget = rawT.replace('/', '.')
                    val bucket = map.computeIfAbsent(dotTarget) { ArrayList() }
                    val infos: Set<IMixinInfo> = runCatching { Mixins.getMixinsForClass(dotTarget) }.getOrDefault(emptySet())
                    val matched = infos.filter { info ->
                        runCatching { info.config?.name == cfgName }.getOrDefault(false)
                    }
                    if (matched.isNotEmpty()) {
                        for (info in matched) {
                            val mCls = runCatching { info.className }.getOrDefault(info.name)
                            val prio = runCatching { info.priority }.getOrDefault(imCfg.priority)
                            val nid = "$cfgName::$mCls"
                            if (bucket.none { it.nodeId == nid }) {
                                bucket.add(AppliedMixinItem(nid, cfgName, mCls, prio, owned))
                            }
                        }
                    } else {
                        val fallbackCls = if (pkg.isNotEmpty()) "$pkg.*" else cfgName
                        val nid = "$cfgName::$fallbackCls"
                        if (bucket.none { it.nodeId == nid }) {
                            val prio = runCatching { imCfg.priority }.getOrDefault(1000)
                            bucket.add(AppliedMixinItem(nid, cfgName, fallbackCls, prio, owned))
                        }
                    }
                }
            }

            totalConfigsCount = cfgTotal
            ownTargetsCount = ownCount
            cachedTargets = map.entries.map { (targetCls, list) ->
                val sorted = list.sortedWith(compareBy<AppliedMixinItem> { it.priority }.thenBy { it.configName })
                val touchesOwn = sorted.any { it.ownedByEpiphy }
                val hitsProtected = isProtectedCorePackage(targetCls)
                HostTargetSnapshot(
                    targetClass = targetCls,
                    shortClass = targetCls.substringAfterLast('.'),
                    items = sorted,
                    touchesEpiphy = touchesOwn,
                    hitsProtectedPkg = hitsProtected
                )
            }.sortedWith(
                compareByDescending<HostTargetSnapshot> { it.hitsProtectedPkg }
                    .thenByDescending { it.touchesEpiphy }
                    .thenByDescending { it.items.size }
                    .thenBy { it.shortClass }
            )
        }
    }

    override fun listTargets(): List<PanelTopologyTargetEntry> {
        if (!snapshotInitialized) {
            refreshSnapshot()
        }
        return cachedTargets.take(96).map { item ->
            val foreignOnProtected = item.hitsProtectedPkg && item.items.any { !it.ownedByEpiphy }
            val tone = when {
                foreignOnProtected -> PanelMetricTone.FAULT_CRIMSON
                item.touchesEpiphy -> PanelMetricTone.WARNING_AMBER
                else -> PanelMetricTone.ACCENT_CYAN
            }
            val keywords = ArrayList<String>(item.items.size * 2 + 2)
            keywords.add(item.targetClass)
            item.items.forEach { m ->
                keywords.add(m.configName)
                keywords.add(m.mixinClassName)
            }
            PanelTopologyTargetEntry(
                targetId = item.targetClass,
                titleKey = null,
                fallbackTitle = item.shortClass,
                subtitle = item.targetClass.substringBeforeLast('.', ""),
                badgeText = "${item.items.size}",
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
        if (!snapshotInitialized) {
            refreshSnapshot()
        }
        val target = cachedTargets.firstOrNull { it.targetClass == targetId } ?: return null
        val visible = target.items.take(4)
        val selItem = visible.firstOrNull { it.nodeId == selectedNodeId }
            ?: target.items.firstOrNull { it.nodeId == selectedNodeId }
            ?: target.items.firstOrNull()

        val nodes = ArrayList<PanelTopologyNode>(8)
        val edges = ArrayList<PanelTopologyEdge>(8)

        val hostNodeId = "mxhost:${target.targetClass}"
        val summaryNodeId = "mxsum:${target.targetClass}"

        // Col 0: 来源 Mixin 配置框
        for ((idx, entry) in visible.withIndex()) {
            val isSel = entry.nodeId == selItem?.nodeId
            val tone = when {
                target.hitsProtectedPkg && !entry.ownedByEpiphy -> PanelMetricTone.FAULT_CRIMSON
                entry.ownedByEpiphy -> PanelMetricTone.WARNING_AMBER
                else -> PanelMetricTone.ACCENT_CYAN
            }
            nodes.add(
                PanelTopologyNode(
                    nodeId = entry.nodeId,
                    columnIndex = 0,
                    rowOrder = idx,
                    primaryText = entry.configName.removeSuffix(".json"),
                    secondaryText = entry.mixinClassName.substringAfterLast('.'),
                    tone = tone,
                    selectable = true,
                    selected = isSel,
                    rawTooltip = "${entry.configName}\n${entry.mixinClassName}\nPriority: ${entry.priority}"
                )
            )
            edges.add(
                PanelTopologyEdge(
                    fromNodeId = entry.nodeId,
                    toNodeId = hostNodeId,
                    tone = tone,
                    dashed = false,
                    animatedFlow = entry.ownedByEpiphy || isSel
                )
            )
        }

        // Col 1: 中心宿主目标类节点
        nodes.add(
            PanelTopologyNode(
                nodeId = hostNodeId,
                columnIndex = 1,
                rowOrder = 0,
                headerKey = "epiphy_bus.panel.mixin.hostHeader",
                primaryText = target.shortClass,
                secondaryText = target.targetClass.substringBeforeLast('.', ""),
                tone = if (target.hitsProtectedPkg) PanelMetricTone.FAULT_CRIMSON else PanelMetricTone.NEUTRAL,
                rawTooltip = target.targetClass
            )
        )

        // Col 2: 共存与优先级合入摘要节点
        val ownCnt = target.items.count { it.ownedByEpiphy }
        val extCnt = target.items.size - ownCnt
        nodes.add(
            PanelTopologyNode(
                nodeId = summaryNodeId,
                columnIndex = 2,
                rowOrder = 0,
                headerKey = "epiphy_bus.panel.mixin.mergeHeader",
                primaryText = "epiphy_bus.panel.mixin.coexistRatio",
                primaryIsKey = true,
                primaryArgs = listOf(ownCnt, extCnt),
                secondaryText = "epiphy_bus.panel.mixin.selectedPrio",
                secondaryIsKey = true,
                secondaryArgs = listOf(selItem?.priority ?: 1000),
                tone = if (target.hitsProtectedPkg && extCnt > 0) PanelMetricTone.FAULT_CRIMSON else PanelMetricTone.HEALTHY_MINT
            )
        )
        edges.add(
            PanelTopologyEdge(
                fromNodeId = hostNodeId,
                toNodeId = summaryNodeId,
                tone = PanelMetricTone.NEUTRAL,
                dashed = false,
                animatedFlow = true
            )
        )

        val auditRep = ForeignMixinAuditor.latestReport
        return PanelTopologyGraphView(
            canvasHeaderKey = "epiphy_bus.panel.mixin.canvasHeader",
            totalColumns = 3,
            nodes = nodes,
            edges = edges,
            inspectorPrimaryKey = if (selItem != null) "epiphy_bus.panel.mixin.inspectorMeta" else null,
            inspectorPrimaryArgs = if (selItem != null) {
                listOf(
                    selItem.configName,
                    selItem.priority,
                    totalConfigsCount,
                    ownTargetsCount,
                    auditRep.unapprovedHits.size
                )
            } else {
                emptyList()
            },
            inspectorSecondaryRaw = selItem?.mixinClassName.orEmpty()
        )
    }

    private fun isProtectedCorePackage(dotTarget: String): Boolean =
        dotTarget.startsWith("dev.epiphy.core.") ||
            dotTarget.startsWith("dev.epiphy.bus.") ||
            dotTarget.startsWith("dev.epiphy.api.") ||
            dotTarget.startsWith("dev.epiphy.objectmodel.")
}
