// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus

import com.mojang.logging.LogUtils
import dev.epiphy.api.module.EpiphyModuleDescriptor
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.bus.audit.BusMixinPanelContributor
import dev.epiphy.bus.audit.ForeignMixinAuditor
import dev.epiphy.bus.valve.NativePermissionValve
import dev.epiphy.bus.valve.PermissionValveStore
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.debug.EpiphyDebugProvider
import dev.epiphy.core.debug.HealthCheckItem
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.core.kernel.BusBootstrapHook
import dev.epiphy.core.kernel.CoreKernelBridge
import dev.epiphy.core.kernel.EomOptionalIntegration
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.event.CommandEvent
import net.minecraftforge.event.RegisterCommandsEvent
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.eventbus.api.EventPriority
import net.minecraftforge.eventbus.api.IEventBus
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent

/**
 * `epiphy-bus` 嵌合引导入口（由 `EpiphyMod.<init>` 通过同 ClassLoader `ServiceLoader` 调用，内部闭环完成单次认领）。
 *
 * 已知边界：
 * - 本类双端运行（Client 与 Dedicated Server 共用），严禁在此直接引用任何 `net.minecraft.client.*` 类型；
 * - 脚本版 `Epiphy的-权限阀.js` 在控制总线落地后正式进入 EOL 冻结退役，`/epiphy` 根指令树与权限阀由本模块唯一权威接管。
 */
class EpiphyBusBootstrap : BusBootstrapHook {
    companion object {
        const val MODULE_ID: String = "epiphy_bus"
        private val LOGGER = LogUtils.getLogger()

        @Volatile
        var activeGovernedBus: GovernedControlBus? = null
            private set
    }

    override val providerId: String = MODULE_ID

    override fun bootstrap(modBus: IEventBus, forgeBus: IEventBus) {
        EpiphyRuntime.ensureInitialized()
        BusMessages.registerModuleBundle(MODULE_ID, MODULE_ID, EpiphyBusBootstrap::class.java.classLoader)
        val valveStore = PermissionValveStore(EpiphyRuntime.dataManager)
        val nativeValve = NativePermissionValve(valveStore)

        val governedBus = CoreKernelBridge.claimKernelBridge(MODULE_ID) { privilegedHandle ->
            GovernedControlBus(privilegedHandle, nativeValve)
        } as GovernedControlBus
        activeGovernedBus = governedBus

        EpiphyModuleRegistry.register(
            EpiphyModuleDescriptor(
                moduleId = MODULE_ID,
                displayName = "Epiphy Control Bus",
                version = EpiphyBridgeRegistry.coreVersion,
                capabilities = setOf("bus.governance", "bus.permission_valve")
            )
        )

        // 仅在内部加速表登记原生权限阀；面向 KubeJS 的 `EpiphyControlBus` 必须由 EpiphyBusKubeJSPlugin 绑定受限网关 KubeJsControlBusGateway，严禁将裸 GovernedControlBus 暴露至全局脚本表
        EpiphyBridgeRegistry.registerAccelerator("bus.valve", nativeValve)

        registerBusDebugProviders(governedBus, nativeValve)
        BusMixinPanelContributor.registerAll()

        if (CoreKernelBridge.isDevModeJvmFlagEnabled()) {
            LOGGER.warn(
                "[EpiphyBus] Developer flag -D{}=true is active: legacy EpiphyNative.get* direct engine references are unlocked for debugging.",
                CoreKernelBridge.DEV_MODE_JVM_PROPERTY
            )
        } else {
            LOGGER.info("[EpiphyBus] Governed 'core-bus' active (legacy direct engine getters disabled; Epiphy Object Model / EOM kernel online).")
        }

        modBus.addListener(::onCommonSetup)
        forgeBus.addListener(EventPriority.LOW, ::onRegisterCommandsAuthoritative)
        forgeBus.addListener(::onCommandPreParse)
        forgeBus.addListener(::onPlayerLoggedIn)
    }

    private fun onCommonSetup(event: FMLCommonSetupEvent) {
        event.enqueueWork {
            val guarded = ArrayList<Class<*>>()
            guarded.add(GovernedControlBus::class.java)
            guarded.add(NativePermissionValve::class.java)
            guarded.add(PermissionValveStore::class.java)
            guarded.addAll(EomOptionalIntegration.collectGuardedEomClasses(EpiphyBusBootstrap::class.java.classLoader))
            val report = ForeignMixinAuditor.runLiveMixinAudit(guardedClasses = guarded)
            if (!report.probeReady) {
                EpiphyRuntime.logEngine.warn(
                    "EpiphyBus",
                    "ForeignMixinAudit",
                    "Mixin reverse audit probe not ready: ${report.errorNote}",
                    rateLimitMs = 0L
                )
            } else if (report.unapprovedHits.isNotEmpty()) {
                for (hit in report.unapprovedHits) {
                    EpiphyRuntime.logEngine.warn(
                        "EpiphyBus",
                        "ForeignMixinDetected",
                        "External Mixin config '${hit.configName}' targets Epiphy core/bus/api classes: ${hit.matchedTargets}. " +
                            "Inspect '/epiphy debug' for details or whitelist via -D${ForeignMixinAuditor.ALLOW_FOREIGN_MIXIN_PROP}=${hit.configName}.",
                        rateLimitMs = 0L
                    )
                }
            }
            if (report.syntheticMethodFindings.isNotEmpty()) {
                EpiphyRuntime.logEngine.warn(
                    "EpiphyBus",
                    "MixinSyntheticDetected",
                    "Detected Mixin-woven synthetic methods on governance classes: ${report.syntheticMethodFindings}",
                    rateLimitMs = 0L
                )
            }
        }
    }

    private fun onRegisterCommandsAuthoritative(event: RegisterCommandsEvent) {
        activeGovernedBus?.permissionValve?.registerAuthoritativeRootCommands(
            event.dispatcher,
            event.buildContext,
            event.commandSelection
        )
    }

    private fun onCommandPreParse(event: CommandEvent) {
        val valve = activeGovernedBus?.permissionValve ?: return
        val source = event.parseResults?.context?.source ?: return
        val rawInput = event.parseResults?.reader?.string ?: return
        if (valve.interceptUnauthorizedCommandInput(source, rawInput)) {
            event.isCanceled = true
        }
    }

    private fun onPlayerLoggedIn(event: PlayerEvent.PlayerLoggedInEvent) {
        val sp = event.entity as? ServerPlayer ?: return
        activeGovernedBus?.permissionValve?.onPlayerLoggedIn(sp, EpiphyRuntime.dataManager)
    }

    private fun registerBusDebugProviders(bus: GovernedControlBus, valve: NativePermissionValve) {
        EpiphyRuntime.debugHub.register(object : EpiphyDebugProvider {
            override val id: String = "bus"
            override val label: String = "Epiphy Governed Control Bus & EOM Kernel"
            override val order: Int = 20

            override fun summary(): String {
                val audit = ForeignMixinAuditor.latestReport
                val eomCount = bus.eomBridge?.exportAllDecisionTrees()?.size ?: 0
                val valveStats = valve.getStats()
                return "mode=${bus.mode} | devMode=${CoreKernelBridge.isDevModeJvmFlagEnabled()} | " +
                    "foreignMixins=${audit.unapprovedHits.size} (probeReady=${audit.probeReady}) | " +
                    "eomTargets=$eomCount | grants=${valveStats["totalGrantedPlayers"]}"
            }

            override fun metrics(): Map<String, Any?> = bus.diagnosticsSnapshot()

            override fun runHealthChecks(): List<HealthCheckItem> {
                val audit = ForeignMixinAuditor.latestReport
                val valveStats = valve.getStats()
                val stackDepth = (valveStats["declarationStackDepth"] as? Number)?.toInt() ?: 0
                val hitSummary = if (audit.foreignHits.isEmpty()) {
                    "none"
                } else {
                    audit.foreignHits.joinToString("; ") { "${it.configName}->${it.matchedTargets}(allowed=${it.allowedByEscapeHatch})" }
                }
                return listOf(
                    HealthCheckItem(
                        providerId = "bus",
                        checkName = "mixin_audit_probe_non_empty",
                        ok = audit.probeReady,
                        detail = "ownBaselineTargets=${audit.ownBaselineTargetsCount}, note=${audit.errorNote ?: "ok"}"
                    ),
                    HealthCheckItem(
                        providerId = "bus",
                        checkName = "foreign_mixin_targets",
                        ok = audit.unapprovedHits.isEmpty() && audit.syntheticMethodFindings.isEmpty(),
                        detail = "foreignConfigs=[$hitSummary], syntheticMethods=${audit.syntheticMethodFindings}"
                    ),
                    HealthCheckItem(
                        providerId = "bus",
                        checkName = "valve_declaration_stack_balanced",
                        ok = stackDepth == 0,
                        detail = "declarationStackDepth=$stackDepth"
                    )
                )
            }
        })
    }
}
