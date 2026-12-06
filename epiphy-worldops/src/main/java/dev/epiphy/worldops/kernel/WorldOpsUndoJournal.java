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
 * - 回滚时按逆序分帧写回旧 {@link BlockState}，遵守全局每 tick 预算。
 *
 * <p>已知边界：
 * - 仅记录方块状态（{@link BlockState}），不备份复杂容器的 {@code BlockEntity} NBT（保护基线默认跳过容器方块以防数据丢失）；
 * - 存储在服务端内存中并随世界卸载释放。
 */
public final class WorldOpsUndoJournal {

    private final long jobId;
    private final String dimensionKey;
    private final String owner;
    private final int maxEntries;

    private long[] posLongs;
    private BlockState[] oldStates;
    private int size = 0;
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

    public boolean isTruncated() {
        return truncated;
    }

    public void recordBeforeWrite(int x, int y, int z, BlockState oldState) {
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
        }
        posLongs[size] = BlockPos.asLong(x, y, z);
        oldStates[size] = oldState;
        size++;
    }

    /**
     * 按逆序从 {@code cursor} 开始回滚最多 {@code maxBlocks} 格（受时间预算 {@code deadlineNs} 限制），返回新的游标位置（0 表示回滚完毕）。
     */
    public int rollbackBatch(
            ServerLevel level,
            int cursor,
            int maxBlocks,
            long deadlineNs,
            BlockPos.MutableBlockPos scratchPos
    ) {
        if (level == null || cursor <= 0) {
            return 0;
        }
        int remaining = Math.min(cursor, size);
        int processed = 0;
        while (remaining > 0 && processed < maxBlocks) {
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
                if (level.getChunkSource().getChunkNow(x >> 4, z >> 4) != null) {
                    scratchPos.set(x, y, z);
                    level.setBlock(scratchPos, old, 2);
                }
            }
            processed++;
        }
        return remaining;
    }
}
