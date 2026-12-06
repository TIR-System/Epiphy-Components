// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.world;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 16x16x16 {@link LevelChunkSection} 调色板预筛与方块坐标扫描工具。
 *
 * 工作方式：先过滤空区块段并通过 {@link LevelChunkSection#maybeHas} 检查该段调色板是否包含目标方块集合；
 * 未命中时直接跳过逐格遍历，命中时在 Java 侧遍历 4096 个局部坐标收集匹配结果。
 * 优先使用 {@link #compileTargets(Map)} 预编译不可变目标表与可复用调色板谓词，在高频区块扫描热路径中避免每段重复解析 {@link ResourceLocation} 与分配临时集合。
 * 已知边界：调用方需在持有对应区块有效引用的线程上下文（通常为服务端主线程）中调用，扫描期间不会对区块段加锁。
 */
public final class NativeSectionScanner {

    public record MatchedBlockPos(String blockId, int x, int y, int z) {}

    /**
     * 预编译的不可变区块段扫描目标表（供高频渐进扫描复用，未命中区块段零分配）。
     */
    public static final class CompiledTargetSet {
        private final IdentityHashMap<Block, String> blockToId;
        private final Predicate<BlockState> palettePredicate;

        private CompiledTargetSet(IdentityHashMap<Block, String> blockToId) {
            this.blockToId = blockToId;
            this.palettePredicate = state -> state != null && !state.isAir() && blockToId.containsKey(state.getBlock());
        }

        public boolean isEmpty() {
            return blockToId.isEmpty();
        }
    }

    private NativeSectionScanner() {}

    /**
     * 由已解析的 {@code Block -> blockId} 映射预构建可复用扫描目标集（订阅集合变更时重建一次）。
     */
    public static CompiledTargetSet compileTargets(Map<Block, String> resolvedBlocks) {
        if (resolvedBlocks == null || resolvedBlocks.isEmpty()) {
            return new CompiledTargetSet(new IdentityHashMap<>(0));
        }
        IdentityHashMap<Block, String> copy = new IdentityHashMap<>(resolvedBlocks.size() * 2);
        for (Map.Entry<Block, String> entry : resolvedBlocks.entrySet()) {
            Block blk = entry.getKey();
            String id = entry.getValue();
            if (blk != null && id != null && !id.isEmpty() && !blk.defaultBlockState().isAir()) {
                copy.put(blk, id);
            }
        }
        return new CompiledTargetSet(copy);
    }

    /**
     * 热路径重载：直接使用预编译的 {@link CompiledTargetSet} 扫描单个区块段（零字符串解析、零注册表查询、未命中零分配）。
     */
    public static List<MatchedBlockPos> scanSection(
            LevelChunkSection section,
            int sectionX,
            int sectionY,
            int sectionZ,
            CompiledTargetSet compiled
    ) {
        if (section == null || compiled == null || compiled.isEmpty() || section.hasOnlyAir()) {
            return Collections.emptyList();
        }
        if (!section.maybeHas(compiled.palettePredicate)) {
            return Collections.emptyList();
        }
        return scanMatchedCells(section, sectionX, sectionY, sectionZ, compiled.blockToId);
    }

    /**
     * 在给定 {@link LevelChunkSection} 中扫描命中 {@code targetBlockIds} 的全部方块坐标。
     *
     * @return 若整段仅含空气或调色板不含目标方块则 O(palette) 立即返回空列表；否则返回紧凑命中列表。
     */
    public static List<MatchedBlockPos> scanSection(
            LevelChunkSection section,
            int sectionX,
            int sectionY,
            int sectionZ,
            Collection<String> targetBlockIds
    ) {
        if (section == null || section.hasOnlyAir() || targetBlockIds == null || targetBlockIds.isEmpty()) {
            return Collections.emptyList();
        }

        final IdentityHashMap<Block, String> targetMap = new IdentityHashMap<>(targetBlockIds.size() * 2);
        for (String rawId : targetBlockIds) {
            if (rawId == null || rawId.isEmpty()) continue;
            ResourceLocation rl = ResourceLocation.tryParse(rawId.trim());
            if (rl == null) continue;
            Block block = ForgeRegistries.BLOCKS.getValue(rl);
            if (block != null && !block.defaultBlockState().isAir()) {
                targetMap.put(block, rl.toString());
            }
        }
        if (targetMap.isEmpty()) {
            return Collections.emptyList();
        }

        final Set<Block> targetBlocks = targetMap.keySet();
        if (!section.maybeHas(state -> state != null && !state.isAir() && targetBlocks.contains(state.getBlock()))) {
            return Collections.emptyList();
        }
        return scanMatchedCells(section, sectionX, sectionY, sectionZ, targetMap);
    }

    private static List<MatchedBlockPos> scanMatchedCells(
            LevelChunkSection section,
            int sectionX,
            int sectionY,
            int sectionZ,
            IdentityHashMap<Block, String> targetMap
    ) {
        final int baseX = sectionX << 4;
        final int baseY = sectionY << 4;
        final int baseZ = sectionZ << 4;
        List<MatchedBlockPos> out = null;

        for (int ly = 0; ly < 16; ly++) {
            final int wy = baseY + ly;
            for (int lx = 0; lx < 16; lx++) {
                final int wx = baseX + lx;
                for (int lz = 0; lz < 16; lz++) {
                    BlockState st = section.getBlockState(lx, ly, lz);
                    if (st == null || st.isAir()) continue;
                    String matchedId = targetMap.get(st.getBlock());
                    if (matchedId != null) {
                        if (out == null) {
                            out = new ArrayList<>(8);
                        }
                        out.add(new MatchedBlockPos(matchedId, wx, wy, baseZ + lz));
                    }
                }
            }
        }
        return out != null ? out : Collections.emptyList();
    }
}
