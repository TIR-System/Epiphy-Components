// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d

import com.mojang.logging.LogUtils
import dev.epiphy.api.bridge.AcceleratorDomain
import dev.epiphy.api.module.EpiphyModuleDescriptor
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.surface2d.client.EpiphySurface2DClientBootstrap
import dev.epiphy.surface2d.config.Surface2DConfig
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.config.ModConfig
import net.minecraftforge.fml.event.config.ModConfigEvent
import thedarkcolour.kotlinforforge.forge.FORGE_BUS
import thedarkcolour.kotlinforforge.forge.MOD_BUS
import thedarkcolour.kotlinforforge.forge.runForDist

@Mod(EpiphySurface2DMod.ID)
object EpiphySurface2DMod {
    const val ID: String = "epiphy_surface2d"
    const val VERSION: String = EpiphySurface2DBuildConstants.MOD_VERSION

    val LOGGER = LogUtils.getLogger()

    init {
        EpiphyRuntime.ensureInitialized()
        EpiphyModuleRegistry.register(
            EpiphyModuleDescriptor(
                moduleId = ID,
                displayName = "Epiphy Surface2D",
                version = VERSION,
                capabilities = setOf("surface2d.masked_fill"),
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

        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, Surface2DConfig.CLIENT_SPEC, "epiphy_surface2d-client.toml")

        MOD_BUS.addListener(::onConfigLoading)
        MOD_BUS.addListener(::onConfigReloading)

        runForDist(
            clientTarget = {
                EpiphySurface2DClientBootstrap.init(MOD_BUS, FORGE_BUS)
            },
            serverTarget = {
                LOGGER.info("[EpiphySurface2D] Dedicated server mode active (client-only 2D rendering pipeline skipped).")
            }
        )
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
