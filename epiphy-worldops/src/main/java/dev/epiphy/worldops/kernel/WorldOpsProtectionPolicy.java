// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops.kernel;

import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.registries.ForgeRegistries;

/**
 * 空间批处理写入保护策略与不可破坏基线（纯 Java 17 指针哈希表，零字符串热路径）。
 *
 * <p>工作机制：
 * - 默认保护基岩、屏障、传送门/框架、命令方块、结构方块与拼图方块不被批处理作业误毁；
 * - 可按作业叠加额外保护方块集与 {@code BlockEntity} 容器保护开关。
 *
 * <p>已知边界：
 * - 仅针对本模块内的空间批处理写入生效，不拦截原版或其他 Mod 自身的世界修改。
 */
public final class WorldOpsProtectionPolicy {

    private static volatile IdentityHashMap<Block, Boolean> baselineProtectedCache;

    private final IdentityHashMap<Block, Boolean> extraProtected;
    private final boolean protectBaseline;
    private final boolean protectBlockEntities;

    private WorldOpsProtectionPolicy(
            IdentityHashMap<Block, Boolean> extraProtected,
            boolean protectBaseline,
            boolean protectBlockEntities
    ) {
        this.extraProtected = extraProtected;
        this.protectBaseline = protectBaseline;
        this.protectBlockEntities = protectBlockEntities;
    }

    public static WorldOpsProtectionPolicy of(
            Collection<String> extraProtectedIds,
            boolean protectBaseline,
            boolean protectBlockEntities
    ) {
        IdentityHashMap<Block, Boolean> extra = resolveBlocksMap(extraProtectedIds);
        return new WorldOpsProtectionPolicy(extra, protectBaseline, protectBlockEntities);
    }

    public static IdentityHashMap<Block, Boolean> resolveBlocksMap(Collection<String> rawIds) {
        IdentityHashMap<Block, Boolean> out = new IdentityHashMap<>();
        if (rawIds == null || rawIds.isEmpty()) {
            return out;
        }
        for (String raw : rawIds) {
            Block blk = resolveBlockOrNull(raw);
            if (blk != null) {
                out.put(blk, Boolean.TRUE);
            }
        }
        return out;
    }

    public static Block resolveBlockOrNull(String rawId) {
        if (rawId == null || rawId.isBlank()) {
            return null;
        }
        String clean = rawId.trim().toLowerCase(Locale.ROOT);
        ResourceLocation rl = ResourceLocation.tryParse(clean.indexOf(':') >= 0 ? clean : ("minecraft:" + clean));
        if (rl == null) {
            return null;
        }
        try {
            if (!ForgeRegistries.BLOCKS.containsKey(rl)) {
                return null;
            }
            Block blk = ForgeRegistries.BLOCKS.getValue(rl);
            if (blk == null) {
                return null;
            }
            if (blk == Blocks.AIR && !"minecraft:air".equals(rl.toString())) {
                return null;
            }
            return blk;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static IdentityHashMap<Block, Boolean> baselineMap() {
        IdentityHashMap<Block, Boolean> cached = baselineProtectedCache;
        if (cached != null) {
            return cached;
        }
        IdentityHashMap<Block, Boolean> map = new IdentityHashMap<>(24);
        map.put(Blocks.BEDROCK, Boolean.TRUE);
        map.put(Blocks.BARRIER, Boolean.TRUE);
        map.put(Blocks.END_PORTAL_FRAME, Boolean.TRUE);
        map.put(Blocks.END_PORTAL, Boolean.TRUE);
        map.put(Blocks.END_GATEWAY, Boolean.TRUE);
        map.put(Blocks.COMMAND_BLOCK, Boolean.TRUE);
        map.put(Blocks.CHAIN_COMMAND_BLOCK, Boolean.TRUE);
        map.put(Blocks.REPEATING_COMMAND_BLOCK, Boolean.TRUE);
        map.put(Blocks.STRUCTURE_BLOCK, Boolean.TRUE);
        map.put(Blocks.JIGSAW, Boolean.TRUE);
        baselineProtectedCache = map;
        return map;
    }

    public boolean isProtected(ServerLevel level, BlockPos pos, BlockState state) {
        if (state == null) {
            return false;
        }
        Block block = state.getBlock();
        if (protectBaseline && baselineMap().containsKey(block)) {
            return true;
        }
        if (!extraProtected.isEmpty() && extraProtected.containsKey(block)) {
            return true;
        }
        return protectBlockEntities && state.hasBlockEntity();
    }
}
