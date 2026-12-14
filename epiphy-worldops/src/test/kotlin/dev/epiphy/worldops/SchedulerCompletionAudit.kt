// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.bus.CapabilityAvailability
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.bus.ControlBusSpi
import dev.epiphy.api.bus.CoordinationBroker
import dev.epiphy.api.bus.CoreWindowFacet
import dev.epiphy.api.bus.DirectCoreWindow
import dev.epiphy.api.bus.InternalModuleCredential
import dev.epiphy.api.bus.ModuleCredentialIssuer
import dev.epiphy.api.bus.UpwardSignalEnvelope
import dev.epiphy.api.bus.WindowRequest
import dev.epiphy.api.v7.V7ProgramManifest
import dev.epiphy.api.v7.V7ValidationReport
import dev.epiphy.api.world.WorldOpsGeometry
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.worldops.config.WorldOpsConfig
import dev.epiphy.worldops.server.WorldOpsScheduler
import net.minecraft.core.BlockPos
import net.minecraft.core.HolderLookup
import net.minecraft.core.Registry
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.IntTag
import net.minecraft.nbt.ListTag
import net.minecraft.resources.ResourceKey
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerChunkCache
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager
import net.minecraftforge.event.TickEvent
import net.minecraftforge.eventbus.api.Event
import net.minecraftforge.eventbus.api.IEventBus
import sun.misc.Unsafe
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.Optional
import java.util.function.Consumer

/**
 * 校验真实 WorldOpsScheduler 在多空间作业上的完成态语义、跳过/无匹配记账与分帧扫描预算契约：
 * - Control：区块就绪且方块可写时，结构放置、贴地轮廓与体积替换均在分帧 Tick 后完成写入、归档撤销日志并发出 COMPLETED 信号；
 * - Red 1 (StructurePlace)：当目标区块未加载导致 0 方块实际写入时，不得把游标扫完混同为任务全部完成 (COMPLETED & skippedUnloaded=0)；
 * - Red 2 (SurfaceContour)：当目标全部未加载或受基线保护导致 0 方块实际写入时，不得污染区块保护租约表 (activeLeases) 或虚报完成；
 * - Red 3 (BlockReplace)：面对大体积区块柱与受限帧预算时，单 Tick 块级扫描读取量须有界，且未加载区块处理与兄弟空间作业一致。
 */
object SchedulerCompletionAudit {

    private val unsafe: Unsafe by lazy {
        val f = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> allocate(cls: Class<T>): T = unsafe.allocateInstance(cls) as T

    private class ObservingChunk : LevelChunk {
        constructor() : super(null, null)
        override fun getSections(): Array<LevelChunkSection>? = null
        override fun getMinBuildHeight(): Int = 0
        override fun getMaxBuildHeight(): Int = 128
    }

    private class ObservingChunkSource : ServerChunkCache {
        lateinit var harness: WorldHarness
        lateinit var chunkRef: ObservingChunk
        constructor() : super(null, null, null, null, null, null, 0, 0, false, null, null, null)
        override fun getChunkNow(chunkX: Int, chunkZ: Int): LevelChunk? =
            if (harness.isLoaded(chunkX, chunkZ)) chunkRef else null
    }

    private class ObservingTemplates : StructureTemplateManager {
        lateinit var harness: WorldHarness
        constructor() : super(null, null, null, null)
        override fun get(id: ResourceLocation): Optional<StructureTemplate> =
            Optional.ofNullable(harness.templates[id])
    }

    private class ObservingLevel : ServerLevel {
        lateinit var harness: WorldHarness
        lateinit var chunkSrc: ObservingChunkSource
        lateinit var templateMgr: ObservingTemplates
        constructor() : super(null, null, null, null, null, null, null, false, 0L, emptyList(), false, null)

        override fun dimension(): ResourceKey<Level> = Level.OVERWORLD
        override fun getMinBuildHeight(): Int = 0
        override fun getMaxBuildHeight(): Int = 128
        override fun getChunkSource(): ServerChunkCache = chunkSrc
        override fun getStructureManager(): StructureTemplateManager = templateMgr
        override fun getBlockEntity(pos: BlockPos): BlockEntity? = null

        override fun getBlockState(pos: BlockPos): BlockState {
            harness.stateReads++
            return harness.blocks[pos.asLong()] ?: harness.defaultState
        }

        override fun setBlock(pos: BlockPos, state: BlockState, flags: Int): Boolean {
            val prev = harness.blocks[pos.asLong()] ?: harness.defaultState
            if (prev == state) return false
            harness.blocks[pos.asLong()] = state
            harness.writes++
            return true
        }

        @Suppress("UNCHECKED_CAST", "DEPRECATION")
        override fun <T : Any> holderLookup(key: ResourceKey<out Registry<out T>>): HolderLookup.RegistryLookup<T> {
            if (key == Registries.BLOCK) {
                return BuiltInRegistries.BLOCK.asLookup() as HolderLookup.RegistryLookup<T>
            }
            throw UnsupportedOperationException("Unexpected registry lookup: $key")
        }
    }

    private class ObservingServer : MinecraftServer {
        lateinit var overworldLevel: ObservingLevel
        constructor() : super(null, null, null, null, null, null, null, null)
        override fun getLevel(key: ResourceKey<Level>): ServerLevel? =
            if (key == Level.OVERWORLD) overworldLevel else null
        override fun initServer(): Boolean = true
        override fun getOperatorUserPermissionLevel(): Int = 4
        override fun getFunctionCompilationLevel(): Int = 2
        override fun shouldRconBroadcast(): Boolean = false
        override fun fillServerSystemReport(report: net.minecraft.SystemReport): net.minecraft.SystemReport = report
        override fun isDedicatedServer(): Boolean = true
        override fun getRateLimitPacketsPerSecond(): Int = 0
        override fun isEpollEnabled(): Boolean = false
        override fun isCommandBlockEnabled(): Boolean = true
        override fun isPublished(): Boolean = false
        override fun shouldInformAdmins(): Boolean = false
        override fun isSingleplayerOwner(profile: com.mojang.authlib.GameProfile): Boolean = false
    }

    private class WorldHarness(var defaultState: BlockState = Blocks.AIR.defaultBlockState()) {
        val loadedChunks = HashSet<Long>()
        var allChunksLoaded: Boolean = true
        val blocks = HashMap<Long, BlockState>()
        val templates = HashMap<ResourceLocation, StructureTemplate>()
        var stateReads: Int = 0
        var writes: Int = 0

        val chunk = allocate(ObservingChunk::class.java)
        val chunkSource = allocate(ObservingChunkSource::class.java).also {
            it.harness = this
            it.chunkRef = chunk
        }
        val templateMgr = allocate(ObservingTemplates::class.java).also {
            it.harness = this
        }
        val level = allocate(ObservingLevel::class.java).also {
            it.harness = this
            it.chunkSrc = chunkSource
            it.templateMgr = templateMgr
        }
        val server = allocate(ObservingServer::class.java).also {
            it.overworldLevel = level
        }

        fun isLoaded(cx: Int, cz: Int): Boolean = allChunksLoaded || loadedChunks.contains(ChunkPos.asLong(cx, cz))

        fun reset(defaultBlock: BlockState = Blocks.AIR.defaultBlockState(), allLoaded: Boolean = true) {
            defaultState = defaultBlock
            allChunksLoaded = allLoaded
            loadedChunks.clear()
            blocks.clear()
            stateReads = 0
            writes = 0
        }
    }

    private class CapturingBus : ControlBusSpi {
        override val mode: BusOperatingMode = BusOperatingMode.GOVERNED_CORE_BUS
        override val isDirectEngineAccessAllowed: Boolean = true
        override val coordinationBroker: CoordinationBroker = CoordinationBroker()
        private val issuer = ModuleCredentialIssuer()

        override fun checkAvailability(domainId: String, requiredMajor: Int?): CapabilityAvailability =
            throw UnsupportedOperationException()
        override fun validateV7(programs: List<V7ProgramManifest>): V7ValidationReport =
            throw UnsupportedOperationException()
        override fun submitV7Batch(programs: List<V7ProgramManifest>): V7ValidationReport =
            throw UnsupportedOperationException()
        override fun reloadV7All(programs: List<V7ProgramManifest>): V7ValidationReport =
            throw UnsupportedOperationException()
        override fun revokeV7Program(programId: String): Boolean = false
        override fun revokeOwner(owner: String): Int = 0
        override fun triggerV7Runtime(programId: String, runtimeContext: Map<String, Any?>, capabilityFilter: String?): Int = 0
        override fun <F : CoreWindowFacet> requestDirectWindow(request: WindowRequest, expectedType: Class<F>): DirectCoreWindow<F> =
            throw UnsupportedOperationException()
        override fun issueModuleCredential(moduleId: String): InternalModuleCredential = issuer.issue(moduleId)
        override fun emitModuleSignal(credential: InternalModuleCredential, op: String, target: String?, params: Map<String, Any?>): Boolean = true
        override fun drainRecentSignals(maxCount: Int): List<UpwardSignalEnvelope> = emptyList()
        override fun diagnosticsSnapshot(): Map<String, Any> = emptyMap()
    }

    private fun intList(vararg values: Int): ListTag {
        val list = ListTag()
        for (v in values) list.add(IntTag.valueOf(v))
        return list
    }

    private fun buildTwoChunkStructure(): StructureTemplate {
        val tag = CompoundTag()
        tag.put("size", intList(17, 1, 1))
        val palette = ListTag()
        palette.add(CompoundTag().apply { putString("Name", "minecraft:glass") })
        tag.put("palette", palette)
        val blocks = ListTag()
        blocks.add(CompoundTag().apply {
            putInt("state", 0)
            put("pos", intList(0, 0, 0))
        })
        blocks.add(CompoundTag().apply {
            putInt("state", 0)
            put("pos", intList(16, 0, 0))
        })
        tag.put("blocks", blocks)
        tag.put("entities", ListTag())
        return StructureTemplate().apply {
            @Suppress("DEPRECATION")
            load(BuiltInRegistries.BLOCK.asLookup(), tag)
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val tempGameDir = Files.createTempDirectory("epiphy_worldops_sched_audit_")
        EpiphyRuntime.ensureInitialized(tempGameDir)

        val bus = CapturingBus()
        val doneEvents = ArrayList<Map<String, Any?>>()
        bus.coordinationBroker.subscribe(WorldOpsScheduler.COORD_CHANNEL_JOB_DONE) { payload ->
            doneEvents.add(payload)
        }
        val prevBus = ControlBusHolder.currentOrNull()
        ControlBusHolder.resetForTest(bus)

        val listeners = ArrayList<Consumer<Any>>()
        val eventBus = Proxy.newProxyInstance(
            IEventBus::class.java.classLoader,
            arrayOf(IEventBus::class.java)
        ) { _, method, mArgs ->
            when (method.name) {
                "addListener" -> {
                    val consumer = mArgs?.firstOrNull { it is Consumer<*> }
                    if (consumer is Consumer<*>) {
                        @Suppress("UNCHECKED_CAST")
                        listeners.add(consumer as Consumer<Any>)
                    }
                    Unit
                }
                "post" -> {
                    val evt = mArgs?.firstOrNull() as? Event
                    if (evt != null) {
                        for (l in listeners) {
                            try {
                                l.accept(evt)
                            } catch (_: ClassCastException) {
                            }
                        }
                    }
                    false
                }
                else -> null
            }
        } as IEventBus
        val scheduler = WorldOpsScheduler
        scheduler.clearAllRuntimeState()
        scheduler.registerEvents(eventBus)

        val harness = WorldHarness()
        val templateId = ResourceLocation.tryParse("epiphy:two_chunk_fixture")!!
        harness.templates[templateId] = buildTwoChunkStructure()

        fun stepTick() {
            eventBus.post(TickEvent.ServerTickEvent(TickEvent.Phase.END, { true }, harness.server))
        }

        val failures = ArrayList<String>()
        try {
            // === 1. Control: 已加载区块下的结构放置、贴地轮廓与体积替换均真实完成并记录撤销日志 ===
            WorldOpsConfig.syncFromSpec()
            WorldOpsConfig.structureBlocksPerTick = 1
            harness.reset(defaultBlock = Blocks.AIR.defaultBlockState(), allLoaded = true)
            doneEvents.clear()

            val placedOk = checkNotNull(
                scheduler.startStructurePlacement(
                    harness.level,
                    StructurePlaceRequest(
                        owner = "audit",
                        dimensionKey = "minecraft:overworld",
                        originX = 0,
                        originY = 64,
                        originZ = 0,
                        templateId = templateId.toString(),
                        centerHorizontally = false,
                        snapToSurface = false,
                        recordUndo = true
                    )
                )
            )
            stepTick()
            check(scheduler.hasActiveJobs()) { "With structureBlocksPerTick=1 and 2 blocks, job should span 2 ticks" }
            stepTick()
            check(!scheduler.hasActiveJobs() && harness.writes == 2)
            val ctrlSignal = doneEvents.last { it["jobId"] == placedOk.first }
            check(ctrlSignal["terminalState"] == "COMPLETED" && ctrlSignal["skippedUnloaded"] == 0)
            check(scheduler.getUndoJournalSummary(placedOk.first)?.first == 2)
            println("Control: loaded multi-tick structure placement completed with 2 writes and undo journal")

            // === 2. Red 1: 两个目标区块均未加载时，0 方块写入的结构放置不得伪报 COMPLETED (skippedUnloaded=0) ===
            scheduler.clearAllRuntimeState()
            doneEvents.clear()
            harness.reset(defaultBlock = Blocks.AIR.defaultBlockState(), allLoaded = false)
            WorldOpsConfig.structureBlocksPerTick = 1

            val unloadedPlace = checkNotNull(
                scheduler.startStructurePlacement(
                    harness.level,
                    StructurePlaceRequest(
                        owner = "audit",
                        dimensionKey = "minecraft:overworld",
                        originX = 0,
                        originY = 64,
                        originZ = 0,
                        templateId = templateId.toString(),
                        centerHorizontally = false,
                        snapToSurface = false,
                        recordUndo = true
                    )
                )
            )
            var guardTicks = 0
            while (scheduler.hasActiveJobs() && guardTicks++ < 8) {
                stepTick()
            }
            val unloadedSignal = doneEvents.lastOrNull { it["jobId"] == unloadedPlace.first }
            println("Unloaded structure placement: writes=${harness.writes} active=${scheduler.hasActiveJobs()} signal=$unloadedSignal")
            if (harness.writes == 0 && unloadedSignal != null &&
                (unloadedSignal["terminalState"] == "COMPLETED" || (unloadedSignal["skippedUnloaded"] as? Int ?: 0) < 2)
            ) {
                failures.add(
                    "Unloaded StructurePlaceJob wrote 0/2 blocks yet settled as fully COMPLETED without unloaded accounting: $unloadedSignal"
                )
            }

            // === 3. Red 2: 兄弟作业 SurfaceContour 在全受保护 (0 方块写入) 时不得污染区块保护租约或计入成功列 ===
            scheduler.clearAllRuntimeState()
            doneEvents.clear()
            harness.reset(defaultBlock = Blocks.BEDROCK.defaultBlockState(), allLoaded = true)
            val contourId = scheduler.startSurfaceContour(
                harness.level,
                SurfaceContourRequest(
                    owner = "audit",
                    dimensionKey = "minecraft:overworld",
                    centerX = 4,
                    centerY = 64,
                    centerZ = 4,
                    radius = 2.0,
                    thickness = 2,
                    surfaceOffset = 0,
                    filledDisc = true,
                    targetPalette = listOf(WeightedBlockEntry("minecraft:glass", 1)),
                    protectBaseline = true,
                    leaseProtectionTicks = 600,
                    recordUndo = true
                )
            )
            check(contourId > 0L)
            val leasesBeforeTick = scheduler.collectStats()["activeLeases"] as Int
            while (scheduler.hasActiveJobs()) {
                stepTick()
            }
            val leasesAfterProtectedNoOp = scheduler.collectStats()["activeLeases"] as Int
            println(
                "Protected 0-write SurfaceContour: writes=${harness.writes} leasesBeforeTick=$leasesBeforeTick " +
                    "leasesAfter=$leasesAfterProtectedNoOp undo=${scheduler.getUndoJournalSummary(contourId)}"
            )
            if (harness.writes == 0 && (leasesBeforeTick > 0 || leasesAfterProtectedNoOp > 0)) {
                failures.add(
                    "SurfaceContourJob wrote 0 blocks (all bedrock-protected) yet registered column protection leases " +
                        "(beforeTick=$leasesBeforeTick, afterTick=$leasesAfterProtectedNoOp)"
                )
            }

            // === 4. Red 3: 兄弟作业 BlockReplace 单 Tick 块扫描上限（避免整根 16x16xH 区块柱无上限单步扫穿极小帧预算） ===
            scheduler.clearAllRuntimeState()
            doneEvents.clear()
            harness.reset(defaultBlock = Blocks.STONE.defaultBlockState(), allLoaded = true)
            WorldOpsConfig.tickBudgetMs = 0.5
            WorldOpsConfig.maxColsPerTick = 1
            WorldOpsConfig.structureBlocksPerTick = 64
            val replaceId = scheduler.startBlockReplace(
                harness.level,
                BlockReplaceRequest(
                    owner = "audit",
                    dimensionKey = "minecraft:overworld",
                    centerX = 8.0,
                    centerY = 64.0,
                    centerZ = 8.0,
                    radius = 12.0,
                    halfHeight = 48.0,
                    shape = WorldOpsGeometry.VolumeShape.CYLINDER,
                    targetPalette = listOf(WeightedBlockEntry("minecraft:glass", 1)),
                    recordUndo = false
                )
            )
            check(replaceId > 0L)
            stepTick()
            val reasonableSingleTickScanCap = maxOf(WorldOpsConfig.structureBlocksPerTick, WorldOpsConfig.ringBlocksPerTick, 4096)
            println(
                "Single-tick BlockReplace scan: stateReads=${harness.stateReads} writes=${harness.writes} " +
                    "cap=$reasonableSingleTickScanCap stillActive=${scheduler.hasActiveJobs()}"
            )
            if (harness.stateReads > reasonableSingleTickScanCap) {
                failures.add(
                    "BlockReplaceJob scanned ${harness.stateReads} blocks and wrote ${harness.writes} blocks inside one indivisible tick step " +
                        "(exceeding per-tick scan bound $reasonableSingleTickScanCap)"
                )
            }

            if (failures.isNotEmpty()) {
                throw IllegalStateException("WorldOpsScheduler spatial job contract violated:\n  - " + failures.joinToString("\n  - "))
            }
        } finally {
            WorldOpsConfig.syncFromSpec()
            scheduler.clearAllRuntimeState()
            ControlBusHolder.resetForTest(prevBus)
            runCatching { EpiphyRuntime.logEngine.close() }
            runCatching { tempGameDir.toFile().deleteRecursively() }
        }
    }
}
