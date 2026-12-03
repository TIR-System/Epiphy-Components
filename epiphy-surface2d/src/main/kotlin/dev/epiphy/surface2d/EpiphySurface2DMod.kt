// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d

import com.mojang.logging.LogUtils
import dev.epiphy.api.bridge.AcceleratorDomain
import dev.epiphy.api.module.EpiphyModuleDescriptor
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.debug.EpiphyDebugProvider
import dev.epiphy.core.debug.HealthCheckItem
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.surface2d.client.EpiphySurface2DClientBootstrap
import dev.epiphy.surface2d.config.Surface2DConfig
import dev.epiphy.surface2d.server.Surface2DBlockTracker
import dev.epiphy.surface2d.server.Surface2DCommands
import dev.epiphy.surface2d.server.Surface2DServerDispatcher
import dev.epiphy.surface2d.v7.Surface2DBlockV7Executor
import dev.epiphy.surface2d.v7.Surface2DClientBridgeHooks
import dev.epiphy.surface2d.v7.Surface2DFacade
import dev.epiphy.surface2d.v7.Surface2DHudV7Executor
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.config.ModConfig
import net.minecraftforge.fml.event.config.ModConfigEvent
import thedarkcolour.kotlinforforge.forge.FORGE_BUS
import thedarkcolour.kotlinforforge.forge.MOD_BUS
import thedarkcolour.kotlinforforge.forge.runForDist

/**
 * `epiphy-surface2d` 独立 2D 声明式平面合成、容器夹层与服务端空间分发模块入口。
 *
 * 已知边界：
 * - 服务端仅负责状态演进、空间裁剪与二进制信道下发，客户端渲染器在 `runForDist(clientTarget)` 隔离内挂载；
 * - 本模块独立维护 `assets/epiphy_surface2d/lang/{en_us,zh_cn}.json` 并登记至控制总线文本目录，不向 `epiphy-core` 上游注入模块私有文案。
 */
@Mod(EpiphySurface2DMod.ID)
object EpiphySurface2DMod {
    const val ID: String = "epiphy_surface2d"
    const val VERSION: String = EpiphySurface2DBuildConstants.MOD_VERSION

    val LOGGER = LogUtils.getLogger()

    init {
        EpiphyRuntime.ensureInitialized()
        BusMessages.registerModuleBundle(ID, ID, EpiphySurface2DMod::class.java.classLoader)
        EpiphyModuleRegistry.register(
            EpiphyModuleDescriptor(
                moduleId = ID,
                displayName = "Epiphy Surface2D",
                version = VERSION,
                capabilities = setOf("surface2d.masked_fill", "surface2d.compositor", "surface2d.server_dispatch"),
                capabilityContracts = mapOf(
                    AcceleratorDomain.SURFACE2D_ACCEL.domainId to setOf(AcceleratorDomain.SURFACE2D_ACCEL.contractMajor),
                    AcceleratorDomain.SURFACE2D_FBO.domainId to setOf(AcceleratorDomain.SURFACE2D_FBO.contractMajor),
                    AcceleratorDomain.SURFACE2D_FBO_COMPOSITOR.domainId to setOf(AcceleratorDomain.SURFACE2D_FBO_COMPOSITOR.contractMajor),
                    AcceleratorDomain.SURFACE2D_GUI_HOOKS.domainId to setOf(AcceleratorDomain.SURFACE2D_GUI_HOOKS.contractMajor),
                    AcceleratorDomain.SURFACE2D_WORLD_RAYCAST.domainId to setOf(AcceleratorDomain.SURFACE2D_WORLD_RAYCAST.contractMajor),
                    V7Capability.SURFACE2D_HUD.id to setOf(1),
                    V7Capability.SURFACE2D_BLOCK.id to setOf(1)
                )
            )
        )
        EpiphyConfig.registerSnapshotSupplier(ID, Surface2DConfig::snapshotMap)

        // 注册原生 V7 能力执行器（双端均生效）与单向纯数据门面
        EpiphyRuntime.v7Runtime.registerExecutor(V7Capability.SURFACE2D_HUD, Surface2DHudV7Executor)
        EpiphyRuntime.v7Runtime.registerExecutor(V7Capability.SURFACE2D_BLOCK, Surface2DBlockV7Executor)
        EpiphyBridgeRegistry.registerGlobalComponent("EpiphySurface2D", Surface2DFacade)

        // 注册双端服务端空间分发、方块绑定追踪与原生子指令监听
        Surface2DServerDispatcher.registerEvents(FORGE_BUS)
        Surface2DBlockTracker.registerEvents(FORGE_BUS)
        Surface2DCommands.registerEvents(FORGE_BUS)
        registerDebugProvider()

        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, Surface2DConfig.CLIENT_SPEC, "epiphy_surface2d-client.toml")

        MOD_BUS.addListener(::onConfigLoading)
        MOD_BUS.addListener(::onConfigReloading)

        runForDist(
            clientTarget = {
                EpiphySurface2DClientBootstrap.init(MOD_BUS, FORGE_BUS)
            },
            serverTarget = {
                LOGGER.info("[EpiphySurface2D] Dedicated server mode active (server dispatcher & block tracker ready; client compositor skipped).")
            }
        )
    }

    private fun registerDebugProvider() {
        EpiphyRuntime.debugHub.register(object : EpiphyDebugProvider {
            override val id: String = "surface2d"
            override val label: String = "Epiphy Surface2D Compositor & Dispatcher"
            override val order: Int = 30

            override fun summary(): String {
                val srv = Surface2DServerDispatcher.collectStats()
                val cli = Surface2DClientBridgeHooks.collectClientStats?.invoke() ?: emptyMap()
                val cliOverlays = cli["activeOverlays"] ?: "N/A(server)"
                return "dispatched=${srv["framesDispatched"]} | boundBlocks=${Surface2DBlockTracker.boundBlockIds().size} | activeOverlays=$cliOverlays"
            }

            override fun metrics(): Map<String, Any?> {
                val out = LinkedHashMap<String, Any?>()
                out["server"] = Surface2DServerDispatcher.collectStats()
                out["boundBlocks"] = Surface2DBlockTracker.boundBlockIds().toList()
                out["trackedBlockInstances"] = Surface2DBlockTracker.trackedInstanceCount()
                Surface2DClientBridgeHooks.collectClientStats?.invoke()?.let { out["client"] = it }
                return out
            }

            override fun runHealthChecks(): List<HealthCheckItem> {
                val hudExec = EpiphyRuntime.v7Runtime.hasExecutor(V7Capability.SURFACE2D_HUD)
                val blkExec = EpiphyRuntime.v7Runtime.hasExecutor(V7Capability.SURFACE2D_BLOCK)
                val cliStats = Surface2DClientBridgeHooks.collectClientStats?.invoke()
                val tripped = (cliStats?.get("circuitBreakerTripped") as? Boolean) == true
                return listOf(
                    HealthCheckItem(
                        providerId = "surface2d",
                        checkName = "v7_executors_registered",
                        ok = hudExec && blkExec,
                        detail = "hud=$hudExec, block=$blkExec"
                    ),
                    HealthCheckItem(
                        providerId = "surface2d",
                        checkName = "compositor_circuit_breaker",
                        ok = !tripped,
                        detail = "tripped=$tripped"
                    )
                )
            }

            override fun invokeAction(actionName: String, args: List<String>): String? = when (actionName) {
                "clear" -> {
                    Surface2DServerDispatcher.clearAll()
                    Surface2DClientBridgeHooks.clearAllLocal?.invoke()
                    BusMessages.systemText("epiphy_surface2d.debug.cleared")
                }
                else -> null
            }
        })
    }

    private fun onConfigLoading(event: ModConfigEvent.Loading) {
        if (event.config.modId == ID) {
            Surface2DConfig.syncFromSpec()
            EpiphyConfig.notifySyncListeners()
        }
    }

    private fun onConfigReloading(event: ModConfigEvent.Reloading) {
        if (event.config.modId == ID) {
            Surface2DConfig.syncFromSpec()
            EpiphyConfig.notifySyncListeners()
        }
    }
}
