// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core

import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7CapabilityExecutor
import dev.epiphy.api.v7.V7ProgramRuntime
import dev.epiphy.api.v7.V7ResolvedStep
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.debug.EpiphyDebugHub
import dev.epiphy.core.debug.EpiphyDebugProvider
import dev.epiphy.core.debug.HealthCheckItem
import dev.epiphy.core.log.EpiphyLogEngine
import dev.epiphy.core.storage.EpiphyDataManager
import net.minecraft.server.MinecraftServer
import net.minecraft.world.level.storage.LevelResource
import net.minecraftforge.fml.loading.FMLPaths
import java.nio.file.Path

/**
 * Epiphy 原生基础设施运行时总管（统一串联 `EpiphyDataManager`、`EpiphyLogEngine` 与 `EpiphyDebugHub`）。
 */
object EpiphyRuntime {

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
                return "world=$world | logWritten=${stats["writtenLines"]} | logDropped=${stats["droppedEntries"]}"
            }

            override fun metrics(): Map<String, Any?> =
                debugHub.collectJvmMemoryMetrics() + logEngine.statsSnapshot()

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

        v7Runtime.registerExecutor(
            V7Capability.OBJECT_MODEL,
            object : V7CapabilityExecutor {
                private val unitsByProgram = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

                override fun applyStatic(step: V7ResolvedStep) {
                    val registry = ControlBusHolder.currentOrNull()?.eomRegistry ?: return
                    val rawTarget = step.target?.trim().orEmpty()
                    when (step.op) {
                        "register" -> {
                            val plan = registry.registerUnitFromMap(step.owner, rawTarget, step.params)
                            val unitId = if (':' in rawTarget) rawTarget else "${step.owner}:$rawTarget"
                            unitsByProgram.computeIfAbsent(step.programId) { java.util.concurrent.ConcurrentHashMap.newKeySet() }.add(unitId)
                            for (w in plan.warnings) {
                                logEngine.warn("EpiphyEOM", "PlanWarning", w)
                            }
                        }
                        "revoke" -> {
                            val unitId = if (':' in rawTarget) rawTarget else "${step.owner}:$rawTarget"
                            registry.revokeUnit(unitId)
                        }
                    }
                }

                override fun onProgramRevoked(programId: String) {
                    val registry = ControlBusHolder.currentOrNull()?.eomRegistry ?: return
                    unitsByProgram.remove(programId)?.forEach { registry.revokeUnit(it) }
                }
            }
        )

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
}
