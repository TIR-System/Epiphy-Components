// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.server

import com.mojang.brigadier.arguments.FloatArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import dev.epiphy.core.command.EpiphySubcommandRegistry
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.fx3d.common.Fx3DShapeKind
import dev.epiphy.fx3d.common.Fx3DWorldAction
import dev.epiphy.fx3d.common.Fx3DWorldEnvelope
import dev.epiphy.fx3d.common.Fx3DWorldLifeMode
import dev.epiphy.fx3d.common.Fx3DWorldShapeSpec
import dev.epiphy.fx3d.v7.Fx3DClientBridgeHooks
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.SharedSuggestionProvider
import net.minecraftforge.eventbus.api.IEventBus
import java.util.Locale

/**
 * `/epiphy fx3d` 原生服务端指令集（全量通过 [BusMessages] 输出双语提示，零硬编码单语文案）。
 *
 * 工作机制：
 * - 通过 [EpiphySubcommandRegistry] 向 `/epiphy` 根指令零横向耦合注册；
 * - 在 `core-bus` 下由 `NativePermissionValve` 统一执行真实调用源核验与三态权限树（`fx3d.*`）控制；
 *   在 `core-lite` 下由核心注册表兜底核验真实 OP 身份，严禁依赖可被 `/execute as` 伪造的 `CommandSourceStack.hasPermission`。
 *
 * 已知边界：
 * - 本类严格位于双端安全的服务端包路径，零客户端渲染类引用；
 * - 玩家层级自助授权依赖 `core-bus` 权限阀开启对应 `fx3d` 作用域；`core-lite` 仅允许控制台与真实 OP 执行。
 */
object Fx3DCommands {

    private const val CMD_NAMESPACE = "epiphy_cmd"
    private const val DEFAULT_RADIUS = 2.0f
    private val SHAPE_SUGGESTIONS = Fx3DShapeKind.entries.map { it.wireName }

    fun registerEvents(@Suppress("UNUSED_PARAMETER") forgeBus: IEventBus) {
        EpiphySubcommandRegistry.register(
            name = "fx3d",
            scope = "fx3d",
            summary = "epiphy_fx3d.cmd.summary",
            scopes = listOf(
                "fx3d" to "epiphy_fx3d.cmd.scope.root",
                "fx3d.emit" to "epiphy_fx3d.cmd.scope.emit",
                "fx3d.clear" to "epiphy_fx3d.cmd.scope.clear",
                "fx3d.status" to "epiphy_fx3d.cmd.scope.status"
            ),
            helpItems = listOf(
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy fx3d emit <shape> [radius]",
                    descKey = "epiphy_fx3d.cmd.help.emit",
                    clickCommand = "/epiphy fx3d emit ring 2.5",
                    runDirectly = false,
                    scope = "fx3d.emit"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy fx3d clear [namespace]",
                    descKey = "epiphy_fx3d.cmd.help.clear",
                    clickCommand = "/epiphy fx3d clear",
                    runDirectly = true,
                    scope = "fx3d.clear"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy fx3d status",
                    descKey = "epiphy_fx3d.cmd.help.status",
                    clickCommand = "/epiphy fx3d status",
                    runDirectly = true,
                    scope = "fx3d.status"
                )
            )
        ) { authorize ->
            buildFx3DNode(authorize)
        }
    }

    private fun buildFx3DNode(
        authorize: (CommandSourceStack, String) -> Boolean
    ): LiteralArgumentBuilder<CommandSourceStack> {
        return Commands.literal("fx3d")
            .then(
                Commands.literal("emit")
                    .then(
                        Commands.argument("shape", StringArgumentType.word())
                            .suggests { _, builder -> SharedSuggestionProvider.suggest(SHAPE_SUGGESTIONS, builder) }
                            .executes { ctx ->
                                if (!authorize(ctx.source, "fx3d.emit")) return@executes 0
                                executeEmit(ctx.source, StringArgumentType.getString(ctx, "shape"), DEFAULT_RADIUS)
                            }
                            .then(
                                Commands.argument("radius", FloatArgumentType.floatArg(0.5f, 32.0f))
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "fx3d.emit")) return@executes 0
                                        executeEmit(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "shape"),
                                            FloatArgumentType.getFloat(ctx, "radius")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("clear")
                    .executes { ctx ->
                        if (!authorize(ctx.source, "fx3d.clear")) return@executes 0
                        executeClear(ctx.source, null)
                    }
                    .then(
                        Commands.argument("namespace", StringArgumentType.word())
                            .executes { ctx ->
                                if (!authorize(ctx.source, "fx3d.clear")) return@executes 0
                                executeClear(ctx.source, StringArgumentType.getString(ctx, "namespace"))
                            }
                    )
            )
            .then(
                Commands.literal("status")
                    .executes { ctx ->
                        if (!authorize(ctx.source, "fx3d.status")) return@executes 0
                        val s = Fx3DWorldServerDispatcher.collectStats()
                        ctx.source.sendSuccess(
                            {
                                BusMessages.ui(
                                    "epiphy_fx3d.cmd.status",
                                    s["framesDispatched"] ?: 0,
                                    s["bytesDispatched"] ?: 0,
                                    s["activePersistentEffects"] ?: 0
                                )
                            },
                            false
                        )
                        1
                    }
            )
    }

    private fun executeEmit(source: CommandSourceStack, rawShape: String, radius: Float): Int {
        val normalized = rawShape.trim().lowercase(Locale.ROOT)
        val kind = Fx3DShapeKind.fromWire(normalized)
        if (normalized.isEmpty() || kind == null) {
            source.sendFailure(BusMessages.ui("epiphy_fx3d.cmd.emit.invalid_shape", rawShape, SHAPE_SUGGESTIONS.joinToString(", ")))
            return 0
        }
        val pos = source.position
        val dim = source.level.dimension().location().toString()
        val height = when (kind) {
            Fx3DShapeKind.BEAM -> (radius * 2.5f).coerceIn(2.0f, 24.0f)
            Fx3DShapeKind.HELIX -> (radius * 1.8f).coerceIn(1.5f, 16.0f)
            else -> (radius * 0.25f).coerceIn(0.2f, 4.0f)
        }
        val env = Fx3DWorldEnvelope(
            action = Fx3DWorldAction.PUSH,
            namespace = CMD_NAMESPACE,
            group = "cmd_fx",
            dimension = dim,
            hasWorldPos = true,
            worldX = pos.x,
            worldY = pos.y + 0.8,
            worldZ = pos.z,
            lifeMode = Fx3DWorldLifeMode.TIMED,
            stayMs = 4500,
            fadeInMs = 200,
            fadeOutMs = 500,
            shapes = listOf(
                Fx3DWorldShapeSpec(
                    id = "cmd_${kind.wireName}",
                    kind = kind,
                    radius = radius,
                    height = height,
                    colorRgb = 0x70E6FF,
                    alpha = 0.88f
                )
            )
        )
        val delivered = Fx3DWorldServerDispatcher.sendNear(source.level, pos.x, pos.y + 0.8, pos.z, 96.0, env)
        return if (delivered > 0) {
            source.sendSuccess({ BusMessages.ui("epiphy_fx3d.cmd.emit.ok", kind.wireName, String.format(Locale.ROOT, "%.1f", radius), delivered) }, false)
            delivered
        } else {
            source.sendFailure(BusMessages.ui("epiphy_fx3d.cmd.emit.failed", kind.wireName))
            0
        }
    }

    private fun executeClear(source: CommandSourceStack, rawNamespace: String?): Int {
        val ns = rawNamespace?.trim().orEmpty()
        return if (ns.isEmpty()) {
            Fx3DWorldServerDispatcher.clearAll()
            Fx3DClientBridgeHooks.clearAllLocal?.invoke()
            val env = Fx3DWorldEnvelope(
                action = Fx3DWorldAction.CLEAR,
                namespace = "*",
                priority = 10
            )
            Fx3DWorldServerDispatcher.sendInDimension(source.level, env)
            source.sendSuccess({ BusMessages.ui("epiphy_fx3d.cmd.clear.all") }, false)
            1
        } else {
            Fx3DWorldServerDispatcher.clearByOwnerNamespace(ns)
            val env = Fx3DWorldEnvelope(
                action = Fx3DWorldAction.CLEAR,
                namespace = ns,
                priority = 10
            )
            val sent = Fx3DWorldServerDispatcher.sendInDimension(source.level, env)
            source.sendSuccess({ BusMessages.ui("epiphy_fx3d.cmd.clear.ns", ns, sent) }, false)
            1
        }
    }
}
