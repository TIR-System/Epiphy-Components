// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops

import com.mojang.logging.LogUtils
import dev.epiphy.api.module.EpiphyModuleDescriptor
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.worldops.config.WorldOpsConfig
import dev.epiphy.worldops.panel.WorldOpsPanelContributions
import dev.epiphy.worldops.server.WorldOpsCommands
import dev.epiphy.worldops.server.WorldOpsJsFacade
import dev.epiphy.worldops.server.WorldOpsScheduler
import dev.epiphy.worldops.v7.WorldOpsV7Executor
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.config.ModConfig
import net.minecraftforge.fml.event.config.ModConfigEvent
import thedarkcolour.kotlinforforge.forge.FORGE_BUS
import thedarkcolour.kotlinforforge.forge.MOD_BUS

/**
 * `epiphy-worldops` 纯服务端分帧空间改造与结构放置独立模组入口（`modId = epiphy_worldops`）。
 *
 * 工作机制：
 * - 单向依赖 `:epiphy-api` 与 `:epiphy-core`（共享 `ServerWorldQueries`、日志、诊断与子指令骨架），零 Mixin、零客户端类、与 `bus` / `surface2d` / `fx3d` / `audio` 保持零横向依赖；
 * - 注册自身双语语言包至 `BusTextCatalog`，向 `V7ProgramRuntime` 注册 `world.ops@1` 执行器，注册 `/epiphy worldops` 指令与独立公共配置，并导出纯数据门面 `EpiphyWorldOps`。
 *
 * 已知边界：
 * - 本模块不注册任何客户端渲染钩子或 Mixin，可在 Dedicated Server 独立部署。
 */
@Mod(EpiphyWorldOpsMod.ID)
object EpiphyWorldOpsMod {
    const val ID: String = "epiphy_worldops"
    const val VERSION: String = EpiphyWorldOpsBuildConstants.MOD_VERSION

    private val LOGGER = LogUtils.getLogger()

    init {
        EpiphyRuntime.ensureInitialized()
        BusMessages.registerModuleBundle(ID, ID, EpiphyWorldOpsMod::class.java.classLoader)

        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, WorldOpsConfig.COMMON_SPEC)
        EpiphyConfig.registerSnapshotSupplier(ID, WorldOpsConfig::snapshotMap)
        MOD_BUS.addListener(::onConfigLoading)
        MOD_BUS.addListener(::onConfigReloading)

        EpiphyModuleRegistry.register(
            EpiphyModuleDescriptor(
                moduleId = ID,
                displayName = "Epiphy WorldOps",
                version = VERSION,
                capabilities = setOf(V7Capability.WORLD_OPS.id),
                capabilityContracts = mapOf(V7Capability.WORLD_OPS.id to setOf(1))
            )
        )

        EpiphyRuntime.v7Runtime.registerExecutor(V7Capability.WORLD_OPS, WorldOpsV7Executor)
        EpiphyBridgeRegistry.registerGlobalComponent("EpiphyWorldOps", WorldOpsJsFacade)
        WorldOpsScheduler.registerEvents(FORGE_BUS)
        WorldOpsCommands.registerEvents(FORGE_BUS)
        WorldOpsPanelContributions.registerAll()

        LOGGER.info("[EpiphyWorldOps] Native server-side spatial batching module v{} initialized.", VERSION)
    }

    private fun onConfigLoading(event: ModConfigEvent.Loading) {
        if (event.config.modId == ID) {
            WorldOpsConfig.syncFromSpec()
            EpiphyConfig.notifySyncListeners()
        }
    }

    private fun onConfigReloading(event: ModConfigEvent.Reloading) {
        if (event.config.modId == ID) {
            WorldOpsConfig.syncFromSpec()
            EpiphyConfig.notifySyncListeners()
        }
    }
}
