// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus.audit

import dev.epiphy.core.util.runCatchingNonFatal
import com.mojang.logging.LogUtils
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelDomainStatus
import dev.epiphy.api.panel.PanelManagedHookEntry
import dev.epiphy.api.panel.PanelMetricTone
import dev.epiphy.api.panel.PanelModeRequirement
import dev.epiphy.api.panel.PanelTopologyContributor
import dev.epiphy.api.panel.PanelTopologyDetailRow
import dev.epiphy.api.panel.PanelTopologyEdge
import dev.epiphy.api.panel.PanelTopologyGraphView
import dev.epiphy.api.panel.PanelTopologyNode
import dev.epiphy.api.panel.PanelTopologyPivotLink
import dev.epiphy.api.panel.PanelTopologyTargetEntry
import dev.epiphy.api.panel.PanelTopologyViewMode
import com.google.gson.JsonParser
import net.minecraftforge.fml.ModList
import net.minecraftforge.fml.loading.FMLEnvironment
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.spongepowered.asm.mixin.Mixins
import org.spongepowered.asm.mixin.extensibility.IMixinConfig
import org.spongepowered.asm.mixin.extensibility.IMixinInfo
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
 * - 已知边界：图谱涵盖已注册 Mixin 配置的宿主，其他字节码转换器需要独立取证。提供器仅在 `core-bus` 正常受控时显示。
 */
object BusMixinPanelContributor : PanelTopologyContributor {
    private val logger = LogUtils.getLogger()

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

    internal data class MixinInjectionPoint(
        val handlerName: String,
        val handlerDescriptor: String,
        val injectorTag: String,
        val targetMethods: List<String>,
        val atSummary: String
    )

    private enum class MixinEvidence(val key: String) {
        RUNTIME("epiphy_bus.panel.mixin.detail.runtime"),
        DECLARATION("epiphy_bus.panel.mixin.detail.declaration"),
        CONFIG_ONLY("epiphy_bus.panel.mixin.detail.configOnly")
    }

    private data class MixinItem(
        val nodeId: String,
        val configName: String,
        val mixinClassName: String,
        val priority: Int,
        val ownedByEpiphy: Boolean,
        val sourceMod: ModAttribution,
        val injections: List<MixinInjectionPoint> = emptyList(),
        val evidence: MixinEvidence = MixinEvidence.RUNTIME
    )

    private data class HostTargetSnapshot(
        val targetClass: String,
        val shortClass: String,
        val items: List<MixinItem>,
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
        runCatchingNonFatal {
            val isClientSide = runCatchingNonFatal { FMLEnvironment.dist.isClient }.getOrDefault(true)
            val modLookup = buildModAttributionIndex()
            val map = LinkedHashMap<String, MutableList<MixinItem>>()
            val seenConfigNames = LinkedHashSet<String>()
            var ownCount = 0

            // 1. 优先采集当前 Mixin 运行时可见的配置目标，并按目标级与 ASM 静态类名合并（既不丢弃插件动态目标，也不把被插件否决的条目混入）
            for (imCfg in ForeignMixinAuditor.readMixinConfigs()) {
                val cfgName = imCfg.name.orEmpty().trim()
                if (cfgName.isEmpty()) continue
                seenConfigNames.add(cfgName)
                val pkg = runCatchingNonFatal { imCfg.mixinPackage }.getOrDefault("")
                val owned = cfgName in ForeignMixinAuditor.OWN_MIXIN_CONFIGS || pkg.startsWith("dev.epiphy.")
                val sourceMod = resolveAttribution(cfgName, pkg, imCfg, modLookup)
                val rawTargets = ForeignMixinAuditor.extractTargetsFromMixinConfig(imCfg)

                if (rawTargets.isNotEmpty()) {
                    val asmByTarget = collectAsmTargetsByHost(cfgName, sourceMod, modLookup, isClientSide)
                    val cleanPkg = pkg.trim().trimEnd('.')
                    val cfgPriority = runCatchingNonFatal { imCfg.priority }.getOrDefault(1000)
                    val dotTargets = rawTargets.asSequence()
                        .map { it.trim().replace('/', '.') }
                        .filter { it.isNotEmpty() }
                        .distinct()
                        .toList()
                    val runtimeDetailsByTarget = LinkedHashMap<String, List<MixinItem>>(dotTargets.size)
                    for (dotTarget in dotTargets) {
                        val infos: Set<IMixinInfo> = runCatchingNonFatal { Mixins.getMixinsForClass(dotTarget) }.getOrDefault(emptySet())
                        val matched = infos.filter { info ->
                            runCatchingNonFatal { info.config?.name == cfgName }.getOrDefault(false)
                        }
                        if (matched.isNotEmpty()) {
                            val asmItemsForTarget = asmByTarget[dotTarget].orEmpty()
                            runtimeDetailsByTarget[dotTarget] = matched.map { info ->
                                val mCls = runCatchingNonFatal { info.className }.getOrDefault(info.name)
                                val prio = runCatchingNonFatal { info.priority }.getOrDefault(cfgPriority)
                                val asmInjs = asmItemsForTarget.firstOrNull { it.mixinClassName == mCls }?.injections
                                    ?: readMixinHeader(mCls, modLookup.byConfigFile[cfgName])?.injections.orEmpty()
                                MixinItem("$cfgName::$mCls", cfgName, mCls, prio, owned, sourceMod, asmInjs)
                            }
                        }
                    }
                    ownCount += mergeRuntimeTargetsWithAsm(
                        cfgName = cfgName,
                        cleanPkg = cleanPkg,
                        cfgPriority = cfgPriority,
                        owned = owned,
                        sourceMod = sourceMod,
                        runtimeTargets = dotTargets,
                        runtimeDetailsByTarget = runtimeDetailsByTarget,
                        asmByTarget = asmByTarget,
                        outMap = map
                    )
                } else {
                    // MixinBooster / 队列已清空导致 Config.create 未 prepare() 时，按当前运行端静态解析真实 @Mixin 目标
                    val asmByTarget = collectAsmTargetsByHost(cfgName, sourceMod, modLookup, isClientSide)
                    ownCount += appendAsmTargets(asmByTarget, map)
                }
            }

            // 2. 补充扫描 ModList 中通过 MANIFEST.MF MixinConfigs 声明但未出现在运行时待处理队列中的配置（按当前运行端过滤）
            for ((cfgName, attr) in modLookup.byConfigName) {
                if (seenConfigNames.add(cfgName)) {
                    val asmByTarget = collectAsmTargetsByHost(cfgName, attr, modLookup, isClientSide)
                    ownCount += appendAsmTargets(asmByTarget, map)
                }
            }

            totalConfigsCount = seenConfigNames.size
            ownTargetsCount = ownCount
            cachedTargets = map.entries.map { (targetCls, list) ->
                val sorted = list.sortedWith(compareBy<MixinItem> { it.priority }.thenBy { it.configName })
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
        }.onFailure {
            logger.warn("Could not refresh the Mixin host coexistence snapshot", it)
        }
    }

    internal fun activeMixinArrayKeysForSide(isClientSide: Boolean): List<String> =
        if (isClientSide) listOf("mixins", "client") else listOf("mixins", "server")

    internal fun extractActiveMixinEntriesFromJson(jsonText: String, isClientSide: Boolean): Pair<String, List<String>> {
        val root = runCatchingNonFatal { JsonParser.parseString(jsonText).asJsonObject }.getOrNull() ?: return "" to emptyList()
        val pkg = root.get("package")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.trimEnd('.').orEmpty()
        val entries = ArrayList<String>(16)
        for (arrayKey in activeMixinArrayKeysForSide(isClientSide)) {
            val arr = root.getAsJsonArray(arrayKey) ?: continue
            for (elem in arr) {
                val rel = runCatchingNonFatal { elem.asString.trim() }.getOrDefault("")
                if (rel.isNotEmpty()) entries.add(rel)
            }
        }
        return pkg to entries
    }

    private fun mergeRuntimeTargetsWithAsm(
        cfgName: String,
        cleanPkg: String,
        cfgPriority: Int,
        owned: Boolean,
        sourceMod: ModAttribution,
        runtimeTargets: List<String>,
        runtimeDetailsByTarget: Map<String, List<MixinItem>>,
        asmByTarget: Map<String, List<MixinItem>>,
        outMap: MutableMap<String, MutableList<MixinItem>>
    ): Int {
        var ownAdded = 0
        for (dotTarget in runtimeTargets) {
            val bucket = outMap.computeIfAbsent(dotTarget) { ArrayList() }
            val runtimeItems = runtimeDetailsByTarget[dotTarget].orEmpty()
            val asmItems = asmByTarget[dotTarget].orEmpty()
            val chosen = when {
                runtimeItems.isNotEmpty() -> runtimeItems
                asmItems.isNotEmpty() -> asmItems
                else -> {
                    val fallbackCls = if (cleanPkg.isNotEmpty()) "$cleanPkg.*" else cfgName
                    listOf(MixinItem("$cfgName::$fallbackCls", cfgName, fallbackCls, cfgPriority, owned, sourceMod, evidence = MixinEvidence.CONFIG_ONLY))
                }
            }
            for (item in chosen) {
                if (bucket.none { it.nodeId == item.nodeId }) {
                    bucket.add(item)
                    if (item.ownedByEpiphy) ownAdded++
                }
            }
        }
        return ownAdded
    }

    private fun appendAsmTargets(
        asmByTarget: Map<String, List<MixinItem>>,
        outMap: MutableMap<String, MutableList<MixinItem>>
    ): Int {
        var ownAdded = 0
        for ((dotTarget, items) in asmByTarget) {
            val bucket = outMap.computeIfAbsent(dotTarget) { ArrayList() }
            for (item in items) {
                if (bucket.none { it.nodeId == item.nodeId }) {
                    bucket.add(item)
                    if (item.ownedByEpiphy) ownAdded++
                }
            }
        }
        return ownAdded
    }

    internal fun mergeRuntimeTargetClassesForTest(
        cfgName: String,
        cleanPkg: String,
        runtimeTargets: List<String>,
        runtimeMixinsByTarget: Map<String, List<String>>,
        asmMixinsByTarget: Map<String, List<String>>
    ): Map<String, List<String>> {
        val dummyMod = ModAttribution("test", "Test", "1.0", "test.jar")
        val rtDetails = runtimeMixinsByTarget.mapValues { (_, list) ->
            list.map { cls -> MixinItem("$cfgName::$cls", cfgName, cls, 1000, false, dummyMod) }
        }
        val asmDetails = asmMixinsByTarget.mapValues { (_, list) ->
            list.map { cls -> MixinItem("$cfgName::$cls", cfgName, cls, 1000, false, dummyMod) }
        }
        val out = LinkedHashMap<String, MutableList<MixinItem>>()
        mergeRuntimeTargetsWithAsm(cfgName, cleanPkg, 1000, false, dummyMod, runtimeTargets, rtDetails, asmDetails, out)
        return out.mapValues { (_, items) -> items.map { it.mixinClassName } }
    }

    /**
     * 零反射、零触发类加载：按当前运行端（Client / Dedicated Server）读取 `*.mixins.json` 对应声明组，
     * 并用 ASM [ClassReader]（`SKIP_CODE`）提取每个 Mixin 类的 `@Mixin` 真实目标类。
     */
    private fun collectAsmTargetsByHost(
        cfgName: String,
        sourceMod: ModAttribution,
        modLookup: ModIndexData,
        isClientSide: Boolean
    ): Map<String, List<MixinItem>> {
        val ownerFile = modLookup.byConfigFile[cfgName]
            ?: modLookup.modFileInfos.firstOrNull { (mf, _) ->
                runCatchingNonFatal {
                    val p = mf.findResource(cfgName)
                    p != null && Files.exists(p)
                }.getOrDefault(false)
            }?.first

        val jsonText = runCatchingNonFatal {
            val resPath = ownerFile?.findResource(cfgName)
            if (resPath != null && Files.exists(resPath)) {
                Files.readString(resPath, StandardCharsets.UTF_8)
            } else {
                BusMixinPanelContributor::class.java.classLoader
                    ?.getResourceAsStream(cfgName)
                    ?.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            }
        }.getOrNull() ?: return emptyMap()

        val (pkg, mixinEntries) = extractActiveMixinEntriesFromJson(jsonText, isClientSide)
        if (mixinEntries.isEmpty()) return emptyMap()

        val owned = cfgName in ForeignMixinAuditor.OWN_MIXIN_CONFIGS || pkg.startsWith("dev.epiphy.")
        val resolvedMod = if (sourceMod.version == "?" && pkg.isNotBlank()) {
            resolveAttributionByPackageOnly(cfgName, pkg, modLookup)
        } else {
            sourceMod
        }

        val byTarget = LinkedHashMap<String, MutableList<MixinItem>>()
        for (relCls in mixinEntries) {
            val fullCls = if (pkg.isNotEmpty()) "$pkg.$relCls" else relCls
            val parsed = readMixinHeader(fullCls, ownerFile) ?: continue
            if (parsed.targets.isEmpty()) continue
            for (dotTarget in parsed.targets) {
                val bucket = byTarget.computeIfAbsent(dotTarget) { ArrayList() }
                val nid = "$cfgName::$fullCls"
                if (bucket.none { it.nodeId == nid }) {
                    bucket.add(MixinItem(nid, cfgName, fullCls, parsed.priority, owned, resolvedMod, parsed.injections, MixinEvidence.DECLARATION))
                }
            }
        }
        return byTarget
    }

    private fun readMixinHeader(binaryName: String, ownerFile: net.minecraftforge.forgespi.locating.IModFile?): ParsedMixinHeader? {
        val resource = binaryName.replace('.', '/') + ".class"
        return runCatchingNonFatal {
            val path = ownerFile?.findResource(*resource.split('/').toTypedArray())
            val bytes = if (path != null && Files.isRegularFile(path)) Files.readAllBytes(path)
                else BusMixinPanelContributor::class.java.classLoader?.getResourceAsStream(resource)?.use { it.readBytes() }
            bytes?.let(::extractMixinAnnotationTargets)
        }.getOrNull()
    }

    internal data class ParsedMixinHeader(
        val targets: List<String>,
        val priority: Int,
        val injections: List<MixinInjectionPoint> = emptyList()
    )

    private val MIXIN_INJECTOR_TAGS: Map<String, String> = mapOf(
        "Lorg/spongepowered/asm/mixin/injection/Inject;" to "@Inject",
        "Lorg/spongepowered/asm/mixin/injection/Redirect;" to "@Redirect",
        "Lorg/spongepowered/asm/mixin/injection/ModifyArg;" to "@ModifyArg",
        "Lorg/spongepowered/asm/mixin/injection/ModifyArgs;" to "@ModifyArgs",
        "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;" to "@ModifyVariable",
        "Lorg/spongepowered/asm/mixin/injection/ModifyConstant;" to "@ModifyConst",
        "Lorg/spongepowered/asm/mixin/Overwrite;" to "@Overwrite",
        "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;" to "@WrapOp",
        "Lcom/llamalad7/mixinextras/injector/v2/WrapWithCondition;" to "@WrapCond",
        "Lcom/llamalad7/mixinextras/injector/WrapWithCondition;" to "@WrapCond",
        "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;" to "@ModifyExpr",
        "Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;" to "@ModifyRet"
    )

    /**
     * 纯 ASM 字节码元数据读取（`SKIP_CODE | SKIP_DEBUG | SKIP_FRAMES`），提取类级 `@Mixin` 目标与方法级注入点（`method` / `@At`）。
     */
    internal fun extractMixinAnnotationTargets(classBytes: ByteArray): ParsedMixinHeader {
        val targets = LinkedHashSet<String>()
        val injections = ArrayList<MixinInjectionPoint>(4)
        var priority = 1000
        runCatchingNonFatal {
            val reader = ClassReader(classBytes)
            reader.accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor? {
                    if (descriptor != "Lorg/spongepowered/asm/mixin/Mixin;") return null
                    return object : AnnotationVisitor(Opcodes.ASM9) {
                        override fun visit(name: String?, value: Any?) {
                            if (name == "priority" && value is Int) {
                                priority = value
                            }
                        }

                        override fun visitArray(name: String?): AnnotationVisitor? {
                            if (name != "value" && name != "targets") return null
                            return object : AnnotationVisitor(Opcodes.ASM9) {
                                override fun visit(elemName: String?, value: Any?) {
                                    when (value) {
                                        is Type -> {
                                            val cn = value.className
                                            if (cn.isNotBlank()) targets.add(cn)
                                        }
                                        is String -> {
                                            val clean = value.trim().replace('/', '.').removePrefix("L").removeSuffix(";")
                                            if (clean.isNotBlank()) targets.add(clean)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                override fun visitMethod(
                    access: Int,
                    methodName: String?,
                    descriptor: String?,
                    signature: String?,
                    exceptions: Array<out String>?
                ): MethodVisitor? {
                    val hName = methodName?.trim().orEmpty()
                    if (hName.isEmpty() || hName == "<clinit>") return null
                    return object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitAnnotation(annDesc: String?, visible: Boolean): AnnotationVisitor? {
                            val tag = MIXIN_INJECTOR_TAGS[annDesc] ?: return null
                            val methodTargets = ArrayList<String>(2)
                            val atParts = ArrayList<String>(2)

                            fun createAtVisitor(): AnnotationVisitor = object : AnnotationVisitor(Opcodes.ASM9) {
                                var atVal = ""
                                var atTgt = ""
                                override fun visit(n: String?, v: Any?) {
                                    if (n == "value" && v is String) atVal = v
                                    if (n == "target" && v is String) atTgt = v
                                }
                                override fun visitEnd() {
                                    if (atVal.isNotEmpty()) {
                                        val shortTgt = if (atTgt.isNotEmpty()) {
                                            val mPart = atTgt.substringAfter(';', atTgt).substringBefore('(')
                                            if (mPart.isNotEmpty()) "($mPart)" else ""
                                        } else {
                                            ""
                                        }
                                        atParts.add(atVal + shortTgt)
                                    }
                                }
                            }

                            return object : AnnotationVisitor(Opcodes.ASM9) {
                                override fun visit(n: String?, v: Any?) {
                                    if (n == "method" && v is String && v.isNotBlank()) {
                                        methodTargets.add(v.trim())
                                    }
                                }

                                override fun visitAnnotation(n: String?, d: String?): AnnotationVisitor? {
                                    if (n == "at" || d == "Lorg/spongepowered/asm/mixin/injection/At;") {
                                        return createAtVisitor()
                                    }
                                    return null
                                }

                                override fun visitArray(n: String?): AnnotationVisitor? {
                                    if (n == "method") {
                                        return object : AnnotationVisitor(Opcodes.ASM9) {
                                            override fun visit(en: String?, v: Any?) {
                                                if (v is String && v.isNotBlank()) {
                                                    methodTargets.add(v.trim())
                                                }
                                            }
                                        }
                                    }
                                    if (n == "at") {
                                        return object : AnnotationVisitor(Opcodes.ASM9) {
                                            override fun visitAnnotation(en: String?, d: String?): AnnotationVisitor? {
                                                if (d == "Lorg/spongepowered/asm/mixin/injection/At;") {
                                                    return createAtVisitor()
                                                }
                                                return null
                                            }
                                        }
                                    }
                                    return null
                                }

                                override fun visitEnd() {
                                    val resolvedTargets = if (methodTargets.isNotEmpty()) {
                                        methodTargets
                                    } else {
                                        if (tag == "@Overwrite") listOf(hName + descriptor.orEmpty()) else emptyList()
                                    }
                                    val atStr = if (atParts.isNotEmpty()) atParts.joinToString(", ") else "DIRECT"
                                    injections.add(MixinInjectionPoint(hName, descriptor.orEmpty(), tag, resolvedTargets, atStr))
                                }
                            }
                        }
                    }
                }
            }, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        }
        return ParsedMixinHeader(targets.toList(), priority, injections)
    }

    private data class ModIndexData(
        val byConfigName: Map<String, ModAttribution>,
        val byConfigFile: Map<String, net.minecraftforge.forgespi.locating.IModFile>,
        val byJarFileName: Map<String, ModAttribution>,
        val byScanPackage: List<Pair<String, ModAttribution>>,
        val byPackagePrefix: List<Pair<String, ModAttribution>>,
        val modFileInfos: List<Pair<net.minecraftforge.forgespi.locating.IModFile, ModAttribution>>
    )

    private fun buildModAttributionIndex(): ModIndexData {
        val byCfg = LinkedHashMap<String, ModAttribution>()
        val byCfgFile = LinkedHashMap<String, net.minecraftforge.forgespi.locating.IModFile>()
        val byJar = HashMap<String, ModAttribution>()
        val scanPkgMap = LinkedHashMap<String, ModAttribution>()
        val byPkg = ArrayList<Pair<String, ModAttribution>>()
        val files = ArrayList<Pair<net.minecraftforge.forgespi.locating.IModFile, ModAttribution>>()
        val genericShortIds = setOf("core", "api", "lib", "mod", "common", "base", "util", "main", "forge")
        val genericRoots = setOf("com", "net", "org", "io", "me", "dev", "de", "cn", "jp", "gg", "mc", "minecraft", "net.minecraft", "com.mojang")
        runCatchingNonFatal {
            val modList = ModList.get() ?: return@runCatchingNonFatal
            for (fileInfo in modList.modFiles) {
                val modFile = fileInfo.file ?: continue
                val modsInFile = fileInfo.mods
                val firstMod = modsInFile.firstOrNull() ?: continue
                val jarName = runCatchingNonFatal { modFile.filePath?.fileName?.toString() }.getOrNull().orEmpty()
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
                val manifestCfgs = runCatchingNonFatal {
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
                            byCfgFile.putIfAbsent(clean, modFile)
                        }
                    }
                }

                // B. 读取 IModFile.scanResult 真实类包前缀索引（精确解决包名与 modId 不一致的外部 Mod）
                runCatchingNonFatal {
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
        return ModIndexData(byCfg, byCfgFile, byJar, sortedScanPkgs, byPkg, files)
    }

    private fun resolveAttribution(cfgName: String, mixinPkg: String, imCfg: IMixinConfig, index: ModIndexData): ModAttribution {
        // 1. 优先命中 MANIFEST.MF MixinConfigs 精确声明
        index.byConfigName[cfgName]?.let { return it }

        // 2. 命中物理 Mod 文件资源路径 findResource(cfgName)
        for ((modFile, attr) in index.modFileInfos) {
            val hit = runCatchingNonFatal {
                val res = modFile.findResource(cfgName)
                res != null && Files.exists(res)
            }.getOrDefault(false)
            if (hit) {
                return attr
            }
        }

        // 3. 命中 IMixinConfig.plugin 类的 CodeSource 物理 JAR 路径反查
        val pluginJar = runCatchingNonFatal {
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
        return cachedTargets.map { item ->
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
     * 当大型整合包宿主类总数超过可读阈值（24）时，自动构建焦点感知的热点全景窗口：
     * 优先保留当前选中节点（或选中 Mod 关联目标）、受保护包越界目标、涉及 Epiphy 共存目标及高 Mixin 共存热点，
     * 避免上千节点纵向堆叠导致画布缩至 0%~4% 不可用；底部检视器仍如实保留全量统计。
     */
    override fun buildGlobalGraphView(selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView? {
        if (!snapshotInitialized) {
            refreshSnapshot()
        }
        if (cachedTargets.isEmpty()) return null

        val allModsMap = LinkedHashMap<String, ModAttribution>()
        for (t in cachedTargets) {
            for (m in t.items) {
                allModsMap.putIfAbsent(m.sourceMod.modId, m.sourceMod)
            }
        }

        val selHostCls = selectedNodeId?.let { raw ->
            if (raw.startsWith("mxtgt:")) raw.removePrefix("mxtgt:")
            else if (!raw.startsWith("mxmod:")) raw
            else null
        }
        val maxGlobalTargets = 24
        val focusTargets = if (cachedTargets.size <= maxGlobalTargets) {
            cachedTargets
        } else {
            val picked = LinkedHashMap<String, HostTargetSnapshot>(maxGlobalTargets + 4)
            if (selHostCls != null) {
                cachedTargets.firstOrNull { it.targetClass == selHostCls }?.let { picked[it.targetClass] = it }
            }
            val selModId = selectedNodeId?.takeIf { it.startsWith("mxmod:") }?.removePrefix("mxmod:")
            if (selModId != null) {
                for (t in cachedTargets) {
                    if (picked.size >= 12) break
                    if (t.items.any { it.sourceMod.modId.equals(selModId, ignoreCase = true) }) {
                        picked.putIfAbsent(t.targetClass, t)
                    }
                }
            }
            val prioritized = cachedTargets.sortedWith(
                compareByDescending<HostTargetSnapshot> { it.hitsProtectedPkg && it.items.any { m -> !m.ownedByEpiphy } }
                    .thenByDescending { it.touchesEpiphy }
                    .thenByDescending { it.items.size }
                    .thenBy { it.shortClass }
            )
            for (t in prioritized) {
                if (picked.size >= maxGlobalTargets) break
                picked.putIfAbsent(t.targetClass, t)
            }
            picked.values.toList()
        }

        val nodes = ArrayList<PanelTopologyNode>(focusTargets.size * 2 + 6)
        val edges = ArrayList<PanelTopologyEdge>(focusTargets.size * 3)
        val seenMods = LinkedHashMap<String, ModAttribution>()
        val modTouchCounts = HashMap<String, Int>()

        for (t in focusTargets) {
            for (m in t.items) {
                val mid = m.sourceMod.modId
                seenMods.putIfAbsent(mid, m.sourceMod)
                modTouchCounts[mid] = (modTouchCounts[mid] ?: 0) + 1
            }
        }

        val maxGlobalMods = 26
        val visibleMods: Map<String, ModAttribution> = if (seenMods.size <= maxGlobalMods) {
            seenMods
        } else {
            val selModId = selectedNodeId?.takeIf { it.startsWith("mxmod:") }?.removePrefix("mxmod:")
            val selHostMods = if (selHostCls != null) {
                focusTargets.firstOrNull { it.targetClass == selHostCls }?.items?.map { it.sourceMod.modId }?.toSet().orEmpty()
            } else {
                emptySet()
            }
            val orderedMods = seenMods.entries.sortedWith(
                compareByDescending<Map.Entry<String, ModAttribution>> { it.key == selModId }
                    .thenByDescending { it.key in selHostMods }
                    .thenByDescending { it.key.startsWith("epiphy") }
                    .thenByDescending { modTouchCounts[it.key] ?: 0 }
                    .thenBy { it.value.displayName }
            )
            val kept = LinkedHashMap<String, ModAttribution>(maxGlobalMods + 2)
            for (e in orderedMods) {
                if (kept.size >= maxGlobalMods && e.key !in selHostMods && e.key != selModId) break
                kept[e.key] = e.value
            }
            kept
        }

        // Col 0: 来源 Mod 节点（含未走 EOM 的外部 Mod，双击直达其改动足迹）
        var modRow = 0
        for ((modId, attr) in visibleMods) {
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
                    selected = selectedNodeId == tid || selectedNodeId == t.targetClass || (selectedNodeId == null && tIdx == 0),
                    rawTooltip = t.targetClass,
                    pivotLinks = listOf(pivotFocus),
                    doubleClickPivot = pivotFocus
                )
            )
            val byMod = t.items.groupBy { it.sourceMod.modId }
            for ((mid, items) in byMod) {
                if (mid !in visibleMods) continue
                val observed = items.any { it.evidence == MixinEvidence.RUNTIME }
                val isOwn = mid.startsWith("epiphy")
                edges.add(
                    PanelTopologyEdge(
                        fromNodeId = "mxmod:$mid",
                        toNodeId = tid,
                        tone = if (foreignOnProtected && !isOwn) PanelMetricTone.FAULT_CRIMSON else if (isOwn) PanelMetricTone.WARNING_AMBER else PanelMetricTone.ACCENT_CYAN,
                        dashed = !observed,
                        animatedFlow = observed && (isOwn || foreignOnProtected)
                    )
                )
            }
        }

        val sel = nodes.firstOrNull { it.selected } ?: nodes.firstOrNull()
        val selHostTarget = sel?.nodeId?.takeIf { it.startsWith("mxtgt:") }?.removePrefix("mxtgt:")
            ?.let { cls -> cachedTargets.firstOrNull { it.targetClass == cls } }
        val globalDetailRows = if (selHostTarget != null) {
            buildDetailRowsForHost(selHostTarget, focusItem = null)
        } else {
            emptyList()
        }
        return PanelTopologyGraphView(
            canvasHeaderKey = "epiphy_bus.panel.mixin.globalCanvasHeader",
            totalColumns = 2,
            nodes = nodes,
            edges = edges,
            inspectorPrimaryKey = "epiphy_bus.panel.mixin.globalSummary",
            inspectorPrimaryArgs = listOf(allModsMap.size, cachedTargets.size, totalConfigsCount),
            inspectorSecondaryRaw = sel?.rawTooltip.orEmpty(),
            inspectorPivots = sel?.pivotLinks.orEmpty(),
            inspectorDetailRows = globalDetailRows,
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
        val maxFootprintTargets = 32
        val visibleTargets = if (matchedTargets.size <= maxFootprintTargets) {
            matchedTargets
        } else {
            val picked = LinkedHashMap<String, HostTargetSnapshot>(maxFootprintTargets + 2)
            val selCls = selectedNodeId?.takeIf { it.startsWith("mxfptgt:") }?.removePrefix("mxfptgt:")
            if (selCls != null) {
                matchedTargets.firstOrNull { it.targetClass == selCls }?.let { picked[it.targetClass] = it }
            }
            for (t in matchedTargets.sortedByDescending { it.items.size }) {
                if (picked.size >= maxFootprintTargets) break
                picked.putIfAbsent(t.targetClass, t)
            }
            picked.values.toList()
        }
        val configs = visibleTargets.flatMap { t -> t.items.filter { it.sourceMod.modId.equals(modId, ignoreCase = true) }.map { it.configName } }.distinct()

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
                    selected = selectedNodeId == tid || selectedNodeId == t.targetClass || (selectedNodeId == null && tIdx == 0),
                    rawTooltip = t.targetClass,
                    pivotLinks = listOf(pivotTarget),
                    doubleClickPivot = pivotTarget
                )
            )
            val ownCfgsOnTarget = t.items.filter { it.sourceMod.modId.equals(modId, ignoreCase = true) }.groupBy { it.configName }
            for ((cfg, items) in ownCfgsOnTarget) {
                val observed = items.any { it.evidence == MixinEvidence.RUNTIME }
                edges.add(PanelTopologyEdge("mxfpcfg:$cfg", tid, tone, dashed = !observed, animatedFlow = observed && t.items.size > 1))
            }
        }

        val sel = nodes.firstOrNull { it.selected } ?: nodes.firstOrNull()
        val fpHostTarget = sel?.nodeId?.takeIf { it.startsWith("mxfptgt:") }?.removePrefix("mxfptgt:")
            ?.let { cls -> cachedTargets.firstOrNull { it.targetClass == cls } }
        val fpDetailRows = if (fpHostTarget != null) {
            buildDetailRowsForHost(fpHostTarget, focusItem = null)
        } else {
            emptyList()
        }
        return PanelTopologyGraphView(
            canvasHeaderKey = "epiphy_bus.panel.mixin.footprintCanvasHeader",
            totalColumns = 3,
            nodes = nodes,
            edges = edges,
            inspectorPrimaryKey = "epiphy_bus.panel.mixin.footprintSummary",
            inspectorPrimaryArgs = listOf(attr.displayName, attr.jarName, matchedTargets.size),
            inspectorSecondaryRaw = sel?.rawTooltip ?: attr.jarName,
            inspectorPivots = sel?.pivotLinks.orEmpty(),
            inspectorDetailRows = fpDetailRows,
            interactiveCamera = true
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
        val visible = target.items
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
                    dashed = entry.evidence != MixinEvidence.RUNTIME,
                    animatedFlow = entry.evidence == MixinEvidence.RUNTIME && (entry.ownedByEpiphy || isSel)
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
        val detailRows = buildDetailRowsForHost(target, focusItem = selItem)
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
            inspectorDetailRows = detailRows,
            interactiveCamera = visible.size > 4
        )
    }

    /**
     * 为指定宿主类生成结构化的方法级 Mixin 注入点清单，并自动关联同一宿主目标方法上的 EOM 受管节点形成并列对照。
     */
    private fun buildDetailRowsForHost(
        target: HostTargetSnapshot,
        focusItem: MixinItem?
    ): List<PanelTopologyDetailRow> {
        val rows = ArrayList<PanelTopologyDetailRow>()
        val hooksOnHost = target.items.flatMap { item ->
            val byHandler = item.injections.groupBy { it.handlerName to it.handlerDescriptor }
            ControlPanelRegistry.lookupManagedHooksForMixin(item.mixinClassName).flatMap { hook ->
                val selectors = byHandler[hook.sourceMethodName to hook.sourceMethodDescriptor]
                    .orEmpty().flatMap { it.targetMethods }.distinct()
                if (selectors.isEmpty()) listOf(hook to null) else selectors.map { hook to it }
            }
        }
        val hooksByMethod = hooksOnHost.mapNotNull { (hook, selector) ->
            exactMethodKey(selector, target.targetClass)?.let { it to hook }
        }.groupBy({ it.first }, { it.second })
        val emitted = HashSet<Pair<String, String?>>()
        for (item in focusItem?.let { listOf(it) } ?: target.items) {
            val methods = item.injections.flatMap { injection -> injection.targetMethods.map { injection to it } }
            if (methods.isEmpty()) {
                rows.add(PanelTopologyDetailRow(
                    badgeText = "",
                    badgeKey = "epiphy_bus.panel.mixin.detail.class",
                    primaryText = "${target.shortClass}  <-  ${item.mixinClassName}",
                    secondaryKey = item.evidence.key,
                    secondaryArgs = listOf(item.sourceMod.displayName, item.configName, item.priority),
                    copyPayload = "${item.mixinClassName} -> ${target.targetClass}"
                ))
            }
            for ((injection, selector) in methods) {
                val signature = methodSelector(selector)
                rows.add(PanelTopologyDetailRow(
                    badgeText = injection.injectorTag,
                    primaryText = "${target.shortClass}#$signature  <-  ${item.mixinClassName.substringAfterLast('.')}#${injection.handlerName}",
                    secondaryKey = item.evidence.key,
                    secondaryArgs = listOf(item.sourceMod.displayName, injection.atSummary, item.priority),
                    copyPayload = "${item.mixinClassName}#${injection.handlerName} ${injection.injectorTag}(method=$selector, at=${injection.atSummary})"
                ))
                val method = exactMethodKey(selector, target.targetClass) ?: continue
                for (hook in hooksByMethod[method].orEmpty()) {
                    if (emitted.add(hook.unitId to method)) rows.add(managedHookRow(target, hook, signature, sameMethod = true))
                }
            }
        }
        for ((hook, selector) in hooksOnHost) {
            if (emitted.add(hook.unitId to exactMethodKey(selector, target.targetClass))) {
                rows.add(managedHookRow(target, hook, selector?.let(::methodSelector), sameMethod = false))
            }
        }
        return rows
    }

    private fun managedHookRow(
        target: HostTargetSnapshot,
        hook: PanelManagedHookEntry,
        selector: String?,
        sameMethod: Boolean
    ): PanelTopologyDetailRow {
        val host = if (selector == null) target.shortClass else "${target.shortClass}#$selector"
        val stateKey = when {
            hook.faultThreshold > 0 && hook.faultCount >= hook.faultThreshold -> "epiphy_bus.panel.mixin.detail.tripped"
            hook.slotActive -> "epiphy_bus.panel.mixin.detail.active"
            else -> "epiphy_bus.panel.mixin.detail.bypassed"
        }
        return PanelTopologyDetailRow(
            badgeText = "",
            badgeKey = if (sameMethod) "epiphy_bus.panel.mixin.detail.sameMethod" else "epiphy_bus.panel.mixin.detail.sameHost",
            primaryText = "$host  <=>  ${hook.unitId}",
            secondaryKey = stateKey,
            secondaryArgs = listOf(hook.injectorKind, hook.slotId, hook.faultCount, hook.faultThreshold, hook.owner),
            tone = if (hook.slotActive) PanelMetricTone.HEALTHY_MINT else PanelMetricTone.NEUTRAL,
            highlighted = sameMethod,
            copyPayload = "${hook.unitId} [targetPoint=${hook.targetPoint}, slot=#${hook.slotId}]"
        )
    }

    private fun methodSelector(raw: String): String {
        val value = raw.trim()
        val ownerEnd = value.indexOf(';')
        val descriptorStart = value.indexOf('(')
        return if (value.startsWith('L') && ownerEnd >= 0 && (descriptorStart < 0 || ownerEnd < descriptorStart)) {
            value.substring(ownerEnd + 1)
        } else value
    }

    internal fun exactMethodKey(raw: String?, hostClass: String? = null): String? {
        val selector = raw?.trim() ?: return null
        val method = methodSelector(selector)
        if (hostClass != null && method != selector) {
            val owner = selector.substringBefore(';').drop(1).replace('/', '.')
            if (owner != hostClass) return null
        }
        val descriptor = method.indexOf('(')
        if (descriptor <= 0 || method.indexOf(')', descriptor) < 0 || '*' in method) return null
        return method
    }

    private fun isProtectedCorePackage(dotTarget: String): Boolean =
        dotTarget.startsWith("dev.epiphy.core.") ||
            dotTarget.startsWith("dev.epiphy.bus.") ||
            dotTarget.startsWith("dev.epiphy.api.") ||
            dotTarget.startsWith("dev.epiphy.objectmodel.")
}
