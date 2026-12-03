// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d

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
import dev.epiphy.fx3d.client.EpiphyFx3DClientBootstrap
import dev.epiphy.fx3d.config.Fx3DConfig
import dev.epiphy.fx3d.server.Fx3DCommands
import dev.epiphy.fx3d.server.Fx3DWorldServerDispatcher
import dev.epiphy.fx3d.v7.Fx3DClientBridgeHooks
import dev.epiphy.fx3d.v7.Fx3DFacade
import dev.epiphy.fx3d.v7.Fx3DWorldV7Executor
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.config.ModConfig
import net.minecraftforge.fml.event.config.ModConfigEvent
import thedarkcolour.kotlinforforge.forge.FORGE_BUS
import thedarkcolour.kotlinforforge.forge.MOD_BUS
import thedarkcolour.kotlinforforge.forge.runForDist

/**
 * `epiphy-fx3d` 独立 3D 物品覆层/环绕几何与世界空间三维特效模块入口。
 *
 * 已知边界：
 * - 服务端仅负责世界空间三维特效生命周期演进、视距裁剪与二进制增量下发，物品三维渲染与世界特效几何发射器仅在客户端挂载；
 * - 本模块独立维护 `assets/epiphy_fx3d/lang/{en_us,zh_cn}.json` 并登记至控制总线文本目录，不向 `epiphy-core` 上游注入模块私有文案。
 */
@Mod(EpiphyFx3DMod.ID)
object EpiphyFx3DMod {
    const val ID: String = "epiphy_fx3d"
    const val VERSION: String = EpiphyFx3DBuildConstants.MOD_VERSION

    val LOGGER = LogUtils.getLogger()

    init {
        EpiphyRuntime.ensureInitialized()
        BusMessages.registerModuleBundle(ID, ID, EpiphyFx3DMod::class.java.classLoader)
        EpiphyModuleRegistry.register(
            EpiphyModuleDescriptor(
                moduleId = ID,
                displayName = "Epiphy 3DFX",
                version = VERSION,
                capabilities = setOf("fx3d.reentrant_item_buffer", "fx3d.world_compositor", "fx3d.server_dispatch"),
                capabilityContracts = mapOf(
                    AcceleratorDomain.FX3D_WORLD_BATCH.domainId to setOf(AcceleratorDomain.FX3D_WORLD_BATCH.contractMajor),
                    AcceleratorDomain.FX3D_ITEM_HOOKS.domainId to setOf(AcceleratorDomain.FX3D_ITEM_HOOKS.contractMajor),
                    AcceleratorDomain.FX3D_ITEM_BRIDGE.domainId to setOf(AcceleratorDomain.FX3D_ITEM_BRIDGE.contractMajor),
                    AcceleratorDomain.FX3D_MESH_BUILDER.domainId to setOf(AcceleratorDomain.FX3D_MESH_BUILDER.contractMajor),
                    V7Capability.FX3D_ITEM.id to setOf(2),
                    V7Capability.FX3D_WORLD.id to setOf(1),
                    V7Capability.FX3D_POINT_INSTANCE.id to setOf(1)
                )
            )
        )
        EpiphyConfig.registerSnapshotSupplier(ID, Fx3DConfig::snapshotMap)

        // 注册双端原生 V7 fx3d.world 执行器、服务端空间分发器与单向纯数据门面 EpiphyFX3D
        EpiphyRuntime.v7Runtime.registerExecutor(V7Capability.FX3D_WORLD, Fx3DWorldV7Executor)
        EpiphyBridgeRegistry.registerGlobalComponent("EpiphyFX3D", Fx3DFacade)
        Fx3DWorldServerDispatcher.registerEvents(FORGE_BUS)
        Fx3DCommands.registerEvents(FORGE_BUS)
        registerDebugProvider()

        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, Fx3DConfig.CLIENT_SPEC, "epiphy_fx3d-client.toml")

        MOD_BUS.addListener(::onConfigLoading)
        MOD_BUS.addListener(::onConfigReloading)

        runForDist(
            clientTarget = {
                EpiphyFx3DClientBootstrap.init(MOD_BUS, FORGE_BUS)
            },
            serverTarget = {
                LOGGER.info("[EpiphyFx3D] Dedicated server mode active (world 3D server dispatcher ready; client rendering pipeline skipped).")
            }
        )
    }

    private fun registerDebugProvider() {
        EpiphyRuntime.debugHub.register(object : EpiphyDebugProvider {
            override val id: String = "fx3d"
            override val label: String = "Epiphy 3DFX Item & World Spatial Engine"
            override val order: Int = 35

            override fun summary(): String {
                val srv = Fx3DWorldServerDispatcher.collectStats()
                val cli = Fx3DClientBridgeHooks.collectClientWorldStats?.invoke() ?: emptyMap()
                val activeCli = cli["activeWorldEffects"] ?: "N/A(server)"
                return "worldDispatched=${srv["framesDispatched"]} | persistent=${srv["activePersistentEffects"]} | activeClientWorld=$activeCli"
            }

            override fun metrics(): Map<String, Any?> {
                val out = LinkedHashMap<String, Any?>()
                out["server"] = Fx3DWorldServerDispatcher.collectStats()
                Fx3DClientBridgeHooks.collectClientWorldStats?.invoke()?.let { out["clientWorld"] = it }
                return out
            }

            override fun runHealthChecks(): List<HealthCheckItem> {
                val worldExec = EpiphyRuntime.v7Runtime.hasExecutor(V7Capability.FX3D_WORLD)
                val cli = Fx3DClientBridgeHooks.collectClientWorldStats?.invoke()
                val tripped = (cli?.get("circuitTripped") as? Boolean) == true
                return listOf(
                    HealthCheckItem(
                        providerId = "fx3d",
                        checkName = "v7_world_executor_registered",
                        ok = worldExec,
                        detail = "fx3d.world=$worldExec"
                    ),
                    HealthCheckItem(
                        providerId = "fx3d",
                        checkName = "world_compositor_circuit_breaker",
                        ok = !tripped,
                        detail = "tripped=$tripped"
                    )
                )
            }

            override fun invokeAction(actionName: String, args: List<String>): String? = when (actionName) {
                "clear", "clear_world" -> {
                    Fx3DWorldServerDispatcher.clearAll()
                    Fx3DClientBridgeHooks.clearAllLocal?.invoke()
                    BusMessages.systemText("epiphy_fx3d.debug.cleared")
                }
                else -> null
            }
        })
    }

    private fun onConfigLoading(event: ModConfigEvent.Loading) {
        if (event.config.modId == ID) {
            Fx3DConfig.syncFromSpec()
            EpiphyConfig.notifySyncListeners()
        }
    }

    private fun onConfigReloading(event: ModConfigEvent.Reloading) {
        if (event.config.modId == ID) {
            Fx3DConfig.syncFromSpec()
            EpiphyConfig.notifySyncListeners()
        }
    }
}
