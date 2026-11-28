// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.compat.kubejs

import com.mojang.logging.LogUtils
import dev.epiphy.api.SemVer
import dev.epiphy.api.cache.BoundedCache
import dev.epiphy.api.cache.EvictionPolicy
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.spec.EpiphyProtocolSpec
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.debug.RollingNanoSampler
import dev.epiphy.core.storage.RawJsonFileStore
import dev.epiphy.core.world.NativeSectionScanner
import dev.latvian.mods.kubejs.BuiltinKubeJSPlugin
import dev.latvian.mods.kubejs.KubeJSPlugin
import dev.latvian.mods.kubejs.script.BindingsEvent
import net.minecraft.world.level.chunk.LevelChunkSection
import java.nio.file.Path

/**
 * KubeJS 软兼容桥接插件（独立 `compat` SourceSet，仅在安装 KubeJS 时激活）。
 *
 * 保持顶层命名空间高度克制：顶层仅暴露单一总入口 `EpiphyNative`，
 * 供现有 KubeJS 脚本像外挂 `CodeChickenLib` 一样非侵入地将高消耗/高危操作挂载到原生 Mod 上。
 */
class EpiphyKubeJSPlugin : KubeJSPlugin() {
    private val logger = LogUtils.getLogger()

    override fun init() {
        EpiphyRuntime.ensureInitialized()
        logger.info("[EpiphyCompat] EpiphyKubeJSPlugin ready (exposing single root 'EpiphyNative' accelerator gateway).")
    }

    override fun registerBindings(event: BindingsEvent) {
        event.add("EpiphyNative", EpiphyNativeJsFacade)

        val globalMap = BuiltinKubeJSPlugin.GLOBAL
        globalMap["EpiphyNative"] = EpiphyNativeJsFacade
        for ((name, facade) in EpiphyBridgeRegistry.snapshotGlobalComponents()) {
            globalMap[name] = facade
        }
    }
}

/**
 * 与脚本层 `EpiphySpec.createBoundedCache` 方法签名对齐的有界缓存包装器。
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
 * 面向 KubeJS 脚本暴露的原生高性能内核与阻塞原语网关（`EpiphyNative`）。
 * 注意：所有客户端加速对象均通过 `EpiphyBridgeRegistry` 以 `Any?` 返回，确保专用服务端零客户端类加载。
 */
object EpiphyNativeJsFacade {
    private val T0_NANOS: Long = System.nanoTime()

    @JvmField
    val VERSION: String = EpiphyProtocolSpec.SCHEMA_VERSION

    fun getCoreVersion(): String = EpiphyBridgeRegistry.coreVersion

    fun isMixinBoosterActive(): Boolean = EpiphyBridgeRegistry.mixinBoosterActive

    fun nowNano(): Long = System.nanoTime()

    fun elapsedMillis(): Double = (System.nanoTime() - T0_NANOS) / 1_000_000.0

    fun isVersionInRange(actual: String?, min: String?, max: String?): Boolean =
        SemVer.isInClosedRange(actual, min, max)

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

    /**
     * 安全校验：检查某路径是否误落在 `saves/<world>/` 世界存档内部（权限配置严禁落入存档内部）。
     */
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

    /**
     * 调用原生 16x16x16 区块段调色板预筛与匹配方块坐标扫描。
     */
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

    fun getAccelerator(domain: String): Any? = EpiphyBridgeRegistry.getAccelerator(domain)

    fun requireAccelerator(domain: String): Any = EpiphyBridgeRegistry.requireAccelerator(domain)

    fun listAccelerators(): Set<String> = EpiphyBridgeRegistry.listAccelerators()

    @JvmOverloads
    fun checkCapability(domainId: String, requiredMajor: Int? = null): String =
        EpiphyBridgeRegistry.checkCapabilityAvailability(domainId, requiredMajor).name

    fun getModuleDiagnostics(): Map<String, Any> = EpiphyBridgeRegistry.getModuleDiagnostics()

    fun validateV7Program(raw: Map<*, *>): Map<String, Any> {
        val manifest = runCatching { dev.epiphy.api.v7.V7ProgramParser.parseUntrusted(raw) }
            .getOrElse { err ->
                return linkedMapOf("valid" to false, "errors" to listOf(err.message ?: err.toString()))
            }
        val report = EpiphyRuntime.v7Runtime.validateBatch(listOf(manifest))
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
        return formatV7Report(EpiphyRuntime.v7Runtime.loadBatch(parsed))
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
        return formatV7Report(EpiphyRuntime.v7Runtime.reloadAll(parsed))
    }

    fun revokeV7Program(programId: String): Boolean = EpiphyRuntime.v7Runtime.revokeProgram(programId)

    @JvmOverloads
    fun triggerV7RuntimeSteps(
        programId: String,
        runtimeContext: Map<String, Any?> = emptyMap(),
        capabilityFilter: String? = null
    ): Int = EpiphyRuntime.v7Runtime.triggerRuntimeSteps(programId, runtimeContext, capabilityFilter)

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

    // 客户端外挂可选探测入口（用于带纯 JS 回退逻辑的脚本；缺失时返回 null 并记录一次性 warnOnce 诊断）
    fun getSurface2D(): Any? = EpiphyBridgeRegistry.getAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_ACCEL)
    fun getFboPool(): Any? = EpiphyBridgeRegistry.getAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_FBO)
    fun getGuiHooks(): Any? = EpiphyBridgeRegistry.getAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_GUI_HOOKS)
    fun getWorld3D(): Any? = EpiphyBridgeRegistry.getAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.FX3D_WORLD_BATCH)
    fun getItem3D(): Any? = EpiphyBridgeRegistry.getAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.FX3D_ITEM_BRIDGE)
    fun getAudioClient(): Any? = EpiphyBridgeRegistry.getAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.AUDIO_CLIENT_ACCESS)

    // 客户端外挂强依赖入口（模块未安装或误在服务端调用时，直接抛出指明缺失 modId 的可读异常）
    fun requireSurface2D(): Any = EpiphyBridgeRegistry.requireAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_ACCEL)
    fun requireFboPool(): Any = EpiphyBridgeRegistry.requireAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_FBO)
    fun requireGuiHooks(): Any = EpiphyBridgeRegistry.requireAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_GUI_HOOKS)
    fun requireWorld3D(): Any = EpiphyBridgeRegistry.requireAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.FX3D_WORLD_BATCH)
    fun requireItem3D(): Any = EpiphyBridgeRegistry.requireAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.FX3D_ITEM_BRIDGE)
    fun requireAudioClient(): Any = EpiphyBridgeRegistry.requireAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.AUDIO_CLIENT_ACCESS)
}
