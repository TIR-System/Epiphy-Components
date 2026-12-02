// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.server

import com.mojang.brigadier.arguments.FloatArgumentType
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import dev.epiphy.audio.common.AudioAnchor
import dev.epiphy.audio.common.AudioConstants
import dev.epiphy.core.i18n.BusMessages
import net.minecraft.commands.Commands
import net.minecraftforge.event.RegisterCommandsEvent
import net.minecraftforge.eventbus.api.IEventBus

/**
 * `/epiphy audio` 原生服务端指令集（全量通过 [BusMessages] 输出双语提示，零硬编码单语文案）。
 *
 * 已知边界：
 * - 指令默认要求权限等级 `>= 2`（服主/OP）；玩家自助分级授权后续可由 `epiphy-bus` 权限阀挂接。
 */
object AudioCommands {

    fun registerEvents(forgeBus: IEventBus) {
        forgeBus.addListener(::onRegisterCommands)
    }

    private fun onRegisterCommands(event: RegisterCommandsEvent) {
        event.dispatcher.register(
            Commands.literal("epiphy")
                .then(
                    Commands.literal("audio")
                        .requires { it.hasPermission(2) }
                        .then(
                            Commands.literal("play")
                                .then(
                                    Commands.argument("soundId", StringArgumentType.string())
                                        .executes { ctx ->
                                            executePlay(
                                                ctx.source,
                                                StringArgumentType.getString(ctx, "soundId"),
                                                AudioConstants.DEFAULT_RANGE
                                            )
                                        }
                                        .then(
                                            Commands.argument("range", FloatArgumentType.floatArg(AudioConstants.MIN_RANGE, AudioConstants.MAX_RANGE))
                                                .executes { ctx ->
                                                    executePlay(
                                                        ctx.source,
                                                        StringArgumentType.getString(ctx, "soundId"),
                                                        FloatArgumentType.getFloat(ctx, "range")
                                                    )
                                                }
                                        )
                                )
                        )
                        .then(
                            Commands.literal("stop")
                                .executes { ctx ->
                                    val stopped = AudioServerScheduler.stopAll()
                                    ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.stop.ok", stopped) }, false)
                                    stopped
                                }
                                .then(
                                    Commands.argument("handleId", IntegerArgumentType.integer(1))
                                        .executes { ctx ->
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
                )
        )
    }

    private fun executePlay(source: net.minecraft.commands.CommandSourceStack, soundId: String, range: Float): Int {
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
