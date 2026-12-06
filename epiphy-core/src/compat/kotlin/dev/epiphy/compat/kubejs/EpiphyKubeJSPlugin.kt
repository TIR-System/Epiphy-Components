// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.compat.kubejs

import com.mojang.logging.LogUtils
import dev.epiphy.api.SemVer
import dev.epiphy.api.cache.BoundedCache
import dev.epiphy.api.cache.EvictionPolicy
import dev.epiphy.api.math.SphereClusterMerger
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.spec.EpiphyProtocolSpec
import dev.epiphy.compat.curios.CuriosCompatBridge
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.debug.EpiphyDebugProvider
import dev.epiphy.core.debug.HealthCheckItem
import dev.epiphy.core.debug.RollingNanoSampler
import dev.epiphy.core.log.EpiphyLogEngine
import dev.epiphy.core.player.PlayerItemLookup
import dev.epiphy.core.storage.EpiphyDataManager
import dev.epiphy.core.storage.RawJsonFileStore
import dev.epiphy.core.world.LevelLookup
import dev.epiphy.core.world.NativeBlockTrackerService
import dev.epiphy.core.world.NativeSectionScanner
import dev.epiphy.core.world.ServerWorldQueries
import dev.latvian.mods.kubejs.BuiltinKubeJSPlugin
import dev.latvian.mods.kubejs.KubeJSPlugin
import dev.latvian.mods.kubejs.level.BlockContainerJS
import dev.latvian.mods.kubejs.script.BindingsEvent
import dev.latvian.mods.rhino.Callable
import dev.latvian.mods.rhino.Context
import dev.latvian.mods.rhino.Scriptable
import net.minecraft.core.BlockPos
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.storage.LevelResource
import net.minecraftforge.fml.ModList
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
        if (ModList.get().isLoaded("curios")) {
            runCatching { CuriosCompatBridge.registerStaticIfNeeded() }
        }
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
 * 面向脚本层的受限日志门面：允许按模块写日志与查询状态，禁止篡改底层日志目录或关闭写盘线程。
 */
class JsSafeLogEngineFacade(private val backing: EpiphyLogEngine) {
    fun isDebugEnabledFor(module: String): Boolean = backing.isDebugEnabledFor(module)
    fun debug(module: String, tag: String, message: String) = backing.debug(module, tag, message)
    fun info(module: String, tag: String, message: String) = backing.info(module, tag, message)
    @JvmOverloads
    fun warn(module: String, tag: String, message: String, rateLimitMs: Long = 5_000L) =
        backing.warn(module, tag, message, rateLimitMs)
    @JvmOverloads
    fun error(module: String, tag: String, message: String, throwable: Throwable? = null, rateLimitMs: Long = 5_000L) =
        backing.error(module, tag, message, throwable, rateLimitMs)
    fun catchWarn(module: String, tag: String, throwable: Throwable, rateLimitMs: Long = 5_000L) =
        backing.catchWarn(module, tag, throwable, rateLimitMs)
    fun warnOnce(module: String, onceKey: String, message: String): Boolean = backing.warnOnce(module, onceKey, message)
    fun warnDeprecatedOnce(module: String, onceKey: String, message: String): Boolean = backing.warnDeprecatedOnce(module, onceKey, message)
    @JvmOverloads
    fun createModuleLogger(module: String, moduleRateLimitMs: Long = 5_000L): EpiphyLogEngine.ModuleLogger =
        backing.createModuleLogger(module, moduleRateLimitMs)
    fun statsSnapshot(): Map<String, Any> = backing.statsSnapshot()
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
        val safeMax = maxSize.coerceIn(1, 65_536)
        return JsBoundedCacheAdapter(safeMax, if (isFifo) "fifo" else "lru", BoundedCache(safeMax, policy))
    }

    @JvmOverloads
    fun createPerfSampler(capacity: Int = 256): RollingNanoSampler =
        RollingNanoSampler(capacity.coerceIn(8, 16384))

    fun getPresetDomain(domain: String): PresetRegistry<Any> = PresetRegistry.domain(domain)

    fun openPresetDomain(domain: String): JsPresetDomainAdapter = JsPresetDomainAdapter(PresetRegistry.domain(domain))

    fun getLogEngine(): Any {
        EpiphyRuntime.ensureInitialized()
        return if (dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.isDirectEngineAccessAllowed == true) {
            EpiphyRuntime.logEngine
        } else {
            JsSafeLogEngineFacade(EpiphyRuntime.logEngine)
        }
    }

    fun getDataManager(): EpiphyDataManager {
        EpiphyRuntime.ensureInitialized()
        if (dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.isDirectEngineAccessAllowed != true) {
            throw SecurityException(
                "Direct EpiphyDataManager access is disabled under GovernedControlBus; use EpiphyNative.resolveWorldSaveFile / isPathInsideWorldSave or enable -Depiphy.devMode=true."
            )
        }
        return EpiphyRuntime.dataManager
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
        val safeTarget = EpiphyRuntime.dataManager.requireSafeScriptJsonPath(Path.of(rawPath.trim()))
        return RawJsonFileStore(safeTarget, lockOnCorrupt, maxQuarantineBackups.coerceIn(0, 32))
    }

    @JvmOverloads
    fun createLogger(moduleName: String, rateLimitMs: Long = 5_000L): EpiphyLogEngine.ModuleLogger {
        EpiphyRuntime.ensureInitialized()
        return EpiphyRuntime.logEngine.createModuleLogger(moduleName, rateLimitMs)
    }

    fun currentServer(): MinecraftServer? = ServerWorldQueries.currentServer()

    fun unwrapLevel(raw: Any?): Level? = when (raw) {
        null -> null
        is Level -> raw
        is BlockContainerJS -> raw.minecraftLevel
        else -> ServerWorldQueries.resolveServerLevel(null, raw)
    }

    @JvmOverloads
    fun resolveLevel(rawDimensionOrLevel: Any?, rawServer: Any? = null): ServerLevel? {
        if (rawDimensionOrLevel is ServerLevel) return rawDimensionOrLevel
        if (rawDimensionOrLevel is BlockContainerJS) return rawDimensionOrLevel.minecraftLevel as? ServerLevel
        val srv = (rawServer as? MinecraftServer) ?: ServerWorldQueries.currentServer()
        return ServerWorldQueries.resolveServerLevel(srv, rawDimensionOrLevel)
    }

    fun dimOfLevel(raw: Any?): String? = when (raw) {
        null -> null
        is Level -> ServerWorldQueries.dimensionIdOf(raw)
        is BlockContainerJS -> ServerWorldQueries.dimensionIdOf(raw.minecraftLevel)
        else -> LevelLookup.normalizeDimensionId(raw)
    }

    fun isChunkLoaded(rawLevel: Any?, blockX: Int, blockZ: Int): Boolean {
        val sl = resolveLevel(rawLevel) ?: return false
        return LevelLookup.isChunkLoadedNow(sl, blockX shr 4, blockZ shr 4)
    }

    fun extractBlockId(raw: Any?): String? = when (raw) {
        null -> null
        is Block -> ServerWorldQueries.extractBlockId(raw)
        is BlockState -> ServerWorldQueries.extractBlockId(raw)
        is BlockContainerJS -> raw.id
        is CharSequence -> {
            val s = raw.toString().trim()
            LevelLookup.parseResourceLocationCached(if (':' in s) s else "minecraft:$s")?.toString()
        }
        else -> null
    }

    fun isCreativePlayer(rawPlayer: Any?): Boolean =
        PlayerItemLookup.isCreative(rawPlayer as? Player)

    fun isHoldingMainHand(rawPlayer: Any?, expectedItemId: String?): Boolean =
        PlayerItemLookup.isHoldingMainHand(rawPlayer as? Player, expectedItemId)

    @JvmOverloads
    fun findPlayerItem(
        rawPlayer: Any?,
        candidateIds: Iterable<*>?,
        skipCreative: Boolean = false,
        scopeMask: Int = PlayerItemLookup.SCOPE_ALL
    ): String? {
        val player = rawPlayer as? Player ?: return null
        if (candidateIds == null) return null
        val ids = candidateIds.mapNotNull { it?.toString() }
        return PlayerItemLookup.findFirstMatchingItemId(player, ids, scopeMask, skipCreative)
    }

    @JvmOverloads
    fun getPlayersNear(
        rawLevel: Any?,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        aliveOnly: Boolean = false,
        excludeSpectators: Boolean = false
    ): List<ServerPlayer> {
        val sl = resolveLevel(rawLevel) ?: return emptyList()
        return ServerWorldQueries.getPlayersNear(sl, x, y, z, radius, aliveOnly, excludeSpectators)
    }

    @JvmOverloads
    fun hasPlayerNear(
        rawLevel: Any?,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        aliveOnly: Boolean = false,
        excludeSpectators: Boolean = false
    ): Boolean {
        val sl = resolveLevel(rawLevel) ?: return false
        return ServerWorldQueries.hasPlayerNear(sl, x, y, z, radius, aliveOnly, excludeSpectators)
    }

    fun getEntitiesNear(rawLevel: Any?, x: Double, y: Double, z: Double, radius: Double): List<Entity> {
        val sl = resolveLevel(rawLevel) ?: return emptyList()
        return ServerWorldQueries.getEntitiesNear(sl, x, y, z, radius, null)
    }

    fun spawnParticles(
        rawLevel: Any?,
        particleId: String?,
        x: Double,
        y: Double,
        z: Double,
        count: Int,
        dx: Double,
        dy: Double,
        dz: Double,
        speed: Double
    ): Int {
        val sl = resolveLevel(rawLevel) ?: return 0
        return ServerWorldQueries.sendParticlesSafe(sl, particleId, x, y, z, count, dx, dy, dz, speed)
    }

    fun tellNear(rawLevel: Any?, x: Double, y: Double, z: Double, radius: Double, message: String?): Int {
        val sl = resolveLevel(rawLevel) ?: return 0
        return ServerWorldQueries.tellNear(sl, x, y, z, radius, message)
    }

    fun actionBarNear(rawLevel: Any?, x: Double, y: Double, z: Double, radius: Double, message: String?): Int {
        val sl = resolveLevel(rawLevel) ?: return 0
        return ServerWorldQueries.actionBarNear(sl, x, y, z, radius, message)
    }

    @JvmOverloads
    fun resolveWorldSaveFile(
        fileName: String,
        fallbackDir: String = "epiphy-data/config",
        rawServer: Any? = null
    ): String {
        EpiphyRuntime.ensureInitialized()
        val dm = EpiphyRuntime.dataManager
        val srv = (rawServer as? MinecraftServer) ?: ServerWorldQueries.currentServer()
        val fallbackRoot = runCatching { srv?.getWorldPath(LevelResource.ROOT) }.getOrNull()
        val resolved = dm.resolveWorldSaveDataFile(fileName, fallbackRoot)
        if (resolved != null) {
            return resolved.toString().replace('\\', '/')
        }
        val cleanFallback = fallbackDir.trim().replace('\\', '/').trimEnd('/')
        val slug = srv?.worldData?.levelName?.let { EpiphyDataManager.sanitizeSlug(it) } ?: "world"
        return "$cleanFallback/$slug.json"
    }

    fun registerDebugProvider(rawSpec: Map<*, *>?): Boolean {
        if (rawSpec == null) return false
        val id = (rawSpec["id"] ?: rawSpec["name"])?.toString()?.trim().orEmpty()
        if (id.isEmpty()) return false
        val label = rawSpec["label"]?.toString()?.takeIf { it.isNotBlank() } ?: id
        val order = (rawSpec["order"] as? Number)?.toInt() ?: 200
        val summaryFn = rawSpec["summary"] as? Callable
        val detailFn = (rawSpec["details"] ?: rawSpec["detailLines"] ?: rawSpec["detail"]) as? Callable
        val metricsFn = (rawSpec["metrics"] ?: rawSpec["stats"]) as? Callable
        val checkFn = (rawSpec["check"] ?: rawSpec["checks"]) as? Callable
        EpiphyRuntime.ensureInitialized()
        EpiphyRuntime.debugHub.register(object : EpiphyDebugProvider {
            override val id: String = id
            override val label: String = label
            override val order: Int = order

            override fun summary(): String {
                if (summaryFn != null) {
                    return invokeJs(summaryFn)?.toString() ?: id
                }
                val m = metrics()
                return if (m.isEmpty()) id else m.entries.take(4).joinToString(", ") { "${it.key}=${it.value}" }
            }

            override fun detailLines(): List<String> {
                val r = detailFn?.let { invokeJs(it) }
                return (r as? Iterable<*>)?.mapNotNull { it?.toString() } ?: emptyList()
            }

            override fun metrics(): Map<String, Any?> {
                val r = metricsFn?.let { invokeJs(it) } as? Map<*, *> ?: return emptyMap()
                val out = LinkedHashMap<String, Any?>(r.size)
                for ((k, v) in r) {
                    if (k != null) out[k.toString()] = v
                }
                return out
            }

            override fun runHealthChecks(): List<HealthCheckItem> {
                val r = checkFn?.let { invokeJs(it) } as? Iterable<*> ?: return emptyList()
                val out = ArrayList<HealthCheckItem>()
                for (item in r) {
                    val m = item as? Map<*, *> ?: continue
                    val name = (m["name"] ?: m["checkName"])?.toString()?.trim().orEmpty()
                    if (name.isEmpty()) continue
                    val ok = (m["ok"] as? Boolean) ?: true
                    val detail = m["detail"]?.toString().orEmpty()
                    out.add(HealthCheckItem(providerId = id, checkName = name, ok = ok, detail = detail))
                }
                return out
            }
        })
        return true
    }

    private fun invokeJs(fn: Callable, args: Array<Any?> = emptyArray()): Any? {
        val cx = Context.enter()
        val scope = (fn as? Scriptable)?.parentScope ?: cx.initStandardObjects()
        return fn.call(cx, scope, scope, args)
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
        EpiphyProtocolSpec.normalizeEnvelopeMap(dev.epiphy.core.bridge.ScriptDataNormalizer.materializeStringMap(raw))

    fun normalizeNode(raw: Map<String, Any?>): Map<String, Any?> =
        EpiphyProtocolSpec.normalizeNodeMap(dev.epiphy.core.bridge.ScriptDataNormalizer.materializeStringMap(raw))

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

    fun publishCoord(owner: String, channelKey: String, payload: Map<String, Any?>): Boolean {
        val mat = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeStringMap(payload)
        return dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.coordinationBroker?.publish(owner, channelKey, mat) ?: false
    }

    fun registerEomUnit(owner: String, id: String, rawSpec: Map<*, *>): Map<String, Any> {
        val bus = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()
            ?: throw IllegalStateException("ControlBus is not initialized")
        val cleanOwner = owner.trim().lowercase()
        if (!isDirectEngineAccessAllowed() && (cleanOwner == "epiphy" || cleanOwner.startsWith("epiphy_") || cleanOwner.startsWith("epiphy-"))) {
            throw SecurityException("KubeJS scripts may not spoof host baseline owner '$owner' outside devMode")
        }
        val bridge = bus.eomBridge ?: return linkedMapOf("available" to false)
        val matSpec = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(rawSpec)
        return bridge.registerUnitFromMap(owner, id, matSpec)
    }

    fun revokeEomUnit(unitId: String): Boolean {
        val cleanUnit = unitId.trim().lowercase()
        if (!isDirectEngineAccessAllowed() && (cleanUnit.startsWith("epiphy:") || cleanUnit.startsWith("epiphy_"))) {
            throw SecurityException("KubeJS scripts may not revoke host baseline EOM unit '$unitId' outside devMode")
        }
        return dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.eomBridge?.revokeUnit(unitId) ?: false
    }

    fun getEomDecisionTrees(): Map<String, Map<String, Any>> =
        dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.eomBridge?.exportAllDecisionTrees() ?: emptyMap()

    fun submitV7Program(raw: Map<*, *>): Map<String, Any> = loadV7Programs(listOf(raw))

    fun upsertV7Program(raw: Map<*, *>): Map<String, Any> = upsertV7Programs(listOf(raw))

    fun validateV7Program(raw: Map<*, *>): Map<String, Any> {
        val mat = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(raw)
        val manifest = runCatching { dev.epiphy.api.v7.V7ProgramParser.parseUntrusted(mat) }
            .getOrElse { err ->
                return linkedMapOf("valid" to false, "errors" to listOf(err.message ?: err.toString()))
            }
        val bus = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()
        val report = bus?.validateV7(listOf(manifest)) ?: EpiphyRuntime.v7Runtime.validateBatch(listOf(manifest))
        return formatV7Report(report)
    }

    fun loadV7Programs(rawPrograms: List<*>): Map<String, Any> {
        val parsed = parseUntrustedV7List(rawPrograms)
            ?: return linkedMapOf("valid" to false, "errors" to listOf("Invalid V7 program manifest list"))
        if (parsed.second != null) return linkedMapOf("valid" to false, "errors" to listOf(parsed.second!!))
        val bus = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()
        val report = bus?.submitV7Batch(parsed.first) ?: EpiphyRuntime.v7Runtime.loadBatch(parsed.first)
        return formatV7Report(report)
    }

    fun upsertV7Programs(rawPrograms: List<*>): Map<String, Any> {
        val parsed = parseUntrustedV7List(rawPrograms)
            ?: return linkedMapOf("valid" to false, "errors" to listOf("Invalid V7 program manifest list"))
        if (parsed.second != null) return linkedMapOf("valid" to false, "errors" to listOf(parsed.second!!))
        val bus = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()
        val report = bus?.upsertV7Batch(parsed.first) ?: EpiphyRuntime.v7Runtime.upsertBatch(parsed.first)
        return formatV7Report(report)
    }

    fun reloadV7Programs(rawPrograms: List<*>): Map<String, Any> {
        val parsed = parseUntrustedV7List(rawPrograms)
            ?: return linkedMapOf("valid" to false, "errors" to listOf("Invalid V7 program manifest list"))
        if (parsed.second != null) return linkedMapOf("valid" to false, "errors" to listOf(parsed.second!!))
        val bus = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()
        val report = bus?.reloadV7All(parsed.first) ?: EpiphyRuntime.v7Runtime.reloadAll(parsed.first)
        return formatV7Report(report)
    }

    private fun parseUntrustedV7List(rawPrograms: List<*>): Pair<List<dev.epiphy.api.v7.V7ProgramManifest>, String?>? {
        val matList = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeList(rawPrograms)
        val parsed = ArrayList<dev.epiphy.api.v7.V7ProgramManifest>(matList.size)
        for ((idx, item) in matList.withIndex()) {
            val map = item as? Map<*, *>
                ?: return emptyList<dev.epiphy.api.v7.V7ProgramManifest>() to "programs[$idx] must be a map"
            val m = runCatching { dev.epiphy.api.v7.V7ProgramParser.parseUntrusted(map) }
                .getOrElse { err ->
                    return emptyList<dev.epiphy.api.v7.V7ProgramManifest>() to "programs[$idx]: ${err.message ?: err}"
                }
            parsed.add(m)
        }
        return parsed to null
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
        val matCtx = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeStringMap(runtimeContext)
        val bus = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()
        return bus?.triggerV7Runtime(programId, matCtx, capabilityFilter)
            ?: EpiphyRuntime.v7Runtime.triggerRuntimeSteps(programId, matCtx, capabilityFilter)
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

    fun getBlockTrackerStats(): Map<String, Any> = NativeBlockTrackerService.collectStats()

    fun createBlockTracker(spec: Any?): JsBlockTrackerHandle {
        val map = spec as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val rawName = map["name"]?.toString()?.trim().orEmpty()
        val subId = if (rawName.isNotEmpty()) "kjs:$rawName" else "kjs:tracker_${System.nanoTime()}"
        val onFoundCb = map["onFound"]
        val onRemovedCb = map["onRemoved"]
        val handle = JsBlockTrackerHandle(subId, onFoundCb, onRemovedCb)
        handle.attach()
        return handle
    }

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

/**
 * 面向 KubeJS 脚本暴露的原生 [NativeBlockTrackerService] 订阅者句柄。
 */
class JsBlockTrackerHandle(
    val subscriberId: String,
    private val onFoundCallback: Any?,
    private val onRemovedCallback: Any?
) {
    fun attach() {
        NativeBlockTrackerService.subscribe(
            subscriberId,
            object : NativeBlockTrackerService.SubscriberCallbacks {
                override fun onBlockFound(level: ServerLevel?, pos: NativeBlockTrackerService.TrackedBlockPos) {
                    invokeJsCallback(onFoundCallback, pos)
                }

                override fun onBlockRemoved(level: ServerLevel?, pos: NativeBlockTrackerService.TrackedBlockPos) {
                    invokeJsCallback(onRemovedCallback, pos)
                }
            }
        )
    }

    @JvmOverloads
    fun bind(blockId: String, @Suppress("UNUSED_PARAMETER") opts: Any? = null): Boolean {
        return NativeBlockTrackerService.bindBlock(subscriberId, blockId) != null
    }

    fun unbind(blockId: String): Boolean = NativeBlockTrackerService.unbindBlock(subscriberId, blockId)

    fun destroy() {
        NativeBlockTrackerService.unsubscribe(subscriberId)
    }

    private fun invokeJsCallback(cb: Any?, pos: NativeBlockTrackerService.TrackedBlockPos) {
        if (cb == null) return
        val rec = linkedMapOf<String, Any>(
            "dim" to pos.dimensionKey,
            "blockId" to pos.blockId,
            "x" to pos.x,
            "y" to pos.y,
            "z" to pos.z
        )
        runCatching {
            when (cb) {
                is Callable -> {
                    val cx = Context.enter()
                    val scope: Scriptable = (cb as? Scriptable)?.parentScope ?: cx.initStandardObjects()
                    cb.call(cx, scope, scope, arrayOf<Any>(rec))
                }
                is java.util.function.Consumer<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    (cb as java.util.function.Consumer<Any>).accept(rec)
                }
                is Function1<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    (cb as Function1<Any, Any?>).invoke(rec)
                }
            }
        }
    }
}
