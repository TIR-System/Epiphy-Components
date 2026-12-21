// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.command

import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.debug.HealthCheckItem
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.core.network.EpiphyNetwork
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.SharedSuggestionProvider
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import java.util.Locale

/**
 * 归属 `epiphy-core` 的 `/epiphy debug` 自洽诊断子指令（通过 [EpiphySubcommandRegistry] 统一挂载）。
 *
 * 已知边界：
 * - 在 `core-bus` 下由 `NativePermissionValve` 执行细粒度三态作用域（`debug.status` / `debug.checks` / `debug.action`）授权；
 * - 在 `core-lite` 下由 [EpiphySubcommandRegistry] 按真实玩家 OP / 服务端控制台直通授权，保持无 Bus 时的诊断自洽。
 */
object EpiphyDebugSubcommand {

    fun register() {
        EpiphySubcommandRegistry.register(
            name = "debug",
            scope = "debug",
            summary = "epiphy.help.debug.summary",
            scopes = listOf(
                "debug" to "epiphy.help.debug.scope.root",
                "debug.status" to "epiphy.help.debug.scope.status",
                "debug.checks" to "epiphy.help.debug.scope.checks",
                "debug.action" to "epiphy.help.debug.scope.action"
            ),
            helpItems = listOf(
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy debug status",
                    descKey = "epiphy.help.debug.cmd.status",
                    clickCommand = "/epiphy debug status",
                    runDirectly = true,
                    scope = "debug.status"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy debug checks",
                    descKey = "epiphy.help.debug.cmd.checks",
                    clickCommand = "/epiphy debug checks",
                    runDirectly = true,
                    scope = "debug.checks"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy debug module <id>",
                    descKey = "epiphy.help.debug.cmd.module",
                    clickCommand = "/epiphy debug module ",
                    runDirectly = false,
                    scope = "debug.status"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy debug action <provider> <action>",
                    descKey = "epiphy.help.debug.cmd.action",
                    clickCommand = "/epiphy debug action ",
                    runDirectly = false,
                    scope = "debug.action"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy debug log <module|*> <on|off>",
                    descKey = "epiphy.help.debug.cmd.log",
                    clickCommand = "/epiphy debug log * on",
                    runDirectly = false,
                    scope = "debug.action"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy debug renderperf <on|off|dump|reset> [players]",
                    descKey = "epiphy.help.debug.cmd.renderperf",
                    clickCommand = "/epiphy debug renderperf dump",
                    runDirectly = false,
                    scope = "debug.action"
                )
            ),
            nodeBuilder = ::buildDebugNode
        )
    }

    private fun buildDebugNode(
        authorize: (CommandSourceStack, String) -> Boolean
    ): LiteralArgumentBuilder<CommandSourceStack> {
        fun sendStatus(source: CommandSourceStack): Int {
            if (!authorize(source, "debug.status")) return 0
            EpiphyRuntime.ensureInitialized()
            val busMode = ControlBusHolder.currentOrNull()?.mode?.name ?: "UNINITIALIZED"
            val summaries = EpiphyRuntime.debugHub.collectSummaries()
            BusMessages.send(source, "epiphy.debug.status_header", busMode, summaries.size)
            for ((pid, summary) in summaries) {
                source.sendSuccess({ Component.literal("§6  ▸ §f$pid§7: $summary") }, false)
            }
            return 1
        }

        return Commands.literal("debug")
            .executes { ctx -> sendStatus(ctx.source) }
            .then(Commands.literal("status").executes { ctx -> sendStatus(ctx.source) })
            .then(
                Commands.literal("checks")
                    .executes { ctx ->
                        if (!authorize(ctx.source, "debug.checks")) return@executes 0
                        val checks = EpiphyRuntime.debugHub.collectAllHealthChecks()
                        sendHealthChecks(ctx.source, checks)
                    }
            )
            .then(
                Commands.literal("module")
                    .then(
                        Commands.argument("moduleId", StringArgumentType.word())
                            .suggests { _, builder ->
                                SharedSuggestionProvider.suggest(EpiphyRuntime.debugHub.listProviderIds(), builder)
                            }
                            .executes { ctx ->
                                if (!authorize(ctx.source, "debug.status")) return@executes 0
                                val modId = StringArgumentType.getString(ctx, "moduleId").trim().lowercase(Locale.ROOT)
                                val p = EpiphyRuntime.debugHub.getProvider(modId)
                                if (p == null) {
                                    BusMessages.send(
                                        ctx.source,
                                        "epiphy.debug.provider_not_found",
                                        modId,
                                        EpiphyRuntime.debugHub.listProviderIds()
                                    )
                                    return@executes 0
                                }
                                ctx.source.sendSuccess({ Component.literal("§b[Epiphy Debug // ${p.label}] §7${p.summary()}") }, false)
                                for (line in p.detailLines()) {
                                    ctx.source.sendSuccess({ Component.literal("§7  $line") }, false)
                                }
                                1
                            }
                    )
            )
            .then(
                Commands.literal("log")
                    .then(
                        Commands.argument("target", StringArgumentType.word())
                            .suggests { _, builder ->
                                val targets = listOf("*") + EpiphyRuntime.debugHub.listProviderIds()
                                SharedSuggestionProvider.suggest(targets, builder)
                            }
                            .then(
                                Commands.argument("state", StringArgumentType.word())
                                    .suggests { _, builder ->
                                        SharedSuggestionProvider.suggest(listOf("on", "off"), builder)
                                    }
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "debug.action")) return@executes 0
                                        val target = StringArgumentType.getString(ctx, "target").trim()
                                        val on = StringArgumentType.getString(ctx, "state").equals("on", ignoreCase = true)
                                        EpiphyRuntime.logEngine.setModuleDebug(target, on)
                                        BusMessages.send(
                                            ctx.source,
                                            "epiphy.debug.log_toggled",
                                            target,
                                            if (on) "ON" else "OFF"
                                        )
                                        1
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("action")
                    .then(
                        Commands.argument("moduleId", StringArgumentType.word())
                            .suggests { _, builder ->
                                SharedSuggestionProvider.suggest(EpiphyRuntime.debugHub.listProviderIds(), builder)
                            }
                            .then(
                                Commands.argument("actionName", StringArgumentType.word())
                                    .suggests { _, builder ->
                                        SharedSuggestionProvider.suggest(listOf("clear", "reset", "dump"), builder)
                                    }
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "debug.action")) return@executes 0
                                        val modId = StringArgumentType.getString(ctx, "moduleId").trim().lowercase(Locale.ROOT)
                                        val act = StringArgumentType.getString(ctx, "actionName").trim().lowercase(Locale.ROOT)
                                        val p = EpiphyRuntime.debugHub.getProvider(modId)
                                        if (p == null) {
                                            BusMessages.send(
                                                ctx.source,
                                                "epiphy.debug.provider_not_found",
                                                modId,
                                                EpiphyRuntime.debugHub.listProviderIds()
                                            )
                                            return@executes 0
                                        }
                                        val reply = p.invokeAction(act)
                                            ?: BusMessages.textForSource(ctx.source, "epiphy.debug.action_unregistered")
                                        ctx.source.sendSuccess({ Component.literal("§a[Epiphy Debug] $modId/$act -> $reply") }, false)
                                        1
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("renderperf")
                    .then(
                        Commands.argument("op", StringArgumentType.word())
                            .suggests { _, builder ->
                                SharedSuggestionProvider.suggest(listOf("on", "off", "dump", "reset"), builder)
                            }
                            .executes { ctx ->
                                if (!authorize(ctx.source, "debug.action")) return@executes 0
                                val op = StringArgumentType.getString(ctx, "op").trim().lowercase(Locale.ROOT)
                                val sp = ctx.source.entity as? ServerPlayer
                                val targets = if (sp != null) listOf(sp) else ctx.source.server.playerList.players
                                dispatchRenderPerfCmd(ctx.source, op, targets)
                            }
                            .then(
                                Commands.argument("targets", EntityArgument.players())
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "debug.action")) return@executes 0
                                        val op = StringArgumentType.getString(ctx, "op").trim().lowercase(Locale.ROOT)
                                        dispatchRenderPerfCmd(ctx.source, op, EntityArgument.getPlayers(ctx, "targets"))
                                    }
                            )
                    )
            )
    }

    private fun sendHealthChecks(source: CommandSourceStack, checks: List<HealthCheckItem>): Int {
        val failed = checks.count { !it.ok }
        val failStr = if (failed == 0) "§a0" else "§c$failed"
        BusMessages.send(source, "epiphy.debug.health_header", checks.size, failStr)
        for (c in checks) {
            val icon = if (c.ok) "§a✔" else "§c✘"
            source.sendSuccess({ Component.literal("  $icon §f[${c.providerId}/${c.checkName}] §7${c.detail}") }, false)
        }
        return if (failed == 0) 1 else 0
    }

    private fun dispatchRenderPerfCmd(
        source: CommandSourceStack,
        op: String,
        targets: Collection<ServerPlayer>
    ): Int {
        if (op !in setOf("on", "off", "dump", "reset")) {
            BusMessages.send(source, "epiphy.debug.renderperf_invalid", op)
            return 0
        }
        val payload = op.toByteArray(Charsets.UTF_8)
        var sent = 0
        for (p in targets) {
            if (EpiphyNetwork.sendToPlayer(p, "core/renderperf_cmd", payload)) {
                sent++
            }
        }
        BusMessages.send(source, "epiphy.debug.renderperf_sent", op, sent)
        return sent
    }
}
