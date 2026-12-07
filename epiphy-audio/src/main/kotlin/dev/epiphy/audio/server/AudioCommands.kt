// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.server

import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.suggestion.SuggestionProvider
import dev.epiphy.api.spec.EpiphyProtocolSpec
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.audio.common.AudioAnchor
import dev.epiphy.audio.common.AudioCategory
import dev.epiphy.audio.common.AudioConstants
import dev.epiphy.audio.common.AudioFalloff
import dev.epiphy.core.command.EpiphySubcommandRegistry
import dev.epiphy.core.i18n.BusMessages
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.SharedSuggestionProvider
import net.minecraft.commands.arguments.DimensionArgument
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.commands.arguments.coordinates.Vec3Argument
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.eventbus.api.IEventBus
import java.util.Locale

/**
 * `/epiphy audio` 原生 V7 扁平语法服务端指令集（全量通过 [BusMessages] 输出双语提示，零硬编码单语文案）。
 *
 * 工作机制：
 * 1. 统一复用 `:epiphy-api` 的 [V7FlatSpecParser] 解析无包裹 V7 声场参数（`loop`、`falloff`、`range`、`volume`、`pitch`、
 *    `fadeIn`、`fadeOut`、`duck`、`duration`、`category`、`key`、`tag`、`group`、`priority` 等），共享 [SPEC_SCHEMA] 驱动 Tab 补全；
 * 2. 支持 `play`/`follow`/`at`/`pos`/`dim`/`all`/`update`/`stop`/`stoptag`/`stopall`/`stopsound`/`stopfor`/`list`/`info`/`status`，
 *    音源标识兼容原版 `namespace:path`、客户端本地 `file:<relPath>` 与服务端显式下放 `server:<relPath>`。
 *
 * 已知边界：
 * - 本类严格位于双端安全的服务端包路径，零客户端音频类引用；
 * - 玩家层级自助授权依赖 `core-bus` 权限阀开启对应 `audio` 作用域；`core-lite` 仅允许控制台与真实 OP 执行。
 */
object AudioCommands {

    val SPEC_SCHEMA: V7FlatSpecParser.Schema = V7FlatSpecParser.Schema.builder(false)
        .field("loop", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_audio.cmd.param.loop")
        .field("falloff", V7FlatSpecParser.FieldType.ENUM, "epiphy_audio.cmd.param.falloff", "linear", "smooth", "cutoff", "flat", "custom")
        .field("curvePoints", V7FlatSpecParser.FieldType.STRING, "epiphy_audio.cmd.param.curvePoints")
        .field("range", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_audio.cmd.param.range")
        .field("volume", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_audio.cmd.param.volume")
        .field("pitch", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_audio.cmd.param.pitch")
        .field("fadeIn", V7FlatSpecParser.FieldType.DURATION_MS, "epiphy_audio.cmd.param.fadeIn")
        .field("fadeOut", V7FlatSpecParser.FieldType.DURATION_MS, "epiphy_audio.cmd.param.fadeOut")
        .field("duck", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_audio.cmd.param.duck")
        .field("duration", V7FlatSpecParser.FieldType.DURATION_MS, "epiphy_audio.cmd.param.duration")
        .field(
            "category",
            V7FlatSpecParser.FieldType.ENUM,
            "epiphy_audio.cmd.param.category",
            "records", "music", "master", "ambient", "block", "hostile", "neutral", "player", "weather", "voice"
        )
        .field("key", V7FlatSpecParser.FieldType.STRING, "epiphy_audio.cmd.param.key")
        .field("tag", V7FlatSpecParser.FieldType.STRING, "epiphy_audio.cmd.param.tag")
        .field("group", V7FlatSpecParser.FieldType.STRING, "epiphy_audio.cmd.param.group")
        .field("priority", V7FlatSpecParser.FieldType.ENUM, "epiphy_audio.cmd.param.priority", "low", "normal", "high", "critical", "active")
        .alias("vol", "volume")
        .alias("pit", "pitch")
        .alias("radius", "range")
        .alias("r", "range")
        .alias("mode", "falloff")
        .alias("cat", "category")
        .alias("stay", "duration")
        .alias("dur", "duration")
        .alias("duckMusic", "duck")
        .alias("fadein", "fadeIn")
        .alias("fadeout", "fadeOut")
        .bareWord("loop", "loop", "true")
        .bareWord("once", "loop", "false")
        .bareWord("linear", "falloff", "linear")
        .bareWord("smooth", "falloff", "smooth")
        .bareWord("cutoff", "falloff", "cutoff")
        .bareWord("flat", "falloff", "flat")
        .bareWord("custom", "falloff", "custom")
        .bareWord("duck", "duck", "true")
        .build()

    /**
     * 可选外部回调：由 Stage 3 的服务端共享资产索引注入 `server:<relPath>` Tab 补全候选项。
     */
    @Volatile
    var sharedAudioCandidatesProvider: (() -> List<String>)? = null

    fun registerEvents(@Suppress("UNUSED_PARAMETER") forgeBus: IEventBus) {
        sharedAudioCandidatesProvider = {
            dev.epiphy.core.network.EpiphyAssetDistributionService.listSharedAssets(setOf("wav", "ogg", "mp3", "flac"))
        }
        EpiphySubcommandRegistry.register(
            name = "audio",
            scope = "audio",
            summary = "epiphy_audio.cmd.summary",
            scopes = listOf(
                "audio" to "epiphy_audio.cmd.scope.root",
                "audio.play" to "epiphy_audio.cmd.scope.play",
                "audio.update" to "epiphy_audio.cmd.scope.update",
                "audio.stop" to "epiphy_audio.cmd.scope.stop",
                "audio.status" to "epiphy_audio.cmd.scope.status"
            ),
            helpItems = listOf(
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy audio play <players> <sound|file:|server:> [opts...]",
                    descKey = "epiphy_audio.cmd.help.play",
                    clickCommand = "/epiphy audio play @s minecraft:music_disc.otherside loop volume=1.0",
                    runDirectly = false,
                    scope = "audio.play"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy audio follow <entity> <sound|file:|server:> [opts...]",
                    descKey = "epiphy_audio.cmd.help.follow",
                    clickCommand = "/epiphy audio follow @s minecraft:block.bell.resonate loop range=48 falloff=linear",
                    runDirectly = false,
                    scope = "audio.play"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy audio at <x y z> \"<sound|file:|server:>\" [opts...]",
                    descKey = "epiphy_audio.cmd.help.at",
                    clickCommand = "/epiphy audio at ~ ~ ~ \"minecraft:music_disc.otherside\" loop range=30 falloff=smooth fadeIn=1s",
                    runDirectly = false,
                    scope = "audio.play"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy audio pos <dim> <x y z> <sound> [opts...]",
                    descKey = "epiphy_audio.cmd.help.pos",
                    clickCommand = "/epiphy audio pos minecraft:overworld ~ ~ ~ ",
                    runDirectly = false,
                    scope = "audio.play"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy audio dim <dim> <sound> [opts...] | all <sound> [opts...]",
                    descKey = "epiphy_audio.cmd.help.broadcast",
                    clickCommand = "/epiphy audio all ",
                    runDirectly = false,
                    scope = "audio.play"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy audio update <idOrKey> <volume=/pitch=/range=...>",
                    descKey = "epiphy_audio.cmd.help.update",
                    clickCommand = "/epiphy audio update ",
                    runDirectly = false,
                    scope = "audio.update"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy audio stop <idOrKey> [fadeOut] | stoptag | stopall | stopsound | stopfor",
                    descKey = "epiphy_audio.cmd.help.stop",
                    clickCommand = "/epiphy audio stopall 500ms",
                    runDirectly = true,
                    scope = "audio.stop"
                ),
                EpiphySubcommandRegistry.CommandHelpItem(
                    syntax = "/epiphy audio list | info <idOrKey> | status",
                    descKey = "epiphy_audio.cmd.help.list",
                    clickCommand = "/epiphy audio list",
                    runDirectly = true,
                    scope = "audio.status"
                )
            ),
            paramGuides = listOf(
                "loop | once | falloff=linear|smooth|cutoff|flat" to "epiphy_audio.cmd.param.falloff",
                "range=1~512 | volume=0~2 | pitch=0.5~2 | duck=true|false" to "epiphy_audio.cmd.param.range",
                "fadeIn=1s | fadeOut=1s | duration=10s | category=records|music" to "epiphy_audio.cmd.param.fadeIn",
                "key=<id> | tag=<tag> | group=<grp> | file:<path> | server:<path>" to "epiphy_audio.cmd.param.key"
            )
        ) { authorize ->
            buildAudioNode(authorize)
        }
    }

    private fun buildAudioNode(
        authorize: (CommandSourceStack, String) -> Boolean
    ): LiteralArgumentBuilder<CommandSourceStack> {
        val optsSuggest = EpiphySubcommandRegistry.suggestFlatSpec(SPEC_SCHEMA)
        val soundSuggest = SuggestionProvider<CommandSourceStack> { _, builder ->
            val candidates = LinkedHashSet<String>()
            // StringArgumentType.string() 遇到冒号需双引号包裹，自动给所有含冒号候选加引号避免 Brigadier 解析中断
            candidates.add("\"minecraft:music_disc.otherside\"")
            candidates.add("\"minecraft:block.bell.resonate\"")
            candidates.add("\"file:\"")
            candidates.add("\"server:\"")
            sharedAudioCandidatesProvider?.invoke()?.forEach { candidates.add("\"server:$it\"") }
            SharedSuggestionProvider.suggest(candidates, builder)
        }
        val handleSuggest = SuggestionProvider<CommandSourceStack> { _, builder ->
            val cands = LinkedHashSet<String>()
            for (h in AudioServerScheduler.snapshotHandles()) {
                cands.add(h.id.toString())
                if (h.request.key.isNotEmpty()) cands.add(h.request.key)
            }
            SharedSuggestionProvider.suggest(cands, builder)
        }

        return Commands.literal("audio")
            .then(
                Commands.literal("play")
                    .then(
                        Commands.argument("targets", EntityArgument.players())
                            .then(
                                Commands.argument("soundId", StringArgumentType.string())
                                    .suggests(soundSuggest)
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "audio.play")) return@executes 0
                                        val players = EntityArgument.getPlayers(ctx, "targets")
                                        executePlayRequest(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "soundId"),
                                            AudioAnchor.Global2D,
                                            AudioServerScheduler.AudienceMode.PLAYERS,
                                            players.map { it.uuid }.toSet(),
                                            ""
                                        )
                                    }
                                    .then(
                                        Commands.argument("opts", StringArgumentType.greedyString())
                                            .suggests(optsSuggest)
                                            .executes { ctx ->
                                                if (!authorize(ctx.source, "audio.play")) return@executes 0
                                                val players = EntityArgument.getPlayers(ctx, "targets")
                                                executePlayRequest(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "soundId"),
                                                    AudioAnchor.Global2D,
                                                    AudioServerScheduler.AudienceMode.PLAYERS,
                                                    players.map { it.uuid }.toSet(),
                                                    StringArgumentType.getString(ctx, "opts")
                                                )
                                            }
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("follow")
                    .then(
                        Commands.argument("entity", EntityArgument.entity())
                            .then(
                                Commands.argument("soundId", StringArgumentType.string())
                                    .suggests(soundSuggest)
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "audio.play")) return@executes 0
                                        val ent = EntityArgument.getEntity(ctx, "entity")
                                        val dim = ent.level().dimension().location().toString()
                                        executePlayRequest(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "soundId"),
                                            AudioAnchor.EntityFollow(dim, ent.stringUUID, ent.id),
                                            AudioServerScheduler.AudienceMode.NEAR,
                                            emptySet(),
                                            ""
                                        )
                                    }
                                    .then(
                                        Commands.argument("opts", StringArgumentType.greedyString())
                                            .suggests(optsSuggest)
                                            .executes { ctx ->
                                                if (!authorize(ctx.source, "audio.play")) return@executes 0
                                                val ent = EntityArgument.getEntity(ctx, "entity")
                                                val dim = ent.level().dimension().location().toString()
                                                executePlayRequest(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "soundId"),
                                                    AudioAnchor.EntityFollow(dim, ent.stringUUID, ent.id),
                                                    AudioServerScheduler.AudienceMode.NEAR,
                                                    emptySet(),
                                                    StringArgumentType.getString(ctx, "opts")
                                                )
                                            }
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("at")
                    .then(
                        Commands.argument("pos", Vec3Argument.vec3())
                            .then(
                                Commands.argument("soundId", StringArgumentType.string())
                                    .suggests(soundSuggest)
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "audio.play")) return@executes 0
                                        val p = Vec3Argument.getVec3(ctx, "pos")
                                        val dim = ctx.source.level.dimension().location().toString()
                                        executePlayRequest(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "soundId"),
                                            AudioAnchor.FixedPos(dim, p.x, p.y, p.z),
                                            AudioServerScheduler.AudienceMode.NEAR,
                                            emptySet(),
                                            ""
                                        )
                                    }
                                    .then(
                                        Commands.argument("opts", StringArgumentType.greedyString())
                                            .suggests(optsSuggest)
                                            .executes { ctx ->
                                                if (!authorize(ctx.source, "audio.play")) return@executes 0
                                                val p = Vec3Argument.getVec3(ctx, "pos")
                                                val dim = ctx.source.level.dimension().location().toString()
                                                executePlayRequest(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "soundId"),
                                                    AudioAnchor.FixedPos(dim, p.x, p.y, p.z),
                                                    AudioServerScheduler.AudienceMode.NEAR,
                                                    emptySet(),
                                                    StringArgumentType.getString(ctx, "opts")
                                                )
                                            }
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("pos")
                    .then(
                        Commands.argument("dimension", DimensionArgument.dimension())
                            .then(
                                Commands.argument("pos", Vec3Argument.vec3())
                                    .then(
                                        Commands.argument("soundId", StringArgumentType.string())
                                            .suggests(soundSuggest)
                                            .executes { ctx ->
                                                if (!authorize(ctx.source, "audio.play")) return@executes 0
                                                val dim = DimensionArgument.getDimension(ctx, "dimension").dimension().location().toString()
                                                val p = Vec3Argument.getVec3(ctx, "pos")
                                                executePlayRequest(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "soundId"),
                                                    AudioAnchor.FixedPos(dim, p.x, p.y, p.z),
                                                    AudioServerScheduler.AudienceMode.NEAR,
                                                    emptySet(),
                                                    ""
                                                )
                                            }
                                            .then(
                                                Commands.argument("opts", StringArgumentType.greedyString())
                                                    .suggests(optsSuggest)
                                                    .executes { ctx ->
                                                        if (!authorize(ctx.source, "audio.play")) return@executes 0
                                                        val dim = DimensionArgument.getDimension(ctx, "dimension").dimension().location().toString()
                                                        val p = Vec3Argument.getVec3(ctx, "pos")
                                                        executePlayRequest(
                                                            ctx.source,
                                                            StringArgumentType.getString(ctx, "soundId"),
                                                            AudioAnchor.FixedPos(dim, p.x, p.y, p.z),
                                                            AudioServerScheduler.AudienceMode.NEAR,
                                                            emptySet(),
                                                            StringArgumentType.getString(ctx, "opts")
                                                        )
                                                    }
                                            )
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("dim")
                    .then(
                        Commands.argument("dimension", DimensionArgument.dimension())
                            .then(
                                Commands.argument("soundId", StringArgumentType.string())
                                    .suggests(soundSuggest)
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "audio.play")) return@executes 0
                                        val dim = DimensionArgument.getDimension(ctx, "dimension").dimension().location().toString()
                                        executePlayRequest(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "soundId"),
                                            AudioAnchor.FixedPos(dim, 0.0, 0.0, 0.0),
                                            AudioServerScheduler.AudienceMode.DIMENSION,
                                            emptySet(),
                                            "flat"
                                        )
                                    }
                                    .then(
                                        Commands.argument("opts", StringArgumentType.greedyString())
                                            .suggests(optsSuggest)
                                            .executes { ctx ->
                                                if (!authorize(ctx.source, "audio.play")) return@executes 0
                                                val dim = DimensionArgument.getDimension(ctx, "dimension").dimension().location().toString()
                                                executePlayRequest(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "soundId"),
                                                    AudioAnchor.FixedPos(dim, 0.0, 0.0, 0.0),
                                                    AudioServerScheduler.AudienceMode.DIMENSION,
                                                    emptySet(),
                                                    StringArgumentType.getString(ctx, "opts")
                                                )
                                            }
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("all")
                    .then(
                        Commands.argument("soundId", StringArgumentType.string())
                            .suggests(soundSuggest)
                            .executes { ctx ->
                                if (!authorize(ctx.source, "audio.play")) return@executes 0
                                executePlayRequest(
                                    ctx.source,
                                    StringArgumentType.getString(ctx, "soundId"),
                                    AudioAnchor.Global2D,
                                    AudioServerScheduler.AudienceMode.ALL,
                                    emptySet(),
                                    "flat"
                                )
                            }
                            .then(
                                Commands.argument("opts", StringArgumentType.greedyString())
                                    .suggests(optsSuggest)
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "audio.play")) return@executes 0
                                        executePlayRequest(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "soundId"),
                                            AudioAnchor.Global2D,
                                            AudioServerScheduler.AudienceMode.ALL,
                                            emptySet(),
                                            StringArgumentType.getString(ctx, "opts")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("update")
                    .then(
                        Commands.argument("idOrKey", StringArgumentType.word())
                            .suggests(handleSuggest)
                            .then(
                                Commands.argument("opts", StringArgumentType.greedyString())
                                    .suggests(optsSuggest)
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "audio.update")) return@executes 0
                                        executeUpdate(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "idOrKey"),
                                            StringArgumentType.getString(ctx, "opts")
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
                        Commands.argument("idOrKey", StringArgumentType.word())
                            .suggests(handleSuggest)
                            .executes { ctx ->
                                if (!authorize(ctx.source, "audio.stop")) return@executes 0
                                val ok = AudioServerScheduler.stopByIdOrKey(StringArgumentType.getString(ctx, "idOrKey"))
                                val count = if (ok) 1 else 0
                                ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.stop.ok", count) }, false)
                                count
                            }
                            .then(
                                Commands.argument("fadeOut", StringArgumentType.word())
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "audio.stop")) return@executes 0
                                        val fadeMs = parseDurationMsToken(StringArgumentType.getString(ctx, "fadeOut"), 600)
                                        val ok = AudioServerScheduler.stopByIdOrKey(StringArgumentType.getString(ctx, "idOrKey"), fadeMs)
                                        val count = if (ok) 1 else 0
                                        ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.stop.ok", count) }, false)
                                        count
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("stoptag")
                    .then(
                        Commands.argument("tag", StringArgumentType.word())
                            .executes { ctx ->
                                if (!authorize(ctx.source, "audio.stop")) return@executes 0
                                val stopped = AudioServerScheduler.stopByTag(StringArgumentType.getString(ctx, "tag"))
                                ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.stop.ok", stopped) }, false)
                                stopped
                            }
                            .then(
                                Commands.argument("fadeOut", StringArgumentType.word())
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "audio.stop")) return@executes 0
                                        val fadeMs = parseDurationMsToken(StringArgumentType.getString(ctx, "fadeOut"), 600)
                                        val stopped = AudioServerScheduler.stopByTag(StringArgumentType.getString(ctx, "tag"), fadeMs)
                                        ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.stop.ok", stopped) }, false)
                                        stopped
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("stopall")
                    .executes { ctx ->
                        if (!authorize(ctx.source, "audio.stop")) return@executes 0
                        val stopped = AudioServerScheduler.stopAll()
                        ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.stop.ok", stopped) }, false)
                        stopped
                    }
                    .then(
                        Commands.argument("fadeOut", StringArgumentType.word())
                            .executes { ctx ->
                                if (!authorize(ctx.source, "audio.stop")) return@executes 0
                                val fadeMs = parseDurationMsToken(StringArgumentType.getString(ctx, "fadeOut"), 600)
                                val stopped = AudioServerScheduler.stopAll(fadeMs)
                                ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.stop.ok", stopped) }, false)
                                stopped
                            }
                    )
            )
            .then(
                Commands.literal("stopsound")
                    .then(
                        Commands.argument("soundId", StringArgumentType.string())
                            .suggests(soundSuggest)
                            .executes { ctx ->
                                if (!authorize(ctx.source, "audio.stop")) return@executes 0
                                val stopped = AudioServerScheduler.stopBySoundId(StringArgumentType.getString(ctx, "soundId"))
                                ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.stop.ok", stopped) }, false)
                                stopped
                            }
                            .then(
                                Commands.argument("targets", EntityArgument.players())
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "audio.stop")) return@executes 0
                                        val uuids = EntityArgument.getPlayers(ctx, "targets").map { it.uuid }.toSet()
                                        val stopped = AudioServerScheduler.stopBySoundId(StringArgumentType.getString(ctx, "soundId"), uuids)
                                        ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.stop.ok", stopped) }, false)
                                        stopped
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("stopfor")
                    .then(
                        Commands.argument("targets", EntityArgument.players())
                            .executes { ctx ->
                                if (!authorize(ctx.source, "audio.stop")) return@executes 0
                                val uuids = EntityArgument.getPlayers(ctx, "targets").map { it.uuid }.toSet()
                                val stopped = AudioServerScheduler.stopForPlayers(uuids)
                                ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.stop.ok", stopped) }, false)
                                stopped
                            }
                            .then(
                                Commands.argument("soundId", StringArgumentType.string())
                                    .suggests(soundSuggest)
                                    .executes { ctx ->
                                        if (!authorize(ctx.source, "audio.stop")) return@executes 0
                                        val uuids = EntityArgument.getPlayers(ctx, "targets").map { it.uuid }.toSet()
                                        val stopped = AudioServerScheduler.stopForPlayers(uuids, StringArgumentType.getString(ctx, "soundId"))
                                        ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.stop.ok", stopped) }, false)
                                        stopped
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("list")
                    .executes { ctx ->
                        if (!authorize(ctx.source, "audio.status")) return@executes 0
                        val handles = AudioServerScheduler.snapshotHandles()
                        if (handles.isEmpty()) {
                            ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.list.empty") }, false)
                        } else {
                            ctx.source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.list.header", handles.size) }, false)
                            for (h in handles.take(20)) {
                                val keyTag = if (h.request.key.isNotEmpty()) " key=${h.request.key}" else ""
                                val row = Component.literal("  §e#${h.id} §f${h.request.soundId}§7$keyTag (listeners=${h.activeListeners.size}) ")
                                    .append(
                                        Component.literal("§b[ℹ]")
                                            .withStyle { st ->
                                                st.withClickEvent(ClickEvent(ClickEvent.Action.RUN_COMMAND, "/epiphy audio info ${h.id}"))
                                                    .withHoverEvent(HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("/epiphy audio info ${h.id}")))
                                            }
                                    )
                                    .append(Component.literal(" "))
                                    .append(
                                        Component.literal("§c[⏹]")
                                            .withStyle { st ->
                                                st.withClickEvent(ClickEvent(ClickEvent.Action.RUN_COMMAND, "/epiphy audio stop ${h.id}"))
                                                    .withHoverEvent(HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("/epiphy audio stop ${h.id}")))
                                            }
                                    )
                                ctx.source.sendSuccess({ row }, false)
                            }
                        }
                        handles.size
                    }
            )
            .then(
                Commands.literal("info")
                    .then(
                        Commands.argument("idOrKey", StringArgumentType.word())
                            .suggests(handleSuggest)
                            .executes { ctx ->
                                if (!authorize(ctx.source, "audio.status")) return@executes 0
                                val token = StringArgumentType.getString(ctx, "idOrKey")
                                val h = AudioServerScheduler.findHandle(token)
                                if (h == null) {
                                    ctx.source.sendFailure(BusMessages.ui("epiphy_audio.cmd.handle.missing", token))
                                    return@executes 0
                                }
                                ctx.source.sendSuccess(
                                    {
                                        BusMessages.ui(
                                            "epiphy_audio.cmd.info",
                                            h.id,
                                            h.request.soundId,
                                            h.request.falloff.name.lowercase(Locale.ROOT),
                                            String.format(Locale.ROOT, "%.2f", h.volume),
                                            String.format(Locale.ROOT, "%.2f", h.pitch),
                                            String.format(Locale.ROOT, "%.1f", h.range),
                                            h.activeListeners.size
                                        )
                                    },
                                    false
                                )
                                1
                            }
                    )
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

    private fun parseDurationMsToken(raw: String, fallbackMs: Int): Int {
        val parsed = V7FlatSpecParser.parse("fadeOut=$raw", SPEC_SCHEMA)
        return parsed.getDurationMs("fadeOut", fallbackMs).coerceIn(0, 30_000)
    }

    private fun executePlayRequest(
        source: CommandSourceStack,
        soundId: String,
        anchor: AudioAnchor,
        audience: AudioServerScheduler.AudienceMode,
        targetUuids: Set<java.util.UUID>,
        rawOpts: String
    ): Int {
        val parsed = V7FlatSpecParser.parse(rawOpts, SPEC_SCHEMA)
        if (parsed.unknownKeys().isNotEmpty()) {
            source.sendSuccess(
                { BusMessages.ui("epiphy_audio.cmd.unknown_opts", parsed.unknownKeys().joinToString(", ")) },
                false
            )
        }
        val loop = parsed.getBoolean("loop", false)
        val category = AudioCategory.parse(parsed.getString("category", "records"))
        val falloff = AudioFalloff.parse(
            parsed.getString("falloff", if (anchor is AudioAnchor.Global2D) "flat" else "linear")
        )
        val customCurveSpec = if (falloff == AudioFalloff.CUSTOM) parsed.getString("curvePoints", "").trim() else ""
        val range = parsed.getDouble("range", AudioConstants.DEFAULT_RANGE.toDouble()).toFloat()
            .coerceIn(AudioConstants.MIN_RANGE, AudioConstants.MAX_RANGE)
        val volume = parsed.getDouble("volume", 1.0).toFloat().coerceIn(0.0f, 2.0f)
        val pitch = parsed.getDouble("pitch", 1.0).toFloat().coerceIn(0.5f, 2.0f)
        val fadeInMs = parsed.getDurationMs("fadeIn", 0).coerceIn(0, 30_000)
        val fadeOutMs = parsed.getDurationMs("fadeOut", 600).coerceIn(0, 30_000)
        val durationMs = parsed.getDurationMs("duration", 0)
        val duck = if (parsed.has("duck")) {
            parsed.getBoolean("duck", false)
        } else {
            loop && (category == AudioCategory.RECORDS || category == AudioCategory.MUSIC)
        }
        val priority = if (parsed.has("priority")) {
            EpiphyProtocolSpec.resolvePriorityLevel(parsed.getString("priority", "normal"), 2)
        } else {
            2
        }

        val id = AudioServerScheduler.play(
            AudioServerScheduler.AudioPlayRequest(
                soundId = soundId.trim(),
                key = parsed.getString("key", ""),
                tag = parsed.getString("tag", ""),
                group = parsed.getString("group", ""),
                category = category,
                falloff = falloff,
                anchor = anchor,
                audience = audience,
                targetPlayerUuids = targetUuids,
                volume = volume,
                pitch = pitch,
                range = range,
                loop = loop,
                durationTicks = if (durationMs > 0) (durationMs / 50L).coerceAtLeast(1L) else 0L,
                fadeInMs = fadeInMs,
                fadeOutMs = fadeOutMs,
                duckVanillaMusic = duck,
                priority = priority.coerceIn(0, 10),
                customCurveSpec = customCurveSpec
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

    private fun executeUpdate(source: CommandSourceStack, idOrKey: String, rawOpts: String): Int {
        val h = AudioServerScheduler.findHandle(idOrKey)
        if (h == null) {
            source.sendFailure(BusMessages.ui("epiphy_audio.cmd.handle.missing", idOrKey))
            return 0
        }
        val parsed = V7FlatSpecParser.parse(rawOpts, SPEC_SCHEMA)
        if (parsed.unknownKeys().isNotEmpty()) {
            source.sendSuccess(
                { BusMessages.ui("epiphy_audio.cmd.unknown_opts", parsed.unknownKeys().joinToString(", ")) },
                false
            )
        }
        val vol = if (parsed.has("volume")) parsed.getDouble("volume", h.volume.toDouble()).toFloat().coerceIn(0f, 2f) else null
        val pit = if (parsed.has("pitch")) parsed.getDouble("pitch", h.pitch.toDouble()).toFloat().coerceIn(0.5f, 2f) else null
        val rng = if (parsed.has("range")) parsed.getDouble("range", h.range.toDouble()).toFloat().coerceIn(AudioConstants.MIN_RANGE, AudioConstants.MAX_RANGE) else null
        val ok = AudioServerScheduler.update(h.id, volume = vol, pitch = pit, range = rng)
        return if (ok) {
            source.sendSuccess({ BusMessages.ui("epiphy_audio.cmd.update.ok", h.id) }, false)
            1
        } else {
            source.sendFailure(BusMessages.ui("epiphy_audio.cmd.handle.missing", idOrKey))
            0
        }
    }
}
