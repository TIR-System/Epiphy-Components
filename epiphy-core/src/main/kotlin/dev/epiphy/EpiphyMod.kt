// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy

import com.mojang.logging.LogUtils
import dev.epiphy.api.bridge.AcceleratorDomain
import dev.epiphy.api.module.EpiphyModuleDescriptor
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.client.EpiphyClientBootstrap
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.core.kernel.CoreKernelBridge
import dev.epiphy.core.kernel.EomOptionalIntegration
import dev.epiphy.core.network.EpiphyNetwork
import dev.epiphy.core.world.NativeBlockTrackerService
import dev.epiphy.mixin.EpiphyMixinPlugin
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.event.server.ServerAboutToStartEvent
import net.minecraftforge.event.server.ServerStoppedEvent
import net.minecraftforge.fml.ModList
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.config.ModConfig
import net.minecraftforge.fml.event.config.ModConfigEvent
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent
import thedarkcolour.kotlinforforge.forge.FORGE_BUS
import thedarkcolour.kotlinforforge.forge.MOD_BUS
import thedarkcolour.kotlinforforge.forge.runForDist

/**
 * `epiphy-core` 底层运行时底座入口（提供存储、日志、网络、着色器与语言目录基础设施）。
 *
 * 已知边界：
 * - 本类在 Client 与 Dedicated Server 双端同时初始化，`runForDist` 闭包内仅调用无客户端专属参数签名的跳板入口；
 * - 底座自身仅宣称已落地原生执行器的核心能力，未迁入原生执行器的扩展域（如脚本侧过渡期声场逻辑）不在底座提前宣称。
 */
@Mod(EpiphyMod.ID)
object EpiphyMod {
    const val ID: String = "epiphy"
    const val VERSION: String = EpiphyBuildConstants.MOD_VERSION

    val LOGGER = LogUtils.getLogger()

    init {
        EpiphyRuntime.ensureInitialized()
        val ownClassLoader = EpiphyMod::class.java.classLoader
        BusMessages.registerModuleBundle(ID, ID, ownClassLoader)
        EpiphyBridgeRegistry.markCoreBootstrapped(VERSION, EpiphyMixinPlugin.isMixinBoosterActive())
        val coreContracts = LinkedHashMap<String, Set<Int>>().apply {
            put(AcceleratorDomain.SHADER_REGISTRY.domainId, setOf(AcceleratorDomain.SHADER_REGISTRY.contractMajor))
            put(AcceleratorDomain.DEBUG_RENDER_PERF.domainId, setOf(AcceleratorDomain.DEBUG_RENDER_PERF.contractMajor))
            put(V7Capability.BUS_SIGNAL.id, setOf(1))
            put(V7Capability.BUS_COORD.id, setOf(1))
            if (EomOptionalIntegration.isEomPresent(ownClassLoader)) {
                put(V7Capability.OBJECT_MODEL.id, setOf(1))
            }
        }
        EpiphyModuleRegistry.register(
            EpiphyModuleDescriptor(
                moduleId = ID,
                displayName = "Epiphy Core",
                version = VERSION,
                capabilities = setOf("core.storage", "core.log", "core.debug"),
                capabilityContracts = coreContracts
            )
        )

        // 引导嵌合的控制总线（core-bus）；纯净 core-lite 走直通桩；若检测到 epiphy-bus 在场但握手失败则切入 FAULT_QUARANTINED 隔离态
        CoreKernelBridge.bootstrapBusOrFallback(ownClassLoader, MOD_BUS, FORGE_BUS)

        LOGGER.info(
            "[Epiphy] Bootstrapping native core v{} (Kotlin {}, MixinBoosterActive={})",
            VERSION,
            KotlinVersion.CURRENT,
            EpiphyMixinPlugin.isMixinBoosterActive()
        )

        val modCtx = ModLoadingContext.get()
        modCtx.registerConfig(ModConfig.Type.COMMON, EpiphyConfig.COMMON_SPEC)
        modCtx.registerConfig(ModConfig.Type.CLIENT, EpiphyConfig.CLIENT_SPEC)

        MOD_BUS.addListener(::onCommonSetup)
        MOD_BUS.addListener(::onConfigLoading)
        MOD_BUS.addListener(::onConfigReloading)
        FORGE_BUS.addListener(::onServerAboutToStart)
        FORGE_BUS.addListener(::onServerStopped)
        FORGE_BUS.addListener(::onPlayerLoggedOut)
        NativeBlockTrackerService.registerEvents(FORGE_BUS)
        dev.epiphy.core.network.EpiphyAssetDistributionService.registerEvents(FORGE_BUS)
        dev.epiphy.core.command.EpiphyDebugSubcommand.register()
        dev.epiphy.core.command.EpiphySubcommandRegistry.registerCoreLiteFallback(FORGE_BUS)
        FORGE_BUS.addListener(dev.epiphy.core.v7.V7DataPackReloadListener::onAddReloadListeners)

        // runForDist 为 inline 函数，clientTarget 内仅调用无客户端专属参数类型的静态跳板入口，
        // 严禁在此闭包中直接引用任何 @OnlyIn(Dist.CLIENT) 事件类，防止 Dedicated Server 类验证崩溃。
        runForDist(
            clientTarget = {
                EpiphyClientBootstrap.init(MOD_BUS, FORGE_BUS)
            },
            serverTarget = {}
        )
    }

    private fun onCommonSetup(event: FMLCommonSetupEvent) {
        event.enqueueWork {
            EpiphyNetwork.register()
            val modList = ModList.get()
            runCatching {
                val loader = java.util.ServiceLoader.load(
                    dev.epiphy.core.compat.CoreOptionalCompatModule::class.java,
                    EpiphyMod::class.java.classLoader
                )
                for (compatMod in loader) {
                    if (modList.isLoaded(compatMod.requiredModId())) {
                        runCatching { compatMod.registerIfNeeded() }
                    }
                }
            }
            val loadedModules = EpiphyModuleRegistry.snapshotAll().map { it.moduleId }
            EpiphyRuntime.logEngine.info(
                "EpiphyCore",
                "CommonSetup",
                "Network ready; active modules=$loadedModules; optional compat: kubejs=${modList.isLoaded("kubejs")}, modernui=${modList.isLoaded("modernui")}, curios=${modList.isLoaded("curios")}"
            )
        }
    }

    private fun onConfigLoading(event: ModConfigEvent.Loading) {
        if (event.config.modId == ID) {
            EpiphyConfig.syncFromSpecs()
        }
    }

    private fun onConfigReloading(event: ModConfigEvent.Reloading) {
        if (event.config.modId == ID) {
            EpiphyConfig.syncFromSpecs()
        }
    }

    private fun onServerAboutToStart(event: ServerAboutToStartEvent) {
        EpiphyRuntime.onServerStarting(event.server)
    }

    private fun onServerStopped(event: ServerStoppedEvent) {
        EpiphyNetwork.clearAllRateWindows()
        EpiphyRuntime.onServerStopped()
    }

    private fun onPlayerLoggedOut(event: PlayerEvent.PlayerLoggedOutEvent) {
        EpiphyNetwork.clearPlayerRateWindow(event.entity.stringUUID)
    }
}
