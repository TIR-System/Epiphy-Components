// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.server

import com.mojang.brigadier.arguments.DoubleArgumentType
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.spec.EpiphyProtocolSpec
import dev.epiphy.api.track.SceneVarValue
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.command.EpiphySubcommandRegistry
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.core.network.EpiphyNetwork
import dev.epiphy.surface2d.common.Surface2DEnvelopeParser
import dev.epiphy.surface2d.common.Surface2DFrameEnvelope
import dev.epiphy.surface2d.common.SurfaceAction
import dev.epiphy.surface2d.common.SurfaceLifeMode
import dev.epiphy.surface2d.common.TextOutlineMode
import dev.epiphy.surface2d.v7.Surface2DClientBridgeHooks
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.SharedSuggestionProvider
import net.minecraft.commands.arguments.DimensionArgument
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.commands.arguments.coordinates.Vec3Argument
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.eventbus.api.IEventBus
import java.util.Locale

/**
 * `/epiphy surface2d`（含 `/epiphy danmaku` 别名）原生 V7 扁平语法服务端指令集。
 *
 * 工作机制：
 * 1. 统一复用 `:epiphy-api` 的 [V7FlatSpecParser] 解析无包裹 V7 词条与自由文本（支持 `|` 主副标题、`&` 颜色码、`\n` 换行、
 *    区间数值 `-40~40`、`V7Units` 时长与 `PresetRegistry` 预设直引覆写），并共享同一份 [SPEC_SCHEMA] 驱动 Brigadier 实时补全；
 * 2. 通过 [EpiphySubcommandRegistry] 向 `/epiphy` 根指令零横向耦合注册，自动继承权限阀三态授权与交互式 `help` 详情页。
 *
 * 已知边界：
 * - 本类严格位于双端安全的服务端包路径，零客户端渲染类引用；
 * - 玩家层级自助授权依赖 `core-bus` 权限阀开启对应 `surface2d` 作用域；`core-lite` 仅允许控制台与真实 OP 执行。
 */
object Surface2DCommands {

    private const val CMD_NAMESPACE = "epiphy_cmd"

    val SPEC_SCHEMA: V7FlatSpecParser.Schema = V7FlatSpecParser.Schema.builder(true)
        .field("title", V7FlatSpecParser.FieldType.STRING, "epiphy_surface2d.cmd.param.title")
        .field("sub", V7FlatSpecParser.FieldType.STRING, "epiphy_surface2d.cmd.param.sub")
        .field("preset", V7FlatSpecParser.FieldType.STRING, "epiphy_surface2d.cmd.param.preset")
        .field(
            "pos",
            V7FlatSpecParser.FieldType.ENUM,
            "epiphy_surface2d.cmd.param.pos",
            "center", "top", "bottom", "left", "right",
            "top_left", "top_right", "bottom_left", "bottom_right",
            "below_minimap", "above_hotbar", "edge", "spread", "random"
        )
        .field("rx", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_surface2d.cmd.param.pos")
        .field("ry", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_surface2d.cmd.param.pos")
        .field("scale", V7FlatSpecParser.FieldType.RANGE_OR_DOUBLE, "epiphy_surface2d.cmd.param.scale")
        .field("angle", V7FlatSpecParser.FieldType.RANGE_OR_DOUBLE, "epiphy_surface2d.cmd.param.angle")
        .field("color", V7FlatSpecParser.FieldType.COLOR_RGB, "epiphy_surface2d.cmd.param.color")
        .field("subColor", V7FlatSpecParser.FieldType.COLOR_RGB, "epiphy_surface2d.cmd.param.subColor")
        .field("stay", V7FlatSpecParser.FieldType.DURATION_MS, "epiphy_surface2d.cmd.param.stay")
        .field("fadeMs", V7FlatSpecParser.FieldType.DURATION_MS, "epiphy_surface2d.cmd.param.fadeMs")
        .field(
            "fadeStyle",
            V7FlatSpecParser.FieldType.ENUM,
            "epiphy_surface2d.cmd.param.fadeStyle",
            "shrink", "char_first", "char_last", "blink", "shatter", "blur", "split", "random"
        )
        .field("lifeMode", V7FlatSpecParser.FieldType.ENUM, "epiphy_surface2d.cmd.param.lifeMode", "timed", "once", "active", "persistent")
        .field("priority", V7FlatSpecParser.FieldType.ENUM, "epiphy_surface2d.cmd.param.priority", "low", "normal", "high", "critical", "active")
        .field("typewriter", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_surface2d.cmd.param.typewriter")
        .field("charMs", V7FlatSpecParser.FieldType.INT, "epiphy_surface2d.cmd.param.charMs")
        .field(
            "shakeMode",
            V7FlatSpecParser.FieldType.ENUM,
            "epiphy_surface2d.cmd.param.shakeMode",
            "none", "constant", "decay", "fade_in", "pulse", "per_char", "random"
        )
        .field("shakeAmp", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_surface2d.cmd.param.shakeAmp")
        .field("letterSpacing", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_surface2d.cmd.param.letterSpacing")
        .field("outlineMode", V7FlatSpecParser.FieldType.ENUM, "epiphy_surface2d.cmd.param.outlineMode", "none", "stroke", "glow", "mui_stroke")
        .field("outlineColor", V7FlatSpecParser.FieldType.COLOR_RGB, "epiphy_surface2d.cmd.param.outlineColor")
        .field("outlineWidth", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_surface2d.cmd.param.outlineWidth")
        .field("group", V7FlatSpecParser.FieldType.STRING, "epiphy_surface2d.cmd.param.group")
        .field("maxGroup", V7FlatSpecParser.FieldType.INT, "epiphy_surface2d.cmd.param.maxGroup")
        .field("namespace", V7FlatSpecParser.FieldType.STRING, "epiphy_surface2d.cmd.param.namespace")
        .field("key", V7FlatSpecParser.FieldType.STRING, "epiphy_surface2d.cmd.param.key")
        .field("showInGui", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_surface2d.cmd.param.showInGui")
        .field("avoidHud", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_surface2d.cmd.param.avoidHud")
        .field("movable", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_surface2d.cmd.param.movable")
        .field("restart", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_surface2d.cmd.param.restart")
        .field("wrap", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_surface2d.cmd.param.wrap")
        .field("clamp", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_surface2d.cmd.param.clamp")
        .alias("text", "title")
        .alias("subtitle", "sub")
        .alias("size", "scale")
        .alias("tilt", "angle")
        .alias("duration", "stay")
        .alias("life", "lifeMode")
        .alias("life.mode", "lifeMode")
        .alias("life.priority", "priority")
        .alias("fade", "fadeStyle")
        .alias("fademode", "fadeStyle")
        .alias("shake", "shakeMode")
        .alias("motion.shake", "shakeMode")
        .alias("spacing", "letterSpacing")
        .alias("outline", "outlineMode")
        .alias("text.outline", "outlineMode")
        .alias("ns", "namespace")
        .alias("slot", "key")
        .alias("slotId", "key")
        .alias("mode", "typewriter")
        .alias("showingui", "showInGui")
        .bareWord("char", "typewriter", "true")
        .bareWord("active", "lifeMode", "active")
        .bareWord("once", "lifeMode", "timed")
        .build()

    private val PATCH_SCHEMA: V7FlatSpecParser.Schema = V7FlatSpecParser.Schema.builder(true).build()

    fun registerEvents(@Suppress("UNUSED_PARAMETER") forgeBus: IEventBus) {
        EpiphySubcommandRegistry.register(
            name = "surface2d",
            scope = "surface2d",
            summary = "epiphy_surface2d.cmd.summary",
            aliases = listOf("danmaku"),
            scopes = listOf(
                "surface2d" to "epiphy_surface2d.cmd.scope.root",
                "surface2d.panel" to "epiphy_surface2d.cmd.scope.panel",
                "surface2d.push" to "epiphy_surface2d.cmd.scope.push",
                "surface2d.patch" to "epiphy_surface2d.cmd.scope.patch",
                "surface2d.clear" to "epiphy_surface2d.cmd.scope.clear",
                "surface2d.status" to "epiphy_surface2d.cmd.scope.status"
            ),
            helpItems = listOf(
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy surface2d panel [guide|controls|eom|debug]",
                    descKey = "epiphy_surface2d.cmd.help.panel",
                    clickCommand = "/epiphy surface2d panel",
                    runDirectly = true,
                    scope = "surface2d.panel"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy surface2d studio [targetId]",
                    descKey = "epiphy_surface2d.cmd.help.studio",
                    clickCommand = "/epiphy surface2d studio",
                    runDirectly = true,
                    scope = "surface2d.panel"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy surface2d self <text & V7 params...>",
                    descKey = "epiphy_surface2d.cmd.help.self",
                    clickCommand = "/epiphy surface2d self &bHello|&7V7 pos=center scale=1.25 outlineMode=glow stay=4s",
                    runDirectly = false,
                    scope = "surface2d.push"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy surface2d player <targets> <text & V7 params...>",
                    descKey = "epiphy_surface2d.cmd.help.player",
                    clickCommand = "/epiphy surface2d player @s &c&l[ALERT]|&7Test pos=edge shakeMode=decay fadeStyle=char_first char",
                    runDirectly = false,
                    scope = "surface2d.push"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy surface2d here <radius> <text & V7 params...>",
                    descKey = "epiphy_surface2d.cmd.help.here",
                    clickCommand = "/epiphy surface2d here 32 &bBroadcast pos=spread angle=-25~25 fadeStyle=blur",
                    runDirectly = false,
                    scope = "surface2d.push"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy surface2d pos <dim> <x y z> <radius> <text & V7 params...>",
                    descKey = "epiphy_surface2d.cmd.help.pos",
                    clickCommand = "/epiphy surface2d pos minecraft:overworld ~ ~ ~ 32 ",
                    runDirectly = false,
                    scope = "surface2d.push"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy surface2d patch <namespace> <slotId> <k=v...>",
                    descKey = "epiphy_surface2d.cmd.help.patch",
                    clickCommand = "/epiphy surface2d patch epiphy_cmd ",
                    runDirectly = false,
                    scope = "surface2d.patch"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy surface2d stop [groupOrKey] [fadeOut] [maxPriority]",
                    descKey = "epiphy_surface2d.cmd.help.stop",
                    clickCommand = "/epiphy surface2d stop * 500ms 10",
                    runDirectly = true,
                    scope = "surface2d.clear"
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
            ),
            paramGuides = listOf(
                "pos=center|edge|spread|top|bottom|random" to "epiphy_surface2d.cmd.param.pos",
                "scale=0.2~4.0 | angle=-40~40 | stay=4s" to "epiphy_surface2d.cmd.param.scale",
                "shakeMode=decay|per_char|pulse | fadeStyle=char_first|blur|shatter" to "epiphy_surface2d.cmd.param.shakeMode",
                "outlineMode=stroke|glow | color=#RRGGBB | char (typewriter)" to "epiphy_surface2d.cmd.param.outlineMode",
                "lifeMode=timed|active | group=name | maxGroup=3 | preset=id" to "epiphy_surface2d.cmd.param.lifeMode"
            )
        ) { authorize ->
            buildSurface2DNode(authorize)
        }
    }

    private fun buildSurface2DNode(
        authorize: (CommandSourceStack, String) -> Boolean
    ): LiteralArgumentBuilder<CommandSourceStack> {
        val specSuggest = EpiphySubcommandRegistry.suggestFlatSpec(SPEC_SCHEMA) {
            PresetRegistry.domain<Map<String, Any?>>("surface").listIds()
        }

        val sendSelfNode = Commands.literal("self")
            .then(
                Commands.argument("spec", StringArgumentType.greedyString())
                    .suggests(specSuggest)
                    .executes { ctx ->
                        if (!authorize(ctx.source, "surface2d.push")) return@executes 0
                        executePushSelf(ctx.source, StringArgumentType.getString(ctx, "spec"))
                    }
            )

        // 保留 push 作为 self 的简短别名
        val pushAliasNode = Commands.literal("push")
            .then(
                Commands.argument("spec", StringArgumentType.greedyString())
                    .suggests(specSuggest)
                    .executes { ctx ->
                        if (!authorize(ctx.source, "surface2d.push")) return@executes 0
                        executePushSelf(ctx.source, StringArgumentType.getString(ctx, "spec"))
                    }
            )

        val playerNode = Commands.literal("player")
            .then(
                Commands.argument("targets", EntityArgument.players())
                    .then(
                        Commands.argument("spec", StringArgumentType.greedyString())
                            .suggests(specSuggest)
                            .executes { ctx ->
                                if (!authorize(ctx.source, "surface2d.push")) return@executes 0
                                executePushPlayers(
                                    ctx.source,
                                    EntityArgument.getPlayers(ctx, "targets"),
                                    StringArgumentType.getString(ctx, "spec")
                                )
                            }
                    )
            )

        val hereNode = Commands.literal("here")
            .then(
                Commands.argument("radius", DoubleArgumentType.doubleArg(1.0, 512.0))
                    .then(
                        Commands.argument("spec", StringArgumentType.greedyString())
                            .suggests(specSuggest)
                            .executes { ctx ->
                                if (!authorize(ctx.source, "surface2d.push")) return@executes 0
                                val pos = ctx.source.position
                                executePushNear(
                                    ctx.source,
                                    ctx.source.level,
                                    pos.x, pos.y, pos.z,
                                    DoubleArgumentType.getDouble(ctx, "radius"),
                                    StringArgumentType.getString(ctx, "spec")
                                )
                            }
                    )
            )

        val posNode = Commands.literal("pos")
            .then(
                Commands.argument("dimension", DimensionArgument.dimension())
                    .then(
                        Commands.argument("pos", Vec3Argument.vec3())
                            .then(
                                Commands.argument("radius", DoubleArgumentType.doubleArg(1.0, 512.0))
                                    .then(
                                        Commands.argument("spec", StringArgumentType.greedyString())
                                            .suggests(specSuggest)
                                            .executes { ctx ->
                                                if (!authorize(ctx.source, "surface2d.push")) return@executes 0
                                                val lvl = DimensionArgument.getDimension(ctx, "dimension")
                                                val p = Vec3Argument.getVec3(ctx, "pos")
                                                executePushNear(
                                                    ctx.source,
                                                    lvl,
                                                    p.x, p.y, p.z,
                                                    DoubleArgumentType.getDouble(ctx, "radius"),
                                                    StringArgumentType.getString(ctx, "spec")
                                                )
                                            }
                                    )
                            )
                    )
            )

        val patchNode = Commands.literal("patch")
            .then(
                Commands.argument("namespace", StringArgumentType.word())
                    .then(
                        Commands.argument("slotId", StringArgumentType.word())
                            .then(
                                Commands.argument("vars", StringArgumentType.greedyString())
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "surface2d.patch")) return@executes 0
                                        executePatch(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "namespace"),
                                            StringArgumentType.getString(ctx, "slotId"),
                                            StringArgumentType.getString(ctx, "vars")
                                        )
                                    }
                            )
                    )
            )

        val stopNode = Commands.literal("stop")
            .executes { ctx ->
                if (!authorize(ctx.source, "surface2d.clear")) return@executes 0
                executeStop(ctx.source, "*", 500, 10)
            }
            .then(
                Commands.argument("target", StringArgumentType.word())
                    .suggests { _, builder -> SharedSuggestionProvider.suggest(listOf("*", "cmd_banner", CMD_NAMESPACE), builder) }
                    .executes { ctx ->
                        if (!authorize(ctx.source, "surface2d.clear")) return@executes 0
                        executeStop(ctx.source, StringArgumentType.getString(ctx, "target"), 500, 10)
                    }
                    .then(
                        Commands.argument("fadeOut", StringArgumentType.word())
                            .executes { ctx ->
                                if (!authorize(ctx.source, "surface2d.clear")) return@executes 0
                                val fadeMs = parseFadeTokenMs(StringArgumentType.getString(ctx, "fadeOut"), 500)
                                executeStop(ctx.source, StringArgumentType.getString(ctx, "target"), fadeMs, 10)
                            }
                            .then(
                                Commands.argument("maxPriority", IntegerArgumentType.integer(0, 10))
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "surface2d.clear")) return@executes 0
                                        val fadeMs = parseFadeTokenMs(StringArgumentType.getString(ctx, "fadeOut"), 500)
                                        executeStop(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "target"),
                                            fadeMs,
                                            IntegerArgumentType.getInteger(ctx, "maxPriority")
                                        )
                                    }
                            )
                    )
            )

        val clearNode = Commands.literal("clear")
            .executes { ctx ->
                if (!authorize(ctx.source, "surface2d.clear")) return@executes 0
                executeClear(ctx.source, null)
            }
            .then(
                Commands.argument("namespace", StringArgumentType.word())
                    .suggests { _, builder -> SharedSuggestionProvider.suggest(listOf("*", CMD_NAMESPACE, "default"), builder) }
                    .executes { ctx ->
                        if (!authorize(ctx.source, "surface2d.clear")) return@executes 0
                        executeClear(ctx.source, StringArgumentType.getString(ctx, "namespace"))
                    }
            )

        val statusNode = Commands.literal("status")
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

        val panelNode = Commands.literal("panel")
            .executes { ctx ->
                if (!authorize(ctx.source, "surface2d.panel")) return@executes 0
                executeOpenPanel(ctx.source, "guide")
            }
            .then(
                Commands.argument("tab", StringArgumentType.word())
                    .suggests { _, builder ->
                        SharedSuggestionProvider.suggest(listOf("guide", "controls", "eom", "debug"), builder)
                    }
                    .executes { ctx ->
                        if (!authorize(ctx.source, "surface2d.panel")) return@executes 0
                        executeOpenPanel(ctx.source, StringArgumentType.getString(ctx, "tab"))
                    }
            )

        val studioNode = Commands.literal("studio")
            .executes { ctx ->
                if (!authorize(ctx.source, "surface2d.panel")) return@executes 0
                executeOpenPanel(ctx.source, "studio")
            }
            .then(
                Commands.argument("targetId", StringArgumentType.word())
                    .suggests { _, builder ->
                        SharedSuggestionProvider.suggest(
                            listOf("surface2d.hud", "surface2d.block", "fx3d.world", "fx3d.point_instance", "fx3d.item", "audio.field", "world.ops", "object_model"),
                            builder
                        )
                    }
                    .executes { ctx ->
                        if (!authorize(ctx.source, "surface2d.panel")) return@executes 0
                        val target = StringArgumentType.getString(ctx, "targetId").trim()
                        executeOpenPanel(ctx.source, if (target.isEmpty()) "studio" else "studio:$target")
                    }
            )

        return Commands.literal("surface2d")
            .then(panelNode)
            .then(studioNode)
            .then(sendSelfNode)
            .then(pushAliasNode)
            .then(playerNode)
            .then(hereNode)
            .then(posNode)
            .then(patchNode)
            .then(stopNode)
            .then(clearNode)
            .then(statusNode)
    }

    private fun executeOpenPanel(source: CommandSourceStack, tabName: String): Int {
        val player = source.entity as? ServerPlayer
        if (player == null) {
            source.sendFailure(BusMessages.ui("epiphy_surface2d.cmd.panel.playerOnly"))
            return 0
        }
        val cleanTab = tabName.trim().lowercase(Locale.ROOT).ifEmpty { "guide" }
        EpiphyNetwork.sendToPlayer(player, "surface2d/open_panel", cleanTab.toByteArray(Charsets.UTF_8))
        source.sendSuccess({ BusMessages.ui("epiphy_surface2d.cmd.panel.opened", cleanTab) }, false)
        return 1
    }

    private fun buildEnvelopeFromFlatSpec(rawSpec: String): Surface2DFrameEnvelope? {
        val parsed = V7FlatSpecParser.parse(rawSpec, SPEC_SCHEMA)
        val freeRaw = V7FlatSpecParser.translateColorCodesAndNewlines(parsed.freeText())
        val pipeIdx = freeRaw.indexOf('|')
        val freeTitle = if (pipeIdx >= 0) freeRaw.substring(0, pipeIdx).trim() else freeRaw
        val freeSub = if (pipeIdx >= 0) freeRaw.substring(pipeIdx + 1).trim() else ""

        val explicitTitle = if (parsed.has("title")) {
            V7FlatSpecParser.translateColorCodesAndNewlines(parsed.getString("title", ""))
        } else {
            freeTitle
        }
        val explicitSub = if (parsed.has("sub")) {
            V7FlatSpecParser.translateColorCodesAndNewlines(parsed.getString("sub", ""))
        } else {
            freeSub
        }

        val presetName = parsed.getString("preset", "").trim()
        if (explicitTitle.isEmpty() && explicitSub.isEmpty() && presetName.isEmpty()) {
            return null
        }

        val baseEnv = if (presetName.isNotEmpty()) {
            val presetMap = EpiphyRuntime.resolvePresetMap("surface", V7Capability.SURFACE2D_HUD, presetName)
            if (presetMap != null) Surface2DEnvelopeParser.parsePureEnvelope(presetMap) else Surface2DFrameEnvelope()
        } else {
            Surface2DFrameEnvelope()
        }

        val lifeRaw = parsed.getString("lifeMode", "")
        val resolvedLife = if (lifeRaw.isNotEmpty()) SurfaceLifeMode.fromWire(lifeRaw) else baseEnv.lifeMode
        val resolvedPrio = if (parsed.has("priority")) {
            EpiphyProtocolSpec.resolvePriorityLevel(parsed.getString("priority", ""), baseEnv.priority)
        } else if (resolvedLife == SurfaceLifeMode.ACTIVE || resolvedLife == SurfaceLifeMode.PERSISTENT) {
            maxOf(baseEnv.priority, 5)
        } else {
            baseEnv.priority
        }
        val twRaw = parsed.getString("typewriter", "")
        val resolvedTypewriter = when {
            twRaw.equals("char", ignoreCase = true) -> true
            twRaw.equals("all", ignoreCase = true) -> false
            parsed.has("typewriter") -> parsed.getBoolean("typewriter", baseEnv.typewriter)
            else -> baseEnv.typewriter
        }
        val resolvedScale = if (parsed.has("scale")) {
            resolveNamedOrNumericScale(parsed.getString("scale", "1.0"), parsed.getRangeOrDouble("scale", 1.0))
        } else {
            if (presetName.isEmpty()) 1.25f else baseEnv.scale
        }
        val resolvedAngle = if (parsed.has("angle")) {
            resolveNamedOrNumericAngle(parsed.getString("angle", "0"), parsed.getRangeOrDouble("angle", 0.0))
        } else {
            baseEnv.angleDeg
        }
        val resolvedOutline = if (parsed.has("outlineMode")) {
            TextOutlineMode.fromWire(parsed.getString("outlineMode", "none"))
        } else if (presetName.isEmpty()) {
            TextOutlineMode.GLOW
        } else {
            baseEnv.outlineMode
        }

        val hasExplicitRxRy = parsed.has("rx") || parsed.has("ry")
        val resolvedRx = if (parsed.has("rx")) parsed.getDouble("rx", baseEnv.rx.toDouble()).toFloat().coerceIn(-0.5f, 1.5f) else baseEnv.rx
        val resolvedRy = if (parsed.has("ry")) parsed.getDouble("ry", baseEnv.ry.toDouble()).toFloat().coerceIn(-0.5f, 1.5f) else baseEnv.ry
        val keyStr = parsed.getString("key", baseEnv.key)
        return baseEnv.copy(
            action = SurfaceAction.PUSH,
            namespace = parsed.getString("namespace", if (presetName.isEmpty()) CMD_NAMESPACE else baseEnv.namespace),
            group = parsed.getString("group", if (presetName.isEmpty()) "cmd_banner" else baseEnv.group),
            slotId = keyStr,
            key = keyStr,
            lifeMode = resolvedLife,
            priority = resolvedPrio.coerceIn(0, 10),
            posPreset = parsed.getString("pos", baseEnv.posPreset),
            hasExplicitPos = hasExplicitRxRy || baseEnv.hasExplicitPos,
            rx = resolvedRx,
            ry = resolvedRy,
            scale = resolvedScale.coerceIn(0.2f, 4.0f),
            angleDeg = resolvedAngle.coerceIn(-180f, 180f),
            title = if (explicitTitle.isNotEmpty()) explicitTitle else baseEnv.title,
            sub = if (explicitSub.isNotEmpty()) explicitSub else baseEnv.sub,
            colorRgb = if (parsed.has("color")) parsed.getColorRgb("color", baseEnv.colorRgb) else if (presetName.isEmpty()) 0x66EEFF else baseEnv.colorRgb,
            subColorRgb = if (parsed.has("subColor")) parsed.getColorRgb("subColor", baseEnv.subColorRgb) else baseEnv.subColorRgb,
            typewriter = resolvedTypewriter,
            charMs = parsed.getInt("charMs", baseEnv.charMs).coerceIn(5, 500),
            stayMs = if (parsed.has("stay")) parsed.getDurationMs("stay", baseEnv.stayMs).coerceIn(100, 3_600_000) else if (presetName.isEmpty()) 4000 else baseEnv.stayMs,
            fadeMs = if (parsed.has("fadeMs")) parsed.getDurationMs("fadeMs", baseEnv.fadeMs).coerceIn(0, 30_000) else if (presetName.isEmpty()) 600 else baseEnv.fadeMs,
            fadeStyle = parsed.getString("fadeStyle", baseEnv.fadeStyle),
            shakeMode = parsed.getString("shakeMode", baseEnv.shakeMode),
            shakeAmp = parsed.getDouble("shakeAmp", baseEnv.shakeAmp.toDouble()).toFloat().coerceIn(0f, 32f),
            letterSpacing = parsed.getDouble("letterSpacing", baseEnv.letterSpacing.toDouble()).toFloat().coerceIn(-4f, 32f),
            outlineMode = resolvedOutline,
            outlineColor = if (parsed.has("outlineColor")) parsed.getColorRgb("outlineColor", baseEnv.outlineColor) else baseEnv.outlineColor,
            outlineWidth = parsed.getDouble("outlineWidth", baseEnv.outlineWidth.toDouble()).toFloat().coerceIn(0.25f, 4.0f),
            maxGroup = parsed.getInt("maxGroup", baseEnv.maxGroup).coerceIn(0, 64),
            showInGui = parsed.getBoolean("showInGui", baseEnv.showInGui),
            avoidHud = parsed.getBoolean("avoidHud", baseEnv.avoidHud),
            movable = parsed.getBoolean("movable", baseEnv.movable),
            restart = parsed.getBoolean("restart", baseEnv.restart),
            wrap = parsed.getBoolean("wrap", baseEnv.wrap),
            clampToScreen = parsed.getBoolean("clamp", baseEnv.clampToScreen)
        )
    }

    private fun resolveNamedOrNumericScale(raw: String, numericFallback: Double): Float = when (raw.trim().lowercase(Locale.ROOT)) {
        "tiny" -> 0.7f
        "small" -> 0.85f
        "small_random" -> (0.75 + Math.random() * 0.30).toFloat()
        "normal" -> 1.0f
        "large" -> 1.45f
        "huge" -> 2.0f
        "random" -> (0.75 + Math.random() * 0.90).toFloat()
        else -> numericFallback.toFloat()
    }

    private fun resolveNamedOrNumericAngle(raw: String, numericFallback: Double): Float = when (raw.trim().lowercase(Locale.ROOT)) {
        "left" -> -12f
        "right" -> 12f
        "random" -> (-25.0 + Math.random() * 50.0).toFloat()
        else -> numericFallback.toFloat()
    }

    private fun parseFadeTokenMs(raw: String, fallbackMs: Int): Int {
        val parsed = V7FlatSpecParser.parse("fadeMs=$raw", SPEC_SCHEMA)
        return parsed.getDurationMs("fadeMs", fallbackMs).coerceIn(0, 30_000)
    }

    private fun executePushSelf(source: CommandSourceStack, rawSpec: String): Int {
        val env = buildEnvelopeFromFlatSpec(rawSpec)
        if (env == null) {
            source.sendFailure(BusMessages.ui("epiphy_surface2d.cmd.push.empty"))
            return 0
        }
        val player = source.entity as? ServerPlayer
        val delivered = if (player != null) {
            if (Surface2DServerDispatcher.sendToPlayer(player, env)) 1 else 0
        } else {
            Surface2DServerDispatcher.sendInDimension(source.level, env)
        }
        return if (delivered > 0) {
            source.sendSuccess({ BusMessages.ui("epiphy_surface2d.cmd.push.ok", delivered, env.title.ifEmpty { env.sub }) }, false)
            delivered
        } else {
            source.sendFailure(BusMessages.ui("epiphy_surface2d.cmd.push.failed"))
            0
        }
    }

    private fun executePushPlayers(source: CommandSourceStack, targets: Collection<ServerPlayer>, rawSpec: String): Int {
        val env = buildEnvelopeFromFlatSpec(rawSpec)
        if (env == null) {
            source.sendFailure(BusMessages.ui("epiphy_surface2d.cmd.push.empty"))
            return 0
        }
        var delivered = 0
        for (p in targets) {
            if (Surface2DServerDispatcher.sendToPlayer(p, env)) delivered++
        }
        return if (delivered > 0) {
            source.sendSuccess({ BusMessages.ui("epiphy_surface2d.cmd.push.ok", delivered, env.title.ifEmpty { env.sub }) }, false)
            delivered
        } else {
            source.sendFailure(BusMessages.ui("epiphy_surface2d.cmd.push.failed"))
            0
        }
    }

    private fun executePushNear(
        source: CommandSourceStack,
        level: ServerLevel,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        rawSpec: String
    ): Int {
        val env = buildEnvelopeFromFlatSpec(rawSpec)
        if (env == null) {
            source.sendFailure(BusMessages.ui("epiphy_surface2d.cmd.push.empty"))
            return 0
        }
        val delivered = Surface2DServerDispatcher.sendNear(level, x, y, z, radius, env)
        return if (delivered > 0) {
            source.sendSuccess({ BusMessages.ui("epiphy_surface2d.cmd.push.ok", delivered, env.title.ifEmpty { env.sub }) }, false)
            delivered
        } else {
            source.sendFailure(BusMessages.ui("epiphy_surface2d.cmd.push.failed"))
            0
        }
    }

    private fun executePatch(source: CommandSourceStack, ns: String, slotId: String, rawVars: String): Int {
        val parsed = V7FlatSpecParser.parse(rawVars, PATCH_SCHEMA)
        val varsMap = LinkedHashMap<String, SceneVarValue>()
        for (tok in parsed.freeText().split(' ').filter { it.contains('=') }) {
            val idx = tok.indexOf('=')
            val k = tok.substring(0, idx).trim()
            val v = tok.substring(idx + 1).trim()
            if (k.isNotEmpty()) {
                val num = v.toDoubleOrNull()
                varsMap[k] = when {
                    num != null && num.isFinite() -> SceneVarValue.Num(num)
                    v.equals("true", ignoreCase = true) -> SceneVarValue.Flag(true)
                    v.equals("false", ignoreCase = true) -> SceneVarValue.Flag(false)
                    else -> SceneVarValue.Text(V7FlatSpecParser.translateColorCodesAndNewlines(v))
                }
            }
        }
        if (varsMap.isEmpty()) {
            source.sendFailure(BusMessages.ui("epiphy_surface2d.cmd.patch.empty"))
            return 0
        }
        val env = Surface2DFrameEnvelope(
            action = SurfaceAction.PATCH,
            namespace = ns.trim(),
            slotId = slotId.trim(),
            key = slotId.trim(),
            vars = varsMap
        )
        val sent = Surface2DServerDispatcher.sendInDimension(source.level, env)
        source.sendSuccess({ BusMessages.ui("epiphy_surface2d.cmd.patch.ok", ns, slotId, varsMap.size, sent) }, false)
        return sent
    }

    private fun executeStop(source: CommandSourceStack, target: String, fadeOutMs: Int, maxPriority: Int): Int {
        val clean = target.trim().ifEmpty { "*" }
        val env = Surface2DFrameEnvelope(
            action = SurfaceAction.DEACTIVATE,
            namespace = "*",
            group = if (clean == "*") "*" else clean,
            slotId = if (clean == "*") "" else clean,
            key = if (clean == "*") "" else clean,
            fadeMs = fadeOutMs,
            priority = maxPriority
        )
        var sent = 0
        for (lvl in source.server.allLevels) {
            sent += Surface2DServerDispatcher.sendInDimension(lvl, env)
        }
        source.sendSuccess({ BusMessages.ui("epiphy_surface2d.cmd.stop.ok", clean, sent) }, false)
        return sent
    }

    private fun executeClear(source: CommandSourceStack, rawNamespace: String?): Int {
        val ns = rawNamespace?.trim().orEmpty()
        return if (ns.isEmpty() || ns == "*") {
            Surface2DServerDispatcher.clearAll()
            Surface2DClientBridgeHooks.clearAllLocal?.invoke()
            val env = Surface2DFrameEnvelope(
                action = SurfaceAction.CLEAR,
                namespace = "*",
                group = "*",
                priority = 10
            )
            for (lvl in source.server.allLevels) {
                Surface2DServerDispatcher.sendInDimension(lvl, env)
            }
            source.sendSuccess({ BusMessages.ui("epiphy_surface2d.cmd.clear.all") }, false)
            1
        } else {
            Surface2DServerDispatcher.clearByOwnerNamespace(ns)
            val env = Surface2DFrameEnvelope(
                action = SurfaceAction.CLEAR,
                namespace = ns,
                group = "*",
                priority = 10
            )
            var sent = 0
            for (lvl in source.server.allLevels) {
                sent += Surface2DServerDispatcher.sendInDimension(lvl, env)
            }
            source.sendSuccess({ BusMessages.ui("epiphy_surface2d.cmd.clear.ns", ns, sent) }, false)
            1
        }
    }
}
