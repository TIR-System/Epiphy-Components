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
import dev.epiphy.api.panel.PanelTopologyPivotLink
import dev.epiphy.api.panel.PanelTopologyTargetEntry
import dev.epiphy.api.panel.PanelTopologyViewMode
import com.google.gson.JsonParser
import net.minecraftforge.fml.ModList
import org.spongepowered.asm.mixin.Mixins
import org.spongepowered.asm.mixin.extensibility.IMixinConfig
import org.spongepowered.asm.mixin.extensibility.IMixinInfo
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * `epiphy-bus` 在自身模块内部向通用 GUI 基座（[ControlPanelRegistry]）注入的「Mixin 宿主共存、来源 Mod 归源与足迹拓扑」贡献器。
 *
 * 职责边界与已知边界：
 * - 本类双端运行安全（零 `net.minecraft.client.*` 或渲染类引用），仅面向 `:epiphy-api` 纯数据拓扑契约提供节点与连线描述；
 * - 通过公开 `ModList.get().modFiles` 资源反查与 Manifest `MixinConfigs` 精确归源未走 EOM 的外部 Mixin 所属 `modId`、显示名与物理 `.jar`；
 * - 已知边界：纯绕过 Mixin 的底层 ASM / Java Agent 改写不会出现在 `Mixins.getConfigs()` 中；标记 `modeRequirement = REQUIRE_GOVERNED_BUS`，`core-lite` 下自动隐藏。
 */
object BusMixinPanelContributor : PanelTopologyContributor {

    override val providerId: String = "bus.mixin_coexistence"
    override val moduleId: String = "epiphy_bus"
    override val sortOrder: Int = 20
    override val tabLabelKey: String = "epiphy_bus.panel.mixin.tabTitle"
    override val modeRequirement: PanelModeRequirement = PanelModeRequirement.REQUIRE_GOVERNED_BUS

    private data class ModAttribution(
        val modId: String,
        val displayName: String,
        val version: String,
        val jarName: String
    )

    private data class AppliedMixinItem(
        val nodeId: String,
        val configName: String,
        val mixinClassName: String,
        val priority: Int,
        val ownedByEpiphy: Boolean,
        val sourceMod: ModAttribution
    )

    private data class HostTargetSnapshot(
        val targetClass: String,
        val shortClass: String,
        val items: List<AppliedMixinItem>,
        val touchesEpiphy: Boolean,
        val hitsProtectedPkg: Boolean
    )

    private val refreshInFlight = AtomicBoolean(false)
    private val snapshotVer = AtomicInteger(0)

    override fun snapshotVersion(): Int = snapshotVer.get()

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
     * 在独立后台守护线程执行全整合包 Mixin 配置、目标类与 `ModList` 物理归源快照采集，避免阻塞渲染主线程。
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
            val modLookup = buildModAttributionIndex()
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
                val sourceMod = resolveAttribution(cfgName, pkg, imCfg, modLookup)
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
                                bucket.add(AppliedMixinItem(nid, cfgName, mCls, prio, owned, sourceMod))
                            }
                        }
                    } else {
                        val fallbackCls = if (pkg.isNotEmpty()) "$pkg.*" else cfgName
                        val nid = "$cfgName::$fallbackCls"
                        if (bucket.none { it.nodeId == nid }) {
                            val prio = runCatching { imCfg.priority }.getOrDefault(1000)
                            bucket.add(AppliedMixinItem(nid, cfgName, fallbackCls, prio, owned, sourceMod))
                        }
                    }
                }
            }

            // 2. 对已加载的焦点宿主类执行运行期 @MixinMerged(mixin = ...) 实锤取证，补录 Mixins.getConfigs() 未覆盖的动态/插件注入
            val cl = BusMixinPanelContributor::class.java.classLoader
            val snapshotTargetKeys = ArrayList(map.keys)
            for (dotTarget in snapshotTargetKeys) {
                if (dotTarget.startsWith("java.") || dotTarget.startsWith("javax.") || dotTarget.startsWith("sun.")) continue
                val loadedCls = runCatching { Class.forName(dotTarget, false, cl) }.getOrNull() ?: continue
                val methods = runCatching { loadedCls.declaredMethods }.getOrNull() ?: continue
                val bucket = map[dotTarget] ?: continue
                for (m in methods) {
                    val merged = runCatching { m.getAnnotation(MixinMerged::class.java) }.getOrNull() ?: continue
                    val mixinCls = merged.mixin.orEmpty().trim()
                    if (mixinCls.isEmpty()) continue
                    if (bucket.any { it.mixinClassName == mixinCls }) continue
                    val mPkg = mixinCls.substringBeforeLast('.', "")
                    val isOwn = mixinCls.startsWith("dev.epiphy.")
                    val attr = resolveAttributionByPackageOnly(mixinCls, mPkg, modLookup)
                    val nid = "@MixinMerged::$mixinCls"
                    if (bucket.none { it.nodeId == nid }) {
                        bucket.add(AppliedMixinItem(nid, "runtime:@MixinMerged", mixinCls, merged.priority, isOwn, attr))
                    }
                }
            }

            // 3. 扫描各已安装 Mod 的 META-INF/coremods.json，补齐规范 Forge JS CoreMod 归源
            for ((modFile, attr) in modLookup.modFileInfos) {
                val cmPath = runCatching { modFile.findResource("META-INF", "coremods.json") }.getOrNull() ?: continue
                if (!Files.exists(cmPath)) continue
                runCatching {
                    val raw = Files.readString(cmPath, StandardCharsets.UTF_8)
                    val obj = JsonParser.parseString(raw).asJsonObject
                    for ((cmName, scriptElem) in obj.entrySet()) {
                        val scriptPath = runCatching { scriptElem.asString }.getOrDefault(cmName)
                        val hostKey = "forge.coremod.$cmName"
                        val bucket = map.computeIfAbsent(hostKey) { ArrayList() }
                        val nid = "coremod::${attr.modId}::$cmName"
                        if (bucket.none { it.nodeId == nid }) {
                            bucket.add(AppliedMixinItem(nid, "META-INF/coremods.json", scriptPath, 500, false, attr))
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
            snapshotVer.incrementAndGet()
        }
    }

    private data class ModIndexData(
        val byConfigName: Map<String, ModAttribution>,
        val byJarFileName: Map<String, ModAttribution>,
        val byScanPackage: List<Pair<String, ModAttribution>>,
        val byPackagePrefix: List<Pair<String, ModAttribution>>,
        val modFileInfos: List<Pair<net.minecraftforge.forgespi.locating.IModFile, ModAttribution>>
    )

    private fun buildModAttributionIndex(): ModIndexData {
        val byCfg = HashMap<String, ModAttribution>()
        val byJar = HashMap<String, ModAttribution>()
        val scanPkgMap = LinkedHashMap<String, ModAttribution>()
        val byPkg = ArrayList<Pair<String, ModAttribution>>()
        val files = ArrayList<Pair<net.minecraftforge.forgespi.locating.IModFile, ModAttribution>>()
        val genericShortIds = setOf("core", "api", "lib", "mod", "common", "base", "util", "main", "forge")
        val genericRoots = setOf("com", "net", "org", "io", "me", "dev", "de", "cn", "jp", "gg", "mc", "minecraft", "net.minecraft", "com.mojang")
        runCatching {
            val modList = ModList.get() ?: return@runCatching
            for (fileInfo in modList.modFiles) {
                val modFile = fileInfo.file ?: continue
                val modsInFile = fileInfo.mods
                val firstMod = modsInFile.firstOrNull() ?: continue
                val jarName = runCatching { modFile.filePath?.fileName?.toString() }.getOrNull().orEmpty()
                val primaryAttr = ModAttribution(
                    modId = firstMod.modId,
                    displayName = firstMod.displayName.ifBlank { firstMod.modId },
                    version = firstMod.version.toString(),
                    jarName = jarName.ifBlank { "${firstMod.modId}.jar" }
                )
                files.add(modFile to primaryAttr)
                if (jarName.isNotBlank()) {
                    byJar.putIfAbsent(jarName.lowercase(), primaryAttr)
                }

                // A. 读取 META-INF/MANIFEST.MF 中的 MixinConfigs 声明
                val manifestCfgs = runCatching {
                    val mfPath = modFile.findResource("META-INF", "MANIFEST.MF")
                    if (mfPath != null && Files.exists(mfPath)) {
                        Files.newInputStream(mfPath).use { stream ->
                            java.util.jar.Manifest(stream).mainAttributes?.getValue("MixinConfigs")
                        }
                    } else {
                        null
                    }
                }.getOrNull().orEmpty()
                if (manifestCfgs.isNotBlank()) {
                    for (token in manifestCfgs.split(',', ';')) {
                        val clean = token.trim()
                        if (clean.isNotEmpty()) {
                            byCfg.putIfAbsent(clean, primaryAttr)
                        }
                    }
                }

                // B. 读取 IModFile.scanResult 真实类包前缀索引（精确解决包名与 modId 不一致的外部 Mod）
                runCatching {
                    val scanData = modFile.scanResult
                    if (scanData != null) {
                        var sampled = 0
                        for (cd in scanData.classes) {
                            val clsName = cd.clazz().className
                            val dotIdx = clsName.lastIndexOf('.')
                            if (dotIdx <= 0) continue
                            val pkg = clsName.substring(0, dotIdx).lowercase()
                            val segs = pkg.split('.')
                            val keyPkg = when {
                                segs.size >= 3 -> "${segs[0]}.${segs[1]}.${segs[2]}"
                                segs.size == 2 -> "${segs[0]}.${segs[1]}"
                                else -> pkg
                            }
                            if (keyPkg !in genericRoots && keyPkg.length >= 5) {
                                scanPkgMap.putIfAbsent(keyPkg, primaryAttr)
                                sampled++
                                if (sampled >= 24) break
                            }
                        }
                    }
                }

                // C. 遍历同 JAR 内全部 Mod 注册包段边界回退索引
                for (mInfo in modsInFile) {
                    val mAttr = ModAttribution(
                        modId = mInfo.modId,
                        displayName = mInfo.displayName.ifBlank { mInfo.modId },
                        version = mInfo.version.toString(),
                        jarName = jarName.ifBlank { "${mInfo.modId}.jar" }
                    )
                    val norm = mInfo.modId.lowercase().replace('_', '.')
                    if (norm.length >= 4 && norm !in genericShortIds) {
                        byPkg.add(norm to mAttr)
                    }
                }
            }
        }
        val sortedScanPkgs = scanPkgMap.entries.map { it.key to it.value }.sortedByDescending { it.first.length }
        byPkg.sortByDescending { it.first.length }
        return ModIndexData(byCfg, byJar, sortedScanPkgs, byPkg, files)
    }

    private fun resolveAttribution(cfgName: String, mixinPkg: String, imCfg: IMixinConfig, index: ModIndexData): ModAttribution {
        // 1. 优先命中 MANIFEST.MF MixinConfigs 精确声明
        index.byConfigName[cfgName]?.let { return it }

        // 2. 命中物理 Mod 文件资源路径 findResource(cfgName)
        for ((modFile, attr) in index.modFileInfos) {
            val hit = runCatching {
                val res = modFile.findResource(cfgName)
                res != null && Files.exists(res)
            }.getOrDefault(false)
            if (hit) {
                return attr
            }
        }

        // 3. 命中 IMixinConfig.plugin 类的 CodeSource 物理 JAR 路径反查
        val pluginJar = runCatching {
            val loc = imCfg.plugin?.javaClass?.protectionDomain?.codeSource?.location?.path.orEmpty()
            loc.substringAfterLast('/').substringBefore('!').lowercase()
        }.getOrDefault("")
        if (pluginJar.isNotBlank()) {
            index.byJarFileName[pluginJar]?.let { return it }
        }

        return resolveAttributionByPackageOnly(cfgName, mixinPkg, index)
    }

    private fun resolveAttributionByPackageOnly(fallbackLabel: String, mixinPkg: String, index: ModIndexData): ModAttribution {
        val lowerPkg = mixinPkg.lowercase()
        if (lowerPkg.isNotBlank()) {
            // 4. 命中 IModFile.scanResult 真实 Java 包前缀索引（最长优先）
            for ((scanPrefix, attr) in index.byScanPackage) {
                if (lowerPkg == scanPrefix || lowerPkg.startsWith("$scanPrefix.")) {
                    return attr
                }
            }
            // 5. 兜底命中按长度降序的 modId 包段边界匹配
            for ((prefix, attr) in index.byPackagePrefix) {
                if (lowerPkg == prefix ||
                    lowerPkg.startsWith("$prefix.") ||
                    lowerPkg.contains(".$prefix.") ||
                    lowerPkg.endsWith(".$prefix")
                ) {
                    return attr
                }
            }
        }
        val inferredId = fallbackLabel.removeSuffix(".mixins.json").removeSuffix(".mixin.json").removeSuffix(".json")
        return ModAttribution(inferredId, inferredId, "?", fallbackLabel)
    }

    override fun listTargets(): List<PanelTopologyTargetEntry> = listTargets(writeLocked = false)

    override fun listTargets(writeLocked: Boolean): List<PanelTopologyTargetEntry> {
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
            val firstMod = item.items.firstOrNull()?.sourceMod
            val distinctMods = item.items.map { it.sourceMod.displayName }.distinct()
            val modSummary = distinctMods.take(2).joinToString(", ") + if (distinctMods.size > 2) " +${distinctMods.size - 2}" else ""
            val keywords = ArrayList<String>(item.items.size * 3 + 2)
            keywords.add(item.targetClass)
            item.items.forEach { m ->
                keywords.add(m.configName)
                keywords.add(m.mixinClassName)
                keywords.add(m.sourceMod.modId)
                keywords.add(m.sourceMod.displayName)
            }
            PanelTopologyTargetEntry(
                targetId = item.targetClass,
                titleKey = null,
                fallbackTitle = item.shortClass,
                subtitle = item.targetClass.substringBeforeLast('.', ""),
                badgeText = "${item.items.size}",
                statusTone = tone,
                searchKeywords = keywords,
                ownerModId = firstMod?.modId.orEmpty(),
                ownerModLabel = modSummary,
                slotSummary = "${distinctMods.size} Mod · ${item.items.size} Mixin"
            )
        }
    }

    /**
     * 构建 Mixin 宿主共存整体结构全景图（Col 0 来源 Mod ➔ Col 1 共存宿主目标类），支持平移缩放与双击下钻。
     */
    override fun buildGlobalGraphView(selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView? {
        if (!snapshotInitialized) {
            refreshSnapshot()
        }
        val focusTargets = cachedTargets.filter { it.touchesEpiphy || it.hitsProtectedPkg || it.items.size > 1 }.take(12)
            .ifEmpty { cachedTargets.take(10) }
        if (focusTargets.isEmpty()) return null

        val nodes = ArrayList<PanelTopologyNode>(focusTargets.size * 2 + 6)
        val edges = ArrayList<PanelTopologyEdge>(focusTargets.size * 3)
        val seenMods = LinkedHashMap<String, ModAttribution>()

        for (t in focusTargets) {
            for (m in t.items) {
                seenMods.putIfAbsent(m.sourceMod.modId, m.sourceMod)
            }
        }

        // Col 0: 来源 Mod 节点（含未走 EOM 的外部 Mod，双击直达其改动足迹）
        var modRow = 0
        for ((modId, attr) in seenMods) {
            val nid = "mxmod:$modId"
            val ownEpiphy = modId.startsWith("epiphy")
            val pivotFp = PanelTopologyPivotLink(
                targetProviderId = providerId,
                targetViewMode = PanelTopologyViewMode.MOD_FOOTPRINT,
                targetEntityId = modId,
                labelKey = "epiphy_bus.panel.mixin.pivotModFootprint",
                labelArgs = listOf(attr.displayName)
            )
            nodes.add(
                PanelTopologyNode(
                    nodeId = nid,
                    columnIndex = 0,
                    rowOrder = modRow++,
                    headerKey = null,
                    primaryText = attr.displayName,
                    secondaryText = "${attr.modId} · ${attr.jarName}",
                    tone = if (ownEpiphy) PanelMetricTone.WARNING_AMBER else PanelMetricTone.ACCENT_CYAN,
                    selectable = true,
                    selected = selectedNodeId == nid,
                    rawTooltip = "${attr.displayName} (${attr.modId} v${attr.version})\nJAR: ${attr.jarName}",
                    pivotLinks = listOf(pivotFp),
                    doubleClickPivot = pivotFp
                )
            )
        }

        // Col 1: 宿主目标类（双击下钻单宿主类共存链）
        for ((tIdx, t) in focusTargets.withIndex()) {
            val tid = "mxtgt:${t.targetClass}"
            val foreignOnProtected = t.hitsProtectedPkg && t.items.any { !it.ownedByEpiphy }
            val tone = when {
                foreignOnProtected -> PanelMetricTone.FAULT_CRIMSON
                t.touchesEpiphy -> PanelMetricTone.WARNING_AMBER
                else -> PanelMetricTone.HEALTHY_MINT
            }
            val pivotFocus = PanelTopologyPivotLink(
                targetProviderId = providerId,
                targetViewMode = PanelTopologyViewMode.FOCUSED_CHAIN,
                targetEntityId = t.targetClass,
                labelKey = "epiphy_bus.panel.mixin.pivotHostDetail"
            )
            nodes.add(
                PanelTopologyNode(
                    nodeId = tid,
                    columnIndex = 1,
                    rowOrder = tIdx,
                    primaryText = t.shortClass,
                    secondaryText = "${t.items.size} Mixin · ${t.targetClass.substringBeforeLast('.', "")}",
                    tone = tone,
                    selectable = true,
                    selected = selectedNodeId == tid || (selectedNodeId == null && tIdx == 0),
                    rawTooltip = t.targetClass,
                    pivotLinks = listOf(pivotFocus),
                    doubleClickPivot = pivotFocus
                )
            )
            val distinctModIds = t.items.map { it.sourceMod.modId }.distinct()
            for (mid in distinctModIds) {
                val isOwn = mid.startsWith("epiphy")
                edges.add(
                    PanelTopologyEdge(
                        fromNodeId = "mxmod:$mid",
                        toNodeId = tid,
                        tone = if (foreignOnProtected && !isOwn) PanelMetricTone.FAULT_CRIMSON else if (isOwn) PanelMetricTone.WARNING_AMBER else PanelMetricTone.ACCENT_CYAN,
                        dashed = false,
                        animatedFlow = isOwn || foreignOnProtected
                    )
                )
            }
        }

        val sel = nodes.firstOrNull { it.selected } ?: nodes.firstOrNull()
        return PanelTopologyGraphView(
            canvasHeaderKey = "epiphy_bus.panel.mixin.globalCanvasHeader",
            totalColumns = 2,
            nodes = nodes,
            edges = edges,
            inspectorPrimaryKey = "epiphy_bus.panel.mixin.globalSummary",
            inspectorPrimaryArgs = listOf(seenMods.size, focusTargets.size, totalConfigsCount),
            inspectorSecondaryRaw = sel?.rawTooltip.orEmpty(),
            inspectorPivots = sel?.pivotLinks.orEmpty(),
            interactiveCamera = true
        )
    }

    /**
     * 构建以指定来源 Mod (`modId`) 为中心的改动足迹视图（Col 0 来源 Mod 档案 ➔ Col 1 配置文件 ➔ Col 2 修改的宿主目标类）。
     */
    override fun buildModFootprintView(modId: String, selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView? {
        if (!snapshotInitialized) {
            refreshSnapshot()
        }
        val matchedTargets = cachedTargets.filter { t ->
            t.items.any { it.sourceMod.modId.equals(modId, ignoreCase = true) }
        }
        if (matchedTargets.isEmpty()) return null

        val attr = matchedTargets.first().items.first { it.sourceMod.modId.equals(modId, ignoreCase = true) }.sourceMod
        val configs = matchedTargets.flatMap { t -> t.items.filter { it.sourceMod.modId.equals(modId, ignoreCase = true) }.map { it.configName } }.distinct()
        val visibleTargets = matchedTargets.take(10)

        val nodes = ArrayList<PanelTopologyNode>(configs.size + visibleTargets.size + 2)
        val edges = ArrayList<PanelTopologyEdge>(configs.size + visibleTargets.size * 2)

        val modRootId = "mxfp:$modId"
        nodes.add(
            PanelTopologyNode(
                nodeId = modRootId,
                columnIndex = 0,
                rowOrder = 0,
                headerKey = "epiphy_bus.panel.mixin.footprintModHeader",
                primaryText = attr.displayName,
                secondaryText = "${attr.modId} · ${attr.jarName}",
                tone = if (modId.startsWith("epiphy")) PanelMetricTone.WARNING_AMBER else PanelMetricTone.ACCENT_CYAN,
                selectable = true,
                selected = selectedNodeId == modRootId,
                rawTooltip = "${attr.displayName} (${attr.modId} v${attr.version})\nJAR: ${attr.jarName}"
            )
        )

        for ((cIdx, cfg) in configs.withIndex()) {
            val cid = "mxfpcfg:$cfg"
            nodes.add(
                PanelTopologyNode(
                    nodeId = cid,
                    columnIndex = 1,
                    rowOrder = cIdx,
                    primaryText = cfg.removeSuffix(".json"),
                    secondaryText = cfg,
                    tone = PanelMetricTone.NEUTRAL,
                    selectable = true,
                    selected = selectedNodeId == cid,
                    rawTooltip = cfg
                )
            )
            edges.add(PanelTopologyEdge(modRootId, cid, PanelMetricTone.ACCENT_CYAN, dashed = false, animatedFlow = true))
        }

        for ((tIdx, t) in visibleTargets.withIndex()) {
            val tid = "mxfptgt:${t.targetClass}"
            val foreignOnProtected = t.hitsProtectedPkg && t.items.any { !it.ownedByEpiphy }
            val tone = when {
                foreignOnProtected -> PanelMetricTone.FAULT_CRIMSON
                t.items.size > 1 -> PanelMetricTone.WARNING_AMBER
                else -> PanelMetricTone.HEALTHY_MINT
            }
            val pivotTarget = PanelTopologyPivotLink(
                targetProviderId = providerId,
                targetViewMode = PanelTopologyViewMode.FOCUSED_CHAIN,
                targetEntityId = t.targetClass,
                labelKey = "epiphy_bus.panel.mixin.pivotHostDetail"
            )
            nodes.add(
                PanelTopologyNode(
                    nodeId = tid,
                    columnIndex = 2,
                    rowOrder = tIdx,
                    primaryText = t.shortClass,
                    secondaryText = "${t.items.size} Mixin",
                    tone = tone,
                    selectable = true,
                    selected = selectedNodeId == tid || (selectedNodeId == null && tIdx == 0),
                    rawTooltip = t.targetClass,
                    pivotLinks = listOf(pivotTarget),
                    doubleClickPivot = pivotTarget
                )
            )
            val ownCfgsOnTarget = t.items.filter { it.sourceMod.modId.equals(modId, ignoreCase = true) }.map { it.configName }.distinct()
            for (cfg in ownCfgsOnTarget) {
                edges.add(PanelTopologyEdge("mxfpcfg:$cfg", tid, tone, dashed = false, animatedFlow = t.items.size > 1))
            }
        }

        val sel = nodes.firstOrNull { it.selected } ?: nodes.firstOrNull()
        return PanelTopologyGraphView(
            canvasHeaderKey = "epiphy_bus.panel.mixin.footprintCanvasHeader",
            totalColumns = 3,
            nodes = nodes,
            edges = edges,
            inspectorPrimaryKey = "epiphy_bus.panel.mixin.footprintSummary",
            inspectorPrimaryArgs = listOf(attr.displayName, attr.jarName, matchedTargets.size),
            inspectorSecondaryRaw = sel?.rawTooltip ?: attr.jarName,
            inspectorPivots = sel?.pivotLinks.orEmpty(),
            interactiveCamera = visibleTargets.size > 5
        )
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

        // Col 0: 来源 Mixin 配置框（直接标注来源 Mod 显示名，支持一键跳「查看此 Mod 全部改动」）
        for ((idx, entry) in visible.withIndex()) {
            val isSel = entry.nodeId == selItem?.nodeId
            val tone = when {
                target.hitsProtectedPkg && !entry.ownedByEpiphy -> PanelMetricTone.FAULT_CRIMSON
                entry.ownedByEpiphy -> PanelMetricTone.WARNING_AMBER
                else -> PanelMetricTone.ACCENT_CYAN
            }
            val pivotMod = PanelTopologyPivotLink(
                targetProviderId = providerId,
                targetViewMode = PanelTopologyViewMode.MOD_FOOTPRINT,
                targetEntityId = entry.sourceMod.modId,
                labelKey = "epiphy_bus.panel.mixin.pivotModFootprint",
                labelArgs = listOf(entry.sourceMod.displayName)
            )
            nodes.add(
                PanelTopologyNode(
                    nodeId = entry.nodeId,
                    columnIndex = 0,
                    rowOrder = idx,
                    primaryText = "${entry.sourceMod.displayName} · ${entry.configName.removeSuffix(".json")}",
                    secondaryText = entry.mixinClassName.substringAfterLast('.'),
                    tone = tone,
                    selectable = true,
                    selected = isSel,
                    rawTooltip = "Mod: ${entry.sourceMod.displayName} (${entry.sourceMod.modId})\nJAR: ${entry.sourceMod.jarName}\nConfig: ${entry.configName}\n${entry.mixinClassName}\nPriority: ${entry.priority}",
                    pivotLinks = listOf(pivotMod),
                    doubleClickPivot = pivotMod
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
        val activePivots = nodes.firstOrNull { it.selected }?.pivotLinks.orEmpty()
        return PanelTopologyGraphView(
            canvasHeaderKey = "epiphy_bus.panel.mixin.canvasHeader",
            totalColumns = 3,
            nodes = nodes,
            edges = edges,
            inspectorPrimaryKey = if (selItem != null) "epiphy_bus.panel.mixin.inspectorMeta" else null,
            inspectorPrimaryArgs = if (selItem != null) {
                listOf(
                    "${selItem.sourceMod.displayName} (${selItem.sourceMod.jarName})",
                    selItem.priority,
                    totalConfigsCount,
                    ownTargetsCount,
                    auditRep.unapprovedHits.size
                )
            } else {
                emptyList()
            },
            inspectorSecondaryRaw = selItem?.mixinClassName.orEmpty(),
            inspectorPivots = activePivots,
            interactiveCamera = false
        )
    }

    private fun isProtectedCorePackage(dotTarget: String): Boolean =
        dotTarget.startsWith("dev.epiphy.core.") ||
            dotTarget.startsWith("dev.epiphy.bus.") ||
            dotTarget.startsWith("dev.epiphy.api.") ||
            dotTarget.startsWith("dev.epiphy.objectmodel.")
}
