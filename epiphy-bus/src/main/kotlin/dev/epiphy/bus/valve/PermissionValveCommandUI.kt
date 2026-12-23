// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus.valve

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.core.util.runCatchingNonFatal
import net.minecraft.commands.CommandBuildContext
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer

/**
 * `/epiphy` 根指令树、交互式 `help` 渲染与 `/epiphy auth` 子命令装配适配器（从 [NativePermissionValve] 拆出的命令表示层）。
 *
 * 已知边界：
 * - 所有权限裁决与策略持久化仍完全委托给 [NativePermissionValve] 与 [PermissionValveStore]，本类不自行持有状态或绕过鉴权；
 * - 交互式可点击帮助行仅在 [NativePermissionValve.isDirectHelpExecutionSafe] 放行只读安全子动词时使用 `RUN_COMMAND`，其余一律降级为 `SUGGEST_COMMAND`。
 */
internal object PermissionValveCommandUI {

    private fun resolveLocalizedOrRaw(source: CommandSourceStack, keyOrLiteral: String): String {
        val raw = keyOrLiteral.trim()
        if (raw.isEmpty()) return ""
        return BusMessages.textForSource(source, raw)
    }

    private fun buildInteractiveModuleRow(
        source: CommandSourceStack,
        moduleName: String,
        prefixLine: String,
        summaryText: String,
        policy: NativePermissionValve.PermissionPolicy,
        scopeCount: Int
    ): Component {
        val hoverText = buildString {
            append(BusMessages.textForSource(source, "epiphy_bus.help.hover.module_title", moduleName))
            append('\n')
            append(BusMessages.textForSource(source, "epiphy_bus.help.hover.module_summary", summaryText))
            append('\n')
            append(BusMessages.textForSource(source, "epiphy_bus.help.hover.module_policy", policy.localizedLabel(source)))
            append('\n')
            append(BusMessages.textForSource(source, "epiphy_bus.help.hover.module_scopes", scopeCount))
            append('\n')
            append(BusMessages.textForSource(source, "epiphy_bus.help.hover.click_open"))
        }
        val style = net.minecraft.network.chat.Style.EMPTY
            .withClickEvent(
                net.minecraft.network.chat.ClickEvent(
                    net.minecraft.network.chat.ClickEvent.Action.RUN_COMMAND,
                    "/${NativePermissionValve.ROOT_LITERAL} help $moduleName"
                )
            )
            .withHoverEvent(
                net.minecraft.network.chat.HoverEvent(
                    net.minecraft.network.chat.HoverEvent.Action.SHOW_TEXT,
                    Component.literal(hoverText)
                )
            )
        val badge = BusMessages.textForSource(source, "epiphy_bus.help.click_detail_badge")
        return Component.literal(prefixLine)
            .append(Component.literal(badge))
            .withStyle(style)
    }

    private fun buildInteractiveHelpCommandRow(
        source: CommandSourceStack,
        item: dev.epiphy.core.command.EpiphySubcommandRegistry.CommandHelpItem
    ): Component {
        val descText = resolveLocalizedOrRaw(source, item.descKey)
        val allowDirectRun = NativePermissionValve.isDirectHelpExecutionSafe(item)
        val actionHint = BusMessages.textForSource(
            source,
            if (allowDirectRun) "epiphy_bus.help.hover.cmd_run" else "epiphy_bus.help.hover.cmd_suggest"
        )
        val hoverText = buildString {
            append("§f").append(item.syntax)
            if (descText.isNotEmpty()) {
                append('\n').append(BusMessages.textForSource(source, "epiphy_bus.help.hover.cmd_desc", descText))
            }
            if (item.scope.isNotBlank()) {
                append('\n').append(BusMessages.textForSource(source, "epiphy_bus.help.hover.cmd_scope", item.scope))
            }
            append('\n').append(actionHint)
        }
        val clickAction = if (allowDirectRun) {
            net.minecraft.network.chat.ClickEvent.Action.RUN_COMMAND
        } else {
            net.minecraft.network.chat.ClickEvent.Action.SUGGEST_COMMAND
        }
        val style = net.minecraft.network.chat.Style.EMPTY
            .withClickEvent(net.minecraft.network.chat.ClickEvent(clickAction, item.clickCommand))
            .withHoverEvent(
                net.minecraft.network.chat.HoverEvent(
                    net.minecraft.network.chat.HoverEvent.Action.SHOW_TEXT,
                    Component.literal(hoverText)
                )
            )
        val badge = BusMessages.textForSource(
            source,
            if (allowDirectRun) "epiphy_bus.help.click_run_badge" else "epiphy_bus.help.click_suggest_badge"
        )
        val suffix = if (descText.isNotEmpty()) " §7- $descText" else ""
        return Component.literal("§7  ▸ §f${item.syntax} ")
            .append(Component.literal(badge))
            .append(Component.literal(suffix))
            .withStyle(style)
    }

    private fun sendInteractiveFooterNav(source: CommandSourceStack, moduleName: String?) {
        val backBtn = Component.literal(BusMessages.textForSource(source, "epiphy_bus.help.back_to_root")).withStyle(
            net.minecraft.network.chat.Style.EMPTY
                .withClickEvent(
                    net.minecraft.network.chat.ClickEvent(
                        net.minecraft.network.chat.ClickEvent.Action.RUN_COMMAND,
                        "/${NativePermissionValve.ROOT_LITERAL}"
                    )
                )
                .withHoverEvent(
                    net.minecraft.network.chat.HoverEvent(
                        net.minecraft.network.chat.HoverEvent.Action.SHOW_TEXT,
                        Component.literal(BusMessages.textForSource(source, "epiphy_bus.help.back_to_root.hover"))
                    )
                )
        )
        val line = Component.literal("  ").append(backBtn)
        if (!moduleName.isNullOrBlank() && moduleName != "auth") {
            val scopesBtn = Component.literal("  " + BusMessages.textForSource(source, "epiphy_bus.help.view_scopes")).withStyle(
                net.minecraft.network.chat.Style.EMPTY
                    .withClickEvent(
                        net.minecraft.network.chat.ClickEvent(
                            net.minecraft.network.chat.ClickEvent.Action.RUN_COMMAND,
                            "/${NativePermissionValve.ROOT_LITERAL} auth scopes $moduleName"
                        )
                    )
                    .withHoverEvent(
                        net.minecraft.network.chat.HoverEvent(
                            net.minecraft.network.chat.HoverEvent.Action.SHOW_TEXT,
                            Component.literal(BusMessages.textForSource(source, "epiphy_bus.help.view_scopes.hover", moduleName))
                        )
                    )
            )
            line.append(scopesBtn)
        }
        source.sendSuccess({ line }, false)
    }

    fun sendAggregatedHelp(valve: NativePermissionValve, source: CommandSourceStack, targetSubName: String?): Int {
        fun tellRaw(line: String) {
            source.sendSuccess({ Component.literal(line) }, false)
        }
        if (!targetSubName.isNullOrBlank()) {
            val key = PermissionValveStore.normalizeKey(targetSubName)
            if (key == "auth" || key == "core" || key == "valve") {
                BusMessages.send(source, "epiphy_bus.help.auth.header")
                val authHelpItems = listOf(
                    dev.epiphy.core.command.EpiphySubcommandRegistry.CommandHelpItem("/epiphy auth list", "epiphy_bus.help.auth.line1", "/epiphy auth list", runDirectly = true, scope = "auth"),
                    dev.epiphy.core.command.EpiphySubcommandRegistry.CommandHelpItem("/epiphy auth scopes [module]", "epiphy_bus.help.auth.line1", "/epiphy auth scopes", runDirectly = true, scope = "auth"),
                    dev.epiphy.core.command.EpiphySubcommandRegistry.CommandHelpItem("/epiphy auth where", "epiphy_bus.help.auth.line1", "/epiphy auth where", runDirectly = true, scope = "auth"),
                    dev.epiphy.core.command.EpiphySubcommandRegistry.CommandHelpItem("/epiphy auth grant <player> [scope]", "epiphy_bus.help.auth.line3", "/epiphy auth grant ", runDirectly = false, scope = "auth"),
                    dev.epiphy.core.command.EpiphySubcommandRegistry.CommandHelpItem("/epiphy auth revoke <player> [scope]", "epiphy_bus.help.auth.line4", "/epiphy auth revoke ", runDirectly = false, scope = "auth"),
                    dev.epiphy.core.command.EpiphySubcommandRegistry.CommandHelpItem("/epiphy auth namegrant status", "epiphy_bus.help.auth.line5", "/epiphy auth namegrant status", runDirectly = true, scope = "auth")
                )
                for (item in authHelpItems) {
                    source.sendSuccess({ buildInteractiveHelpCommandRow(source, item) }, false)
                }
                sendInteractiveFooterNav(source, "auth")
                BusMessages.send(source, "epiphy_bus.help.auth.footer")
                return 1
            }
            val target = valve.registeredSubcommands[key]
                ?: valve.registeredSubcommands.values.firstOrNull { key in it.aliases }
            if (target == null) {
                BusMessages.send(source, "epiphy_bus.help.unknown_sub", key)
                return 0
            }
            val access = valve.evaluateSourceAccess(source, target.name, target.policy.copy(allowSubScopes = true), consumeDispatch = false)
            val statusTag = if (access.allowed) {
                BusMessages.textForSource(source, "epiphy_bus.help.status.ready")
            } else {
                BusMessages.textForSource(source, "epiphy_bus.help.status.restricted", access.localizedReason(source))
            }
            BusMessages.send(source, "epiphy_bus.help.root.footer")
            BusMessages.send(
                source,
                "epiphy_bus.help.module_header",
                target.name,
                statusTag,
                target.policy.localizedLabel(source)
            )
            if (target.helpItems.isNotEmpty()) {
                for (item in target.helpItems) {
                    source.sendSuccess({ buildInteractiveHelpCommandRow(source, item) }, false)
                }
            } else {
                for (line in runCatchingNonFatal { target.helpLinesProvider() }.getOrDefault(emptyList())) {
                    tellRaw(line)
                }
            }
            if (target.paramGuides.isNotEmpty()) {
                BusMessages.send(source, "epiphy_bus.help.param_guides_header")
                for ((paramSyntax, descKey) in target.paramGuides) {
                    val descText = resolveLocalizedOrRaw(source, descKey)
                    val row = Component.literal("  §b$paramSyntax §7- §f$descText")
                    source.sendSuccess({ row }, false)
                }
            }
            sendInteractiveFooterNav(source, target.name)
            BusMessages.send(source, "epiphy_bus.help.root.footer")
            return 1
        }

        val authOk = valve.evaluateSourceAccess(source, "auth.read", NativePermissionValve.PermissionPolicy.ADMIN, consumeDispatch = false).allowed
        val authStatus = BusMessages.textForSource(
            source,
            if (authOk) "epiphy_bus.help.root.badge_exec" else "epiphy_bus.help.root.badge_admin"
        )
        BusMessages.send(source, "epiphy_bus.help.root.banner")
        BusMessages.send(source, "epiphy_bus.help.root.usage")
        BusMessages.send(source, "epiphy_bus.help.root.core_section")
        val authRow = buildInteractiveModuleRow(
            source = source,
            moduleName = "auth",
            prefixLine = BusMessages.textForSource(source, "epiphy_bus.help.root.auth_entry", authStatus),
            summaryText = BusMessages.textForSource(source, "epiphy_bus.help.auth.summary"),
            policy = NativePermissionValve.PermissionPolicy.STRICT_OP,
            scopeCount = 1
        )
        source.sendSuccess({ authRow }, false)
        BusMessages.send(source, "epiphy_bus.help.root.sub_section", valve.subcmdOrder.size)
        if (valve.subcmdOrder.isEmpty()) {
            BusMessages.send(source, "epiphy_bus.help.root.sub_empty")
        } else {
            for (sName in valve.subcmdOrder) {
                val entry = valve.registeredSubcommands[sName] ?: continue
                val subOk = valve.evaluateSourceAccess(source, sName, entry.policy.copy(allowSubScopes = true), consumeDispatch = false).allowed
                val badge = BusMessages.textForSource(
                    source,
                    if (subOk) "epiphy_bus.help.root.badge_exec" else "epiphy_bus.help.root.badge_unauth"
                )
                val summaryText = resolveLocalizedOrRaw(source, entry.summary)
                val prefixLine = BusMessages.textForSource(source, "epiphy_bus.help.root.sub_entry", sName, badge, summaryText)
                val rowComp = buildInteractiveModuleRow(
                    source = source,
                    moduleName = sName,
                    prefixLine = prefixLine,
                    summaryText = summaryText,
                    policy = entry.policy,
                    scopeCount = entry.scopes.size
                )
                source.sendSuccess({ rowComp }, false)
            }
        }
        BusMessages.send(source, "epiphy_bus.help.root.footer")
        return 1
    }

    fun registerAuthoritativeRootCommands(
        valve: NativePermissionValve,
        dispatcher: CommandDispatcher<CommandSourceStack>,
        buildContext: CommandBuildContext,
        selection: Commands.CommandSelection
    ) {
        val authNode = buildFullAuthNode(valve)

        val helpNode = Commands.literal("help")
            .executes { ctx -> sendAggregatedHelp(valve, ctx.source, null) }
            .then(
                Commands.argument("topic", StringArgumentType.word())
                    .suggests { _, builder ->
                        val topics = LinkedHashSet<String>()
                        topics.add("auth")
                        topics.addAll(valve.subcmdOrder)
                        for (meta in valve.registeredSubcommands.values) {
                            topics.addAll(meta.aliases)
                        }
                        net.minecraft.commands.SharedSuggestionProvider.suggest(topics, builder)
                    }
                    .executes { ctx -> sendAggregatedHelp(valve, ctx.source, StringArgumentType.getString(ctx, "topic")) }
            )

        var root = Commands.literal(NativePermissionValve.ROOT_LITERAL)
            .executes { ctx -> sendAggregatedHelp(valve, ctx.source, null) }
            .then(helpNode)
            .then(authNode)

        val externalMounted = HashSet<String>()
        for (ext in dev.epiphy.core.command.EpiphySubcommandRegistry.snapshotEntries()) {
            if (ext.name == "auth" || ext.name == "help") continue
            val scopePolicy = if (ext.name == "debug") {
                NativePermissionValve.PermissionPolicy.ADMIN
            } else {
                NativePermissionValve.PermissionPolicy.AUTHORIZED.copy(allowSubScopes = true)
            }
            valve.registerSubcommandMeta(
                NativePermissionValve.RegisteredSubcommandMeta(
                    name = ext.name,
                    summary = ext.summary,
                    policy = scopePolicy,
                    scopes = ext.scopes.ifEmpty { listOf(ext.scope to ext.summary) },
                    helpLinesProvider = { ext.helpLines },
                    helpItems = ext.helpItems,
                    aliases = ext.aliases,
                    paramGuides = ext.paramGuides
                )
            )
            val built = ext.nodeBuilder { src, reqScope ->
                valve.checkSourceOrReject(src, reqScope.ifBlank { ext.scope }, scopePolicy)
            }
            if (built.command == null) {
                built.executes { ctx -> sendAggregatedHelp(valve, ctx.source, ext.name) }
            }
            built.then(Commands.literal("help").executes { ctx -> sendAggregatedHelp(valve, ctx.source, ext.name) })
            built.requires { src -> valve.canSeeSubcommand(src, ext.scope, scopePolicy) }
            root = root.then(built)
            for (alias in ext.aliases) {
                if (alias == "auth" || alias == "help") continue
                val aliasBuilt = ext.nodeBuilder { src, reqScope ->
                    valve.checkSourceOrReject(src, reqScope.ifBlank { ext.scope }, scopePolicy)
                }
                val aliasNode = Commands.literal(alias)
                    .requires { src -> valve.canSeeSubcommand(src, ext.scope, scopePolicy) }
                    .executes { ctx -> sendAggregatedHelp(valve, ctx.source, ext.name) }
                    .then(Commands.literal("help").executes { ctx -> sendAggregatedHelp(valve, ctx.source, ext.name) })
                for (child in aliasBuilt.arguments) {
                    aliasNode.then(child)
                }
                root = root.then(aliasNode)
            }
            externalMounted.add(ext.name)
        }

        for (subName in valve.subcmdOrder) {
            if (subName in externalMounted) continue
            val meta = valve.registeredSubcommands[subName] ?: continue
            val factory = meta.nodeFactory ?: continue
            val built = runCatchingNonFatal { factory.build(dispatcher, buildContext, selection) }.getOrNull() ?: continue
            val rootVisPolicy = meta.policy.copy(allowSubScopes = true)
            built.requires { src -> valve.canSeeSubcommand(src, subName, rootVisPolicy) }
            root = root.then(built)
        }

        dispatcher.register(root)
    }

    private fun buildFullAuthNode(valve: NativePermissionValve): LiteralArgumentBuilder<CommandSourceStack> {
        fun resolveActorKey(source: CommandSourceStack): String {
            val cls = valve.classifyCommandSource(source)
            if (cls.kind == NativePermissionValve.SourceKind.CONSOLE) return "console"
            val p = cls.player
            if (cls.kind == NativePermissionValve.SourceKind.PLAYER && p != null) {
                return "player:${PermissionValveStore.normalizeKey(p.stringUUID)}"
            }
            return "console"
        }

        val store = valve.store
        return Commands.literal("auth")
            .requires { valve.canSeeSubcommand(it, "auth.read", NativePermissionValve.PermissionPolicy.ADMIN) }
            .executes { ctx -> sendAggregatedHelp(valve, ctx.source, "auth") }
            .then(Commands.literal("help").executes { ctx -> sendAggregatedHelp(valve, ctx.source, "auth") })
            .then(
                Commands.literal("list")
                    .executes { ctx ->
                        if (!valve.checkSourceOrReject(ctx.source, "auth.read", NativePermissionValve.PermissionPolicy.ADMIN)) return@executes 0
                        val src = ctx.source
                        val entry = store.getOrLoadWorld()
                        val entries = store.listGrantedSummaries(locale = BusMessages.localeOf(src))
                        val cheats = valve.isWorldCheatsEnabled(src.server, src.player)
                        val cheatsStr = BusMessages.textForSource(
                            src,
                            if (cheats) "epiphy_bus.auth.bool_on" else "epiphy_bus.auth.bool_off"
                        )
                        val modeStr = BusMessages.textForSource(
                            src,
                            if (entry.allowNameGrant) "epiphy_bus.auth.mode_name_on" else "epiphy_bus.auth.mode_uuid_strict"
                        )
                        BusMessages.send(src, "epiphy_bus.auth.list_header", cheatsStr, modeStr, entries.size)
                        BusMessages.send(
                            src,
                            "epiphy_bus.auth.list_files",
                            entry.externalDir.resolve("permissions.json"),
                            entry.externalDir.resolve("revocations.json")
                        )
                        for (line in entries) {
                            src.sendSuccess({ Component.literal("§7  • §f$line") }, false)
                        }
                        1
                    }
            )
            .then(
                Commands.literal("scopes")
                    .executes { ctx ->
                        if (!valve.checkSourceOrReject(ctx.source, "auth.read", NativePermissionValve.PermissionPolicy.ADMIN)) return@executes 0
                        sendScopesList(valve, ctx.source, null)
                    }
                    .then(
                        Commands.argument("module", StringArgumentType.word())
                            .executes { ctx ->
                                if (!valve.checkSourceOrReject(ctx.source, "auth.read", NativePermissionValve.PermissionPolicy.ADMIN)) return@executes 0
                                sendScopesList(valve, ctx.source, StringArgumentType.getString(ctx, "module"))
                            }
                    )
            )
            .then(
                Commands.literal("where")
                    .executes { ctx ->
                        if (!valve.checkSourceOrReject(ctx.source, "auth.read", NativePermissionValve.PermissionPolicy.ADMIN)) return@executes 0
                        val src = ctx.source
                        val entry = store.getOrLoadWorld()
                        BusMessages.send(src, "epiphy_bus.auth.where_header", entry.worldKey)
                        BusMessages.send(src, "epiphy_bus.auth.where_dir", entry.externalDir)
                        BusMessages.send(src, "epiphy_bus.auth.where_perm", entry.externalDir.resolve("permissions.json"))
                        BusMessages.send(src, "epiphy_bus.auth.where_rev", entry.externalDir.resolve("revocations.json"))
                        BusMessages.send(src, "epiphy_bus.auth.where_mode", entry.externalDir.resolve("auth_mode.json"))
                        1
                    }
            )
            .then(
                Commands.literal("reload")
                    .requires { valve.canSeeSubcommand(it, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP) }
                    .executes { ctx ->
                        if (!valve.checkSourceOrReject(ctx.source, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP)) return@executes 0
                        val reloaded = store.reloadWorld()
                        ctx.source.server.playerList.players.forEach { ctx.source.server.playerList.sendPlayerPermissionLevel(it) }
                        BusMessages.send(ctx.source, "epiphy_bus.auth.reloaded", reloaded.grants.size)
                        1
                    }
            )
            .then(
                Commands.literal("grant")
                    .requires { valve.canSeeSubcommand(it, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP) }
                    .then(
                        Commands.argument("targets", EntityArgument.players())
                            .executes { ctx ->
                                handleNativeGrantRevoke(valve, ctx.source, EntityArgument.getPlayers(ctx, "targets"), isGrant = true, rawScope = "*")
                            }
                            .then(
                                Commands.argument("scope", StringArgumentType.word())
                                    .executes { ctx ->
                                        handleNativeGrantRevoke(
                                            valve,
                                            ctx.source,
                                            EntityArgument.getPlayers(ctx, "targets"),
                                            isGrant = true,
                                            rawScope = StringArgumentType.getString(ctx, "scope")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("revoke")
                    .requires { valve.canSeeSubcommand(it, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP) }
                    .then(
                        Commands.argument("targets", EntityArgument.players())
                            .executes { ctx ->
                                handleNativeGrantRevoke(valve, ctx.source, EntityArgument.getPlayers(ctx, "targets"), isGrant = false, rawScope = "*")
                            }
                            .then(
                                Commands.argument("scope", StringArgumentType.word())
                                    .executes { ctx ->
                                        handleNativeGrantRevoke(
                                            valve,
                                            ctx.source,
                                            EntityArgument.getPlayers(ctx, "targets"),
                                            isGrant = false,
                                            rawScope = StringArgumentType.getString(ctx, "scope")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("grantname")
                    .requires { valve.canSeeSubcommand(it, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP) }
                    .then(
                        Commands.argument("targetName", StringArgumentType.word())
                            .executes { ctx ->
                                handleGrantOrRevokeByName(valve, ctx.source, StringArgumentType.getString(ctx, "targetName"), "*", isGrant = true)
                            }
                            .then(
                                Commands.argument("scope", StringArgumentType.word())
                                    .executes { ctx ->
                                        handleGrantOrRevokeByName(
                                            valve,
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "targetName"),
                                            StringArgumentType.getString(ctx, "scope"),
                                            isGrant = true
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("revokename")
                    .requires { valve.canSeeSubcommand(it, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP) }
                    .then(
                        Commands.argument("targetName", StringArgumentType.word())
                            .executes { ctx ->
                                handleGrantOrRevokeByName(valve, ctx.source, StringArgumentType.getString(ctx, "targetName"), "*", isGrant = false)
                            }
                            .then(
                                Commands.argument("scope", StringArgumentType.word())
                                    .executes { ctx ->
                                        handleGrantOrRevokeByName(
                                            valve,
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "targetName"),
                                            StringArgumentType.getString(ctx, "scope"),
                                            isGrant = false
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("namegrant")
                    .requires { valve.canSeeSubcommand(it, "auth.read", NativePermissionValve.PermissionPolicy.STRICT_OP) }
                    .then(
                        Commands.literal("status")
                            .executes { ctx ->
                                if (!valve.checkSourceOrReject(ctx.source, "auth.read", NativePermissionValve.PermissionPolicy.STRICT_OP)) return@executes 0
                                val src = ctx.source
                                val entry = store.getOrLoadWorld()
                                val status = BusMessages.textForSource(
                                    src,
                                    if (entry.allowNameGrant) "epiphy_bus.auth.namegrant_status_on" else "epiphy_bus.auth.namegrant_status_off"
                                )
                                BusMessages.send(
                                    src,
                                    "epiphy_bus.auth.namegrant_status",
                                    status,
                                    entry.authUpdatedBy,
                                    entry.authUpdatedAt
                                )
                                1
                            }
                    )
                    .then(
                        Commands.literal("enable")
                            .executes { ctx ->
                                if (!valve.checkSourceOrReject(ctx.source, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP)) return@executes 0
                                val src = ctx.source
                                val req = store.requestNameGrantEnable(resolveActorKey(src))
                                if (!req.ok) {
                                    val err = if (req.errorKey.isNotEmpty()) {
                                        BusMessages.textForSource(src, req.errorKey)
                                    } else {
                                        req.error.orEmpty()
                                    }
                                    BusMessages.send(src, "epiphy_bus.auth.namegrant_error", err)
                                    return@executes 0
                                }
                                BusMessages.send(src, "epiphy_bus.auth.namegrant_prompt", req.ttlSeconds)
                                src.sendSuccess({ Component.literal("§a  /epiphy auth namegrant confirm §l§e${req.code}") }, false)
                                1
                            }
                    )
                    .then(
                        Commands.literal("confirm")
                            .then(
                                Commands.argument("code", StringArgumentType.word())
                                    .executes { ctx ->
                                        if (!valve.checkSourceOrReject(ctx.source, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP)) return@executes 0
                                        val src = ctx.source
                                        val res = store.confirmNameGrantEnable(
                                            actorKey = resolveActorKey(src),
                                            actorLabel = src.textName ?: "CONSOLE",
                                            inputCode = StringArgumentType.getString(ctx, "code")
                                        )
                                        if (!res.ok) {
                                            val err = if (res.errorKey.isNotEmpty()) {
                                                BusMessages.textForSource(src, res.errorKey)
                                            } else {
                                                res.error.orEmpty()
                                            }
                                            BusMessages.send(src, "epiphy_bus.auth.namegrant_error", err)
                                            return@executes 0
                                        }
                                        src.server.playerList.players.forEach { src.server.playerList.sendPlayerPermissionLevel(it) }
                                        BusMessages.send(src, "epiphy_bus.auth.namegrant_confirmed", res.authModePath)
                                        1
                                    }
                            )
                    )
                    .then(
                        Commands.literal("disable")
                            .executes { ctx ->
                                if (!valve.checkSourceOrReject(ctx.source, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP)) return@executes 0
                                val src = ctx.source
                                val paused = store.disableNameGrantMode(resolveActorKey(src), src.textName ?: "CONSOLE")
                                src.server.playerList.players.forEach { src.server.playerList.sendPlayerPermissionLevel(it) }
                                BusMessages.send(src, "epiphy_bus.auth.namegrant_disabled", paused)
                                1
                            }
                    )
            )
    }

    private fun sendScopesList(valve: NativePermissionValve, source: CommandSourceStack, filterMod: String?): Int {
        val filter = filterMod?.let { PermissionValveStore.normalizeKey(it) }.orEmpty()
        BusMessages.send(source, "epiphy_bus.auth.scopes_header")
        for (mName in valve.subcmdOrder) {
            if (filter.isNotEmpty() && mName != filter) continue
            val mSpec = valve.registeredSubcommands[mName] ?: continue
            source.sendSuccess({ Component.literal("§6  ▸ §f$mName §8(${mSpec.policy.localizedLabel(source)})") }, false)
            for ((sc, desc) in mSpec.scopes) {
                val localizedDesc = resolveLocalizedOrRaw(source, desc)
                val suffix = if (localizedDesc.isNotBlank()) " §8: $localizedDesc" else ""
                source.sendSuccess({ Component.literal("§7     - §b$sc$suffix") }, false)
            }
        }
        return 1
    }

    private fun handleGrantOrRevokeByName(
        valve: NativePermissionValve,
        source: CommandSourceStack,
        targetName: String,
        rawScope: String,
        isGrant: Boolean
    ): Int {
        if (!valve.checkSourceOrReject(source, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP)) return 0
        val spec = PermissionValveStore.parseScopeSpec(rawScope)
        if (PermissionValveStore.isReservedScope(spec.base)) {
            BusMessages.send(source, "epiphy_bus.auth.reserved_scope", spec.base)
            return 0
        }
        val store = valve.store
        if (isGrant && !store.isNameGrantEnabled() && !PermissionValveStore.isUuidKeyFormat(targetName)) {
            BusMessages.send(source, "epiphy_bus.auth.namegrant_blocked")
            return 0
        }
        val actor = source.textName ?: "CONSOLE"
        val online = source.server.playerList.getPlayerByName(targetName.trim())
        val ok = if (isGrant) {
            store.grant(online?.stringUUID, targetName, spec.base, actor)
        } else {
            store.revoke(online?.stringUUID, targetName, spec.rawNorm, actor)
        }
        if (ok) {
            if (online != null) source.server.playerList.sendPlayerPermissionLevel(online)
            if (isGrant) {
                BusMessages.send(source, "epiphy_bus.auth.name_granted", targetName, spec.base)
            } else {
                BusMessages.send(source, "epiphy_bus.auth.name_revoked", targetName, spec.rawNorm)
            }
            return 1
        }
        BusMessages.send(source, "epiphy_bus.auth.noop_failed")
        return 0
    }

    private fun handleNativeGrantRevoke(
        valve: NativePermissionValve,
        source: CommandSourceStack,
        targets: Collection<ServerPlayer>,
        isGrant: Boolean,
        rawScope: String
    ): Int {
        if (!valve.checkSourceOrReject(source, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP)) return 0
        val spec = PermissionValveStore.parseScopeSpec(rawScope)
        if (PermissionValveStore.isReservedScope(spec.base)) {
            BusMessages.send(source, "epiphy_bus.auth.reserved_scope", spec.base)
            return 0
        }
        val store = valve.store
        val actor = source.textName ?: "SYSTEM"
        var count = 0
        for (p in targets) {
            val ok = if (isGrant) {
                store.grant(p.stringUUID, p.gameProfile.name, spec.base, actor)
            } else {
                store.revoke(p.stringUUID, p.gameProfile.name, spec.rawNorm, actor)
            }
            if (ok) {
                count++
                p.server.playerList.sendPlayerPermissionLevel(p)
            }
        }
        val msgKey = if (isGrant) "epiphy_bus.auth.players_granted" else "epiphy_bus.auth.players_revoked"
        BusMessages.send(source, msgKey, spec.rawNorm, count)
        return count
    }
}
