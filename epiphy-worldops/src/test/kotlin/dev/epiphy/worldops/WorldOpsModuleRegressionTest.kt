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
        assertEquals(1, firstPass.restored)
        assertEquals(1, firstPass.deferredUnloaded)
        assertEquals(1, firstPass.writeFailed)
        assertEquals(1, firstPass.postWriteConflicts)
        assertEquals(stone, worldStates[Triple(0, 64, 0)])

        // 紧缩后仅保留未加载 (20,64,0) 与写入失败 (40,64,0) 两项供重试
        val remaining = journal.compactPendingEntries()
        assertEquals(2, remaining)

        // 区块加载且写入恢复正常后二次重试 -> 全部恢复并紧缩至 0
        loadedChunks.add(1 to 0)
        failWritePositions.clear()
        val retryPass = journal.rollbackBatchWithAdapter(adapter, journal.size(), 10, Long.MAX_VALUE)
        assertEquals(0, retryPass.nextCursor)
        assertEquals(2, retryPass.restored)
        assertEquals(0, retryPass.deferredUnloaded)
        assertEquals(0, retryPass.writeFailed)
        assertEquals(0, journal.compactPendingEntries())
        assertEquals(stone, worldStates[Triple(20, 64, 0)])
        assertEquals(stone, worldStates[Triple(40, 64, 0)])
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

            // P1-04 + P1-01 联合验证：cancel all 需两步确认，abort 不改状态，confirm 取消并归档部分写入记录
            val allJob = scheduler.enqueueSyntheticJobForTest(owner = "charlie", totalSteps = 4) { step, journal ->
                journal?.recordTransition(step, 80, 0, water, air)
                true
            }
            scheduler.stepSyntheticJobsForTest(maxStepsThisTick = 2)
            val firstReq = dev.epiphy.worldops.server.WorldOpsCommands.evaluateCancelCommand("op_user", "all", null, 1_000L)
            assertTrue(firstReq is dev.epiphy.worldops.server.WorldOpsCommands.CancelCommandDecision.RequireConfirm)
            assertEquals(1, scheduler.activeJobCount())

            val aborted = dev.epiphy.worldops.server.WorldOpsCommands.evaluateCancelCommand("op_user", "abort", null, 1_100L)
            assertEquals(dev.epiphy.worldops.server.WorldOpsCommands.CancelCommandDecision.ConfirmationAborted, aborted)
            assertEquals(1, scheduler.activeJobCount())

            val confirmed = dev.epiphy.worldops.server.WorldOpsCommands.evaluateCancelCommand("op_user", "all", "confirm", 1_200L)
            assertEquals(dev.epiphy.worldops.server.WorldOpsCommands.CancelCommandDecision.Executed(1), confirmed)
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
}
