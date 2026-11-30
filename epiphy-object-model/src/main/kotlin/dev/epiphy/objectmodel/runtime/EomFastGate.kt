// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.runtime

import dev.epiphy.api.objectmodel.EomEngineSpi
import dev.epiphy.api.objectmodel.EomIntrusiveness
import dev.epiphy.api.objectmodel.EomMissingDepPolicy
import dev.epiphy.api.objectmodel.EomMixinSide
import dev.epiphy.api.objectmodel.EomScope
import dev.epiphy.api.objectmodel.EomUnitSpec
import dev.epiphy.objectmodel.EomPlanCompiler
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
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
    val slotId: Int
)

/**
 * 面向方法级 `@EomNode` 织入字节码的整数下标快速门禁与分组异常熔断表（`EomFastGate`）。
 *
 * 工作机制与已知边界：
 * - 每个 `@EomNode` 注入方法默认拥有完全独立的整数 `slotId` 与独立故障计数器，单个非关键节点抛错熔断不会连坐同信封或同 `@Mixin` 类下的其他健康方法；
 * - 当同一 `@V7Envelope` 下的成对方法（如 `HEAD` 压栈与 `RETURN` 弹栈）显式声明相同的非空 `faultGroup` 时，它们共享同一 `slotId` 以保证成对共进退；
 * - 热路径 [isSlotActive] 仅对 `volatile BooleanArray` 执行一次边界检查与下标读取，无锁、无字符串哈希、无对象分配；
 * - 已知边界：类加载早期通过 `META-INF/epiphy/eom-nodes.index` 完成静态预加载，待 `DefaultEomEngine` 初始化后自动完成双向状态同步。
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
    private val nodesByMixinBinaryName = ConcurrentHashMap<String, CopyOnWriteArrayList<EomManagedNodeDescriptor>>()
    private val allNodes = CopyOnWriteArrayList<EomManagedNodeDescriptor>()
    private val boundEngines = CopyOnWriteArrayList<EomEngineSpi>()
    private val scannedLoaders = ConcurrentHashMap.newKeySet<Int>()
    private val reentrancyGuard = AtomicBoolean(false)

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
            setSlotActiveInternal(slotId, false)
            val boundUnits = unitIdsBySlot[slotId].orEmpty()
            if (boundUnits.isNotEmpty() && reentrancyGuard.compareAndSet(false, true)) {
                try {
                    for (engine in boundEngines) {
                        for (uid in boundUnits) {
                            runCatching { engine.revokeUnit(uid) }
                        }
                    }
                } finally {
                    reentrancyGuard.set(false)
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
        val slot = synchronized(registryLock) {
            val existing = slotByKey[normKey]
            val resolved = if (existing != null) {
                existing
            } else {
                val created = nextSlotCounter.getAndIncrement()
                ensureCapacityLocked(created + 1)
                val nextArr = activeFlags.copyOf()
                nextArr[created] = initialActive
                activeFlags = nextArr
                slotByKey[normKey] = created
                faultThresholds[created] = faultTripThreshold
                created
            }
            slotByUnitId[normUid] = resolved
            val list = unitIdsBySlot.computeIfAbsent(resolved) { CopyOnWriteArrayList() }
            if (normUid !in list) list.add(normUid)
            if (faultTripThreshold >= 0) {
                val cur = faultThresholds[resolved]
                faultThresholds[resolved] = if (cur == null) faultTripThreshold else minOf(cur, faultTripThreshold)
            }
            resolved
        }
        return slot
    }

    @JvmStatic
    fun syncUnitActiveState(unitId: String, active: Boolean) {
        val normUid = unitId.trim().lowercase(Locale.ROOT)
        val slot = slotByUnitId[normUid] ?: allocateOrGetSlot(normUid, initialActive = active)
        if (!active) {
            // 若单节点或成对 faultGroup 中任一成员被撤销，立即关闭该槽位
            setSlotActiveInternal(slot, false)
        } else {
            setSlotActiveInternal(slot, true)
            faultCounters[slot]?.set(0)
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
        val current = allNodes.toList()
        if (current.isNotEmpty()) {
            engine.registerUnitsBatch(current.map { it.spec })
        }
    }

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

        val byTarget = loadedBatch.groupBy { it.spec.targetPoint }
        for ((tp, group) in byTarget) {
            val plan = runCatching {
                EomPlanCompiler.compile(tp, group.map { it.spec })
            }.getOrNull()
            for (desc in group) {
                val admitted = plan?.containsAdmittedUnit(desc.spec.unitId) ?: true
                setSlotActiveInternal(desc.slotId, admitted)
                registerNodeDescriptor(desc)
            }
        }
    }

    fun parseNodeDescriptorFromProperties(props: Properties): EomManagedNodeDescriptor {
        fun splitCsv(raw: String?): List<String> =
            raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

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
        val side = runCatching { EomMixinSide.valueOf(props.getProperty("side", "AUTO").trim().uppercase(Locale.ROOT)) }
            .getOrDefault(EomMixinSide.AUTO)
        val enclosing = props.getProperty("enclosingClass", "").trim()
        val mixinClass = props.getProperty("mixinClass", "").trim()
        val sourceMethodName = props.getProperty("sourceMethodName", "").trim()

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
            onMissingDep = EomMissingDepPolicy.parse(props.getProperty("onMissingDep")),
            sharedStateKeys = splitCsv(props.getProperty("sharedStateKeys")).toCollection(LinkedHashSet()),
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
            slotId = slotId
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
            nodesByMixinBinaryName.clear()
            allNodes.clear()
            boundEngines.clear()
            scannedLoaders.clear()
        }
    }

    private fun setSlotActiveInternal(slotId: Int, active: Boolean) {
        synchronized(registryLock) {
            ensureCapacityLocked(slotId + 1)
            if (activeFlags[slotId] == active) return
            val next = activeFlags.copyOf()
            next[slotId] = active
            activeFlags = next
        }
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
