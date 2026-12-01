// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.runtime

import dev.epiphy.api.objectmodel.EomEngineSpi
import dev.epiphy.api.objectmodel.EomFaultPolicy
import dev.epiphy.api.objectmodel.EomIntrusiveness
import dev.epiphy.api.objectmodel.EomMissingDepPolicy
import dev.epiphy.api.objectmodel.EomMixinSide
import dev.epiphy.api.objectmodel.EomPresetRedirect
import dev.epiphy.api.objectmodel.EomRelationPatch
import dev.epiphy.api.objectmodel.EomScope
import dev.epiphy.api.objectmodel.EomUnitSpec
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.objectmodel.EomPlanCompiler
import dev.epiphy.objectmodel.EomV7Codec
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 编译期由 `@V7Envelope` + 方法级 `@EomNode` 生成并在极早期类转换阶段加载的单个方法节点描述符。
 */
data class EomManagedNodeDescriptor(
    val spec: EomUnitSpec,
    val programId: String,
    val nodeId: String,
    val enclosingClassName: String,
    val mixinBinaryName: String,
    val sourceMethodName: String,
    val faultGroup: String,
    val faultTripThreshold: Int,
    val side: EomMixinSide,
    val slotId: Int,
    val faultPolicy: EomFaultPolicy = EomFaultPolicy.SWALLOW_AND_FALLBACK,
    val injectorKind: String = "INJECT",
    val sourceMethodDesc: String = ""
)

/**
 * 面向方法级 `@EomNode` 织入字节码的整数下标快速门禁与分组异常熔断表（`EomFastGate`）。
 *
 * 工作机制与已知边界：
 * - 每个 `@EomNode` 注入方法默认拥有完全独立的整数 `slotId` 与独立故障计数器，单个非关键节点抛错熔断不会连坐同信封或同 `@Mixin` 类下的其他健康方法；
 * - 当同一 `@V7Envelope` 下的成对方法（如 `HEAD` 压栈与 `RETURN` 弹栈）显式声明相同的非空 `faultGroup` 时，它们共享同一 `slotId`；槽位有效激活态由组内全部成员激活状态的逻辑与（`allActive`）决定，任意成员撤销或故障熔断后，另一成员所属 `targetPoint` 重编译不会错误重开共享槽；
 * - 热路径 [isSlotActive] 仅对 `volatile BooleanArray` 执行一次边界检查与下标读取，无锁、无字符串哈希、无对象分配；
 * - 已知边界：类加载早期通过 `META-INF/epiphy/eom-nodes.index` 完成静态预加载，待控制总线引擎通过 [setPrimaryEngine] 或 [bindEngine] 绑定后完成双向状态同步与冷路径预设重定向挂载。
 */
object EomFastGate {
    const val INDEX_RESOURCE_PATH: String = "META-INF/epiphy/eom-nodes.index"
    private const val INITIAL_CAPACITY: Int = 256

    private val registryLock = Any()
    private val nextSlotCounter = AtomicInteger(1) // 0 号槽保留为默认开启安全槽

    @Volatile
    private var activeFlags: BooleanArray = BooleanArray(INITIAL_CAPACITY) { true }

    private val faultThresholds = ConcurrentHashMap<Int, Int>()
    private val faultCounters = ConcurrentHashMap<Int, AtomicInteger>()
    private val slotByKey = ConcurrentHashMap<String, Int>()
    private val unitIdsBySlot = ConcurrentHashMap<Int, CopyOnWriteArrayList<String>>()
    private val slotByUnitId = ConcurrentHashMap<String, Int>()
    private val unitActiveByUnitId = ConcurrentHashMap<String, Boolean>()
    private val nodesByMixinBinaryName = ConcurrentHashMap<String, CopyOnWriteArrayList<EomManagedNodeDescriptor>>()
    private val allNodes = CopyOnWriteArrayList<EomManagedNodeDescriptor>()
    private val boundEngines = CopyOnWriteArrayList<EomEngineSpi>()
    private val scannedLoaders = ConcurrentHashMap.newKeySet<Int>()
    private val activeFaultSlotsInThread = ThreadLocal.withInitial { HashSet<Int>() }

    /**
     * 供 ASM 织入字节码在每次进入受管方法首部直接调用的快速布尔门禁。
     */
    @JvmStatic
    fun isSlotActive(slotId: Int): Boolean {
        val arr = activeFlags
        return if (slotId in arr.indices) arr[slotId] else true
    }

    /**
     * 供 ASM 织入字节码在捕获受管方法未处理异常时调用的原子熔断入口。
     */
    @JvmStatic
    fun onMethodFault(slotId: Int, error: Throwable) {
        val threshold = faultThresholds[slotId] ?: 3
        if (threshold <= 0) return
        val count = faultCounters.computeIfAbsent(slotId) { AtomicInteger(0) }.incrementAndGet()
        if (count >= threshold) {
            val boundUnits: List<String>
            synchronized(registryLock) {
                boundUnits = unitIdsBySlot[slotId]?.toList().orEmpty()
                for (uid in boundUnits) {
                    unitActiveByUnitId[uid] = false
                }
                setSlotActiveInternalLocked(slotId, false)
            }
            val inFlight = activeFaultSlotsInThread.get()
            if (boundUnits.isNotEmpty() && inFlight.add(slotId)) {
                try {
                    for (engine in boundEngines) {
                        for (uid in boundUnits) {
                            runCatching { engine.revokeUnit(uid) }
                        }
                    }
                } finally {
                    inFlight.remove(slotId)
                }
            }
        }
    }

    @JvmStatic
    fun allocateOrGetSlot(
        unitId: String,
        slotShareKey: String = unitId,
        faultTripThreshold: Int = 3,
        initialActive: Boolean = true
    ): Int {
        val normUid = unitId.trim().lowercase(Locale.ROOT)
        val normKey = slotShareKey.trim().lowercase(Locale.ROOT).ifEmpty { normUid }
        return synchronized(registryLock) {
            val existing = slotByKey[normKey]
            val resolved = if (existing != null) {
                existing
            } else {
                val created = nextSlotCounter.getAndIncrement()
                ensureCapacityLocked(created + 1)
                slotByKey[normKey] = created
                faultThresholds[created] = faultTripThreshold
                created
            }
            slotByUnitId[normUid] = resolved
            val list = unitIdsBySlot.computeIfAbsent(resolved) { CopyOnWriteArrayList() }
            if (normUid !in list) list.add(normUid)
            unitActiveByUnitId.putIfAbsent(normUid, initialActive)
            if (faultTripThreshold >= 0) {
                val cur = faultThresholds[resolved]
                faultThresholds[resolved] = if (cur == null) faultTripThreshold else minOf(cur, faultTripThreshold)
            }
            val groupActive = list.all { unitActiveByUnitId[it] != false }
            setSlotActiveInternalLocked(resolved, groupActive)
            resolved
        }
    }

    @JvmStatic
    fun syncUnitActiveState(unitId: String, active: Boolean) {
        val normUid = unitId.trim().lowercase(Locale.ROOT)
        synchronized(registryLock) {
            unitActiveByUnitId[normUid] = active
            val slot = slotByUnitId[normUid] ?: allocateOrGetSlot(normUid, initialActive = active)
            val members = unitIdsBySlot[slot]?.toList().orEmpty()
            val groupActive = if (members.isEmpty()) active else members.all { unitActiveByUnitId[it] != false }
            setSlotActiveInternalLocked(slot, groupActive)
            if (groupActive) {
                faultCounters[slot]?.set(0)
            }
        }
    }

    @JvmStatic
    fun slotIdForUnit(unitId: String): Int? =
        slotByUnitId[unitId.trim().lowercase(Locale.ROOT)]

    @JvmStatic
    fun nodesForMixinClass(mixinClassName: String): List<EomManagedNodeDescriptor> =
        nodesByMixinBinaryName[mixinClassName.replace('/', '.')]?.toList().orEmpty()

    @JvmStatic
    fun allLoadedNodes(): List<EomManagedNodeDescriptor> = allNodes.toList()

    /**
     * 按指定的 `mixinPackage`（如 `"dev.epiphy.fx3d.mixin"`）与当前端侧发现所有应加载的内部 `@Mixin` 相对类名。
     */
    @JvmStatic
    fun discoverRelativeMixinClasses(mixinPackage: String, isClientEnvironment: Boolean): List<String> {
        val prefix = if (mixinPackage.endsWith('.')) mixinPackage else "$mixinPackage."
        val matched = LinkedHashSet<String>()
        for (node in allNodes) {
            val bin = node.mixinBinaryName.replace('/', '.')
            if (!bin.startsWith(prefix)) continue
            val effectiveSide = resolveEffectiveSide(node.side, bin)
            val sideAllowed = when (effectiveSide) {
                EomMixinSide.COMMON, EomMixinSide.AUTO -> true
                EomMixinSide.CLIENT -> isClientEnvironment
                EomMixinSide.SERVER -> !isClientEnvironment
            }
            if (sideAllowed) {
                matched.add(bin.removePrefix(prefix))
            }
        }
        return matched.toList()
    }

    private fun resolveEffectiveSide(declared: EomMixinSide, binaryName: String): EomMixinSide {
        if (declared != EomMixinSide.AUTO) return declared
        return when {
            ".client." in binaryName -> EomMixinSide.CLIENT
            ".server." in binaryName -> EomMixinSide.SERVER
            else -> EomMixinSide.COMMON
        }
    }

    fun registerNodeDescriptor(descriptor: EomManagedNodeDescriptor) {
        synchronized(registryLock) {
            val normUid = descriptor.spec.unitId.lowercase(Locale.ROOT)
            if (allNodes.none { it.spec.unitId.lowercase(Locale.ROOT) == normUid }) {
                allNodes.add(descriptor)
            }
            val dotMixin = descriptor.mixinBinaryName.replace('/', '.')
            val bucket = nodesByMixinBinaryName.computeIfAbsent(dotMixin) { CopyOnWriteArrayList() }
            if (bucket.none { it.spec.unitId.lowercase(Locale.ROOT) == normUid }) {
                bucket.add(descriptor)
            }
        }
        for (engine in boundEngines) {
            runCatching { engine.registerUnit(descriptor.spec) }
        }
    }

    fun bindEngine(engine: EomEngineSpi) {
        if (!boundEngines.contains(engine)) {
            boundEngines.add(engine)
        }
        installPresetRedirectResolver(engine)
        val current = allNodes.toList()
        if (current.isNotEmpty()) {
            engine.registerUnitsBatch(current.map { it.spec })
        }
    }

    fun unbindEngine(engine: EomEngineSpi) {
        boundEngines.remove(engine)
        val next = boundEngines.lastOrNull()
        if (next != null) {
            installPresetRedirectResolver(next)
        } else {
            PresetRegistry.globalRedirectResolver = null
        }
    }

    fun setPrimaryEngine(engine: EomEngineSpi) {
        boundEngines.clear()
        boundEngines.add(engine)
        installPresetRedirectResolver(engine)
        val current = allNodes.toList()
        if (current.isNotEmpty()) {
            engine.registerUnitsBatch(current.map { it.spec })
        }
    }

    private fun installPresetRedirectResolver(engine: EomEngineSpi) {
        PresetRegistry.globalRedirectResolver = { domain, presetId ->
            val resolved = engine.resolvePresetRedirect(domain, presetId)
            if (resolved == presetId) null else resolved
        }
    }

    fun activeEngineCount(): Int = boundEngines.size

    @JvmStatic
    fun ensureClasspathDescriptorsLoaded(classLoader: ClassLoader = EomFastGate::class.java.classLoader) {
        val loaderKey = System.identityHashCode(classLoader)
        if (!scannedLoaders.add(loaderKey)) return

        val loadedBatch = ArrayList<EomManagedNodeDescriptor>()
        runCatching {
            val urls = classLoader.getResources(INDEX_RESOURCE_PATH)
            val seenPaths = LinkedHashSet<String>()
            while (urls.hasMoreElements()) {
                val url = urls.nextElement()
                url.openStream().use { ins ->
                    InputStreamReader(ins, StandardCharsets.UTF_8).buffered().forEachLine { line ->
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                            seenPaths.add(trimmed)
                        }
                    }
                }
            }
            for (resPath in seenPaths) {
                val resUrl = classLoader.getResource(resPath) ?: continue
                val props = Properties()
                resUrl.openStream().use { ins ->
                    InputStreamReader(ins, StandardCharsets.UTF_8).use { reader -> props.load(reader) }
                }
                loadedBatch.add(parseNodeDescriptorFromProperties(props))
            }
        }

        if (loadedBatch.isEmpty()) return

        val globalCatalog = loadedBatch.associate { it.spec.unitId.lowercase(Locale.ROOT) to it.spec }
        val byTarget = loadedBatch.groupBy { it.spec.targetPoint }
        for ((tp, group) in byTarget) {
            val plan = runCatching {
                EomPlanCompiler.compile(tp, group.map { it.spec }, globalCatalog = globalCatalog)
            }.getOrNull()
            for (desc in group) {
                val admitted = plan?.containsAdmittedUnit(desc.spec.unitId) ?: true
                syncUnitActiveState(desc.spec.unitId, admitted)
                registerNodeDescriptor(desc)
            }
        }
    }

    fun parseNodeDescriptorFromProperties(props: Properties): EomManagedNodeDescriptor {
        fun splitCsv(raw: String?): List<String> =
            raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

        fun splitList(raw: String?): List<String> =
            raw?.split('|')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

        val owner = props.getProperty("owner", "").trim().lowercase(Locale.ROOT)
        val programId = props.getProperty("programId", "").trim().lowercase(Locale.ROOT)
        val nodeId = props.getProperty("nodeId", "").trim().lowercase(Locale.ROOT)
        val unitId = props.getProperty("unitId", "$owner:$programId/$nodeId").trim().lowercase(Locale.ROOT)
        val targetPoint = props.getProperty("targetPoint", "").trim().ifEmpty { unitId }
        val scope = EomScope.parse(props.getProperty("scope"))
        val intrusiveness = EomIntrusiveness.parse(props.getProperty("intrusiveness"))
        val prio = props.getProperty("arbitrationPriority", "10").trim().toIntOrNull() ?: 10
        val tripThreshold = props.getProperty("faultTripThreshold", "3").trim().toIntOrNull() ?: 3
        val faultGroup = props.getProperty("faultGroup", "").trim().lowercase(Locale.ROOT)
        val faultPolicy = runCatching {
            EomFaultPolicy.valueOf(props.getProperty("faultPolicy", "SWALLOW_AND_FALLBACK").trim().uppercase(Locale.ROOT))
        }.getOrDefault(EomFaultPolicy.SWALLOW_AND_FALLBACK)
        val injectorKind = props.getProperty("injectorKind", "INJECT").trim().uppercase(Locale.ROOT).ifEmpty { "INJECT" }
        val sourceMethodDesc = props.getProperty("sourceMethodDesc", "").trim()
        val side = runCatching { EomMixinSide.valueOf(props.getProperty("side", "AUTO").trim().uppercase(Locale.ROOT)) }
            .getOrDefault(EomMixinSide.AUTO)
        val enclosing = props.getProperty("enclosingClass", "").trim()
        val mixinClass = props.getProperty("mixinClass", "").trim()
        val sourceMethodName = props.getProperty("sourceMethodName", "").trim()

        val coldFields = LinkedHashMap<String, Any?>()
        for (entry in splitList(props.getProperty("coldFields"))) {
            val (k, v) = EomV7Codec.parseColdFieldEntry(entry)
            coldFields[k] = v
        }
        val presetRedirects = ArrayList<EomPresetRedirect>()
        for (entry in splitList(props.getProperty("presetRedirects"))) {
            presetRedirects.add(EomV7Codec.parsePresetRedirectSpec(entry))
        }
        val injectionRedirects = LinkedHashMap<String, String>()
        for (entry in splitList(props.getProperty("injectionRedirects"))) {
            val (f, t) = EomV7Codec.parseInjectionRedirectEntry(entry)
            injectionRedirects[f] = t
        }
        val relationPatches = ArrayList<EomRelationPatch>()
        for (entry in splitList(props.getProperty("relationPatches"))) {
            relationPatches.add(EomV7Codec.parseRelationPatchSpec(entry))
        }

        val spec = EomUnitSpec(
            unitId = unitId,
            owner = owner,
            targetPoint = targetPoint,
            scope = scope,
            intrusiveness = intrusiveness,
            arbitrationPriority = prio,
            isolatedSlots = splitCsv(props.getProperty("isolatedSlots")).toCollection(LinkedHashSet()),
            sealedSlots = splitCsv(props.getProperty("sealedSlots")).toCollection(LinkedHashSet()),
            touchedSlots = splitCsv(props.getProperty("touchedSlots")).toCollection(LinkedHashSet()),
            exportTag = props.getProperty("exportTag", "").trim().takeIf { it.isNotEmpty() },
            optInTags = splitCsv(props.getProperty("optInTags")).toCollection(LinkedHashSet()),
            targetModules = splitCsv(props.getProperty("targetModules")).mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            deniedUnits = splitCsv(props.getProperty("deniedUnits")).mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            deniedOwners = splitCsv(props.getProperty("deniedOwners")).mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            exclusiveSlot = props.getProperty("exclusiveSlot", "").trim().takeIf { it.isNotEmpty() },
            replacesUnits = splitCsv(props.getProperty("replacesUnits")).mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            conflictsWith = splitCsv(props.getProperty("conflictsWith")).mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            before = splitCsv(props.getProperty("before")).mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            after = splitCsv(props.getProperty("after")).mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            around = splitCsv(props.getProperty("around")).mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) },
            mergeGroup = props.getProperty("mergeGroup", "").trim().takeIf { it.isNotEmpty() },
            onMissingDep = EomMissingDepPolicy.parse(props.getProperty("onMissingDep")),
            sharedStateKeys = splitCsv(props.getProperty("sharedStateKeys")).toCollection(LinkedHashSet()),
            coldParents = splitCsv(props.getProperty("coldParents")).map { it.lowercase(Locale.ROOT) },
            coldFields = coldFields,
            presetRedirects = presetRedirects,
            injectionRedirects = injectionRedirects,
            relationPatches = relationPatches,
            isHostBaseline = props.getProperty("isHostBaseline", "false").toBoolean()
        )
        val shareKey = if (faultGroup.isNotEmpty()) "$owner:$programId#group:$faultGroup" else unitId
        val slotId = allocateOrGetSlot(unitId, slotShareKey = shareKey, faultTripThreshold = tripThreshold, initialActive = true)
        return EomManagedNodeDescriptor(
            spec = spec,
            programId = programId,
            nodeId = nodeId,
            enclosingClassName = enclosing,
            mixinBinaryName = mixinClass,
            sourceMethodName = sourceMethodName,
            faultGroup = faultGroup,
            faultTripThreshold = tripThreshold,
            side = side,
            slotId = slotId,
            faultPolicy = faultPolicy,
            injectorKind = injectorKind,
            sourceMethodDesc = sourceMethodDesc
        )
    }

    internal fun resetForTestOnly() {
        synchronized(registryLock) {
            nextSlotCounter.set(1)
            activeFlags = BooleanArray(INITIAL_CAPACITY) { true }
            faultThresholds.clear()
            faultCounters.clear()
            slotByKey.clear()
            unitIdsBySlot.clear()
            slotByUnitId.clear()
            unitActiveByUnitId.clear()
            nodesByMixinBinaryName.clear()
            allNodes.clear()
            boundEngines.clear()
            scannedLoaders.clear()
            PresetRegistry.globalRedirectResolver = null
        }
    }

    private fun setSlotActiveInternalLocked(slotId: Int, active: Boolean) {
        ensureCapacityLocked(slotId + 1)
        if (activeFlags[slotId] == active) return
        val next = activeFlags.copyOf()
        next[slotId] = active
        activeFlags = next
    }

    private fun ensureCapacityLocked(minSize: Int) {
        if (minSize <= activeFlags.size) return
        var newCap = activeFlags.size
        while (newCap < minSize) {
            newCap *= 2
        }
        val grown = BooleanArray(newCap) { true }
        System.arraycopy(activeFlags, 0, grown, 0, activeFlags.size)
        activeFlags = grown
    }
}
