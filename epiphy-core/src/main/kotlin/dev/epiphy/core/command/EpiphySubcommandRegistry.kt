// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.command

import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.suggestion.SuggestionProvider
import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.v7.V7FlatSpecParser
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.event.RegisterCommandsEvent
import net.minecraftforge.eventbus.api.IEventBus
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 面向独立功能模块的 `/epiphy <subcommand>` 零横向耦合子指令注册表（归属 `epiphy-core`）。
 *
 * 工作机制：
 * 1. 同级功能模块（如 `epiphy-audio`、`epiphy-surface2d`）在初始化时通过 [register] 声明自身子指令节点工厂与权限作用域，
 *    无需编译期依赖 `epiphy-bus`；
 * 2. 在 `core-bus` 受控模式下，由 `epiphy-bus` 的 `NativePermissionValve` 统一消费本注册表，将子指令挂载至 `/epiphy` 根指令树，
 *    并绑定真实调用源核验、三态权限树（`grant|revoke|inherit`）与 `/epiphy help` 聚合披露；
 * 3. 在 `core-lite` 极简底座下，由本注册表的 [registerCoreLiteFallback] 兜底挂载，并直接核验真实玩家 OP 身份与服务端控制台，
 *    不信任可被 `/execute as <op>` 伪造的 `CommandSourceStack.hasPermission`。
 *
 * 已知边界：
 * - `core-lite` 兜底路径不提供三态细粒度权限树或撤销墓碑，仅区分服务端控制台与真实 OP 玩家。
 */
object EpiphySubcommandRegistry {

    data class CommandHelpItem(
        val syntax: String,
        val descKey: String,
        val clickCommand: String,
        val runDirectly: Boolean = false,
        val scope: String = ""
    )

    data class SubcommandEntry(
        val name: String,
        val scope: String,
        val summary: String,
        val scopes: List<Pair<String, String>> = emptyList(),
        val helpLines: List<String> = emptyList(),
        val helpItems: List<CommandHelpItem> = emptyList(),
        val aliases: List<String> = emptyList(),
        val paramGuides: List<Pair<String, String>> = emptyList(),
        val nodeBuilder: (authorize: (CommandSourceStack, String) -> Boolean) -> LiteralArgumentBuilder<CommandSourceStack>
    )

    private val entries = CopyOnWriteArrayList<SubcommandEntry>()

    @Volatile
    private var fallbackRegistered: Boolean = false

    fun register(
        name: String,
        scope: String,
        summary: String,
        scopes: List<Pair<String, String>> = emptyList(),
        helpLines: List<String> = emptyList(),
        helpItems: List<CommandHelpItem> = emptyList(),
        aliases: List<String> = emptyList(),
        paramGuides: List<Pair<String, String>> = emptyList(),
        nodeBuilder: (authorize: (CommandSourceStack, String) -> Boolean) -> LiteralArgumentBuilder<CommandSourceStack>
    ) {
        val cleanName = name.trim().lowercase()
        val cleanScope = scope.trim().lowercase()
        require(cleanName.isNotEmpty() && cleanScope.isNotEmpty()) { "Subcommand name and scope must not be blank" }
        val cleanAliases = aliases.map { it.trim().lowercase() }.filter { it.isNotEmpty() && it != cleanName }.distinct()
        entries.removeIf { it.name == cleanName }
        entries.add(SubcommandEntry(cleanName, cleanScope, summary, scopes, helpLines, helpItems, cleanAliases, paramGuides, nodeBuilder))
    }

    /**
     * 基于 [V7FlatSpecParser.Schema] 的通用 Brigadier 实时上下文 Tab 补全构建器（供全仓功能模块共享，禁止各自重复造轮子）。
     */
    fun suggestFlatSpec(
        schema: V7FlatSpecParser.Schema,
        dynamicCandidates: (() -> List<String>)? = null
    ): SuggestionProvider<CommandSourceStack> = SuggestionProvider { _, builder ->
        val dyn = dynamicCandidates?.invoke()
        for (cand in V7FlatSpecParser.suggestCompletions(builder.remaining, schema, dyn)) {
            builder.suggest(cand)
        }
        builder.buildFuture()
    }

    fun snapshotEntries(): List<SubcommandEntry> = entries.toList()

    fun registerCoreLiteFallback(forgeBus: IEventBus) {
        if (fallbackRegistered) return
        fallbackRegistered = true
        forgeBus.addListener(::onRegisterCommands)
    }

    private fun onRegisterCommands(event: RegisterCommandsEvent) {
        val mode = ControlBusHolder.currentOrNull()?.mode
        if (mode == BusOperatingMode.GOVERNED_CORE_BUS || mode == BusOperatingMode.FAULT_QUARANTINED) {
            return
        }
        if (entries.isEmpty()) return
        var root = Commands.literal("epiphy")
        for (entry in entries) {
            val built = entry.nodeBuilder { src, _ -> isTrustedDirectAdmin(src) }
            built.requires { src -> isTrustedDirectAdmin(src) }
            root = root.then(built)
            for (alias in entry.aliases) {
                val aliasBuilt = entry.nodeBuilder { src, _ -> isTrustedDirectAdmin(src) }
                val aliasNode = Commands.literal(alias)
                    .requires { src -> isTrustedDirectAdmin(src) }
                if (aliasBuilt.command != null) {
                    aliasNode.executes(aliasBuilt.command)
                }
                for (child in aliasBuilt.arguments) {
                    aliasNode.then(child)
                }
                root = root.then(aliasNode)
            }
        }
        event.dispatcher.register(root)
    }

    internal fun isTrustedDirectAdmin(source: CommandSourceStack): Boolean {
        val raw = source.source
        if (raw is net.minecraft.world.level.BaseCommandBlock) {
            return false
        }
        val ent = source.entity
        if (ent == null) {
            val isServerOrRcon = raw === source.server || raw is net.minecraft.server.rcon.RconConsoleSource
            return isServerOrRcon && source.hasPermission(2)
        }
        val sp = ent as? ServerPlayer ?: return false
        if (raw !== sp && raw !== source.server) {
            return false
        }
        val srv = source.server
        return sp.hasPermissions(2) || srv.playerList.isOp(sp.gameProfile)
    }
}
