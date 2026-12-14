// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops.server

import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.api.world.WorldOpsGeometry
import dev.epiphy.core.command.EpiphySubcommandRegistry
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.worldops.BlockReplaceRequest
import dev.epiphy.worldops.FluidPurgeRequest
import dev.epiphy.worldops.StructurePlaceRequest
import dev.epiphy.worldops.SurfaceContourRequest
import dev.epiphy.worldops.WeightedBlockEntry
import dev.epiphy.worldops.v7.WorldOpsV7Executor
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.SharedSuggestionProvider
import net.minecraftforge.eventbus.api.IEventBus
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor

/**
 * `/epiphy worldops` 原生服务端指令集（全量复用 `V7FlatSpecParser`、`EpiphySubcommandRegistry` 与 `BusMessages` 双语本地化）。
 *
 * 已知边界：
 * - 严格位于服务端安全包下，零客户端类依赖；执行权限由控制总线 `PermissionPolicy.AUTHORIZED`（或 `core-lite` 管理员守卫）统一裁决。
 */
object WorldOpsCommands {

    val SPEC_SCHEMA: V7FlatSpecParser.Schema = V7FlatSpecParser.Schema.builder(false)
        .field("radius", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_worldops.cmd.help.purge")
        .field("padding", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_worldops.cmd.help.purge")
        .field("depth", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_worldops.cmd.help.carve")
        .field("width", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_worldops.cmd.help.contour")
        .field("thickness", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_worldops.cmd.help.contour")
        .field("shape", V7FlatSpecParser.FieldType.ENUM, "epiphy_worldops.cmd.help.replace", "sphere", "box", "shell", "cylinder", "column_sphere", "crater")
        .field("block", V7FlatSpecParser.FieldType.STRING, "epiphy_worldops.cmd.help.replace")
        .field("palette", V7FlatSpecParser.FieldType.STRING, "epiphy_worldops.cmd.help.replace")
        .field("from", V7FlatSpecParser.FieldType.STRING, "epiphy_worldops.cmd.help.replace")
        .field("exclude", V7FlatSpecParser.FieldType.STRING, "epiphy_worldops.cmd.help.purge")
        .field("rotation", V7FlatSpecParser.FieldType.ENUM, "epiphy_worldops.cmd.help.structure", "0", "90", "180", "270")
        .field("mirror", V7FlatSpecParser.FieldType.ENUM, "epiphy_worldops.cmd.help.structure", "none", "left_right", "front_back")
        .field("undo", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_worldops.cmd.help.undo")
        .field("snap", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_worldops.cmd.help.structure")
        .field("center", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_worldops.cmd.help.structure")
        .field("offsetY", V7FlatSpecParser.FieldType.DOUBLE, "epiphy_worldops.cmd.help.structure")
        .field("disc", V7FlatSpecParser.FieldType.BOOLEAN, "epiphy_worldops.cmd.help.contour")
        .field("tag", V7FlatSpecParser.FieldType.STRING, "epiphy_worldops.cmd.help.status")
        .alias("r", "radius")
        .alias("blockId", "block")
        .alias("fill", "block")
        .alias("recordUndo", "undo")
        .alias("snapToSurface", "snap")
        .bareWord("undo", "undo", "true")
        .bareWord("disc", "disc", "true")
        .build()

    fun registerEvents(@Suppress("UNUSED_PARAMETER") forgeBus: IEventBus) {
        EpiphySubcommandRegistry.register(
            name = "worldops",
            scope = "worldops",
            summary = "epiphy_worldops.cmd.summary",
            scopes = listOf(
                "worldops.status" to "epiphy_worldops.scope.status",
                "worldops.purge" to "epiphy_worldops.scope.purge",
                "worldops.place" to "epiphy_worldops.scope.place",
                "worldops.cancel" to "epiphy_worldops.scope.cancel"
            ),
            helpItems = listOf(
                EpiphySubcommandRegistry.CommandHelpItem("/epiphy worldops status", "epiphy_worldops.cmd.help.status", "/epiphy worldops status", runDirectly = true, scope = "worldops.status"),
                EpiphySubcommandRegistry.CommandHelpItem("/epiphy worldops list", "epiphy_worldops.cmd.help.list", "/epiphy worldops list", runDirectly = true, scope = "worldops.status"),
                EpiphySubcommandRegistry.CommandHelpItem("/epiphy worldops purge [r=32 padding=12 undo=true]", "epiphy_worldops.cmd.help.purge", "/epiphy worldops purge r=24 undo=true", runDirectly = false, scope = "worldops.purge"),
                EpiphySubcommandRegistry.CommandHelpItem("/epiphy worldops sweep [r=24 padding=8 undo=true]", "epiphy_worldops.cmd.help.sweep", "/epiphy worldops sweep r=24 undo=true", runDirectly = false, scope = "worldops.purge"),
                EpiphySubcommandRegistry.CommandHelpItem("/epiphy worldops replace [r=12 block=minecraft:stone undo=true]", "epiphy_worldops.cmd.help.replace", "/epiphy worldops replace r=10 block=minecraft:stone undo=true", runDirectly = false, scope = "worldops.place"),
                EpiphySubcommandRegistry.CommandHelpItem("/epiphy worldops contour [r=16 width=2 thickness=3 block=minecraft:obsidian undo=true]", "epiphy_worldops.cmd.help.contour", "/epiphy worldops contour r=16 width=2 thickness=3 block=minecraft:obsidian undo=true", runDirectly = false, scope = "worldops.place"),
                EpiphySubcommandRegistry.CommandHelpItem("/epiphy worldops carve [r=16 depth=10 undo=true]", "epiphy_worldops.cmd.help.carve", "/epiphy worldops carve r=16 depth=10 undo=true", runDirectly = false, scope = "worldops.place"),
                EpiphySubcommandRegistry.CommandHelpItem("/epiphy worldops structure <templateId> [rotation=0 snap=true undo=true]", "epiphy_worldops.cmd.help.structure", "/epiphy worldops structure \"minecraft:igloo/top\" snap=true undo=true", runDirectly = false, scope = "worldops.place"),
                EpiphySubcommandRegistry.CommandHelpItem("/epiphy worldops undo <jobId> [force]", "epiphy_worldops.cmd.help.undo", "/epiphy worldops undo ", runDirectly = false, scope = "worldops.cancel"),
                EpiphySubcommandRegistry.CommandHelpItem("/epiphy worldops cancel <jobId|all>", "epiphy_worldops.cmd.help.cancel", "/epiphy worldops cancel ", runDirectly = false, scope = "worldops.cancel")
            ),
            nodeBuilder = ::buildNode
        )
    }

    internal sealed interface CancelCommandDecision {
        data class RequireConfirm(val activeCount: Int) : CancelCommandDecision
        data object ConfirmationAborted : CancelCommandDecision
        data class Executed(val cancelledCount: Int) : CancelCommandDecision
        data object NoneMatched : CancelCommandDecision
    }

    private const val CANCEL_CONFIRM_TTL_MS = 60_000L
    private val pendingCancelAllByActor = ConcurrentHashMap<String, Long>()

    internal fun clearPendingConfirmationsForTest() {
        pendingCancelAllByActor.clear()
    }

    internal fun evaluateCancelCommand(
        actorKey: String,
        rawTarget: String,
        confirmToken: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): CancelCommandDecision {
        val normActor = actorKey.trim().lowercase(Locale.ROOT).ifEmpty { "unknown" }
        val cleanTarget = rawTarget.trim()
        val cleanConfirm = confirmToken?.trim()?.lowercase(Locale.ROOT).orEmpty()

        if (cleanTarget.equals("abort", ignoreCase = true) || cleanConfirm == "abort" || cleanConfirm == "cancel") {
            pendingCancelAllByActor.remove(normActor)
            return CancelCommandDecision.ConfirmationAborted
        }

        if (cleanTarget.equals("all", ignoreCase = true)) {
            val activeNow = WorldOpsScheduler.activeJobCount()
            if (activeNow <= 0) {
                pendingCancelAllByActor.remove(normActor)
                return CancelCommandDecision.NoneMatched
            }
            val issuedAt = pendingCancelAllByActor[normActor]
            val hasValidPending = issuedAt != null && (nowMs - issuedAt) in 0..CANCEL_CONFIRM_TTL_MS
            if (cleanConfirm != "confirm" || !hasValidPending) {
                pendingCancelAllByActor[normActor] = nowMs
                return CancelCommandDecision.RequireConfirm(activeNow)
            }
            pendingCancelAllByActor.remove(normActor)
            val cancelled = WorldOpsScheduler.cancelAll()
            return if (cancelled > 0) CancelCommandDecision.Executed(cancelled) else CancelCommandDecision.NoneMatched
        }

        val id = cleanTarget.toLongOrNull() ?: return CancelCommandDecision.NoneMatched
        val cancelled = WorldOpsScheduler.cancelJob(id)
        return if (cancelled > 0) CancelCommandDecision.Executed(cancelled) else CancelCommandDecision.NoneMatched
    }

    private fun buildNode(auth: (CommandSourceStack, String) -> Boolean): LiteralArgumentBuilder<CommandSourceStack> {
        val optsSuggest = EpiphySubcommandRegistry.suggestFlatSpec(SPEC_SCHEMA)
        return Commands.literal("worldops")
            .then(
                Commands.literal("status").executes { ctx ->
                    if (!auth(ctx.source, "worldops.status")) return@executes 0
                    val s = WorldOpsScheduler.collectStats()
                    replyInfo(
                        ctx.source,
                        "epiphy_worldops.cmd.status",
                        s["enabled"] ?: false,
                        s["activeJobs"] ?: 0,
                        s["maxActiveJobs"] ?: 0,
                        s["undoJournals"] ?: 0,
                        s["activeLeases"] ?: 0,
                        "%.2f".format(Locale.ROOT, (s["lastTickMs"] as? Double) ?: 0.0),
                        "%.2f".format(Locale.ROOT, (s["maxTickMs"] as? Double) ?: 0.0)
                    )
                    1
                }
            )
            .then(
                Commands.literal("list").executes { ctx ->
                    if (!auth(ctx.source, "worldops.status")) return@executes 0
                    val jobs = WorldOpsScheduler.listActiveJobs()
                    if (jobs.isEmpty()) {
                        replyInfo(ctx.source, "epiphy_worldops.cmd.list.empty")
                    } else {
                        replyInfo(ctx.source, "epiphy_worldops.cmd.list.header", jobs.size)
                        for (j in jobs) {
                            replyInfo(ctx.source, "epiphy_worldops.cmd.list.item", j.jobId, j.kind, j.owner, j.dimensionKey, j.doneUnits, j.totalUnits)
                        }
                    }
                    1
                }
            )
            .then(
                Commands.literal("cancel")
                    .then(
                        Commands.argument("target", StringArgumentType.word())
                            .suggests { _, b -> SharedSuggestionProvider.suggest(listOf("all", "abort"), b) }
                            .executes { ctx ->
                                if (!auth(ctx.source, "worldops.cancel")) return@executes 0
                                val raw = StringArgumentType.getString(ctx, "target").trim()
                                handleCancelDecision(ctx.source, evaluateCancelCommand(ctx.source.textName, raw, null))
                            }
                            .then(
                                Commands.argument("confirm", StringArgumentType.word())
                                    .suggests { _, b -> SharedSuggestionProvider.suggest(listOf("confirm", "abort"), b) }
                                    .executes { ctx ->
                                        if (!auth(ctx.source, "worldops.cancel")) return@executes 0
                                        val raw = StringArgumentType.getString(ctx, "target").trim()
                                        val conf = StringArgumentType.getString(ctx, "confirm").trim()
                                        handleCancelDecision(ctx.source, evaluateCancelCommand(ctx.source.textName, raw, conf))
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("undo")
                    .then(
                        Commands.argument("jobId", LongArgumentType.longArg(1L))
                            .executes { ctx ->
                                executeUndo(ctx.source, auth, LongArgumentType.getLong(ctx, "jobId"), forceOverwrite = false)
                            }
                            .then(
                                Commands.argument("mode", StringArgumentType.word())
                                    .suggests { _, b -> SharedSuggestionProvider.suggest(listOf("force", "safe"), b) }
                                    .executes { ctx ->
                                        val mode = StringArgumentType.getString(ctx, "mode").trim().lowercase(Locale.ROOT)
                                        val force = mode == "force" || mode == "force=true"
                                        executeUndo(ctx.source, auth, LongArgumentType.getLong(ctx, "jobId"), forceOverwrite = force)
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("purge")
                    .executes { ctx -> executePurge(ctx.source, auth, "") }
                    .then(
                        Commands.argument("spec", StringArgumentType.greedyString())
                            .suggests(optsSuggest)
                            .executes { ctx -> executePurge(ctx.source, auth, StringArgumentType.getString(ctx, "spec")) }
                    )
            )
            .then(
                Commands.literal("sweep")
                    .executes { ctx -> executePurge(ctx.source, auth, "", rimOnly = true) }
                    .then(
                        Commands.argument("spec", StringArgumentType.greedyString())
                            .suggests(optsSuggest)
                            .executes { ctx -> executePurge(ctx.source, auth, StringArgumentType.getString(ctx, "spec"), rimOnly = true) }
                    )
            )
            .then(
                Commands.literal("replace")
                    .then(
                        Commands.argument("spec", StringArgumentType.greedyString())
                            .suggests(optsSuggest)
                            .executes { ctx -> executeReplace(ctx.source, auth, StringArgumentType.getString(ctx, "spec")) }
                    )
            )
            .then(
                Commands.literal("contour")
                    .then(
                        Commands.argument("spec", StringArgumentType.greedyString())
                            .suggests(optsSuggest)
                            .executes { ctx -> executeContour(ctx.source, auth, StringArgumentType.getString(ctx, "spec")) }
                    )
            )
            .then(
                Commands.literal("carve")
                    .executes { ctx -> executeCarve(ctx.source, auth, "") }
                    .then(
                        Commands.argument("spec", StringArgumentType.greedyString())
                            .suggests(optsSuggest)
                            .executes { ctx -> executeCarve(ctx.source, auth, StringArgumentType.getString(ctx, "spec")) }
                    )
            )
            .then(
                Commands.literal("structure")
                    .then(
                        Commands.argument("template", StringArgumentType.string())
                            .executes { ctx -> executeStructure(ctx.source, auth, StringArgumentType.getString(ctx, "template"), "") }
                            .then(
                                Commands.argument("spec", StringArgumentType.greedyString())
                                    .suggests(optsSuggest)
                                    .executes { ctx ->
                                        executeStructure(
                                            ctx.source,
                                            auth,
                                            StringArgumentType.getString(ctx, "template"),
                                            StringArgumentType.getString(ctx, "spec")
                                        )
                                    }
                            )
                    )
            )
    }

    private fun executeUndo(
        src: CommandSourceStack,
        auth: (CommandSourceStack, String) -> Boolean,
        targetId: Long,
        forceOverwrite: Boolean
    ): Int {
        if (!auth(src, "worldops.cancel")) return 0
        val summary = WorldOpsScheduler.getUndoJournalSummary(targetId)
        val policy = if (forceOverwrite) {
            dev.epiphy.worldops.kernel.WorldOpsUndoJournal.ConflictPolicy.FORCE_OVERWRITE
        } else {
            dev.epiphy.worldops.kernel.WorldOpsUndoJournal.ConflictPolicy.SKIP_MODIFIED
        }
        val res = WorldOpsScheduler.startUndoRollback(src.textName, targetId, policy)
        return if (res == null) {
            replyErr(src, "epiphy_worldops.cmd.undo.missing", targetId)
            0
        } else {
            val key = when {
                forceOverwrite -> "epiphy_worldops.cmd.undo.started_force"
                summary?.second == true -> "epiphy_worldops.cmd.undo.started_truncated"
                else -> "epiphy_worldops.cmd.undo.started"
            }
            replyInfo(src, key, res.first, targetId, res.second)
            1
        }
    }

    private fun handleCancelDecision(src: CommandSourceStack, dec: CancelCommandDecision): Int = when (dec) {
        is CancelCommandDecision.RequireConfirm -> {
            replyInfo(src, "epiphy_worldops.cmd.cancel.confirm_required", dec.activeCount)
            0
        }
        CancelCommandDecision.ConfirmationAborted -> {
            replyInfo(src, "epiphy_worldops.cmd.cancel.aborted")
            1
        }
        is CancelCommandDecision.Executed -> {
            replyInfo(src, "epiphy_worldops.cmd.cancel.ok", dec.cancelledCount)
            1
        }
        CancelCommandDecision.NoneMatched -> {
            replyErr(src, "epiphy_worldops.cmd.cancel.none")
            0
        }
    }

    private fun warnUnknownIfAny(src: CommandSourceStack, parsed: V7FlatSpecParser.ParsedSpec) {
        val unknown = parsed.unknownKeys()
        if (unknown.isNotEmpty()) {
            replyInfo(src, "epiphy_worldops.cmd.unknown_opts", unknown.joinToString(", "))
        }
    }

    private fun executePurge(src: CommandSourceStack, auth: (CommandSourceStack, String) -> Boolean, rawSpec: String, rimOnly: Boolean = false): Int {
        if (!auth(src, "worldops.purge")) return 0
        val level = src.level ?: run { replyErr(src, "epiphy_worldops.cmd.err.no_level"); return 0 }
        val parsed = V7FlatSpecParser.parse(rawSpec, SPEC_SCHEMA)
        warnUnknownIfAny(src, parsed)
        val radius = parsed.getDouble("radius", 24.0)
        val padding = parsed.getDouble("padding", 8.0)
        val undo = parsed.getBoolean("undo", false)
        val pos = src.position
        val label = if (rimOnly) "sweep" else "purge"
        val jobId = WorldOpsScheduler.startFluidPurge(
            level,
            FluidPurgeRequest(
                owner = src.textName,
                dimensionKey = level.dimension().location().toString(),
                centerX = pos.x,
                centerY = pos.y,
                centerZ = pos.z,
                radius = radius,
                padding = padding,
                rimOnlySweep = rimOnly,
                shape = WorldOpsGeometry.VolumeShape.parse(parsed.getString("shape", null), WorldOpsGeometry.VolumeShape.UPPER_CYLINDER_LOWER_HEMISPHERE),
                excludedFluidBlocks = WorldOpsV7Executor.parseStringSet(parsed.getString("exclude", null)),
                recordUndo = undo,
                tag = parsed.getString("tag", "") ?: ""
            )
        )
        if (jobId < 0L) {
            replyErr(src, "epiphy_worldops.cmd.rejected", label)
            return 0
        }
        replyInfo(src, "epiphy_worldops.cmd.started", label, jobId, radius, undo)
        return 1
    }

    private fun executeReplace(src: CommandSourceStack, auth: (CommandSourceStack, String) -> Boolean, rawSpec: String): Int {
        if (!auth(src, "worldops.place")) return 0
        val level = src.level ?: run { replyErr(src, "epiphy_worldops.cmd.err.no_level"); return 0 }
        val parsed = V7FlatSpecParser.parse(rawSpec, SPEC_SCHEMA)
        warnUnknownIfAny(src, parsed)
        val radius = parsed.getDouble("radius", 12.0)
        val rawPal = parsed.getString("palette", null) ?: parsed.getString("block", null)
        val palette = WorldOpsV7Executor.parsePalette(rawPal)
        if (palette.isEmpty() || WorldOpsScheduler.compileWeightedPalette(palette) == null) {
            replyErr(src, "epiphy_worldops.cmd.err.invalid_block", rawPal ?: "")
            return 0
        }
        val undo = parsed.getBoolean("undo", false)
        val pos = src.position
        val jobId = WorldOpsScheduler.startBlockReplace(
            level,
            BlockReplaceRequest(
                owner = src.textName,
                dimensionKey = level.dimension().location().toString(),
                centerX = pos.x,
                centerY = pos.y,
                centerZ = pos.z,
                radius = radius,
                shape = WorldOpsGeometry.VolumeShape.parse(parsed.getString("shape", null), WorldOpsGeometry.VolumeShape.SPHERE),
                matchSourceBlocks = WorldOpsV7Executor.parseStringSet(parsed.getString("from", null)),
                excludeSourceBlocks = WorldOpsV7Executor.parseStringSet(parsed.getString("exclude", null)),
                targetPalette = palette,
                recordUndo = undo,
                tag = parsed.getString("tag", "") ?: ""
            )
        )
        if (jobId < 0L) {
            replyErr(src, "epiphy_worldops.cmd.rejected", "replace")
            return 0
        }
        replyInfo(src, "epiphy_worldops.cmd.started", "replace", jobId, radius, undo)
        return 1
    }

    private fun executeContour(src: CommandSourceStack, auth: (CommandSourceStack, String) -> Boolean, rawSpec: String): Int {
        if (!auth(src, "worldops.place")) return 0
        val level = src.level ?: run { replyErr(src, "epiphy_worldops.cmd.err.no_level"); return 0 }
        val parsed = V7FlatSpecParser.parse(rawSpec, SPEC_SCHEMA)
        warnUnknownIfAny(src, parsed)
        val radius = parsed.getDouble("radius", 16.0)
        val rawPal = parsed.getString("palette", null) ?: parsed.getString("block", null)
        val palette = WorldOpsV7Executor.parsePalette(rawPal)
        if (palette.isEmpty() || WorldOpsScheduler.compileWeightedPalette(palette) == null) {
            replyErr(src, "epiphy_worldops.cmd.err.invalid_block", rawPal ?: "")
            return 0
        }
        val undo = parsed.getBoolean("undo", false)
        val pos = src.position
        val jobId = WorldOpsScheduler.startSurfaceContour(
            level,
            SurfaceContourRequest(
                owner = src.textName,
                dimensionKey = level.dimension().location().toString(),
                centerX = floor(pos.x).toInt(),
                centerY = floor(pos.y).toInt(),
                centerZ = floor(pos.z).toInt(),
                radius = radius,
                width = parsed.getDouble("width", 2.0).toInt(),
                thickness = parsed.getDouble("thickness", 3.0).toInt(),
                filledDisc = parsed.getBoolean("disc", false),
                targetPalette = palette,
                recordUndo = undo,
                tag = parsed.getString("tag", "") ?: ""
            )
        )
        if (jobId < 0L) {
            replyErr(src, "epiphy_worldops.cmd.rejected", "contour")
            return 0
        }
        replyInfo(src, "epiphy_worldops.cmd.started", "contour", jobId, radius, undo)
        return 1
    }

    private fun executeCarve(src: CommandSourceStack, auth: (CommandSourceStack, String) -> Boolean, rawSpec: String): Int {
        if (!auth(src, "worldops.place")) return 0
        val level = src.level ?: run { replyErr(src, "epiphy_worldops.cmd.err.no_level"); return 0 }
        val parsed = V7FlatSpecParser.parse(rawSpec, SPEC_SCHEMA)
        warnUnknownIfAny(src, parsed)
        val radius = parsed.getDouble("radius", 16.0)
        val depth = parsed.getDouble("depth", radius * 0.65)
        val undo = parsed.getBoolean("undo", false)
        val fill = WorldOpsV7Executor.parsePalette(parsed.getString("block", null)).ifEmpty {
            listOf(WeightedBlockEntry("minecraft:air", 1))
        }
        val pos = src.position
        val jobId = WorldOpsScheduler.startBlockReplace(
            level,
            BlockReplaceRequest(
                owner = src.textName,
                dimensionKey = level.dimension().location().toString(),
                centerX = pos.x,
                centerY = pos.y,
                centerZ = pos.z,
                radius = radius,
                halfHeight = depth,
                shape = WorldOpsGeometry.VolumeShape.CRATER,
                skipAirSource = true,
                targetPalette = fill,
                recordUndo = undo,
                tag = parsed.getString("tag", "") ?: ""
            ),
            kindLabel = "carve"
        )
        if (jobId < 0L) {
            replyErr(src, "epiphy_worldops.cmd.rejected", "carve")
            return 0
        }
        replyInfo(src, "epiphy_worldops.cmd.started", "carve", jobId, radius, undo)
        return 1
    }

    private fun executeStructure(
        src: CommandSourceStack,
        auth: (CommandSourceStack, String) -> Boolean,
        templateId: String,
        rawSpec: String
    ): Int {
        if (!auth(src, "worldops.place")) return 0
        val level = src.level ?: run { replyErr(src, "epiphy_worldops.cmd.err.no_level"); return 0 }
        val parsed = V7FlatSpecParser.parse(rawSpec, SPEC_SCHEMA)
        warnUnknownIfAny(src, parsed)
        val undo = parsed.getBoolean("undo", false)
        val pos = src.position
        val res = WorldOpsScheduler.startStructurePlacement(
            level,
            StructurePlaceRequest(
                owner = src.textName,
                dimensionKey = level.dimension().location().toString(),
                originX = floor(pos.x).toInt(),
                originY = floor(pos.y).toInt(),
                originZ = floor(pos.z).toInt(),
                templateId = templateId,
                rotation = WorldOpsV7Executor.parseRotation(parsed.getString("rotation", null)),
                mirror = WorldOpsV7Executor.parseMirror(parsed.getString("mirror", null)),
                centerHorizontally = parsed.getBoolean("center", true),
                snapToSurface = parsed.getBoolean("snap", true),
                surfaceOffsetY = parsed.getDouble("offsetY", 0.0).toInt(),
                recordUndo = undo,
                tag = parsed.getString("tag", "") ?: ""
            )
        )
        if (res == null) {
            replyErr(src, "epiphy_worldops.cmd.structure.not_found", templateId)
            return 0
        }
        replyInfo(src, "epiphy_worldops.cmd.structure.started", res.first, templateId, res.second, undo)
        return 1
    }

    private fun replyInfo(src: CommandSourceStack, key: String, vararg args: Any) {
        src.sendSuccess({ BusMessages.forSource(src, key, *args) }, false)
    }

    private fun replyErr(src: CommandSourceStack, key: String, vararg args: Any) {
        src.sendFailure(BusMessages.forSource(src, key, *args))
    }
}
