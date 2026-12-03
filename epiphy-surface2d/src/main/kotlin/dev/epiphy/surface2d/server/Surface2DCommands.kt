// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.server

import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import dev.epiphy.core.command.EpiphySubcommandRegistry
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.surface2d.common.Surface2DFrameEnvelope
import dev.epiphy.surface2d.common.SurfaceAction
import dev.epiphy.surface2d.common.TextOutlineMode
import dev.epiphy.surface2d.v7.Surface2DClientBridgeHooks
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.eventbus.api.IEventBus

/**
 * `/epiphy surface2d` 原生服务端指令集（全量通过 [BusMessages] 输出双语提示，零硬编码单语文案）。
 *
 * 工作机制：
 * - 通过 [EpiphySubcommandRegistry] 向 `/epiphy` 根指令零横向耦合注册；
 * - 在 `core-bus` 下由 `NativePermissionValve` 统一执行真实调用源核验与三态权限树（`surface2d.*`）控制；
 *   在 `core-lite` 下由核心注册表兜底核验真实 OP 身份，严禁依赖可被 `/execute as` 伪造的 `CommandSourceStack.hasPermission`。
 *
 * 已知边界：
 * - 本类严格位于双端安全的服务端包路径，零客户端渲染类引用；
 * - 玩家层级自助授权依赖 `core-bus` 权限阀开启对应 `surface2d` 作用域；`core-lite` 仅允许控制台与真实 OP 执行。
 */
object Surface2DCommands {

    private const val CMD_NAMESPACE = "epiphy_cmd"

    fun registerEvents(@Suppress("UNUSED_PARAMETER") forgeBus: IEventBus) {
        EpiphySubcommandRegistry.register(
            name = "surface2d",
            scope = "surface2d",
            summary = "epiphy_surface2d.cmd.summary",
            scopes = listOf(
                "surface2d" to "epiphy_surface2d.cmd.scope.root",
                "surface2d.push" to "epiphy_surface2d.cmd.scope.push",
                "surface2d.clear" to "epiphy_surface2d.cmd.scope.clear",
                "surface2d.status" to "epiphy_surface2d.cmd.scope.status"
            ),
            helpItems = listOf(
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy surface2d push <text>",
                    descKey = "epiphy_surface2d.cmd.help.push",
                    clickCommand = "/epiphy surface2d push ",
                    runDirectly = false,
                    scope = "surface2d.push"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy surface2d clear [namespace]",
                    descKey = "epiphy_surface2d.cmd.help.clear",
                    clickCommand = "/epiphy surface2d clear",
                    runDirectly = true,
                    scope = "surface2d.clear"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy surface2d status",
                    descKey = "epiphy_surface2d.cmd.help.status",
                    clickCommand = "/epiphy surface2d status",
                    runDirectly = true,
                    scope = "surface2d.status"
                )
            )
        ) { authorize ->
            buildSurface2DNode(authorize)
        }
    }

    private fun buildSurface2DNode(
        authorize: (CommandSourceStack, String) -> Boolean
    ): LiteralArgumentBuilder<CommandSourceStack> {
        return Commands.literal("surface2d")
            .then(
                Commands.literal("push")
                    .then(
                        Commands.argument("text", StringArgumentType.greedyString())
                            .executes { ctx ->
                                if (!authorize(ctx.source, "surface2d.push")) return@executes 0
                                executePush(ctx.source, StringArgumentType.getString(ctx, "text"))
                            }
                    )
            )
            .then(
                Commands.literal("clear")
                    .executes { ctx ->
                        if (!authorize(ctx.source, "surface2d.clear")) return@executes 0
                        executeClear(ctx.source, null)
                    }
                    .then(
                        Commands.argument("namespace", StringArgumentType.word())
                            .executes { ctx ->
                                if (!authorize(ctx.source, "surface2d.clear")) return@executes 0
                                executeClear(ctx.source, StringArgumentType.getString(ctx, "namespace"))
                            }
                    )
            )
            .then(
                Commands.literal("status")
                    .executes { ctx ->
                        if (!authorize(ctx.source, "surface2d.status")) return@executes 0
                        val s = Surface2DServerDispatcher.collectStats()
                        ctx.source.sendSuccess(
                            {
                                BusMessages.ui(
                                    "epiphy_surface2d.cmd.status",
                                    s["framesDispatched"] ?: 0,
                                    s["bytesDispatched"] ?: 0,
                                    s["activeWorldPlanes"] ?: 0,
                                    Surface2DBlockTracker.boundBlockIds().size,
                                    Surface2DBlockTracker.trackedInstanceCount()
                                )
                            },
                            false
                        )
                        1
                    }
            )
    }

    private fun executePush(source: CommandSourceStack, rawText: String): Int {
        val text = rawText.trim()
        if (text.isEmpty()) {
            source.sendFailure(BusMessages.ui("epiphy_surface2d.cmd.push.empty"))
            return 0
        }
        val env = Surface2DFrameEnvelope(
            action = SurfaceAction.PUSH,
            namespace = CMD_NAMESPACE,
            group = "cmd_banner",
            posPreset = "center",
            scale = 1.25f,
            title = text,
            colorRgb = 0x66EEFF,
            stayMs = 4000,
            fadeMs = 600,
            outlineMode = TextOutlineMode.GLOW
        )
        val player = source.entity as? ServerPlayer
        val delivered = if (player != null) {
            if (Surface2DServerDispatcher.sendToPlayer(player, env)) 1 else 0
        } else {
            Surface2DServerDispatcher.sendInDimension(source.level, env)
        }
        return if (delivered > 0) {
            source.sendSuccess({ BusMessages.ui("epiphy_surface2d.cmd.push.ok", delivered, text) }, false)
            delivered
        } else {
            source.sendFailure(BusMessages.ui("epiphy_surface2d.cmd.push.failed"))
            0
        }
    }

    private fun executeClear(source: CommandSourceStack, rawNamespace: String?): Int {
        val ns = rawNamespace?.trim().orEmpty()
        return if (ns.isEmpty()) {
            Surface2DServerDispatcher.clearAll()
            Surface2DClientBridgeHooks.clearAllLocal?.invoke()
            val env = Surface2DFrameEnvelope(
                action = SurfaceAction.CLEAR,
                namespace = "*",
                priority = 10
            )
            Surface2DServerDispatcher.sendInDimension(source.level, env)
            source.sendSuccess({ BusMessages.ui("epiphy_surface2d.cmd.clear.all") }, false)
            1
        } else {
            Surface2DServerDispatcher.clearByOwnerNamespace(ns)
            val env = Surface2DFrameEnvelope(
                action = SurfaceAction.CLEAR,
                namespace = ns,
                priority = 10
            )
            val sent = Surface2DServerDispatcher.sendInDimension(source.level, env)
            source.sendSuccess({ BusMessages.ui("epiphy_surface2d.cmd.clear.ns", ns, sent) }, false)
            1
        }
    }
}
