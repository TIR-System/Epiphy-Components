// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d

import com.mojang.logging.LogUtils
import dev.epiphy.api.bridge.AcceleratorDomain
import dev.epiphy.api.module.EpiphyModuleDescriptor
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.fx3d.client.EpiphyFx3DClientBootstrap
import dev.epiphy.fx3d.config.Fx3DConfig
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.config.ModConfig
import net.minecraftforge.fml.event.config.ModConfigEvent
import thedarkcolour.kotlinforforge.forge.FORGE_BUS
import thedarkcolour.kotlinforforge.forge.MOD_BUS
import thedarkcolour.kotlinforforge.forge.runForDist

@Mod(EpiphyFx3DMod.ID)
object EpiphyFx3DMod {
    const val ID: String = "epiphy_fx3d"
    const val VERSION: String = EpiphyFx3DBuildConstants.MOD_VERSION

    val LOGGER = LogUtils.getLogger()

    init {
        EpiphyRuntime.ensureInitialized()
        EpiphyModuleRegistry.register(
            EpiphyModuleDescriptor(
                moduleId = ID,
                displayName = "Epiphy 3DFX",
                version = VERSION,
                capabilities = setOf("fx3d.reentrant_item_buffer"),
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

        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, Fx3DConfig.CLIENT_SPEC, "epiphy_fx3d-client.toml")

        MOD_BUS.addListener(::onConfigLoading)
        MOD_BUS.addListener(::onConfigReloading)

        runForDist(
            clientTarget = {
                EpiphyFx3DClientBootstrap.init(MOD_BUS, FORGE_BUS)
            },
            serverTarget = {
                LOGGER.info("[EpiphyFx3D] Dedicated server mode active (client-only 3D rendering pipeline skipped).")
            }
        )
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
