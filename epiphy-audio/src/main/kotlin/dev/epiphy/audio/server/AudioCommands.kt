// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.server

import com.mojang.brigadier.arguments.FloatArgumentType
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import dev.epiphy.audio.common.AudioAnchor
import dev.epiphy.audio.common.AudioConstants
import dev.epiphy.core.command.EpiphySubcommandRegistry
import dev.epiphy.core.i18n.BusMessages
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.ResourceLocationArgument
import net.minecraft.commands.synchronization.SuggestionProviders
import net.minecraftforge.eventbus.api.IEventBus

/**
 * `/epiphy audio` 原生服务端指令集（全量通过 [BusMessages] 输出双语提示，零硬编码单语文案）。
 *
 * 工作机制：
 * - 通过 [EpiphySubcommandRegistry] 向 `/epiphy` 根指令零横向耦合注册；
 * - 在 `core-bus` 下由 `NativePermissionValve` 统一执行真实调用源核验与三态权限树（`audio.*`）控制；
 *   在 `core-lite` 下由核心注册表兜底核验真实 OP 身份，严禁依赖可被 `/execute as` 伪造的 `CommandSourceStack.hasPermission`。
 *
 * 已知边界：
 * - 玩家层级自助授权依赖 `core-bus` 权限阀开启对应 `audio` 作用域；`core-lite` 仅允许控制台与真实 OP 执行。
 */
object AudioCommands {

    fun registerEvents(@Suppress("UNUSED_PARAMETER") forgeBus: IEventBus) {
        EpiphySubcommandRegistry.register(
            name = "audio",
            scope = "audio",
            summary = "epiphy_audio.cmd.summary",
            scopes = listOf(
                "audio" to "epiphy_audio.cmd.scope.root",
                "audio.play" to "epiphy_audio.cmd.scope.play",
                "audio.stop" to "epiphy_audio.cmd.scope.stop",
                "audio.status" to "epiphy_audio.cmd.scope.status"
            ),
            helpItems = listOf(
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy audio play <soundId> [range]",
                    descKey = "epiphy_audio.cmd.help.play",
                    clickCommand = "/epiphy audio play ",
                    runDirectly = false,
                    scope = "audio.play"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy audio stop [handleId]",
                    descKey = "epiphy_audio.cmd.help.stop",
                    clickCommand = "/epiphy audio stop ",
                    runDirectly = false,
                    scope = "audio.stop"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy audio list",
                    descKey = "epiphy_audio.cmd.help.list",
                    clickCommand = "/epiphy audio list",
                    runDirectly = true,
                    scope = "audio.status"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy audio status",
                    descKey = "epiphy_audio.cmd.help.status",
                    clickCommand = "/epiphy audio status",
                    runDirectly = true,
                    scope = "audio.status"
                )
            )
        ) { authorize ->
            buildAudioNode(authorize)
        }
    }

    private fun buildAudioNode(
        authorize: (CommandSourceStack, String) -> Boolean
    ): LiteralArgumentBuilder<CommandSourceStack> {
        return Commands.literal("audio")
            .then(
                Commands.literal("play")
                    .then(
                        Commands.argument("soundId", ResourceLocationArgument.id())
                            .suggests(SuggestionProviders.AVAILABLE_SOUNDS)
                            .executes { ctx ->
                                if (!authorize(ctx.source, "audio.play")) return@executes 0
                                executePlay(
                                    ctx.source,
                                    ResourceLocationArgument.getId(ctx, "soundId").toString(),
                                    AudioConstants.DEFAULT_RANGE
                                )
                            }
                            .then(
                                Commands.argument("range", FloatArgumentType.floatArg(AudioConstants.MIN_RANGE, AudioConstants.MAX_RANGE))
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "audio.play")) return@executes 0
                                        executePlay(
                                            ctx.source,
                                            ResourceLocationArgument.getId(ctx, "soundId").toString(),
                                            FloatArgumentType.getFloat(ctx, "range")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("stop")
                    .executes { ctx ->
                        if (!authorize(ctx.source, "audio.stop")) return@executes 0
                        val stopped = AudioServerScheduler.stopAll()
                        ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.stop.ok", stopped) }, false)
                        stopped
                    }
                    .then(
                        Commands.argument("handleId", IntegerArgumentType.integer(1))
                            .executes { ctx ->
                                if (!authorize(ctx.source, "audio.stop")) return@executes 0
                                val id = IntegerArgumentType.getInteger(ctx, "handleId")
                                val ok = AudioServerScheduler.stopById(id)
                                val count = if (ok) 1 else 0
                                ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.stop.ok", count) }, false)
                                count
                            }
                    )
            )
            .then(
                Commands.literal("list")
                    .executes { ctx ->
                        if (!authorize(ctx.source, "audio.status")) return@executes 0
                        val list = AudioServerScheduler.snapshotHandleSummaries()
                        if (list.isEmpty()) {
                            ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.list.empty") }, false)
                        } else {
                            ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.list.header", list.size) }, false)
                            for (line in list.take(20)) {
                                ctx.source.sendSuccess({ net.minecraft.network.chat.Component.literal(" - $line") }, false)
                            }
                        }
                        list.size
                    }
            )
            .then(
                Commands.literal("status")
                    .executes { ctx ->
                        if (!authorize(ctx.source, "audio.status")) return@executes 0
                        val s = AudioServerScheduler.collectStats()
                        ctx.source.sendSuccess(
                            {
                                BusMessages.ui(
                                    "epiphy_audio.cmd.status",
                                    s["activeHandles"] ?: 0,
                                    s["blockBindings"] ?: 0,
                                    s["framesSent"] ?: 0,
                                    s["bytesSent"] ?: 0
                                )
                            },
                            false
                        )
                        1
                    }
            )
    }

    private fun executePlay(source: CommandSourceStack, soundId: String, range: Float): Int {
        val pos = source.position
        val dim = source.level.dimension().location().toString()
        val id = AudioServerScheduler.play(
            AudioServerScheduler.AudioPlayRequest(
                soundId = soundId,
                anchor = AudioAnchor.FixedPos(dim, pos.x, pos.y, pos.z),
                audience = AudioServerScheduler.AudienceMode.NEAR,
                range = range
            )
        )
        return if (id > 0) {
            source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.play.ok", id, soundId) }, false)
            1
        } else {
            source.sendFailure(BusMessages.ui("epiphy_audio.cmd.play.failed", soundId))
            0
        }
    }
}
