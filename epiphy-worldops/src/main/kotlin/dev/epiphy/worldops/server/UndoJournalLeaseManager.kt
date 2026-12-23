// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops.server

import dev.epiphy.worldops.kernel.WorldOpsUndoJournal

/**
 * 空间批处理撤销日志池与独占租约状态机管理器（从 [WorldOpsScheduler] 拆出）。
 *
 * 状态迁移：
 * `AVAILABLE ➔ ROLLING_BACK ➔ (PARTIAL/CANCELLED ➔ AVAILABLE 刷新热序 | RESTORED ➔ RELEASED)`。
 *
 * 已知边界：
 * - 非线程安全，所有方法必须在调用方持有的同一调度锁内调用；
 * - 容量上限淘汰仅驱逐 `AVAILABLE` 空闲日志，绝不驱逐正在执行 `ROLLING_BACK` 的在用日志。
 */
internal class UndoJournalLeaseManager {

    enum class Lifecycle {
        AVAILABLE,
        ROLLING_BACK
    }

    private class ManagedEntry(
        val journal: WorldOpsUndoJournal,
        var state: Lifecycle = Lifecycle.AVAILABLE,
        var activeRollbackJobId: Long = -1L
    )

    data class AcquiredLease(
        val rollbackJobId: Long,
        val journal: WorldOpsUndoJournal,
        val initialSize: Int
    )

    private val entries = LinkedHashMap<Long, ManagedEntry>(16, 0.75f, false)

    fun clear() {
        entries.clear()
    }

    fun size(): Int = entries.size

    fun summary(jobId: Long): Triple<Int, Boolean, String>? {
        val j = entries[jobId]?.journal ?: return null
        return Triple(j.size(), j.isTruncated, j.dimensionKey)
    }

    fun store(journal: WorldOpsUndoJournal, cap: Int) {
        if (cap <= 0 || journal.size() <= 0) return
        val existing = entries[journal.jobId]
        if (existing != null && existing.state == Lifecycle.ROLLING_BACK) {
            return
        }
        entries[journal.jobId] = ManagedEntry(journal, Lifecycle.AVAILABLE, -1L)
        evictExcessAvailable(cap)
    }

    fun acquireForRollback(targetJournalJobId: Long, jobIdSupplier: () -> Long): AcquiredLease? {
        val managed = entries[targetJournalJobId] ?: return null
        if (managed.state != Lifecycle.AVAILABLE) return null
        val currentSize = managed.journal.size()
        if (currentSize <= 0) {
            entries.remove(targetJournalJobId)
            return null
        }
        val rollbackJobId = jobIdSupplier()
        managed.state = Lifecycle.ROLLING_BACK
        managed.activeRollbackJobId = rollbackJobId
        return AcquiredLease(rollbackJobId, managed.journal, currentSize)
    }

    fun releaseAfterRollback(
        targetJournalJobId: Long,
        rollbackJobId: Long,
        sourceJournal: WorldOpsUndoJournal,
        cap: Int
    ): Int {
        val rem = sourceJournal.compactPendingEntries()
        val managed = entries[targetJournalJobId]
        if (rem <= 0) {
            if (managed != null && (managed.activeRollbackJobId == rollbackJobId || managed.journal === sourceJournal)) {
                entries.remove(targetJournalJobId)
            }
        } else if (managed != null && managed.activeRollbackJobId == rollbackJobId) {
            managed.state = Lifecycle.AVAILABLE
            managed.activeRollbackJobId = -1L
            // 刷新刚刚中断或部分保留（如等待管理员确认 force 回滚）的热日志顺序，避免释放瞬间被当作最老空闲项立即驱逐
            entries.remove(targetJournalJobId)
            entries[targetJournalJobId] = managed
        }
        evictExcessAvailable(cap)
        return rem
    }

    fun evictExcessAvailable(cap: Int) {
        if (cap <= 0) {
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.state == Lifecycle.AVAILABLE) {
                    it.remove()
                }
            }
            return
        }
        var availableCount = entries.values.count { it.state == Lifecycle.AVAILABLE }
        while (availableCount > cap) {
            val evictKey = entries.entries
                .firstOrNull { it.value.state == Lifecycle.AVAILABLE }
                ?.key ?: break
            entries.remove(evictKey)
            availableCount--
        }
    }
}
