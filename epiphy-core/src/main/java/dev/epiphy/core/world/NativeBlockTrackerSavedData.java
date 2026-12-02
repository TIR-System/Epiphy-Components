// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.world;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 随世界存档同步回滚的原生方块追踪持久化数据（`saves/<world>/data/epiphy_tracked_blocks.dat`）。
 *
 * 工作机制：
 * - 按 `blockId -> long[]`（`BlockPos.asLong()` 紧凑 64 位坐标数组）存储于原版维度 `DimensionDataStorage` 中，
 *   随存档备份与回档自然同步，避免外置文件与世界方块状态脱节；
 * - 严守存储隔离红线：本类仅保存物理世界方块坐标，绝不存放权限配置、撤销墓碑或模组全局安全配置。
 *
 * 已知边界：
 * - 单维度单个 `blockId` 持久化容量上限为 {@link #MAX_POSITIONS_PER_BLOCK}，防止异常世界生成撑爆单个 NBT 标签。
 */
public final class NativeBlockTrackerSavedData extends SavedData {
    public static final String DATA_NAME = "epiphy_tracked_blocks";
    public static final int MAX_POSITIONS_PER_BLOCK = 65_536;
    private static final String TAG_BLOCKS = "blocks";

    private final Map<String, Set<Long>> positionsByBlockId = new HashMap<>();

    public NativeBlockTrackerSavedData() {}

    public static NativeBlockTrackerSavedData getOrCreate(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(
            NativeBlockTrackerSavedData::load,
            NativeBlockTrackerSavedData::new,
            DATA_NAME
        );
    }

    public static NativeBlockTrackerSavedData load(CompoundTag root) {
        NativeBlockTrackerSavedData data = new NativeBlockTrackerSavedData();
        if (root != null && root.contains(TAG_BLOCKS, CompoundTag.TAG_COMPOUND)) {
            CompoundTag blocksTag = root.getCompound(TAG_BLOCKS);
            for (String blockId : blocksTag.getAllKeys()) {
                long[] arr = blocksTag.getLongArray(blockId);
                if (arr.length == 0) continue;
                int cap = Math.min(arr.length, MAX_POSITIONS_PER_BLOCK);
                Set<Long> set = new LinkedHashSet<>(cap);
                for (int i = 0; i < cap; i++) {
                    set.add(arr[i]);
                }
                data.positionsByBlockId.put(blockId, set);
            }
        }
        return data;
    }

    @Override
    public synchronized CompoundTag save(CompoundTag root) {
        CompoundTag blocksTag = new CompoundTag();
        for (Map.Entry<String, Set<Long>> entry : positionsByBlockId.entrySet()) {
            Set<Long> set = entry.getValue();
            if (set == null || set.isEmpty()) continue;
            long[] arr = new long[set.size()];
            int idx = 0;
            for (Long v : set) {
                arr[idx++] = v;
            }
            blocksTag.putLongArray(entry.getKey(), arr);
        }
        root.put(TAG_BLOCKS, blocksTag);
        return root;
    }

    public synchronized boolean addPosition(String blockId, long posLong) {
        Set<Long> set = positionsByBlockId.computeIfAbsent(blockId, k -> new LinkedHashSet<>());
        if (set.size() >= MAX_POSITIONS_PER_BLOCK && !set.contains(posLong)) {
            return false;
        }
        if (set.add(posLong)) {
            setDirty();
            return true;
        }
        return false;
    }

    public synchronized boolean removePosition(String blockId, long posLong) {
        Set<Long> set = positionsByBlockId.get(blockId);
        if (set == null) return false;
        if (set.remove(posLong)) {
            if (set.isEmpty()) {
                positionsByBlockId.remove(blockId);
            }
            setDirty();
            return true;
        }
        return false;
    }

    public synchronized Map<String, Set<Long>> snapshotAll() {
        Map<String, Set<Long>> out = new HashMap<>(positionsByBlockId.size());
        for (Map.Entry<String, Set<Long>> entry : positionsByBlockId.entrySet()) {
            out.put(entry.getKey(), Collections.unmodifiableSet(new LinkedHashSet<>(entry.getValue())));
        }
        return out;
    }
}
