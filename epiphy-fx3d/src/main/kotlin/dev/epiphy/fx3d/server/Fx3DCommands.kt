// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.server

import com.mojang.brigadier.arguments.DoubleArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.spec.EpiphyProtocolSpec
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.command.EpiphySubcommandRegistry
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.fx3d.common.Fx3DBlendMode
import dev.epiphy.fx3d.common.Fx3DShapeKind
import dev.epiphy.fx3d.common.Fx3DWorldAction
import dev.epiphy.fx3d.common.Fx3DWorldEnvelope
import dev.epiphy.fx3d.common.Fx3DWorldEnvelopeParser
import dev.epiphy.fx3d.common.Fx3DWorldLifeMode
import dev.epiphy.fx3d.common.Fx3DWorldShapeSpec
import dev.epiphy.fx3d.v7.Fx3DClientBridgeHooks
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.SharedSuggestionProvider
import net.minecraft.commands.arguments.DimensionArgument
import net.minecraft.commands.arguments.coordinates.Vec3Argument
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.server.level.ServerLevel
import net.minecraftforge.eventbus.api.IEventBus
import java.util.Locale

/**
 * `/epiphy fx3d` 原生 V7 扁平语法服务端指令集。
 *
 * 工作机制：
 * 1. 统一复用 `:epiphy-api` 的 [V7FlatSpecParser] 解析无包裹 V7 词条（支持 `radius`、`height`、`color`、`alpha`、`speed`、`stay`、
 *    `lifeMode`、`tiltX/Y/Z`、`segments`、`turns`、`seeThrough`、`group`、`key` 等），并共享 [SPEC_SCHEMA] 驱动 Brigadier 实时补全；
 * 2. 支持 `here` / `pos` / `preset` / `presets` / `stop` / `clear` / `status`（兼容旧版 `emit` 别名），通过 [EpiphySubcommandRegistry]
 *    零横向耦合接入权限阀与交互式 `help`。
 *
 * 已知边界：
 * - 本类严格位于双端安全的服务端包路径，零客户端渲染类引用；
 * - 玩家层级自助授权依赖 `core-bus` 权限阀开启对应 `fx3d` 作用域；`core-lite` 仅允许控制台与真实 OP 执行。
 */
object Fx3DCommands {

    private const val CMD_NAMESPACE = "epiphy_cmd"
    private const val DEFAULT_RADIUS = 2.0f
    private val SHAPE_SUGGESTIONS = Fx3DShapeKind.entries.map { it.wireName }

    val SPEC_SCHEMA: V7FlatSpecParser.Schema = V7FlatSpecParser.Schema.builder(true)
        .field("radius", V7FlatSpecParser.FieldType.RANGE_OR_DOUBLE, "epiphy_fx3d.cmd.param.radius")
        .field("height", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_fx3d.cmd.param.height")
        .field("width", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_fx3d.cmd.param.width")
        .field("color", V7FlatSpecParser.FieldType.COLOR_RGB, "epiphy_fx3d.cmd.param.color")
        .field("alpha", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_fx3d.cmd.param.alpha")
        .field("speed", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_fx3d.cmd.param.speed")
        .field("stay", V7FlatSpecParser.FieldType.DURATION_MS, "epiphy_fx3d.cmd.param.stay")
        .field("fadeIn", V7FlatSpecParser.FieldType.DURATION_MS, "epiphy_fx3d.cmd.param.fadeIn")
        .field("fadeOut", V7FlatSpecParser.FieldType.DURATION_MS, "epiphy_fx3d.cmd.param.fadeOut")
        .field("lifeMode", V7FlatSpecParser.FieldType.ENUM, "epiphy_fx3d.cmd.param.lifeMode", "timed", "active", "persistent")
        .field("priority", V7FlatSpecParser.FieldType.ENUM, "epiphy_fx3d.cmd.param.priority", "low", "normal", "high", "critical", "active")
        .field("segments", V7FlatSpecParser.FieldType.INT, "epiphy_fx3d.cmd.param.segments")
        .field("turns", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_fx3d.cmd.param.turns")
        .field("tiltX", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_fx3d.cmd.param.tilt")
        .field("tiltY", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_fx3d.cmd.param.tilt")
        .field("tiltZ", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_fx3d.cmd.param.tilt")
        .field("blend", V7FlatSpecParser.FieldType.ENUM, "epiphy_fx3d.cmd.param.blend", "additive", "translucent")
        .field("seeThrough", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_fx3d.cmd.param.seeThrough")
        .field("group", V7FlatSpecParser.FieldType.STRING, "epiphy_fx3d.cmd.param.group")
        .field("namespace", V7FlatSpecParser.FieldType.STRING, "epiphy_fx3d.cmd.param.namespace")
        .field("key", V7FlatSpecParser.FieldType.STRING, "epiphy_fx3d.cmd.param.key")
        .alias("r", "radius")
        .alias("duration", "stay")
        .alias("life", "lifeMode")
        .alias("ns", "namespace")
        .alias("slot", "key")
        .alias("slotId", "key")
        .bareWord("persistent", "lifeMode", "persistent")
        .bareWord("active", "lifeMode", "active")
        .bareWord("seethrough", "seeThrough", "true")
        .build()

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
                    syntax = "/epiphy fx3d here <shape> [V7 params...]",
                    descKey = "epiphy_fx3d.cmd.help.here",
                    clickCommand = "/epiphy fx3d here ring radius=2.5 color=#70E6FF stay=5s",
                    runDirectly = false,
                    scope = "fx3d.emit"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy fx3d pos <dim> <x y z> <range> <shape> [V7 params...]",
                    descKey = "epiphy_fx3d.cmd.help.pos",
                    clickCommand = "/epiphy fx3d pos minecraft:overworld ~ ~ ~ 64 ring radius=3",
                    runDirectly = false,
                    scope = "fx3d.emit"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy fx3d preset <name> [range]",
                    descKey = "epiphy_fx3d.cmd.help.preset",
                    clickCommand = "/epiphy fx3d preset ",
                    runDirectly = false,
                    scope = "fx3d.emit"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy fx3d presets",
                    descKey = "epiphy_fx3d.cmd.help.presets",
                    clickCommand = "/epiphy fx3d presets",
                    runDirectly = true,
                    scope = "fx3d.status"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy fx3d stop [keyOrGroup|*]",
                    descKey = "epiphy_fx3d.cmd.help.stop",
                    clickCommand = "/epiphy fx3d stop ",
                    runDirectly = false,
                    scope = "fx3d.clear"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy fx3d clear [namespace]",
                    descKey = "epiphy_fx3d.cmd.help.clear",
                    clickCommand = "/epiphy fx3d clear ",
                    runDirectly = false,
                    scope = "fx3d.clear"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy fx3d status",
                    descKey = "epiphy_fx3d.cmd.help.status",
                    clickCommand = "/epiphy fx3d status",
                    runDirectly = true,
                    scope = "fx3d.status"
                )
            ),
            paramGuides = listOf(
                "radius=0.5~32 | height=0.2~24 | width=0.05~4" to "epiphy_fx3d.cmd.param.radius",
                "color=#RRGGBB | alpha=0~1 | speed=0.1~8 | stay=5s" to "epiphy_fx3d.cmd.param.color",
                "lifeMode=timed|active|persistent | segments=24 | turns=2" to "epiphy_fx3d.cmd.param.lifeMode"
            )
        ) { authorize ->
            buildFx3DNode(authorize)
        }
    }

    private fun buildFx3DNode(
        authorize: (CommandSourceStack, String) -> Boolean
    ): LiteralArgumentBuilder<CommandSourceStack> {
        val specSuggest = EpiphySubcommandRegistry.suggestFlatSpec(SPEC_SCHEMA)
        val presetSuggest = { _: com.mojang.brigadier.context.CommandContext<CommandSourceStack>, b: com.mojang.brigadier.suggestion.SuggestionsBuilder ->
            SharedSuggestionProvider.suggest(
                EpiphyRuntime.listPresetIds("fx3d.world", V7Capability.FX3D_WORLD, V7Capability.FX3D_POINT_INSTANCE),
                b
            )
        }

        fun buildHereOrEmit(literal: String) = Commands.literal(literal)
            .then(
                Commands.argument("shape", StringArgumentType.word())
                    .suggests { _, builder -> SharedSuggestionProvider.suggest(SHAPE_SUGGESTIONS, builder) }
                    .executes { ctx ->
                        if (!authorize(ctx.source, "fx3d.emit")) return@executes 0
                        val p = ctx.source.position
                        executeEmitAt(ctx.source, ctx.source.level, p.x, p.y + 0.8, p.z, 96.0, StringArgumentType.getString(ctx, "shape"), "")
                    }
                    .then(
                        Commands.argument("spec", StringArgumentType.greedyString())
                            .suggests(specSuggest)
                            .executes { ctx ->
                                if (!authorize(ctx.source, "fx3d.emit")) return@executes 0
                                val p = ctx.source.position
                                executeEmitAt(
                                    ctx.source,
                                    ctx.source.level,
                                    p.x, p.y + 0.8, p.z,
                                    96.0,
                                    StringArgumentType.getString(ctx, "shape"),
                                    StringArgumentType.getString(ctx, "spec")
                                )
                            }
                    )
            )

        return Commands.literal("fx3d")
            .then(buildHereOrEmit("here"))
            .then(buildHereOrEmit("emit"))
            .then(
                Commands.literal("pos")
                    .then(
                        Commands.argument("dimension", DimensionArgument.dimension())
                            .then(
                                Commands.argument("pos", Vec3Argument.vec3())
                                    .then(
                                        Commands.argument("range", DoubleArgumentType.doubleArg(4.0, 256.0))
                                            .then(
                                                Commands.argument("shape", StringArgumentType.word())
                                                    .suggests { _, builder -> SharedSuggestionProvider.suggest(SHAPE_SUGGESTIONS, builder) }
                                                    .executes { ctx ->
                                                        if (!authorize(ctx.source, "fx3d.emit")) return@executes 0
                                                        val lvl = DimensionArgument.getDimension(ctx, "dimension")
                                                        val p = Vec3Argument.getVec3(ctx, "pos")
                                                        executeEmitAt(
                                                            ctx.source, lvl, p.x, p.y, p.z,
                                                            DoubleArgumentType.getDouble(ctx, "range"),
                                                            StringArgumentType.getString(ctx, "shape"),
                                                            ""
                                                        )
                                                    }
                                                    .then(
                                                        Commands.argument("spec", StringArgumentType.greedyString())
                                                            .suggests(specSuggest)
                                                            .executes { ctx ->
                                                                if (!authorize(ctx.source, "fx3d.emit")) return@executes 0
                                                                val lvl = DimensionArgument.getDimension(ctx, "dimension")
                                                                val p = Vec3Argument.getVec3(ctx, "pos")
                                                                executeEmitAt(
                                                                    ctx.source, lvl, p.x, p.y, p.z,
                                                                    DoubleArgumentType.getDouble(ctx, "range"),
                                                                    StringArgumentType.getString(ctx, "shape"),
                                                                    StringArgumentType.getString(ctx, "spec")
                                                                )
                                                            }
                                                    )
                                            )
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("preset")
                    .then(
                        Commands.argument("presetName", StringArgumentType.word())
                            .suggests(presetSuggest)
                            .executes { ctx ->
                                if (!authorize(ctx.source, "fx3d.emit")) return@executes 0
                                executePreset(ctx.source, StringArgumentType.getString(ctx, "presetName"), 96.0)
                            }
                            .then(
                                Commands.argument("range", DoubleArgumentType.doubleArg(4.0, 256.0))
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "fx3d.emit")) return@executes 0
                                        executePreset(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "presetName"),
                                            DoubleArgumentType.getDouble(ctx, "range")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("presets")
                    .executes { ctx ->
                        if (!authorize(ctx.source, "fx3d.status")) return@executes 0
                        executeListPresets(ctx.source)
                    }
            )
            .then(
                Commands.literal("stop")
                    .executes { ctx ->
                        if (!authorize(ctx.source, "fx3d.clear")) return@executes 0
                        executeStop(ctx.source, "*")
                    }
                    .then(
                        Commands.argument("target", StringArgumentType.word())
                            .suggests { _, builder -> SharedSuggestionProvider.suggest(listOf("*", "cmd_fx"), builder) }
                            .executes { ctx ->
                                if (!authorize(ctx.source, "fx3d.clear")) return@executes 0
                                executeStop(ctx.source, StringArgumentType.getString(ctx, "target"))
                            }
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
                            .suggests { _, builder -> SharedSuggestionProvider.suggest(listOf("*", CMD_NAMESPACE, "default"), builder) }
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

    private fun executeEmitAt(
        source: CommandSourceStack,
        level: ServerLevel,
        x: Double,
        y: Double,
        z: Double,
        broadcastRange: Double,
        rawShape: String,
        rawSpec: String
    ): Int {
        val normalized = rawShape.trim().lowercase(Locale.ROOT)
        val kind = Fx3DShapeKind.fromWire(normalized)
        if (normalized.isEmpty() || kind == null) {
            source.sendFailure(BusMessages.ui("epiphy_fx3d.cmd.emit.invalid_shape", rawShape, SHAPE_SUGGESTIONS.joinToString(", ")))
            return 0
        }
        val parsed = V7FlatSpecParser.parse(rawSpec, SPEC_SCHEMA)
        // 若用户未写 key=value 仅写了一个裸数字（兼容旧版 /epiphy fx3d emit ring 2.5），当作 radius
        val freeNum = parsed.freeText().split(' ').firstOrNull()?.toDoubleOrNull()
        val radius = if (parsed.has("radius")) {
            parsed.getRangeOrDouble("radius", DEFAULT_RADIUS.toDouble()).toFloat()
        } else if (freeNum != null) {
            freeNum.toFloat()
        } else {
            DEFAULT_RADIUS
        }.coerceIn(0.5f, 32.0f)

        val defaultHeight = when (kind) {
            Fx3DShapeKind.BEAM -> (radius * 2.5f).coerceIn(2.0f, 24.0f)
            Fx3DShapeKind.HELIX -> (radius * 1.8f).coerceIn(1.5f, 16.0f)
            else -> (radius * 0.25f).coerceIn(0.2f, 4.0f)
        }
        val dim = level.dimension().location().toString()
        val lifeMode = Fx3DWorldLifeMode.fromWire(parsed.getString("lifeMode", "timed"))
        val prio = if (parsed.has("priority")) {
            EpiphyProtocolSpec.resolvePriorityLevel(parsed.getString("priority", "normal"), 2)
        } else if (lifeMode == Fx3DWorldLifeMode.PERSISTENT || lifeMode == Fx3DWorldLifeMode.ACTIVE) {
            5
        } else {
            2
        }
        val key = parsed.getString("key", "")
        val env = Fx3DWorldEnvelope(
            action = Fx3DWorldAction.PUSH,
            namespace = parsed.getString("namespace", CMD_NAMESPACE),
            group = parsed.getString("group", "cmd_fx"),
            slotId = key,
            key = key,
            dimension = dim,
            hasWorldPos = true,
            worldX = x,
            worldY = y,
            worldZ = z,
            lifeMode = lifeMode,
            priority = prio.coerceIn(0, 10),
            stayMs = parsed.getDurationMs("stay", 4500).coerceIn(100, 3_600_000),
            fadeInMs = parsed.getDurationMs("fadeIn", 200).coerceIn(0, 30_000),
            fadeOutMs = parsed.getDurationMs("fadeOut", 500).coerceIn(0, 30_000),
            shapes = listOf(
                Fx3DWorldShapeSpec(
                    id = "cmd_${kind.wireName}",
                    kind = kind,
                    radius = radius,
                    height = parsed.getDouble("height", defaultHeight.toDouble()).toFloat().coerceIn(0.05f, 48.0f),
                    width = parsed.getDouble("width", 0.14).toFloat().coerceIn(0.02f, 8.0f),
                    colorRgb = parsed.getColorRgb("color", 0x70E6FF),
                    alpha = parsed.getDouble("alpha", 0.88).toFloat().coerceIn(0.05f, 1.0f),
                    speed = parsed.getDouble("speed", 1.0).toFloat().coerceIn(-16.0f, 16.0f),
                    segments = parsed.getInt("segments", 24).coerceIn(6, 96),
                    turns = parsed.getDouble("turns", 2.0).toFloat().coerceIn(0.25f, 12.0f),
                    tiltXDeg = parsed.getDouble("tiltX", 0.0).toFloat(),
                    tiltYDeg = parsed.getDouble("tiltY", 0.0).toFloat(),
                    tiltZDeg = parsed.getDouble("tiltZ", 0.0).toFloat(),
                    blendMode = Fx3DBlendMode.parseOrWarn(parsed.getString("blend", "additive"), "cmd_fx", Fx3DBlendMode.ADDITIVE),
                    seeThrough = parsed.getBoolean("seeThrough", false)
                )
            )
        )
        val delivered = Fx3DWorldServerDispatcher.sendNear(level, x, y, z, broadcastRange, env)
        return if (delivered > 0) {
            source.sendSuccess({ BusMessages.ui("epiphy_fx3d.cmd.emit.ok", kind.wireName, String.format(Locale.ROOT, "%.1f", radius), delivered) }, false)
            delivered
        } else {
            source.sendFailure(BusMessages.ui("epiphy_fx3d.cmd.emit.failed", kind.wireName))
            0
        }
    }

    private fun executePreset(source: CommandSourceStack, presetName: String, range: Double): Int {
        val rawMap = EpiphyRuntime.resolvePresetMap("fx3d.world", V7Capability.FX3D_WORLD, presetName)
            ?: EpiphyRuntime.resolvePresetMap("fx3d.world", V7Capability.FX3D_POINT_INSTANCE, presetName)?.let { pt ->
                // 将 fx3d.point_instance 独立预设自动包装为世界 3D point_instance 封包以便直接预览播放
                val shapeMap = LinkedHashMap<String, Any?>(pt)
                shapeMap.putIfAbsent("kind", "point_instance")
                mapOf("shapes" to listOf(shapeMap), "stay" to "5 s")
            }
        if (rawMap == null) {
            source.sendFailure(BusMessages.ui("epiphy_fx3d.cmd.preset.missing", presetName))
            return 0
        }
        val pos = source.position
        val env = Fx3DWorldEnvelopeParser.parsePureEnvelope(rawMap).copy(
            dimension = source.level.dimension().location().toString(),
            hasWorldPos = true,
            worldX = pos.x,
            worldY = pos.y + 0.8,
            worldZ = pos.z
        )
        val delivered = Fx3DWorldServerDispatcher.sendNear(source.level, pos.x, pos.y + 0.8, pos.z, range, env)
        source.sendSuccess({ BusMessages.ui("epiphy_fx3d.cmd.preset.ok", presetName, delivered) }, false)
        return delivered
    }

    private fun executeListPresets(source: CommandSourceStack): Int {
        val presets = EpiphyRuntime.listPresetIds("fx3d.world", V7Capability.FX3D_WORLD, V7Capability.FX3D_POINT_INSTANCE)
        source.sendSuccess({ BusMessages.ui("epiphy_fx3d.cmd.presets.shapes", SHAPE_SUGGESTIONS.joinToString(", ")) }, false)
        if (presets.isEmpty()) {
            source.sendSuccess({ BusMessages.ui("epiphy_fx3d.cmd.presets.empty") }, false)
        } else {
            source.sendSuccess({ BusMessages.ui("epiphy_fx3d.cmd.presets.header", presets.size) }, false)
            for (id in presets.take(24)) {
                val btn = Component.literal("  §b▸ §f$id ")
                    .append(
                        Component.literal("§a[▶]")
                            .withStyle { st ->
                                st.withClickEvent(ClickEvent(ClickEvent.Action.RUN_COMMAND, "/epiphy fx3d preset $id"))
                                    .withHoverEvent(HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("/epiphy fx3d preset $id")))
                            }
                    )
                source.sendSuccess({ btn }, false)
            }
        }
        return presets.size
    }

    private fun executeStop(source: CommandSourceStack, target: String): Int {
        val clean = target.trim().ifEmpty { "*" }
        val env = Fx3DWorldEnvelope(
            action = Fx3DWorldAction.DEACTIVATE,
            namespace = "*",
            group = if (clean == "*") "*" else clean,
            slotId = if (clean == "*") "*" else clean,
            key = if (clean == "*") "*" else clean,
            priority = 10,
            fadeOutMs = 500
        )
        var sent = 0
        for (lvl in source.server.allLevels) {
            sent += Fx3DWorldServerDispatcher.sendInDimension(lvl, env)
        }
        source.sendSuccess({ BusMessages.ui("epiphy_fx3d.cmd.stop.ok", clean, sent) }, false)
        return sent
    }

    private fun executeClear(source: CommandSourceStack, rawNamespace: String?): Int {
        val ns = rawNamespace?.trim().orEmpty()
        return if (ns.isEmpty() || ns == "*") {
            Fx3DWorldServerDispatcher.clearAll()
            Fx3DClientBridgeHooks.clearAllLocal?.invoke()
            val env = Fx3DWorldEnvelope(
                action = Fx3DWorldAction.CLEAR,
                namespace = "*",
                group = "*",
                priority = 10
            )
            for (lvl in source.server.allLevels) {
                Fx3DWorldServerDispatcher.sendInDimension(lvl, env)
            }
            source.sendSuccess({ BusMessages.ui("epiphy_fx3d.cmd.clear.all") }, false)
            1
        } else {
            Fx3DWorldServerDispatcher.clearByOwnerNamespace(ns)
            val env = Fx3DWorldEnvelope(
                action = Fx3DWorldAction.CLEAR,
                namespace = ns,
                group = "*",
                priority = 10
            )
            var sent = 0
            for (lvl in source.server.allLevels) {
                sent += Fx3DWorldServerDispatcher.sendInDimension(lvl, env)
            }
            source.sendSuccess({ BusMessages.ui("epiphy_fx3d.cmd.clear.ns", ns, sent) }, false)
            1
        }
    }
}
