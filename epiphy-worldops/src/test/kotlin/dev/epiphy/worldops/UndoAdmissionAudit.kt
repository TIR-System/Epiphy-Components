// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops

import dev.epiphy.worldops.config.WorldOpsConfig
import dev.epiphy.worldops.kernel.WorldOpsUndoJournal
import dev.epiphy.worldops.server.WorldOpsScheduler
import net.minecraft.world.level.block.Blocks

/**
 * 校验撤销日志在调度器中的独占持有与容量保留生命周期契约（无需启动完整游戏服务端）：
 * - Control：不同日志可并行回滚；取消回滚后原日志锁释放可重入；容量满额时未占用的旧空闲日志正常淘汰；
 * - Red 1：同一份可变日志处于活跃回滚期间，拒绝第二个回滚作业重复准入；
 * - Red 2：处于活跃回滚中的日志受持有关系保护，不得在新正向作业归档触发容量淘汰时被静默驱逐出索引。
 */
object UndoAdmissionAudit {
    @JvmStatic
    fun main(args: Array<String>) {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val scheduler = WorldOpsScheduler
        scheduler.clearAllRuntimeState()
        val failures = ArrayList<String>()
        try {
            fun complete(entries: Int = 1): Long {
                val id = scheduler.enqueueSyntheticJobForTest("owner", totalSteps = 1) { _, journal ->
                    val j = checkNotNull(journal)
                    for (i in 0 until entries) {
                        j.recordTransition(i, 64, 0, Blocks.STONE.defaultBlockState(), Blocks.AIR.defaultBlockState())
                    }
                    true
                }
                scheduler.stepSyntheticJobsForTest(1)
                checkNotNull(scheduler.getUndoJournalSummary(id))
                return id
            }

            // 1. 独占准入与取消释放对照
            val a = complete()
            val b = complete()
            val first = checkNotNull(scheduler.startUndoRollback("a", a))
            val second = checkNotNull(scheduler.startUndoRollback("b", b))
            check(scheduler.cancelJob(first.first) == 1)
            check(scheduler.cancelJob(second.first) == 1)
            val retry = checkNotNull(scheduler.startUndoRollback("a", a))
            println("Control: distinct journals accepted and cancelled lease reusable")

            val duplicate = scheduler.startUndoRollback("b", a)
            println("Journal $a active rollback =$retry duplicate =$duplicate")
            if (duplicate != null && duplicate.first != retry.first) {
                failures.add("Two independent active rollback jobs share mutable journal $a: active=$retry duplicate=$duplicate")
            }

            // 2. 容量上限压力下的空闲淘汰 (Control) 与活跃持有保留 (Red)
            scheduler.clearAllRuntimeState()
            WorldOpsConfig.maxUndoJournals = 2
            val idleOld = complete(entries = 1)
            val pinnedActive = complete(entries = 2)
            val activeRollback = checkNotNull(scheduler.startUndoRollback("owner", pinnedActive))

            // 连续归档两个新日志：空闲的 idleOld 应当被淘汰，但正在回滚的 pinnedActive 必须保留可寻址
            val newer1 = complete(entries = 1)
            val newer2 = complete(entries = 1)
            check(scheduler.getUndoJournalSummary(idleOld) == null) {
                "Idle oldest journal $idleOld should evict under maxUndoJournals=2"
            }
            check(scheduler.getUndoJournalSummary(newer2) != null && scheduler.getUndoJournalSummary(newer1) != null)
            println("Control: idle journal evicted under capacity pressure while newer journals remain indexed")

            val pinnedSummaryDuringRollback = scheduler.getUndoJournalSummary(pinnedActive)
            check(scheduler.cancelJob(activeRollback.first) == 1)
            val forceRetryAfterInterrupt = scheduler.startUndoRollback(
                "owner",
                pinnedActive,
                WorldOpsUndoJournal.ConflictPolicy.FORCE_OVERWRITE
            )
            println(
                "Pinned journal $pinnedActive during capacity pressure: summary=$pinnedSummaryDuringRollback, " +
                    "retryAfterInterrupt=$forceRetryAfterInterrupt"
            )
            if (pinnedSummaryDuringRollback == null || forceRetryAfterInterrupt == null) {
                failures.add(
                    "Active rollback journal $pinnedActive was evicted under capacity pressure before remaining entries settled " +
                        "(summary=$pinnedSummaryDuringRollback, retryAfterInterrupt=$forceRetryAfterInterrupt)"
                )
            }

            if (failures.isNotEmpty()) {
                throw IllegalStateException("Undo journal lifecycle contract violated:\n  - " + failures.joinToString("\n  - "))
            }
        } finally {
            WorldOpsConfig.syncFromSpec()
            scheduler.clearAllRuntimeState()
        }
    }
}
