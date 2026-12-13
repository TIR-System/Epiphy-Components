// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops.kernel;

import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 紧凑写前撤销日志（纯 Java 17 原始数组存储，零 {@link BlockPos} 装箱分配）。
 *
 * <p>工作机制：
 * - 在批处理作业写改方块前，将 {@code BlockPos.asLong(x, y, z)} 与旧 {@link BlockState} 依次追加至平行数组；
 * - 达到 {@code maxEntries} 硬上限后标记 {@link #isTruncated()} 并停止追加，防止超大作业撑爆服务端堆内存；
 * - 回滚时按逆序分帧写回旧 {@link BlockState}，遵守全局每 tick 预算；
 * - 未加载区块或写入失败的条目不会被静默丢弃，扫描到底后经 {@link #compactPendingEntries()} 原地紧缩保留，供区块加载后重试回滚。
 *
 * <p>已知边界：
 * - 仅记录并恢复方块状态（{@link BlockState}），不备份复杂容器的完整 {@code BlockEntity} NBT（保护基线默认跳过容器方块以防数据丢失）；
 * - 存储在服务端内存中并随世界卸载或进程重启释放。
 */
public final class WorldOpsUndoJournal {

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
            int postWriteConflicts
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

    public void recordBeforeWrite(int x, int y, int z, BlockState oldState) {
        recordTransition(x, y, z, oldState, null);
    }

    public void recordTransition(int x, int y, int z, BlockState oldState, BlockState expectedNewState) {
        if (oldState == null) {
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
            if (expectedAfterWriteStates != null) {
                expectedAfterWriteStates = Arrays.copyOf(expectedAfterWriteStates, nextCap);
            }
        }
        posLongs[size] = BlockPos.asLong(x, y, z);
        oldStates[size] = oldState;
        if (expectedNewState != null) {
            if (expectedAfterWriteStates == null) {
                expectedAfterWriteStates = new BlockState[posLongs.length];
            }
            expectedAfterWriteStates[size] = expectedNewState;
        } else if (expectedAfterWriteStates != null) {
            expectedAfterWriteStates[size] = null;
        }
        size++;
        totalRecorded++;
    }

    /**
     * 按逆序从 {@code cursor} 开始回滚最多 {@code maxBlocks} 格（受时间预算 {@code deadlineNs} 限制），返回新的游标位置（0 表示本轮扫描完毕）。
     */
    public int rollbackBatch(
            ServerLevel level,
            int cursor,
            int maxBlocks,
            long deadlineNs,
            BlockPos.MutableBlockPos scratchPos
    ) {
        return rollbackBatchDetailed(level, cursor, maxBlocks, deadlineNs, scratchPos).nextCursor();
    }

    public RollbackStepStats rollbackBatchDetailed(
            ServerLevel level,
            int cursor,
            int maxBlocks,
            long deadlineNs,
            BlockPos.MutableBlockPos scratchPos
    ) {
        if (level == null || cursor <= 0) {
            return new RollbackStepStats(0, 0, 0, 0, 0, 0);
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
                deadlineNs
        );
    }

    public RollbackStepStats rollbackBatchWithAdapter(
            BlockRestoreAdapter adapter,
            int cursor,
            int maxBlocks,
            long deadlineNs
    ) {
        if (adapter == null || cursor <= 0) {
            return new RollbackStepStats(0, 0, 0, 0, 0, 0);
        }
        int remaining = Math.min(cursor, size);
        int limit = Math.max(1, maxBlocks);
        int processed = 0;
        int restored = 0;
        int alreadyMatching = 0;
        int deferredUnloaded = 0;
        int writeFailed = 0;
        int conflicts = 0;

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
                    BlockState expectedAfter = expectedAfterWriteStates != null ? expectedAfterWriteStates[remaining] : null;
                    if (expectedAfter != null && current != null && current != expectedAfter && current != old) {
                        conflicts++;
                    }
                    if (current == old) {
                        alreadyMatching++;
                        oldStates[remaining] = null;
                        if (expectedAfterWriteStates != null) {
                            expectedAfterWriteStates[remaining] = null;
                        }
                    } else if (adapter.applyOldState(x, y, z, old)) {
                        restored++;
                        oldStates[remaining] = null;
                        if (expectedAfterWriteStates != null) {
                            expectedAfterWriteStates[remaining] = null;
                        }
                    } else {
                        writeFailed++;
                    }
                }
            }
            processed++;
        }
        return new RollbackStepStats(remaining, restored, alreadyMatching, deferredUnloaded, writeFailed, conflicts);
    }

    /**
     * 将已成功恢复（{@code oldStates[i] == null}）的槽位剔除，保留因区块未加载或写入失败尚未恢复的条目按原顺序紧缩，返回剩余待恢复条数。
     */
    public int compactPendingEntries() {
        int writeIdx = 0;
        for (int readIdx = 0; readIdx < size; readIdx++) {
            BlockState pending = oldStates[readIdx];
            if (pending != null) {
                if (writeIdx != readIdx) {
                    posLongs[writeIdx] = posLongs[readIdx];
                    oldStates[writeIdx] = pending;
                    if (expectedAfterWriteStates != null) {
                        expectedAfterWriteStates[writeIdx] = expectedAfterWriteStates[readIdx];
                    }
                }
                writeIdx++;
            }
        }
        for (int clearIdx = writeIdx; clearIdx < size; clearIdx++) {
            oldStates[clearIdx] = null;
            if (expectedAfterWriteStates != null) {
                expectedAfterWriteStates[clearIdx] = null;
            }
        }
        size = writeIdx;
        return size;
    }
}
