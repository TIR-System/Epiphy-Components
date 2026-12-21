// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core

import com.mojang.logging.LogUtils
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.cache.BoundedCache
import dev.epiphy.api.cache.EvictionPolicy
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7CapabilityExecutor
import dev.epiphy.api.v7.V7CapabilityRef
import dev.epiphy.api.v7.V7DefineKind
import dev.epiphy.api.v7.V7DefinedEntry
import dev.epiphy.api.v7.V7ProgramRuntime
import dev.epiphy.api.v7.V7ResolvedStep
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.debug.EpiphyDebugHub
import dev.epiphy.core.debug.EpiphyDebugProvider
import dev.epiphy.core.debug.HealthCheckItem
import dev.epiphy.core.kernel.EomOptionalIntegration
import dev.epiphy.core.log.EpiphyLogEngine
import dev.epiphy.core.storage.EpiphyDataManager
import net.minecraft.server.MinecraftServer
import net.minecraft.world.level.storage.LevelResource
import net.minecraftforge.fml.loading.FMLPaths
import java.nio.file.Path
import java.util.Locale

/**
 * Epiphy 原生基础设施运行时总管（统一串联 `EpiphyDataManager`、`EpiphyLogEngine`、`EpiphyDebugHub` 与 `V7ProgramRuntime`）。
 *
 * 已知边界：
 * - 单例生命周期与当前 JVM 进程绑定；无头测试传入自定义 `customGameDir` 时仅在首次初始化生效，切换世界上下文通过 [onServerStarting] 与 [onServerStopped] 管理。
 */
object EpiphyRuntime {

    private val LOGGER = LogUtils.getLogger()
    private val warnedOnceKeys = BoundedCache<String, Boolean>(512, EvictionPolicy.LRU)

    @Volatile
    private var initialized = false

    lateinit var dataManager: EpiphyDataManager
        private set

    lateinit var logEngine: EpiphyLogEngine
        private set

    val debugHub: EpiphyDebugHub = EpiphyDebugHub()

    val v7Runtime: V7ProgramRuntime = V7ProgramRuntime()

    @Synchronized
    fun ensureInitialized(customGameDir: Path? = null) {
        if (initialized) return
        val gameDir = customGameDir ?: runCatching { FMLPaths.GAMEDIR.get() }.getOrElse { Path.of(".") }
        dataManager = EpiphyDataManager(gameDir)
        dataManager.ensureSkeletonDirectories()
        logEngine = EpiphyLogEngine(dataManager.rootLogsDir)

        val syncCommonLogConfig = Runnable {
            logEngine.fileLoggingEnabled = EpiphyConfig.asyncFileLogging
            logEngine.deprecationWarningsEnabled = EpiphyConfig.deprecationWarnings
        }
        EpiphyConfig.addSyncListener(syncCommonLogConfig)
        syncCommonLogConfig.run()

        debugHub.register(object : EpiphyDebugProvider {
            override val id: String = "core"
            override val label: String = "Epiphy Native Core Infrastructure"
            override val order: Int = 10

            override fun summary(): String {
                val world = dataManager.activeWorldContext?.folderName ?: "<unbound>"
                val stats = logEngine.statsSnapshot()
                val telemetryCount = dev.epiphy.core.kernel.CoreKernelBridge.snapshotTelemetryChannels().size
                return "world=$world | logWritten=${stats["writtenLines"]} | logDropped=${stats["droppedEntries"]} | telemetryChannels=$telemetryCount"
            }

            override fun detailLines(): List<String> {
                val channels = dev.epiphy.core.kernel.CoreKernelBridge.snapshotTelemetryChannels()
                if (channels.isEmpty()) {
                    return listOf("telemetryChannels: <empty>")
                }
                return channels.entries.map { (ch, s) ->
                    "telemetry[$ch]: calls=${s.totalCalls}, p50=${"%.3f".format(Locale.ROOT, s.p50Ms)}ms, p95=${"%.3f".format(Locale.ROOT, s.p95Ms)}ms, max=${"%.3f".format(Locale.ROOT, s.maxMs)}ms, last=${"%.3f".format(Locale.ROOT, s.lastMs)}ms"
                }
            }

            override fun metrics(): Map<String, Any?> {
                val channels = dev.epiphy.core.kernel.CoreKernelBridge.snapshotTelemetryChannels().mapValues { (_, s) ->
                    mapOf(
                        "calls" to s.totalCalls,
                        "windowSamples" to s.windowSamples,
                        "p50Ms" to s.p50Ms,
                        "p95Ms" to s.p95Ms,
                        "maxMs" to s.maxMs,
                        "lastMs" to s.lastMs
                    )
                }
                return debugHub.collectJvmMemoryMetrics() + logEngine.statsSnapshot() + mapOf("telemetryChannels" to channels)
            }

            override fun actionDescriptions(): Map<String, String> = mapOf(
                "reset" to "Clear direct-window telemetry channel samples",
                "clear" to "Clear direct-window telemetry channel samples"
            )

            override fun invokeAction(actionName: String, args: List<String>): String? = when (actionName.lowercase(Locale.ROOT)) {
                "reset", "clear" -> {
                    val cleared = dev.epiphy.core.kernel.CoreKernelBridge.resetTelemetrySamples()
                    "Cleared $cleared direct telemetry channel(s)."
                }
                else -> null
            }

            override fun runHealthChecks(): List<HealthCheckItem> {
                val logStats = logEngine.statsSnapshot()
                val dropped = (logStats["droppedEntries"] as? Number)?.toLong() ?: 0L
                return listOf(
                    HealthCheckItem(
                        providerId = "core",
                        checkName = "async_log_backpressure",
                        ok = dropped == 0L,
                        detail = "droppedLogEntries=$dropped"
                    )
                )
            }
        })

        Runtime.getRuntime().addShutdownHook(Thread({
            runCatching { logEngine.close() }
        }, "Epiphy-LogShutdownHook"))

        if (EomOptionalIntegration.isEomPresent(EpiphyRuntime::class.java.classLoader)) {
            v7Runtime.registerExecutor(
                V7Capability.OBJECT_MODEL,
                object : V7CapabilityExecutor {
                    private val unitsByProgram = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

                    override fun applyStatic(step: V7ResolvedStep) {
                        val bridge = ControlBusHolder.currentOrNull()?.eomBridge ?: return
                        val rawTarget = step.target?.trim().orEmpty()
                        val explicitUnitId = step.params["unitId"]?.toString()?.trim().orEmpty()
                        val effectiveId = explicitUnitId.ifEmpty { rawTarget }
                        val unitId = (if (':' in effectiveId) effectiveId else "${step.owner}:$effectiveId").lowercase(Locale.ROOT)
                        when (step.op) {
                            "register" -> {
                                val decisionTree = bridge.registerUnitFromMap(step.owner, effectiveId, step.params)
                                unitsByProgram.computeIfAbsent(step.programId) { java.util.concurrent.ConcurrentHashMap.newKeySet() }.add(unitId)
                                val warnings = decisionTree["warnings"] as? Iterable<*>
                                if (warnings != null) {
                                    for (w in warnings) {
                                        if (w != null) logEngine.warn("EpiphyEOM", "PlanWarning", w.toString())
                                    }
                                }
                            }
                            "revoke" -> {
                                bridge.revokeUnit(unitId)
                            }
                        }
                    }

                    override fun onProgramRevoked(programId: String) {
                        val bridge = ControlBusHolder.currentOrNull()?.eomBridge ?: return
                        unitsByProgram.remove(programId)?.forEach { bridge.revokeUnit(it) }
                    }
                }
            )
        }

        initialized = true
        logEngine.info("EpiphyCore", "Bootstrap", "Initialized epiphy-data root at ${dataManager.dataRoot}")
    }

    @Synchronized
    fun onServerStarting(server: MinecraftServer) {
        ensureInitialized()
        val worldRoot = server.getWorldPath(LevelResource.ROOT)
        val levelName = runCatching { server.worldData.levelName }.getOrNull()
        val ctx = dataManager.bindWorld(worldRoot, levelName)
        logEngine.switchLogDirectory(ctx.worldLogsDir)
        if (ctx.forkedOnThisLoad) {
            logEngine.warn(
                "EpiphyCore",
                "WorldFork",
                "Detected copied world save! Auto-forked external directory '${ctx.forkedFromFolderName}' -> '${ctx.folderName}'",
                rateLimitMs = 0L
            )
        } else {
            logEngine.info("EpiphyCore", "WorldBind", "Bound world context '${ctx.folderName}' (${ctx.saveRootPath})")
        }
    }

    @Synchronized
    fun onServerStopped() {
        if (!initialized) return
        val prev = dataManager.activeWorldContext?.folderName
        dataManager.unbindWorld()
        logEngine.resetToRootDirectory()
        logEngine.flushSync(1_000L)
        if (prev != null) {
            logEngine.info("EpiphyCore", "WorldUnbind", "Unbound world '$prev'; switched logs back to root directory.")
        }
    }

    @JvmStatic
    fun warnOnce(dedupKey: String, message: String) {
        val clean = dedupKey.trim()
        if (clean.isEmpty()) return
        synchronized(warnedOnceKeys) {
            if (warnedOnceKeys.get(clean) != null) return
            warnedOnceKeys.set(clean, true)
        }
        if (initialized) {
            logEngine.warn("Epiphy", clean, message, rateLimitMs = 0L)
        } else {
            LOGGER.warn(message)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun warnRateLimited(category: String, tag: String, message: String, rateLimitMs: Long = 5_000L) {
        if (initialized) {
            logEngine.warn(category, tag, message, rateLimitMs = rateLimitMs)
        } else {
            LOGGER.warn("[{}/{}] {}", category, tag, message)
        }
    }

    @JvmStatic
    fun warnDeprecatedOnce(module: String, onceKey: String, message: String) {
        if (!EpiphyConfig.deprecationWarnings) return
        if (initialized) {
            logEngine.warnDeprecatedOnce(module, onceKey, message)
        } else {
            warnOnce("deprecated:$module:$onceKey", message)
        }
    }

    /**
     * 汇总 [PresetRegistry] 命名域与 V7 `define.presets` 中归属指定能力集合的全部预设 ID（排重排序）。
     */
    @JvmStatic
    fun listPresetIds(presetDomain: String, vararg v7Capabilities: V7Capability): List<String> {
        val merged = LinkedHashSet<String>()
        merged.addAll(PresetRegistry.domain<Any>(presetDomain).listIds())
        val allowedCapIds = v7Capabilities.map { it.id }.toSet()
        for (id in v7Runtime.listDefinedIds(V7DefineKind.PRESET)) {
            val entry = v7Runtime.getDefined(V7DefineKind.PRESET, id) ?: continue
            val rawCap = entry.body["capability"]?.toString()?.trim().orEmpty()
            if (allowedCapIds.isEmpty() || rawCap.isEmpty()) {
                merged.add(id)
                continue
            }
            val parsedCap = try { V7CapabilityRef.parse(rawCap) } catch (_: IllegalArgumentException) { null }
            if (parsedCap != null && parsedCap.capabilityId in allowedCapIds) {
                merged.add(id)
            }
        }
        return merged.sorted()
    }

    /**
     * 统一按优先级查找 V7 静态暂存预设（`defines`）或跨阶段 [PresetRegistry] 命名预设，消除下游模块重复双表查询。
     */
    @JvmStatic
    @JvmOverloads
    fun resolvePresetMap(presetDomain: String, v7Capability: V7Capability? = null, presetId: String): Map<String, Any?>? {
        val clean = presetId.trim()
        if (clean.isEmpty()) return null

        fun extractBody(entry: V7DefinedEntry?): Map<String, Any?>? {
            if (entry == null) return null
            if (v7Capability != null) {
                val rawCap = entry.body["capability"]?.toString()?.trim()
                if (!rawCap.isNullOrEmpty()) {
                    val parsedCap = try { V7CapabilityRef.parse(rawCap) } catch (_: IllegalArgumentException) { null }
                    if (parsedCap != null && parsedCap.capabilityId != v7Capability.id) {
                        return null
                    }
                }
            }
            val out = LinkedHashMap<String, Any?>(entry.body.size)
            for ((k, v) in entry.body) {
                if (k != "capability") out[k] = v
            }
            return out
        }

        extractBody(v7Runtime.getDefined(V7DefineKind.PRESET, clean))?.let { return it }
        if (':' !in clean) {
            extractBody(v7Runtime.getDefined(V7DefineKind.PRESET, "epiphy:$clean"))?.let { return it }
        }

        val rawFromDomain = PresetRegistry.domain<Any>(presetDomain).resolve(clean) as? Map<*, *> ?: return null
        val out = LinkedHashMap<String, Any?>(rawFromDomain.size)
        for ((k, v) in rawFromDomain) {
            if (k != null && k.toString() != "capability") {
                out[k.toString()] = v
            }
        }
        return out
    }
}
