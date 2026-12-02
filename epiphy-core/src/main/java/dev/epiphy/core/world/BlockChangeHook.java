// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.world;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * 紧邻 {@link dev.epiphy.mixin.LevelChunkBlockChangeMixin} 的纯 Java 17 方块变更快速分发器。
 *
 * 工作机制：
 * - 使用 copy-on-write 替换不可变视角的 {@link IdentityHashMap}（键为 {@link Block} 指针身份），
 *   热路径通过单次 {@code volatile boolean} 快速短路，命中时通过指针哈希 O(1) 判定旧方块或新方块是否在关注集内；
 * - 回调逻辑全权交由已注册的唯一监听者（`NativeBlockTrackerService`）处理，本类不持有业务状态。
 *
 * 已知边界：
 * - 仅由服务端主线程的 `LevelChunk.setBlockState` 触发；`updateWatchedBlocks` 在订阅集变更时重建小型 `IdentityHashMap`。
 */
public final class BlockChangeHook {

    @FunctionalInterface
    public interface Listener {
        void onTrackedBlockChanged(
            ServerLevel level,
            BlockPos pos,
            String oldBlockIdOrNull,
            String newBlockIdOrNull
        );
    }

    private static volatile boolean active = false;
    private static volatile IdentityHashMap<Block, String> watchedBlocks = new IdentityHashMap<>(0);
    private static volatile Listener listener = null;

    private BlockChangeHook() {}

    public static boolean hasActiveWatchers() {
        return active;
    }

    public static void setListener(Listener nextListener) {
        listener = nextListener;
        active = (nextListener != null && !watchedBlocks.isEmpty());
    }

    public static void updateWatchedBlocks(Map<Block, String> blockToId) {
        if (blockToId == null || blockToId.isEmpty()) {
            watchedBlocks = new IdentityHashMap<>(0);
            active = false;
            return;
        }
        IdentityHashMap<Block, String> copy = new IdentityHashMap<>(blockToId.size() * 2);
        copy.putAll(blockToId);
        watchedBlocks = copy;
        active = (listener != null && !copy.isEmpty());
    }

    public static void clear() {
        watchedBlocks = new IdentityHashMap<>(0);
        active = false;
    }

    public static void onServerBlockChanged(
        ServerLevel level,
        BlockPos pos,
        BlockState oldState,
        BlockState newState
    ) {
        Listener currentListener = listener;
        IdentityHashMap<Block, String> map = watchedBlocks;
        if (currentListener == null || map.isEmpty()) {
            return;
        }
        String oldId = oldState != null ? map.get(oldState.getBlock()) : null;
        String newId = newState != null ? map.get(newState.getBlock()) : null;
        if (oldId == null && newId == null) {
            return;
        }
        currentListener.onTrackedBlockChanged(level, pos, oldId, newId);
    }
}
