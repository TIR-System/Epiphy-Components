// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.client

import dev.epiphy.api.bridge.AcceleratorDomain
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelChoiceOption
import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelDomainStatus
import dev.epiphy.api.panel.PanelSectionContributor
import dev.epiphy.api.panel.StudioExportBundle
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.v7.V7CanonicalExporter
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.audio.common.AudioConstants
import java.util.Locale
import dev.epiphy.audio.config.EpiphyAudioConfig
import dev.epiphy.client.config.EpiphyConfigScreen
import dev.epiphy.client.config.EpiphyConfigSectionBuilder
import dev.epiphy.client.config.EpiphyConfigSectionContributor
import dev.epiphy.client.config.EpiphyConfigSectionRegistry
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.network.EpiphyNetwork
import net.minecraftforge.client.ConfigScreenHandler
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.event.TickEvent
import net.minecraftforge.eventbus.api.IEventBus
import net.minecraftforge.fml.ModLoadingContext

/**
 * `epiphy-audio` 客户端安全跳板（方法签名不含任何 `@OnlyIn(Dist.CLIENT)` 类型，供 `runForDist` 安全调用）。
 *
 * 已知边界：
 * - 仅在物理客户端加载初始化，专用服务端不会触发本类或其引用的 `Minecraft` / `SoundEngine` 类验证。
 */
object EpiphyAudioClientBootstrap {

    private object AudioConfigContributor : EpiphyConfigSectionContributor {
        override val sectionId: String = "epiphy_audio"
        override val sortOrder: Int = 250
        override val categoryTitleKey: String = "epiphy_audio.config.category"

        private var draftSpatialAudio: Boolean = true
        private var draftMusicDucking: Boolean = true

        override fun loadDrafts() {
            draftSpatialAudio = EpiphyAudioConfig.spatialAudioEnabled
            draftMusicDucking = EpiphyAudioConfig.vanillaMusicDuckingEnabled
        }

        override fun resetDraftsToDefault() {
            draftSpatialAudio = true
            draftMusicDucking = true
        }

        override fun buildOptions(builder: EpiphyConfigSectionBuilder) {
            builder.addBoolean("epiphy_audio.config.enableSpatialAudio", { draftSpatialAudio }) { draftSpatialAudio = it }
            builder.addBoolean("epiphy_audio.config.enableVanillaMusicDucking", { draftMusicDucking }) { draftMusicDucking = it }
        }

        override fun commitAndSave() {
            applyAudioSettings(draftSpatialAudio, draftMusicDucking)
        }
    }

    private object AudioPanelSectionContributor : PanelSectionContributor {
        override val sectionId: String = "epiphy_audio"
        override val moduleId: String = "epiphy_audio"
        override val indexBadge: String = "AUD-01"
        override val sortOrder: Int = 250
        override val titleKey: String = "epiphy_audio.config.category"
        override val subtitleKey: String = "epiphy_audio.panel.sectionSub"

        private var dSpatial: Boolean = true
        private var dDucking: Boolean = true

        override fun loadDrafts() {
            dSpatial = EpiphyAudioConfig.spatialAudioEnabled
            dDucking = EpiphyAudioConfig.vanillaMusicDuckingEnabled
        }

        override fun resetDraftsToDefault() {
            dSpatial = true
            dDucking = true
        }

        override fun buildControls(): List<PanelControlItem> = listOf(
            PanelControlItem.Toggle(
                id = "audio.enableSpatialAudio",
                labelKey = "epiphy_audio.config.enableSpatialAudio",
                tooltipKey = "epiphy_audio.config.enableSpatialAudio.tooltip",
                defaultValue = true,
                getter = { dSpatial },
                setter = { dSpatial = it }
            ),
            PanelControlItem.Toggle(
                id = "audio.enableVanillaMusicDucking",
                labelKey = "epiphy_audio.config.enableVanillaMusicDucking",
                tooltipKey = "epiphy_audio.config.enableVanillaMusicDucking.tooltip",
                defaultValue = true,
                getter = { dDucking },
                setter = { dDucking = it }
            )
        )

        override fun commitAndSave() {
            applyAudioSettings(dSpatial, dDucking)
        }
    }

    private fun applyAudioSettings(spatial: Boolean, duckMusic: Boolean) {
        if (EpiphyAudioConfig.CLIENT_SPEC.isLoaded) {
            EpiphyAudioConfig.CLIENT.enableSpatialAudio.set(spatial)
            EpiphyAudioConfig.CLIENT.enableVanillaMusicDucking.set(duckMusic)
            EpiphyAudioConfig.saveAndSync()
        } else {
            EpiphyAudioConfig.spatialAudioEnabled = spatial
            EpiphyAudioConfig.vanillaMusicDuckingEnabled = duckMusic
        }
    }

    private object AudioFieldStudioTarget : StudioTargetDescriptor {
        override val targetId: String = "audio.field"
        override val moduleId: String = "epiphy_audio"
        override val sortOrder: Int = 250
        override val titleKey: String = "epiphy_audio.studio.field.title"
        override val subtitleKey: String = "epiphy_audio.studio.field.sub"
        override val v7OnTarget: String = "audio.field"

        private val params = listOf(
            StudioParamSpec.Text("sound", "epiphy_audio.studio.param.sound", "minecraft:music_disc.otherside", 192),
            StudioParamSpec.Choice(
                paramId = "falloff",
                labelKey = "epiphy_audio.studio.param.falloff",
                options = listOf(
                    PanelChoiceOption("smooth", "epiphy_audio.studio.falloff.smooth"),
                    PanelChoiceOption("linear", "epiphy_audio.studio.falloff.linear"),
                    PanelChoiceOption("cutoff", "epiphy_audio.studio.falloff.cutoff"),
                    PanelChoiceOption("flat", "epiphy_audio.studio.falloff.flat")
                ),
                defaultOptionId = "smooth"
            ),
            StudioParamSpec.Range("range", "epiphy_audio.studio.param.range", 4.0, 128.0, 4.0, " block", 32.0),
            StudioParamSpec.Range("volume", "epiphy_audio.studio.param.volume", 0.1, 2.0, 0.1, "x", 1.0),
            StudioParamSpec.Toggle("loop", "epiphy_audio.studio.param.loop", true),
            StudioParamSpec.Toggle("duck", "epiphy_audio.studio.param.duck", true)
        )

        override fun buildParams(): List<StudioParamSpec> = params

        override fun exportAll(values: Map<String, Any>): StudioExportBundle {
            val falloff = (values["falloff"] as? String) ?: "smooth"
            val range = (values["range"] as? Number)?.toDouble() ?: 32.0
            val volume = (values["volume"] as? Number)?.toDouble() ?: 1.0
            val loop = (values["loop"] as? Boolean) ?: true
            val duck = (values["duck"] as? Boolean) ?: true
            val rStr = String.format(Locale.ROOT, "%.0f", range)
            val vStr = String.format(Locale.ROOT, "%.1f", volume)
            val rawSound = (values["sound"] as? String).orEmpty().trim()
            require(rawSound.isNotEmpty())
            val source = rawSound.substringBefore(':')
            val soundId = if (source == "file" || source == "server") {
                val path = requireNotNull(dev.epiphy.core.network.EpiphyAssetDistributionService.normalizeSafeRelPath(rawSound.substringAfter(':')))
                require(path.substringAfterLast('.', "").lowercase(Locale.ROOT) in setOf("wav", "ogg", "mp3", "flac"))
                "$source:$path"
            } else {
                requireNotNull(net.minecraft.resources.ResourceLocation.tryParse(rawSound)).toString()
            }
            val quotedSound = com.google.gson.JsonPrimitive(soundId).toString()
            val v7 = V7CanonicalExporter.exportStepJson(
                v7OnTarget,
                "play",
                mapOf(
                    "sound" to V7TypedValue.Text(soundId),
                    "falloff" to V7TypedValue.Text(falloff),
                    "range" to V7TypedValue.WorldLength(range),
                    "volume" to V7TypedValue.Scalar(volume),
                    "loop" to V7TypedValue.Flag(loop),
                    "duckVanillaMusic" to V7TypedValue.Flag(duck)
                )
            )
            val flat = """/epiphy audio at ~ ~ ~ $quotedSound $falloff range=$rStr volume=$vStr loop=$loop duck=$duck"""
            val kjs = """EpiphyAudio.at(pos.x, pos.y, pos.z, level, $quotedSound, { falloff: "$falloff", range: $rStr, volume: $vStr, loop: $loop, duckVanillaMusic: $duck });"""
            return StudioExportBundle(v7StepJson = v7, flatCommand = flat, kubeJsSnippet = kjs)
        }
    }

    fun init(forgeBus: IEventBus) {
        EpiphyConfigSectionRegistry.register(AudioConfigContributor)
        ControlPanelRegistry.registerSection(AudioPanelSectionContributor)
        ControlPanelRegistry.registerStudioTarget(AudioFieldStudioTarget)
        ControlPanelRegistry.registerDomainStatus(
            PanelDomainStatus(
                domainId = "audio.runtime",
                moduleId = "epiphy_audio",
                sortOrder = 40,
                titleKey = "epiphy_audio.panel.domainTitle",
                statusSupplier = {
                    val active = EpiphyAudioConfig.spatialAudioEnabled
                    PanelActionFeedback(
                        ok = active,
                        messageKey = if (active) "epiphy_audio.panel.domainActive" else "epiphy_audio.panel.domainPaused"
                    )
                }
            )
        )
        ControlPanelRegistry.registerModuleShortLabelKey("epiphy_audio", "epiphy_audio.panel.moduleShort")
        ControlPanelRegistry.registerHealthGroupLabelKey("audio", "epiphy_audio.panel.health.group.audio")
        ControlPanelRegistry.registerHealthCheckLabelKey("audio", "audio_handle_headroom", "epiphy_audio.panel.health.check.audioHandleHeadroom")
        ModLoadingContext.get().registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory::class.java) {
            ConfigScreenHandler.ConfigScreenFactory { _, parent ->
                EpiphyConfigScreen(parent, focusSectionId = "epiphy_audio")
            }
        }
        EpiphyBridgeRegistry.registerAccelerator(AcceleratorDomain.AUDIO_CLIENT_ACCESS, NativeAudioClientAccess.INSTANCE)
        EpiphyNetwork.registerS2CHandler(AudioConstants.SUBCHANNEL_S2C_FRAME) { _, payload ->
            AudioClientPlayerEngine.INSTANCE.onNetworkFrame(payload)
        }
        EpiphyAudioConfig.addSyncListener {
            if (!EpiphyAudioConfig.spatialAudioEnabled || !EpiphyAudioConfig.vanillaMusicDuckingEnabled) {
                net.minecraft.client.Minecraft.getInstance().execute {
                    NativeAudioClientAccess.INSTANCE.setVanillaMusicDucked(false)
                }
            }
        }
        forgeBus.addListener(::onClientTick)
        forgeBus.addListener(::onClientLoggingOut)
    }

    private fun onClientTick(event: TickEvent.ClientTickEvent) {
        if (event.phase == TickEvent.Phase.END) {
            AudioClientPlayerEngine.INSTANCE.onClientTick()
        }
    }

    private fun onClientLoggingOut(@Suppress("UNUSED_PARAMETER") event: ClientPlayerNetworkEvent.LoggingOut) {
        AudioClientPlayerEngine.INSTANCE.resetSession()
    }
}
