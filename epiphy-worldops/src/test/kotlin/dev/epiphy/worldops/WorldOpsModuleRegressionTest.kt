// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops

import dev.epiphy.worldops.kernel.WorldOpsUndoJournal
import dev.epiphy.worldops.v7.WorldOpsV7Executor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class WorldOpsModuleRegressionTest {

    @Test
    fun `epiphy-worldops classes contain zero client-only references and zero reflection calls`() {
        val rawDirs = System.getProperty("epiphy.worldOpsClassesDirs").orEmpty()
        val roots = rawDirs.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
        var scanned = 0
        val violations = ArrayList<String>()

        for (root in roots) {
            if (!Files.isDirectory(root)) continue
            Files.walk(root).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }.forEach { file ->
                    val rel = root.relativize(file).toString().replace('\\', '/')
                    if (!rel.startsWith("dev/epiphy/worldops/")) return@forEach
                    scanned++
                    ClassReader(Files.readAllBytes(file)).accept(object : ClassVisitor(Opcodes.ASM9) {
                        override fun visitMethod(
                            access: Int,
                            name: String?,
                            descriptor: String?,
                            signature: String?,
                            exceptions: Array<out String>?
                        ): MethodVisitor {
                            if (descriptor != null && (descriptor.contains("net/minecraft/client/") || descriptor.contains("com/mojang/blaze3d/"))) {
                                violations.add("$rel::$name client descriptor $descriptor")
                            }
                            return object : MethodVisitor(Opcodes.ASM9) {
                                override fun visitMethodInsn(
                                    opcode: Int,
                                    owner: String?,
                                    mName: String?,
                                    mDesc: String?,
                                    isInterface: Boolean
                                ) {
                                    if (owner == null) return
                                    if (owner.startsWith("net/minecraft/client/") || owner.startsWith("com/mojang/blaze3d/")) {
                                        violations.add("$rel::$name client call $owner.$mName")
                                    }
                                    if (owner.startsWith("java/lang/reflect/") ||
                                        owner.startsWith("java/lang/invoke/MethodHandles") ||
                                        (owner == "java/lang/Class" && mName in setOf("forName", "getMethod", "getDeclaredMethod", "getField", "getDeclaredField"))
                                    ) {
                                        violations.add("$rel::$name reflection call $owner.$mName")
                                    }
                                    if (owner.startsWith("dev/epiphy/bus/") ||
                                        owner.startsWith("dev/epiphy/surface2d/") ||
                                        owner.startsWith("dev/epiphy/fx3d/") ||
                                        owner.startsWith("dev/epiphy/audio/")
                                    ) {
                                        violations.add("$rel::$name lateral module ref $owner.$mName")
                                    }
                                }
                            }
                        }
                    }, 0)
                }
            }
        }

        assertTrue(scanned >= 6, "Expected >= 6 compiled classes in epiphy-worldops, got $scanned")
        assertTrue(violations.isEmpty(), "WorldOps bytecode boundary violations:\n  - " + violations.joinToString("\n  - "))
    }

    @Test
    fun `weighted palette parser supports single blocks, comma lists and weighted syntax`() {
        val parsed = WorldOpsV7Executor.parsePalette("3*minecraft:blackstone, 2*minecraft:basalt, minecraft:air")
        assertEquals(3, parsed.size)
        assertEquals(WeightedBlockEntry("minecraft:blackstone", 3), parsed[0])
        assertEquals(WeightedBlockEntry("minecraft:basalt", 2), parsed[1])
        assertEquals(WeightedBlockEntry("minecraft:air", 1), parsed[2])
    }

    @Test
    fun `undo journal respects max entry cap and reports truncation cleanly`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()

        val stone = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState()
        val air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()
        val dirt = net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState()

        val journal = WorldOpsUndoJournal(42L, "minecraft:overworld", "test_owner", 3)
        assertEquals(42L, journal.jobId)
        assertEquals(0, journal.size())
        assertFalse(journal.isTruncated)

        // P1-02: 记录 4 条超过上限 3 -> 标记 isTruncated 且保留前 3 条
        journal.recordTransition(0, 64, 0, stone, air)
        journal.recordTransition(20, 64, 0, stone, air) // chunk (1, 0)
        journal.recordTransition(40, 64, 0, stone, air) // chunk (2, 0)
        journal.recordTransition(60, 64, 0, stone, air)
        assertEquals(3, journal.size())
        assertTrue(journal.isTruncated)

        // 模拟世界状态：chunk 0 已加载且被外部改成了 dirt（冲突）；chunk 1 未加载（延期保留）；chunk 2 已加载但模拟写入失败
        val loadedChunks = mutableSetOf(0 to 0, 2 to 0)
        val failWritePositions = mutableSetOf(Triple(40, 64, 0))
        val worldStates = mutableMapOf(
            Triple(0, 64, 0) to dirt,
            Triple(20, 64, 0) to air,
            Triple(40, 64, 0) to air
        )
        val adapter = object : WorldOpsUndoJournal.BlockRestoreAdapter {
            override fun isChunkLoaded(chunkX: Int, chunkZ: Int): Boolean = (chunkX to chunkZ) in loadedChunks
            override fun getCurrentState(x: Int, y: Int, z: Int): net.minecraft.world.level.block.state.BlockState? =
                worldStates[Triple(x, y, z)]
            override fun applyOldState(x: Int, y: Int, z: Int, oldState: net.minecraft.world.level.block.state.BlockState): Boolean {
                val key = Triple(x, y, z)
                if (key in failWritePositions) return false
                worldStates[key] = oldState
                return true
            }
        }

        val firstPass = journal.rollbackBatchWithAdapter(adapter, journal.size(), 10, Long.MAX_VALUE)
        assertEquals(0, firstPass.nextCursor)
        assertEquals(0, firstPass.restored)
        assertEquals(1, firstPass.deferredUnloaded)
        assertEquals(1, firstPass.writeFailed)
        assertEquals(1, firstPass.postWriteConflicts)
        assertEquals(1, firstPass.skippedConflicts)
        // 默认 SKIP_MODIFIED 冲突保护策略：绝不覆盖玩家后续放置的 dirt
        assertEquals(dirt, worldStates[Triple(0, 64, 0)])

        // 紧缩后保留冲突跳过项 (0,64,0)、未加载项 (20,64,0) 与写失败项 (40,64,0) 共 3 项
        val remaining = journal.compactPendingEntries()
        assertEquals(3, remaining)

        // 区块加载且写入恢复正常后，默认安全模式重试 -> 恢复无冲突的 (20,64,0) 与 (40,64,0)，仍保留玩家改过的 (0,64,0)
        loadedChunks.add(1 to 0)
        failWritePositions.clear()
        val retryPass = journal.rollbackBatchWithAdapter(
            adapter,
            journal.size(),
            10,
            Long.MAX_VALUE,
            WorldOpsUndoJournal.ConflictPolicy.SKIP_MODIFIED
        )
        assertEquals(0, retryPass.nextCursor)
        assertEquals(2, retryPass.restored)
        assertEquals(1, retryPass.skippedConflicts)
        assertEquals(0, retryPass.deferredUnloaded)
        assertEquals(0, retryPass.writeFailed)
        assertEquals(1, journal.compactPendingEntries())
        assertEquals(dirt, worldStates[Triple(0, 64, 0)])
        assertEquals(stone, worldStates[Triple(20, 64, 0)])
        assertEquals(stone, worldStates[Triple(40, 64, 0)])

        // 显式指定 FORCE_OVERWRITE 时，才将保留的冲突项 (0,64,0) 强制恢复回初始 stone 并清空日志
        val forcePass = journal.rollbackBatchWithAdapter(
            adapter,
            journal.size(),
            10,
            Long.MAX_VALUE,
            WorldOpsUndoJournal.ConflictPolicy.FORCE_OVERWRITE
        )
        assertEquals(1, forcePass.restored)
        assertEquals(1, forcePass.postWriteConflicts)
        assertEquals(0, forcePass.skippedConflicts)
        assertEquals(0, journal.compactPendingEntries())
        assertEquals(stone, worldStates[Triple(0, 64, 0)])
    }

    @Test
    fun `real NativeWorldOpsKernels record expectedNewState across all 4 production write paths and protect post-job player edits`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()

        val blocks = net.minecraft.world.level.block.Blocks::class.java
        assertTrue(blocks.name.isNotEmpty())
        val air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()
        val stone = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState()
        val dirt = net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState()
        val cobble = net.minecraft.world.level.block.Blocks.COBBLESTONE.defaultBlockState()
        val glass = net.minecraft.world.level.block.Blocks.GLASS.defaultBlockState()
        val blackstone = net.minecraft.world.level.block.Blocks.BLACKSTONE.defaultBlockState()
        val grass = net.minecraft.world.level.block.Blocks.GRASS_BLOCK.defaultBlockState()
        val bricks = net.minecraft.world.level.block.Blocks.STONE_BRICKS.defaultBlockState()
        val planks = net.minecraft.world.level.block.Blocks.OAK_PLANKS.defaultBlockState()
        val water = net.minecraft.world.level.block.Blocks.WATER.defaultBlockState().also { it.initCache() }
        val waterloggedStairs = net.minecraft.world.level.block.Blocks.OAK_STAIRS.defaultBlockState()
            .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED, true)
            .also { it.initCache() }
        val dryStairs = waterloggedStairs
            .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED, false)
            .also { it.initCache() }

        val cells = HashMap<Triple<Int, Int, Int>, net.minecraft.world.level.block.state.BlockState>()
        val scratch = net.minecraft.core.BlockPos.MutableBlockPos()
        val surface = object : dev.epiphy.worldops.kernel.NativeWorldOpsKernels.WorldMutationSurface,
            WorldOpsUndoJournal.BlockRestoreAdapter {
            override fun getMinBuildHeight(): Int = 0
            override fun getMaxBuildHeight(): Int = 128
            override fun isChunkLoaded(chunkX: Int, chunkZ: Int): Boolean = true
            override fun findLoadedSurfaceYOrMinValue(x: Int, z: Int, refY: Int, searchUp: Int, searchDown: Int): Int = 63
            override fun getBlockState(
                x: Int,
                y: Int,
                z: Int,
                scratchPos: net.minecraft.core.BlockPos.MutableBlockPos?
            ): net.minecraft.world.level.block.state.BlockState = cells[Triple(x, y, z)] ?: air
            override fun isProtected(
                protection: dev.epiphy.worldops.kernel.WorldOpsProtectionPolicy?,
                x: Int,
                y: Int,
                z: Int,
                cur: net.minecraft.world.level.block.state.BlockState?,
                scratchPos: net.minecraft.core.BlockPos.MutableBlockPos?
            ): Boolean = false
            override fun setBlock(
                x: Int,
                y: Int,
                z: Int,
                nextState: net.minecraft.world.level.block.state.BlockState,
                flags: Int,
                scratchPos: net.minecraft.core.BlockPos.MutableBlockPos?
            ): Boolean {
                val prev = cells[Triple(x, y, z)] ?: air
                if (prev == nextState) return false
                cells[Triple(x, y, z)] = nextState
                return true
            }
            override fun getCurrentState(x: Int, y: Int, z: Int): net.minecraft.world.level.block.state.BlockState =
                cells[Triple(x, y, z)] ?: air
            override fun applyOldState(x: Int, y: Int, z: Int, oldState: net.minecraft.world.level.block.state.BlockState): Boolean {
                cells[Triple(x, y, z)] = oldState
                return true
            }
        }

        // 1. 生产路径 #1: replaceChunkColumnBlocks (石头 -> WorldOps 写空气 -> 玩家放泥土 -> 默认 undo 保留泥土 -> force 恢复石头)
        cells[Triple(1, 64, 1)] = stone
        cells[Triple(2, 64, 1)] = stone
        val replaceJournal = WorldOpsUndoJournal(101L, "minecraft:overworld", "op", 64)
        val airPalette = dev.epiphy.worldops.kernel.NativeWorldOpsKernels.CompiledWeightedPalette(arrayOf(air), intArrayOf(1))
        val replaceStatus = dev.epiphy.worldops.kernel.NativeWorldOpsKernels.replaceChunkColumnBlocks(
            surface,
            0, 0,
            0.0, 64.0, 0.0,
            6.0, 0.0, 4.0,
            64, 64,
            dev.epiphy.api.world.WorldOpsGeometry.VolumeShape.SPHERE,
            null, null,
            true,
            airPalette,
            12345L,
            null, null,
            replaceJournal,
            scratch
        )
        assertEquals(dev.epiphy.worldops.kernel.NativeWorldOpsKernels.STATUS_MODIFIED, replaceStatus)
        assertEquals(air, cells[Triple(1, 64, 1)])
        // 玩家在 (1,64,1) 放置泥土，(2,64,1) 保持空气
        cells[Triple(1, 64, 1)] = dirt

        val safeReplaceUndo = replaceJournal.rollbackBatchWithAdapter(
            surface, replaceJournal.size(), 64, Long.MAX_VALUE, WorldOpsUndoJournal.ConflictPolicy.SKIP_MODIFIED
        )
        assertEquals(1, safeReplaceUndo.skippedConflicts)
        assertEquals(dirt, cells[Triple(1, 64, 1)], "Player dirt placed after WorldOps carve must be preserved under default undo")
        assertEquals(stone, cells[Triple(2, 64, 1)], "Unmodified block must roll back to stone")
        assertEquals(1, replaceJournal.compactPendingEntries())

        val forceReplaceUndo = replaceJournal.rollbackBatchWithAdapter(
            surface, replaceJournal.size(), 64, Long.MAX_VALUE, WorldOpsUndoJournal.ConflictPolicy.FORCE_OVERWRITE
        )
        assertEquals(1, forceReplaceUndo.restored)
        assertEquals(0, replaceJournal.compactPendingEntries())
        assertEquals(stone, cells[Triple(1, 64, 1)])

        // 2. 生产路径 #2: purgeChunkColumnFluids (纯水 + 含水楼梯 WATERLOGGED=true -> false)
        cells.clear()
        cells[Triple(1, 64, 1)] = water
        cells[Triple(2, 64, 1)] = waterloggedStairs
        val purgeJournal = WorldOpsUndoJournal(102L, "minecraft:overworld", "op", 64)
        val purgeStatus = dev.epiphy.worldops.kernel.NativeWorldOpsKernels.purgeChunkColumnFluids(
            surface,
            0, 0,
            0.0, 64.0, 0.0,
            6.0, 36.0,
            64, 64,
            dev.epiphy.api.world.WorldOpsGeometry.VolumeShape.SPHERE,
            64,
            null,
            purgeJournal,
            scratch
        )
        assertEquals(dev.epiphy.worldops.kernel.NativeWorldOpsKernels.STATUS_MODIFIED, purgeStatus)
        assertEquals(air, cells[Triple(1, 64, 1)])
        assertEquals(dryStairs, cells[Triple(2, 64, 1)])
        // 玩家在原纯水格填上圆石，含水楼梯保持除水态
        cells[Triple(1, 64, 1)] = cobble
        val safePurgeUndo = purgeJournal.rollbackBatchWithAdapter(
            surface, purgeJournal.size(), 64, Long.MAX_VALUE, WorldOpsUndoJournal.ConflictPolicy.SKIP_MODIFIED
        )
        assertEquals(1, safePurgeUndo.skippedConflicts)
        assertEquals(1, safePurgeUndo.restored)
        assertEquals(cobble, cells[Triple(1, 64, 1)])
        assertEquals(waterloggedStairs, cells[Triple(2, 64, 1)])

        // 3. 生产路径 #3: placeSurfaceContourColumn (地表轮廓写入黑石 -> 玩家替换其中一格为玻璃)
        cells.clear()
        val contourJournal = WorldOpsUndoJournal(103L, "minecraft:overworld", "op", 64)
        val blackstonePalette = dev.epiphy.worldops.kernel.NativeWorldOpsKernels.CompiledWeightedPalette(arrayOf(blackstone), intArrayOf(1))
        val c1 = dev.epiphy.worldops.kernel.NativeWorldOpsKernels.placeSurfaceContourColumn(
            surface, 3, 0, 64, 16, 16, 1, 1, blackstonePalette, 99L, null, contourJournal, scratch
        )
        val c2 = dev.epiphy.worldops.kernel.NativeWorldOpsKernels.placeSurfaceContourColumn(
            surface, 0, 3, 64, 16, 16, 1, 1, blackstonePalette, 99L, null, contourJournal, scratch
        )
        assertEquals(dev.epiphy.worldops.kernel.NativeWorldOpsKernels.STATUS_MODIFIED, c1)
        assertEquals(dev.epiphy.worldops.kernel.NativeWorldOpsKernels.STATUS_MODIFIED, c2)
        assertEquals(blackstone, cells[Triple(3, 64, 0)])
        assertEquals(blackstone, cells[Triple(0, 64, 3)])
        cells[Triple(3, 64, 0)] = glass
        val safeContourUndo = contourJournal.rollbackBatchWithAdapter(
            surface, contourJournal.size(), 64, Long.MAX_VALUE, WorldOpsUndoJournal.ConflictPolicy.SKIP_MODIFIED
        )
        assertEquals(1, safeContourUndo.skippedConflicts)
        assertEquals(glass, cells[Triple(3, 64, 0)])
        assertEquals(air, cells[Triple(0, 64, 3)])

        // 4. 生产路径 #4: applyStructureBatch (结构模板批量写入石砖 -> 玩家替换为木板)
        cells.clear()
        cells[Triple(10, 65, 10)] = grass
        cells[Triple(11, 65, 10)] = grass
        val structBatch = dev.epiphy.worldops.kernel.NativeWorldOpsKernels.PreparedStructureBatch(
            longArrayOf(
                net.minecraft.core.BlockPos.asLong(10, 65, 10),
                net.minecraft.core.BlockPos.asLong(11, 65, 10)
            ),
            arrayOf(bricks, bricks),
            arrayOfNulls<net.minecraft.nbt.CompoundTag>(2),
            2
        )
        val structJournal = WorldOpsUndoJournal(104L, "minecraft:overworld", "op", 64)
        val nextIdx = dev.epiphy.worldops.kernel.NativeWorldOpsKernels.applyStructureBatch(
            surface, structBatch, 0, 16, Long.MAX_VALUE, false, null, structJournal, scratch
        )
        assertEquals(2, nextIdx)
        assertEquals(bricks, cells[Triple(10, 65, 10)])
        cells[Triple(10, 65, 10)] = planks
        val safeStructUndo = structJournal.rollbackBatchWithAdapter(
            surface, structJournal.size(), 64, Long.MAX_VALUE, WorldOpsUndoJournal.ConflictPolicy.SKIP_MODIFIED
        )
        assertEquals(1, safeStructUndo.skippedConflicts)
        assertEquals(1, safeStructUndo.restored)
        assertEquals(planks, cells[Triple(10, 65, 10)])
        assertEquals(grass, cells[Triple(11, 65, 10)])
    }

    @Test
    fun `P1-01 P1-03 P1-04 S04 - partial cancel undo archival, single terminal job_done event, cancel all confirmation and remote stat`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val water = net.minecraft.world.level.block.Blocks.WATER.defaultBlockState()
        val air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()

        dev.epiphy.core.kernel.CoreKernelBridge.resetForTestOnly()
        val bus = dev.epiphy.core.kernel.CoreKernelBridge.ensureLiteFallbackIfUnclaimed(
            WorldOpsModuleRegressionTest::class.java.classLoader
        )
        val receivedEvents = ArrayList<Map<String, Any?>>()
        bus.coordinationBroker.subscribe(dev.epiphy.worldops.server.WorldOpsScheduler.COORD_CHANNEL_JOB_DONE) { payload ->
            receivedEvents.add(payload)
        }

        val scheduler = dev.epiphy.worldops.server.WorldOpsScheduler
        scheduler.clearAllRuntimeState()
        dev.epiphy.worldops.server.WorldOpsCommands.clearPendingConfirmationsForTest()
        try {
            // 1. P1-01: 分帧任务部分写入后分别按 jobId / owner / all 取消 -> 已写入部分归档可恢复，0 写入任务不产生空记录
            val partialJob1 = scheduler.enqueueSyntheticJobForTest(owner = "alice", totalSteps = 4) { step, journal ->
                journal?.recordTransition(step, 64, 0, water, air)
                true
            }
            val unstartedJob = scheduler.enqueueSyntheticJobForTest(owner = "alice", totalSteps = 3) { _, _ -> true }
            scheduler.stepSyntheticJobsForTest(maxStepsThisTick = 2) // partialJob1 执行 2 步，unstartedJob 执行 0 步

            assertEquals(1, scheduler.cancelJob(partialJob1))
            assertEquals(1, scheduler.cancelJob(unstartedJob))
            val j1Summary = scheduler.getUndoJournalSummary(partialJob1)
            org.junit.jupiter.api.Assertions.assertNotNull(j1Summary, "Partially written job must archive undo journal on cancelJob")
            assertEquals(2, j1Summary!!.first)
            org.junit.jupiter.api.Assertions.assertNull(
                scheduler.getUndoJournalSummary(unstartedJob),
                "Unstarted 0-write job must not archive an empty undo journal"
            )

            // 验证事件发布时归档已完成（订阅者在收到 CANCELLED 时即可查到 undoJournal）
            assertEquals(2, receivedEvents.size)
            assertEquals("CANCELLED", receivedEvents[0]["terminalState"])
            assertEquals(2, receivedEvents[0]["recordedUndoBlocks"])

            // 按 owner 取消
            val ownerJob = scheduler.enqueueSyntheticJobForTest(owner = "bob_builder", totalSteps = 3) { step, journal ->
                journal?.recordTransition(step, 70, 0, water, air)
                true
            }
            scheduler.stepSyntheticJobsForTest(maxStepsThisTick = 1)
            assertEquals(1, scheduler.cancelByOwner("bob_builder"))
            assertEquals(1, scheduler.getUndoJournalSummary(ownerJob)?.first)

            // P1-04 + P1-01 联合状态机验证：
            // (a) 未发起预热直接 cancel all confirm -> 必须拒绝并转为 RequireConfirm
            // (b) 预热后超过 60s TTL 再 confirm -> 必须拒绝并刷新预热
            // (c) abort 清除预热后再直接 confirm -> 必须拒绝（禁止旧意图绕过）
            // (d) 预热后在 60s 窗口内且未 abort 时 confirm -> 真正执行取消并归档部分写入记录
            val allJob = scheduler.enqueueSyntheticJobForTest(owner = "charlie", totalSteps = 4) { step, journal ->
                journal?.recordTransition(step, 80, 0, water, air)
                true
            }
            scheduler.stepSyntheticJobsForTest(maxStepsThisTick = 2)

            dev.epiphy.worldops.server.WorldOpsCommands.clearPendingConfirmationsForTest()
            val unprimedConfirm = dev.epiphy.worldops.server.WorldOpsCommands.evaluateCancelCommand("op_user", "all", "confirm", 500L)
            assertTrue(
                unprimedConfirm is dev.epiphy.worldops.server.WorldOpsCommands.CancelCommandDecision.RequireConfirm,
                "Unprimed `cancel all confirm` must not execute without a prior pending request"
            )
            assertEquals(1, scheduler.activeJobCount())

            // 上一步 RequireConfirm 已在 t=500L 记录预热；模拟超过 60_000ms (t=61_000L) 后才输入 confirm -> 必须过期拒绝
            val expiredConfirm = dev.epiphy.worldops.server.WorldOpsCommands.evaluateCancelCommand("op_user", "all", "confirm", 61_000L)
            assertTrue(
                expiredConfirm is dev.epiphy.worldops.server.WorldOpsCommands.CancelCommandDecision.RequireConfirm,
                "Expired `cancel all confirm` (>60s TTL) must be rejected"
            )
            assertEquals(1, scheduler.activeJobCount())

            // 执行 abort 放弃确认后，即使仍在 60s 内再次输入 confirm，也必须被拒绝
            val aborted = dev.epiphy.worldops.server.WorldOpsCommands.evaluateCancelCommand("op_user", "abort", null, 61_500L)
            assertEquals(dev.epiphy.worldops.server.WorldOpsCommands.CancelCommandDecision.ConfirmationAborted, aborted)
            assertEquals(1, scheduler.activeJobCount())

            val postAbortConfirm = dev.epiphy.worldops.server.WorldOpsCommands.evaluateCancelCommand("op_user", "all", "confirm", 61_600L)
            assertTrue(
                postAbortConfirm is dev.epiphy.worldops.server.WorldOpsCommands.CancelCommandDecision.RequireConfirm,
                "`cancel all confirm` immediately after `cancel abort` must be rejected"
            )
            assertEquals(1, scheduler.activeJobCount())

            // 此时 t=61_600L 已重新建立有效预热；在 60s 窗口内 (t=65_000L) 确认 -> 正常执行并归档撤销日志
            val validConfirmed = dev.epiphy.worldops.server.WorldOpsCommands.evaluateCancelCommand("op_user", "all", "confirm", 65_000L)
            assertEquals(dev.epiphy.worldops.server.WorldOpsCommands.CancelCommandDecision.Executed(1), validConfirmed)
            assertEquals(0, scheduler.activeJobCount())
            assertEquals(2, scheduler.getUndoJournalSummary(allJob)?.first)

            // 2. P1-03: 分帧正常完成、未加载延期后恢复完成、未加载超期 TTL 完成均严格只发布 1 次终态事件且日志先归档
            receivedEvents.clear()
            var chunkReady = false
            val deferredThenDoneJob = scheduler.enqueueSyntheticJobForTest(owner = "dana", totalSteps = 2, ttlTicks = 20L) { step, journal ->
                if (step == 1 && !chunkReady) {
                    false
                } else {
                    journal?.recordTransition(step, 65, 0, water, air)
                    true
                }
            }
            scheduler.stepSyntheticJobsForTest(maxStepsThisTick = 2) // step 0 完成，step 1 延期
            assertTrue(receivedEvents.isEmpty(), "Deferred job must not emit premature job_done")
            chunkReady = true
            scheduler.stepSyntheticJobsForTest(maxStepsThisTick = 2) // step 1 恢复完成
            assertEquals(1, receivedEvents.size)
            assertEquals(deferredThenDoneJob, receivedEvents.single()["jobId"])
            assertEquals("COMPLETED", receivedEvents.single()["terminalState"])
            assertEquals(2, scheduler.getUndoJournalSummary(deferredThenDoneJob)?.first)

            receivedEvents.clear()
            val expiredJob = scheduler.enqueueSyntheticJobForTest(owner = "erin", totalSteps = 2, ttlTicks = 1L) { step, journal ->
                if (step == 0) {
                    journal?.recordTransition(0, 66, 0, water, air)
                    true
                } else {
                    false
                }
            }
            scheduler.stepSyntheticJobsForTest(maxStepsThisTick = 2) // tick +1: step 0 完成，step 1 延期
            scheduler.stepSyntheticJobsForTest(maxStepsThisTick = 2) // tick +2 > expire: 超期结算
            assertEquals(1, receivedEvents.size)
            assertEquals(expiredJob, receivedEvents.single()["jobId"])
            assertEquals("COMPLETED_EXPIRED_UNLOADED", receivedEvents.single()["terminalState"])
            assertEquals(1, scheduler.getUndoJournalSummary(expiredJob)?.first)

            // 3. S04: 本地有内置服时展示真实统计，远程联机客户端无本地服时展示明确未知文案而非伪造 "0/24"
            val localStat = dev.epiphy.worldops.panel.WorldOpsPanelContributions.WorldOpsPanelContributor.formatLocalOrRemoteStat(
                localValueSupplier = { "0/24" },
                hasLocalServer = true
            )
            val remoteStat = dev.epiphy.worldops.panel.WorldOpsPanelContributions.WorldOpsPanelContributor.formatLocalOrRemoteStat(
                localValueSupplier = { "0/24" },
                hasLocalServer = false
            )
            assertEquals("0/24", localStat)
            org.junit.jupiter.api.Assertions.assertNotEquals("0/24", remoteStat)
            assertTrue(remoteStat.isNotBlank())
        } finally {
            scheduler.clearAllRuntimeState()
            dev.epiphy.worldops.server.WorldOpsCommands.clearPendingConfirmationsForTest()
            dev.epiphy.core.kernel.CoreKernelBridge.resetForTestOnly()
        }
    }

    @Test
    fun `WorldOpsV7Executor unwraps V7TypedValue Flag and Text accurately`() {
        assertEquals(true, dev.epiphy.worldops.v7.WorldOpsV7Executor.asBool(dev.epiphy.api.v7.V7TypedValue.Flag(true), false))
        assertEquals(false, dev.epiphy.worldops.v7.WorldOpsV7Executor.asBool(dev.epiphy.api.v7.V7TypedValue.Flag(false), true))
        assertEquals(true, dev.epiphy.worldops.v7.WorldOpsV7Executor.asBool(dev.epiphy.api.v7.V7TypedValue.Text("on"), false))
        assertEquals("minecraft:stone", dev.epiphy.worldops.v7.WorldOpsV7Executor.text(dev.epiphy.api.v7.V7TypedValue.Text(" minecraft:stone ")))
    }
}
