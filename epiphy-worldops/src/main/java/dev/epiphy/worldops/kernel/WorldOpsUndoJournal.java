// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops.kernel;

import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 紧凑写前/写后双态撤销日志（纯 Java 17 原始数组存储，零 {@link BlockPos} 装箱分配）。
 *
 * <p>工作机制：
 * - 在批处理作业写改方块前，通过 {@link #recordTransition(int, int, int, BlockState, BlockState)} 将
 *   {@code BlockPos.asLong(x, y, z)}、旧 {@link BlockState} 与本次写入的预期新 {@link BlockState} 依次追加至平行数组；
 * - 达到 {@code maxEntries} 硬上限后标记 {@link #isTruncated()} 并停止追加，防止超大作业撑爆服务端堆内存；
 * - 回滚时按逆序分帧扫描，比对世界当前状态与预期写后状态：
 *   1. 若检测到该位置在作业写入后已被玩家或外部逻辑改写为其他方块，按 {@link ConflictPolicy} 裁决：
 *      默认 {@link ConflictPolicy#SKIP_MODIFIED} 保护外部更改不被覆盖并将条目紧缩保留在日志中；
 *      显式指定 {@link ConflictPolicy#FORCE_OVERWRITE} 时强制写回旧状态；
 *   2. 未加载区块或底层写入失败的条目同样经 {@link #compactPendingEntries()} 原地紧缩保留，供后续重试。
 *
 * <p>已知边界：
 * - 仅记录并恢复方块状态（{@link BlockState}），不备份复杂容器的完整 {@code BlockEntity} NBT（保护基线默认跳过容器方块以防数据丢失）；
 * - 存储在服务端内存中并随世界卸载或进程重启释放。
 */
public final class WorldOpsUndoJournal {

    /**
     * 写后外部修改冲突恢复策略。
     */
    public enum ConflictPolicy {
        /** 默认安全策略：保留玩家或外部逻辑在作业之后放置/修改的方块，不予覆盖，并将冲突条目紧缩留存供按需强制回滚。 */
        SKIP_MODIFIED,
        /** 强制回滚策略：无视作业后的外部方块改动，强制覆盖还原为作业写入前的旧状态。 */
        FORCE_OVERWRITE
    }

    /**
     * 面向真实服务端世界与无头单元测试共用的方块状态读写适配器。
     */
    public interface BlockRestoreAdapter {
        boolean isChunkLoaded(int chunkX, int chunkZ);

        BlockState getCurrentState(int x, int y, int z);

        boolean applyOldState(int x, int y, int z, BlockState oldState);
    }

    /**
     * 单批次分帧回滚执行统计快照。
     */
    public record RollbackStepStats(
            int nextCursor,
            int restored,
            int alreadyMatching,
            int deferredUnloaded,
            int writeFailed,
            int postWriteConflicts,
            int skippedConflicts
    ) {}

    private final long jobId;
    private final String dimensionKey;
    private final String owner;
    private final int maxEntries;

    private long[] posLongs;
    private BlockState[] oldStates;
    private BlockState[] expectedAfterWriteStates;
    private int size = 0;
    private int totalRecorded = 0;
    private boolean truncated = false;

    public WorldOpsUndoJournal(long jobId, String dimensionKey, String owner, int maxEntries) {
        this.jobId = jobId;
        this.dimensionKey = dimensionKey;
        this.owner = owner;
        this.maxEntries = Math.max(1, maxEntries);
        int initialCap = Math.min(256, this.maxEntries);
        this.posLongs = new long[initialCap];
        this.oldStates = new BlockState[initialCap];
        this.expectedAfterWriteStates = new BlockState[initialCap];
    }

    public long getJobId() {
        return jobId;
    }

    public String getDimensionKey() {
        return dimensionKey;
    }

    public String getOwner() {
        return owner;
    }

    public int size() {
        return size;
    }

    public int totalRecordedCount() {
        return totalRecorded;
    }

    public boolean isTruncated() {
        return truncated;
    }

    /**
     * 记录单坐标从 {@code oldState} 到 {@code expectedNewState} 的状态跃迁（两个状态均不可为 {@code null}）。
     */
    public void recordTransition(int x, int y, int z, BlockState oldState, BlockState expectedNewState) {
        if (oldState == null || expectedNewState == null) {
            return;
        }
        if (size >= maxEntries) {
            truncated = true;
            return;
        }
        if (size >= posLongs.length) {
            int nextCap = Math.min(maxEntries, posLongs.length * 2);
            posLongs = Arrays.copyOf(posLongs, nextCap);
            oldStates = Arrays.copyOf(oldStates, nextCap);
            expectedAfterWriteStates = Arrays.copyOf(expectedAfterWriteStates, nextCap);
        }
        posLongs[size] = BlockPos.asLong(x, y, z);
        oldStates[size] = oldState;
        expectedAfterWriteStates[size] = expectedNewState;
        size++;
        totalRecorded++;
    }

    /**
     * 按默认安全冲突策略（{@link ConflictPolicy#SKIP_MODIFIED}）逆序回滚最多 {@code maxBlocks} 格，返回新的游标位置（0 表示本轮扫描完毕）。
     */
    public int rollbackBatch(
            ServerLevel level,
            int cursor,
            int maxBlocks,
            long deadlineNs,
            BlockPos.MutableBlockPos scratchPos
    ) {
        return rollbackBatchDetailed(level, cursor, maxBlocks, deadlineNs, scratchPos, ConflictPolicy.SKIP_MODIFIED).nextCursor();
    }

    public RollbackStepStats rollbackBatchDetailed(
            ServerLevel level,
            int cursor,
            int maxBlocks,
            long deadlineNs,
            BlockPos.MutableBlockPos scratchPos
    ) {
        return rollbackBatchDetailed(level, cursor, maxBlocks, deadlineNs, scratchPos, ConflictPolicy.SKIP_MODIFIED);
    }

    public RollbackStepStats rollbackBatchDetailed(
            ServerLevel level,
            int cursor,
            int maxBlocks,
            long deadlineNs,
            BlockPos.MutableBlockPos scratchPos,
            ConflictPolicy conflictPolicy
    ) {
        if (level == null || cursor <= 0) {
            return new RollbackStepStats(0, 0, 0, 0, 0, 0, 0);
        }
        return rollbackBatchWithAdapter(
                new BlockRestoreAdapter() {
                    @Override
                    public boolean isChunkLoaded(int chunkX, int chunkZ) {
                        return level.getChunkSource().getChunkNow(chunkX, chunkZ) != null;
                    }

                    @Override
                    public BlockState getCurrentState(int x, int y, int z) {
                        scratchPos.set(x, y, z);
                        return level.getBlockState(scratchPos);
                    }

                    @Override
                    public boolean applyOldState(int x, int y, int z, BlockState oldState) {
                        scratchPos.set(x, y, z);
                        return level.setBlock(scratchPos, oldState, 2) || level.getBlockState(scratchPos) == oldState;
                    }
                },
                cursor,
                maxBlocks,
                deadlineNs,
                conflictPolicy
        );
    }

    public RollbackStepStats rollbackBatchWithAdapter(
            BlockRestoreAdapter adapter,
            int cursor,
            int maxBlocks,
            long deadlineNs
    ) {
        return rollbackBatchWithAdapter(adapter, cursor, maxBlocks, deadlineNs, ConflictPolicy.SKIP_MODIFIED);
    }

    public RollbackStepStats rollbackBatchWithAdapter(
            BlockRestoreAdapter adapter,
            int cursor,
            int maxBlocks,
            long deadlineNs,
            ConflictPolicy conflictPolicy
    ) {
        if (adapter == null || cursor <= 0) {
            return new RollbackStepStats(0, 0, 0, 0, 0, 0, 0);
        }
        ConflictPolicy policy = conflictPolicy != null ? conflictPolicy : ConflictPolicy.SKIP_MODIFIED;
        int remaining = Math.min(cursor, size);
        int limit = Math.max(1, maxBlocks);
        int processed = 0;
        int restored = 0;
        int alreadyMatching = 0;
        int deferredUnloaded = 0;
        int writeFailed = 0;
        int conflicts = 0;
        int skippedConflicts = 0;

        while (remaining > 0 && processed < limit) {
            if (processed > 0 && System.nanoTime() >= deadlineNs) {
                break;
            }
            remaining--;
            long packed = posLongs[remaining];
            BlockState old = oldStates[remaining];
            if (old != null) {
                int x = BlockPos.getX(packed);
                int y = BlockPos.getY(packed);
                int z = BlockPos.getZ(packed);
                if (!adapter.isChunkLoaded(x >> 4, z >> 4)) {
                    // 未加载区块保留在 oldStates[remaining] 中，本轮扫描结束后紧缩留待后续重试
                    deferredUnloaded++;
                } else {
                    BlockState current = adapter.getCurrentState(x, y, z);
                    BlockState expectedAfter = expectedAfterWriteStates[remaining];
                    boolean isConflict = expectedAfter != null && current != null && current != expectedAfter && current != old;
                    if (isConflict) {
                        conflicts++;
                    }
                    if (current == old) {
                        alreadyMatching++;
                        oldStates[remaining] = null;
                        expectedAfterWriteStates[remaining] = null;
                    } else if (isConflict && policy == ConflictPolicy.SKIP_MODIFIED) {
                        // 默认保护玩家/外部逻辑在作业之后的方块改动，保留日志槽位供管理员按需执行 force=true 强制回滚
                        skippedConflicts++;
                    } else if (adapter.applyOldState(x, y, z, old)) {
                        restored++;
                        oldStates[remaining] = null;
                        expectedAfterWriteStates[remaining] = null;
                    } else {
                        writeFailed++;
                    }
                }
            }
            processed++;
        }
        return new RollbackStepStats(
                remaining,
                restored,
                alreadyMatching,
                deferredUnloaded,
                writeFailed,
                conflicts,
                skippedConflicts
        );
    }

    /**
     * 将已成功恢复（{@code oldStates[i] == null}）的槽位剔除，保留因区块未加载、写入失败或冲突保护跳过而尚未恢复的条目按原顺序紧缩，返回剩余待恢复条数。
     */
    public int compactPendingEntries() {
        int writeIdx = 0;
        for (int readIdx = 0; readIdx < size; readIdx++) {
            BlockState pending = oldStates[readIdx];
            if (pending != null) {
                if (writeIdx != readIdx) {
                    posLongs[writeIdx] = posLongs[readIdx];
                    oldStates[writeIdx] = pending;
                    expectedAfterWriteStates[writeIdx] = expectedAfterWriteStates[readIdx];
                }
                writeIdx++;
            }
        }
        for (int clearIdx = writeIdx; clearIdx < size; clearIdx++) {
            oldStates[clearIdx] = null;
            expectedAfterWriteStates[clearIdx] = null;
        }
        size = writeIdx;
        return size;
    }
}
