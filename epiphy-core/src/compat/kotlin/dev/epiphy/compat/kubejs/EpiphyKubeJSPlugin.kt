// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.compat.kubejs

import com.mojang.logging.LogUtils
import dev.epiphy.api.SemVer
import dev.epiphy.api.cache.BoundedCache
import dev.epiphy.api.cache.EvictionPolicy
import dev.epiphy.api.math.SphereClusterMerger
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.spec.EpiphyProtocolSpec
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.debug.RollingNanoSampler
import dev.epiphy.core.storage.RawJsonFileStore
import dev.epiphy.core.world.LevelLookup
import dev.epiphy.core.world.NativeSectionScanner
import dev.latvian.mods.kubejs.BuiltinKubeJSPlugin
import dev.latvian.mods.kubejs.KubeJSPlugin
import dev.latvian.mods.kubejs.script.BindingsEvent
import net.minecraft.world.level.chunk.LevelChunkSection
import java.nio.file.Path
import kotlin.math.E
import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * KubeJS 软兼容桥接插件（独立 `compat` SourceSet，仅在安装 KubeJS 时激活）。
 *
 * 设计说明与已知边界：
 * - 顶层仅暴露原生能力网关 `EpiphyNative`、受控组件门面以及修补 Rhino `NativeMath` 缺失常量的不可变表 `EpiphyMath`；
 * - 已知边界：客户端专属加速句柄仅通过 `Any?` 间接返回且受 `core-bus` 治理开关约束，专用服务端加载本类时不会触发任何客户端类验证。
 */
class EpiphyKubeJSPlugin : KubeJSPlugin() {
    private val logger = LogUtils.getLogger()

    override fun init() {
        EpiphyRuntime.ensureInitialized()
        BuiltinKubeJSPlugin.GLOBAL["EpiphyMath"] = EpiphyMathConstants
        EpiphyBridgeRegistry.onGlobalExportRegistered = { name, facade ->
            BuiltinKubeJSPlugin.GLOBAL[name] = facade
        }
        for ((name, facade) in EpiphyBridgeRegistry.snapshotGlobalComponents()) {
            BuiltinKubeJSPlugin.GLOBAL[name] = facade
        }
        logger.info("[EpiphyCompat] EpiphyKubeJSPlugin ready (exposing native V7 gateway 'EpiphyNative' and 'EpiphyMath').")
    }

    override fun registerBindings(event: BindingsEvent) {
        event.add("EpiphyNative", EpiphyNativeJsFacade)
        event.add("EpiphyMath", EpiphyMathConstants)

        val globalMap = BuiltinKubeJSPlugin.GLOBAL
        globalMap["EpiphyNative"] = EpiphyNativeJsFacade
        globalMap["EpiphyMath"] = EpiphyMathConstants
        for ((name, facade) in EpiphyBridgeRegistry.snapshotGlobalComponents()) {
            event.add(name, facade)
            globalMap[name] = facade
        }
    }
}

/**
 * 规避上游 `kube-mods/rhino` `NativeMath` 遗漏 `PI / E` 等 8 个标准常量导致脚本侧读取返回 `undefined` 的只读数学常量表。
 */
object EpiphyMathConstants {
    @JvmField val E: Double = kotlin.math.E
    @JvmField val PI: Double = kotlin.math.PI
    @JvmField val TWO_PI: Double = kotlin.math.PI * 2.0
    @JvmField val HALF_PI: Double = kotlin.math.PI * 0.5
    @JvmField val DEG_TO_RAD: Double = kotlin.math.PI / 180.0
    @JvmField val RAD_TO_DEG: Double = 180.0 / kotlin.math.PI
    @JvmField val LN2: Double = ln(2.0)
    @JvmField val LN10: Double = ln(10.0)
    @JvmField val LOG2E: Double = 1.0 / ln(2.0)
    @JvmField val LOG10E: Double = log10(kotlin.math.E)
    @JvmField val SQRT1_2: Double = sqrt(0.5)
    @JvmField val SQRT2: Double = sqrt(2.0)
}

/**
 * 面向脚本层暴露的有界缓存适配器（包装原生 [BoundedCache]）。
 */
class JsBoundedCacheAdapter(
    private val limitCount: Int,
    private val policyName: String,
    private val backing: BoundedCache<String, Any>
) {
    private object NullValue

    fun get(key: Any?): Any? {
        val v = backing.get(key?.toString() ?: "")
        return if (v === NullValue) null else v
    }
    fun has(key: Any?): Boolean = backing.has(key?.toString() ?: "")
    fun set(key: Any?, value: Any?): Any? {
        backing.set(key?.toString() ?: "", value ?: NullValue)
        return value
    }
    fun delete(key: Any?): Boolean = backing.delete(key?.toString() ?: "")
    fun clear() = backing.clear()
    fun size(): Int = backing.size
    fun limit(): Int = limitCount
    fun policy(): String = policyName
}

/**
 * 面向跨阶段脚本预设（如过渡期 `audio`、`world_ops`）包装原生 [PresetRegistry] 的轻量适配器，支持覆写键浅合并。
 */
class JsPresetDomainAdapter(private val registry: PresetRegistry<Any>) {
    fun register(id: String?, preset: Any?): Boolean {
        val clean = id?.trim().orEmpty()
        if (clean.isEmpty() || preset == null) return false
        registry.register(clean, preset)
        return true
    }

    fun has(id: String?): Boolean = !id.isNullOrBlank() && registry.has(id.trim())

    fun get(id: String?): Any? = if (id.isNullOrBlank()) null else registry.resolve(id.trim())

    fun remove(id: String?): Boolean = !id.isNullOrBlank() && registry.unregister(id.trim())

    fun list(): List<String> = registry.listIds()

    @JvmOverloads
    fun resolve(id: String?, overrides: Map<*, *>? = null): Any? {
        if (id.isNullOrBlank()) return null
        val params = LinkedHashMap<String, Any?>()
        if (overrides != null) {
            for ((k, v) in overrides) {
                val ks = k?.toString() ?: continue
                if (ks != "preset") params[ks] = v
            }
        }
        val base = registry.resolve(id.trim(), params) ?: return null
        if (base is Map<*, *> && params.isNotEmpty()) {
            val merged = LinkedHashMap<String, Any?>(base.size + params.size)
            for ((k, v) in base) {
                if (k != null) merged[k.toString()] = v
            }
            merged.putAll(params)
            return merged
        }
        return base
    }
}

/**
 * 面向 KubeJS 脚本暴露的原生高性能内核与 V7 网关（`EpiphyNative`）。
 */
object EpiphyNativeJsFacade {
    private val T0_NANOS: Long = System.nanoTime()

    @JvmField
    val V7_FORMAT: Int = EpiphyProtocolSpec.V7_PROTOCOL_VERSION

    @JvmField
    val AUDIO_CHANNEL: String = EpiphyProtocolSpec.AUDIO_CHANNEL

    @JvmField
    val AUDIO_PROTO_VERSION: Int = EpiphyProtocolSpec.AUDIO_PROTO_VERSION

    @JvmField
    val PRIORITY_MAP: Map<String, Int> = EpiphyProtocolSpec.PRIORITY_MAP

    @JvmField
    val MATH: EpiphyMathConstants = EpiphyMathConstants

    fun getCoreVersion(): String = EpiphyBridgeRegistry.coreVersion

    fun isMixinBoosterActive(): Boolean = EpiphyBridgeRegistry.mixinBoosterActive

    fun nowNano(): Long = System.nanoTime()

    fun elapsedMillis(): Double = (System.nanoTime() - T0_NANOS) / 1_000_000.0

    fun isVersionInRange(actual: String?, min: String?, max: String?): Boolean =
        SemVer.isInClosedRange(actual, min, max)

    fun normalizeDim(raw: Any?): String? = LevelLookup.normalizeDimensionId(raw)

    @JvmOverloads
    fun resolvePriority(raw: Any?, defaultLevel: Int = 2): Int =
        EpiphyProtocolSpec.resolvePriorityLevel(raw, defaultLevel)

    fun mergeSphereClusters(rawNodes: List<Map<*, *>>?): List<Map<String, Any>> =
        SphereClusterMerger.mergeMapClusters(rawNodes)

    @JvmOverloads
    fun createBoundedCache(maxSize: Int, mode: String = "lru"): JsBoundedCacheAdapter {
        val isFifo = mode.equals("fifo", ignoreCase = true)
        val policy = if (isFifo) EvictionPolicy.FIFO else EvictionPolicy.LRU
        val safeMax = maxSize.coerceAtLeast(1)
        return JsBoundedCacheAdapter(safeMax, if (isFifo) "fifo" else "lru", BoundedCache(safeMax, policy))
    }

    @JvmOverloads
    fun createPerfSampler(capacity: Int = 256): RollingNanoSampler =
        RollingNanoSampler(capacity.coerceIn(8, 16384))

    fun getPresetDomain(domain: String): PresetRegistry<Any> = PresetRegistry.domain(domain)

    fun openPresetDomain(domain: String): JsPresetDomainAdapter = JsPresetDomainAdapter(PresetRegistry.domain(domain))

    fun getLogEngine() = run {
        EpiphyRuntime.ensureInitialized()
        EpiphyRuntime.logEngine
    }

    fun getDataManager() = run {
        EpiphyRuntime.ensureInitialized()
        EpiphyRuntime.dataManager
    }

    fun getDebugHub() = run {
        EpiphyRuntime.ensureInitialized()
        EpiphyRuntime.debugHub
    }

    fun isPathInsideWorldSave(rawPath: String?): Boolean {
        if (rawPath.isNullOrBlank()) return false
        EpiphyRuntime.ensureInitialized()
        return runCatching { EpiphyRuntime.dataManager.isPathInsideWorldSave(Path.of(rawPath.trim())) }.getOrDefault(false)
    }

    @JvmOverloads
    fun openRawJsonStore(rawPath: String, lockOnCorrupt: Boolean = true, maxQuarantineBackups: Int = 5): RawJsonFileStore {
        EpiphyRuntime.ensureInitialized()
        return RawJsonFileStore(Path.of(rawPath.trim()), lockOnCorrupt, maxQuarantineBackups)
    }

    fun scanChunkSection(
        section: LevelChunkSection?,
        sx: Int,
        sy: Int,
        sz: Int,
        targetBlockIds: Collection<String>?
    ): List<NativeSectionScanner.MatchedBlockPos> =
        NativeSectionScanner.scanSection(section, sx, sy, sz, targetBlockIds)

    fun normalizeEnvelope(raw: Map<String, Any?>): Map<String, Any?> =
        EpiphyProtocolSpec.normalizeEnvelopeMap(raw)

    fun normalizeNode(raw: Map<String, Any?>): Map<String, Any?> =
        EpiphyProtocolSpec.normalizeNodeMap(raw)

    fun hasAccelerator(domain: String): Boolean = EpiphyBridgeRegistry.hasAccelerator(domain)

    fun hasModule(modId: String): Boolean = EpiphyBridgeRegistry.isModLoaded(modId)

    fun getBusMode(): String =
        dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.mode?.name ?: "UNINITIALIZED"

    fun isGovernedBusActive(): Boolean =
        dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.isGoverned == true

    fun isDirectEngineAccessAllowed(): Boolean =
        EpiphyBridgeRegistry.isDirectExternalAccessPermitted()

    fun getAccelerator(domain: String): Any? = EpiphyBridgeRegistry.getExternalAccelerator(domain)

    fun requireAccelerator(domain: String): Any = EpiphyBridgeRegistry.requireExternalAccelerator(domain)

    fun listAccelerators(): Set<String> = EpiphyBridgeRegistry.listAccelerators()

    @JvmOverloads
    fun checkCapability(domainId: String, requiredMajor: Int? = null): String =
        EpiphyBridgeRegistry.checkCapabilityAvailability(domainId, requiredMajor).name

    @JvmOverloads
    fun evaluateCapabilityAction(
        domainId: String,
        requiredMajor: Int? = null,
        strictRequired: Boolean = true,
        crossDistSharedManifest: Boolean = false
    ): String = dev.epiphy.api.bus.CapabilityAvailabilityPolicy.resolveAction(
        EpiphyBridgeRegistry.checkCapabilityAvailability(domainId, requiredMajor),
        strictRequired = strictRequired,
        crossDistSharedManifest = crossDistSharedManifest
    ).name

    fun getModuleDiagnostics(): Map<String, Any> = EpiphyBridgeRegistry.getModuleDiagnostics()

    fun getBusDiagnostics(): Map<String, Any> =
        dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.diagnosticsSnapshot() ?: emptyMap()

    fun putCoordSnapshot(owner: String, key: String, value: Any) {
        val bus = dev.epiphy.api.bus.ControlBusHolder.currentOrNull() ?: return
        bus.coordinationBroker.putSnapshot(owner, key, value)
    }

    fun readCoordSnapshot(key: String): Any? =
        dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.coordinationBroker?.readSnapshot(key)

    fun publishCoord(owner: String, channelKey: String, payload: Map<String, Any?>): Boolean =
        dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.coordinationBroker?.publish(owner, channelKey, payload) ?: false

    fun registerEomUnit(owner: String, id: String, rawSpec: Map<*, *>): Map<String, Any> {
        val registry = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.eomRegistry
            ?: throw IllegalStateException("ControlBus is not initialized")
        return registry.registerUnitFromMap(owner, id, rawSpec).toDecisionTreeMap()
    }

    fun revokeEomUnit(unitId: String): Boolean =
        dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.eomRegistry?.revokeUnit(unitId) ?: false

    fun getEomDecisionTrees(): Map<String, Map<String, Any>> =
        dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.eomRegistry?.exportAllDecisionTrees() ?: emptyMap()

    fun submitV7Program(raw: Map<*, *>): Map<String, Any> = loadV7Programs(listOf(raw))

    fun validateV7Program(raw: Map<*, *>): Map<String, Any> {
        val manifest = runCatching { dev.epiphy.api.v7.V7ProgramParser.parseUntrusted(raw) }
            .getOrElse { err ->
                return linkedMapOf("valid" to false, "errors" to listOf(err.message ?: err.toString()))
            }
        val bus = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()
        val report = bus?.validateV7(listOf(manifest)) ?: EpiphyRuntime.v7Runtime.validateBatch(listOf(manifest))
        return formatV7Report(report)
    }

    fun loadV7Programs(rawPrograms: List<*>): Map<String, Any> {
        val parsed = ArrayList<dev.epiphy.api.v7.V7ProgramManifest>(rawPrograms.size)
        for ((idx, item) in rawPrograms.withIndex()) {
            val map = item as? Map<*, *>
                ?: return linkedMapOf("valid" to false, "errors" to listOf("programs[$idx] must be a map"))
            val m = runCatching { dev.epiphy.api.v7.V7ProgramParser.parseUntrusted(map) }
                .getOrElse { err ->
                    return linkedMapOf("valid" to false, "errors" to listOf("programs[$idx]: ${err.message ?: err}"))
                }
            parsed.add(m)
        }
        val bus = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()
        val report = bus?.submitV7Batch(parsed) ?: EpiphyRuntime.v7Runtime.loadBatch(parsed)
        return formatV7Report(report)
    }

    fun reloadV7Programs(rawPrograms: List<*>): Map<String, Any> {
        val parsed = ArrayList<dev.epiphy.api.v7.V7ProgramManifest>(rawPrograms.size)
        for ((idx, item) in rawPrograms.withIndex()) {
            val map = item as? Map<*, *>
                ?: return linkedMapOf("valid" to false, "errors" to listOf("programs[$idx] must be a map"))
            val m = runCatching { dev.epiphy.api.v7.V7ProgramParser.parseUntrusted(map) }
                .getOrElse { err ->
                    return linkedMapOf("valid" to false, "errors" to listOf("programs[$idx]: ${err.message ?: err}"))
                }
            parsed.add(m)
        }
        val bus = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()
        val report = bus?.reloadV7All(parsed) ?: EpiphyRuntime.v7Runtime.reloadAll(parsed)
        return formatV7Report(report)
    }

    fun revokeV7Program(programId: String): Boolean {
        val bus = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()
        return bus?.revokeV7Program(programId) ?: EpiphyRuntime.v7Runtime.revokeProgram(programId)
    }

    @JvmOverloads
    fun triggerV7RuntimeSteps(
        programId: String,
        runtimeContext: Map<String, Any?> = emptyMap(),
        capabilityFilter: String? = null
    ): Int {
        val bus = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()
        return bus?.triggerV7Runtime(programId, runtimeContext, capabilityFilter)
            ?: EpiphyRuntime.v7Runtime.triggerRuntimeSteps(programId, runtimeContext, capabilityFilter)
    }

    fun getV7Diagnostics(): Map<String, Any> = EpiphyRuntime.v7Runtime.diagnosticsSnapshot()

    private fun formatV7Report(report: dev.epiphy.api.v7.V7ValidationReport): Map<String, Any> = linkedMapOf(
        "valid" to report.valid,
        "errors" to report.errors,
        "inferredCapabilities" to report.inferredCapabilities.map { it.toString() },
        "stagedDefines" to report.stagedDefines,
        "staticStepCount" to report.staticStepCount,
        "runtimeTemplateCount" to report.runtimeTemplateCount,
        "stepCount" to report.stepCount
    )

    fun getConfigSnapshot(): Map<String, Any> = EpiphyConfig.snapshotMap()

    fun getSurface2D(): Any? = EpiphyBridgeRegistry.getExternalAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_ACCEL)
    fun getFboPool(): Any? = EpiphyBridgeRegistry.getExternalAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_FBO)
    fun getGuiHooks(): Any? = EpiphyBridgeRegistry.getExternalAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_GUI_HOOKS)
    fun getWorld3D(): Any? = EpiphyBridgeRegistry.getExternalAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.FX3D_WORLD_BATCH)
    fun getItem3D(): Any? = EpiphyBridgeRegistry.getExternalAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.FX3D_ITEM_BRIDGE)
    fun getAudioClient(): Any? = EpiphyBridgeRegistry.getExternalAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.AUDIO_CLIENT_ACCESS)

    fun requireSurface2D(): Any = EpiphyBridgeRegistry.requireExternalAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_ACCEL)
    fun requireFboPool(): Any = EpiphyBridgeRegistry.requireExternalAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_FBO)
    fun requireGuiHooks(): Any = EpiphyBridgeRegistry.requireExternalAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_GUI_HOOKS)
    fun requireWorld3D(): Any = EpiphyBridgeRegistry.requireExternalAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.FX3D_WORLD_BATCH)
    fun requireItem3D(): Any = EpiphyBridgeRegistry.requireExternalAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.FX3D_ITEM_BRIDGE)
    fun requireAudioClient(): Any = EpiphyBridgeRegistry.requireExternalAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.AUDIO_CLIENT_ACCESS)
}
