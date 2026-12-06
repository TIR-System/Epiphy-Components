// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops.kernel;

import dev.epiphy.api.world.WorldOpsGeometry;
import dev.epiphy.core.world.ServerWorldQueries;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Optional;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/**
 * 纯 Java 17 服务端空间批处理零反射热路径内核（归属 `:epiphy-worldops`）。
 *
 * <p>工作机制：
 * <ol>
 *   <li>{@link #purgeChunkColumnFluids}：基于 {@link LevelChunkSection#maybeHas(Predicate)} 调色板剪枝跳过无流体区块段，
 *       支持任意 {@link WorldOpsGeometry.VolumeShape}、含水方块剥离（{@code WATERLOGGED=false}）、核内 {@code flag=2} / 外壳 {@code flag=3} 与通用排除方块集合；</li>
 *   <li>{@link #replaceChunkColumnBlocks}：支持体积内加权随机方块调色板替换与分帧弹坑开挖，遵守 {@link WorldOpsProtectionPolicy} 与可选 {@link WorldOpsUndoJournal}；</li>
 *   <li>{@link #placeSurfaceContourColumn}：复用 {@code epiphy-core} 的无装箱 {@link ServerWorldQueries#findLoadedSurfaceYOrMinValue} 非阻塞贴合地表按厚度放置；</li>
 *   <li>{@link #extractStructurePlacements} / {@link #applyStructureBatch}：通过 {@link StructureTemplate#save(CompoundTag)} 公开 API 零反射展开原版/数据包 {@code .nbt} 结构模板，
 *       按每 tick 预算分帧放置并支持旋转、镜像、地表贴合、保护基线与撤销记账。</li>
 * </ol>
 *
 * <p>已知边界：
 * <ul>
 *   <li>全部方法仅限服务端主线程调用，严禁对未加载区块触发同步磁盘加载（未加载区块由调用方挂起队列延后补扫）；</li>
 *   <li>结构放置采用紧凑数组按批写入，不包含结构内嵌实体（{@code entities}）生成，避免破坏服务端实体配额。</li>
 * </ul>
 */
public final class NativeWorldOpsKernels {

    public static final int STATUS_NO_MATCH = 0;
    public static final int STATUS_MODIFIED = 1;
    public static final int STATUS_UNLOADED = 2;

    private static final Predicate<BlockState> HAS_FLUID_PREDICATE =
            state -> state != null && !state.getFluidState().isEmpty();

    private NativeWorldOpsKernels() {}

    /**
     * 编译后的加权目标方块调色板（纯原始数组，零装箱随机选择）。
     */
    public static final class CompiledWeightedPalette {
        private final BlockState[] states;
        private final int[] cumulativeWeights;
        private final int totalWeight;

        public CompiledWeightedPalette(BlockState[] states, int[] weights) {
            if (states == null || states.length == 0) {
                throw new IllegalArgumentException("Weighted palette must contain at least one block state");
            }
            this.states = Arrays.copyOf(states, states.length);
            this.cumulativeWeights = new int[states.length];
            int acc = 0;
            for (int i = 0; i < states.length; i++) {
                int w = (weights != null && i < weights.length && weights[i] > 0) ? weights[i] : 1;
                acc += w;
                this.cumulativeWeights[i] = acc;
            }
            this.totalWeight = Math.max(1, acc);
        }

        public BlockState pickDeterministic(int x, int y, int z, long seed) {
            if (states.length == 1) {
                return states[0];
            }
            long h = seed ^ (x * 0x9E3779B97F4A7C15L) ^ (y * 0xBF58476D1CE4E5B9L) ^ (z * 0x94D049BB133111EBL);
            h ^= (h >>> 30);
            h *= 0xBF58476D1CE4E5B9L;
            h ^= (h >>> 27);
            int slot = (int) (Math.floorMod(h, totalWeight));
            for (int i = 0; i < cumulativeWeights.length; i++) {
                if (slot < cumulativeWeights[i]) {
                    return states[i];
                }
            }
            return states[states.length - 1];
        }
    }

    /**
     * 展开后的结构模板待放条目紧凑载荷。
     */
    public static final class PreparedStructureBatch {
        public final long[] posLongs;
        public final BlockState[] states;
        public final CompoundTag[] blockEntityNbts;
        public final int count;

        PreparedStructureBatch(long[] posLongs, BlockState[] states, CompoundTag[] blockEntityNbts, int count) {
            this.posLongs = posLongs;
            this.states = states;
            this.blockEntityNbts = blockEntityNbts;
            this.count = count;
        }
    }

    /**
     * 单区块列流体与含水剥离内核。
     */
    public static int purgeChunkColumnFluids(
            ServerLevel level,
            int chunkX,
            int chunkZ,
            double cx,
            double cy,
            double cz,
            double radius,
            double rimShellRSq,
            int minWorldY,
            int maxWorldY,
            WorldOpsGeometry.VolumeShape shape,
            int cylFloorY,
            IdentityHashMap<Block, Boolean> excludedBlocks,
            WorldOpsUndoJournal undoJournal,
            BlockPos.MutableBlockPos scratchPos
    ) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null) {
            return STATUS_UNLOADED;
        }
        LevelChunkSection[] sections = chunk.getSections();
        if (sections == null || sections.length == 0) {
            return STATUS_NO_MATCH;
        }

        double rSq = radius * radius;
        int minBuildY = chunk.getMinBuildHeight();
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;

        double nearX = cx < baseX ? (baseX - cx) : (cx > baseX + 15 ? (cx - (baseX + 15)) : 0.0);
        double nearZ = cz < baseZ ? (baseZ - cz) : (cz > baseZ + 15 ? (cz - (baseZ + 15)) : 0.0);
        double near2DSq = nearX * nearX + nearZ * nearZ;
        if (near2DSq > rSq) {
            return STATUS_NO_MATCH;
        }

        double cylFloorDeltaY = cylFloorY - cy;
        double halfY = Math.max(1.0, (maxWorldY - minWorldY) * 0.5);
        BlockState airState = Blocks.AIR.defaultBlockState();
        boolean hadFluid = false;
        boolean hasExcluded = excludedBlocks != null && !excludedBlocks.isEmpty();

        for (int sIdx = 0; sIdx < sections.length; sIdx++) {
            LevelChunkSection section = sections[sIdx];
            if (section == null || section.hasOnlyAir()) {
                continue;
            }
            int secBottomY = minBuildY + (sIdx << 4);
            int secTopY = secBottomY + 15;
            if (secTopY < minWorldY || secBottomY > maxWorldY) {
                continue;
            }
            if (shape == WorldOpsGeometry.VolumeShape.SPHERE) {
                double nearY = cy < secBottomY ? (secBottomY - cy) : (cy > secTopY ? (cy - secTopY) : 0.0);
                if (near2DSq + nearY * nearY > rSq) {
                    continue;
                }
            } else if (shape == WorldOpsGeometry.VolumeShape.UPPER_CYLINDER_LOWER_HEMISPHERE && secTopY < cylFloorY) {
                double nearFloorY = cylFloorY - secTopY;
                if (near2DSq + nearFloorY * nearFloorY > rSq) {
                    continue;
                }
            }
            if (!section.maybeHas(HAS_FLUID_PREDICATE)) {
                continue;
            }

            for (int ly = 0; ly < 16; ly++) {
                int wy = secBottomY + ly;
                if (wy < minWorldY || wy > maxWorldY) {
                    continue;
                }
                double dy = wy - cy;
                for (int lx = 0; lx < 16; lx++) {
                    int wx = baseX + lx;
                    double dx = wx - cx;
                    double dxSq = dx * dx;
                    for (int lz = 0; lz < 16; lz++) {
                        int wz = baseZ + lz;
                        double dz = wz - cz;
                        double horizSq = dxSq + dz * dz;
                        if (!WorldOpsGeometry.isPointInsideVolume(shape, dx, dy, dz, radius, 0.0, halfY, cylFloorDeltaY)) {
                            continue;
                        }
                        BlockState state = section.getBlockState(lx, ly, lz);
                        if (state == null || state.getFluidState().isEmpty()) {
                            continue;
                        }
                        if (hasExcluded && excludedBlocks.containsKey(state.getBlock())) {
                            continue;
                        }
                        hadFluid = true;
                        int setFlags = horizSq > rimShellRSq ? 3 : 2;
                        scratchPos.set(wx, wy, wz);
                        if (undoJournal != null) {
                            undoJournal.recordBeforeWrite(wx, wy, wz, state);
                        }
                        if (state.hasProperty(BlockStateProperties.WATERLOGGED)) {
                            level.setBlock(scratchPos, state.setValue(BlockStateProperties.WATERLOGGED, Boolean.FALSE), setFlags);
                        } else {
                            level.setBlock(scratchPos, airState, setFlags);
                        }
                    }
                }
            }
        }
        return hadFluid ? STATUS_MODIFIED : STATUS_NO_MATCH;
    }

    /**
     * 单区块列通用体积块替换 / 开坑塑形内核。
     */
    public static int replaceChunkColumnBlocks(
            ServerLevel level,
            int chunkX,
            int chunkZ,
            double cx,
            double cy,
            double cz,
            double radius,
            double innerRadius,
            double halfHeight,
            int minWorldY,
            int maxWorldY,
            WorldOpsGeometry.VolumeShape shape,
            IdentityHashMap<Block, Boolean> matchSourceBlocks,
            IdentityHashMap<Block, Boolean> excludeSourceBlocks,
            boolean skipAirSource,
            CompiledWeightedPalette targetPalette,
            long seed,
            WorldOpsProtectionPolicy protection,
            IdentityHashMap<Block, Boolean> leaseProtectedBlocks,
            WorldOpsUndoJournal undoJournal,
            BlockPos.MutableBlockPos scratchPos
    ) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null) {
            return STATUS_UNLOADED;
        }
        LevelChunkSection[] sections = chunk.getSections();
        if (sections == null || sections.length == 0) {
            return STATUS_NO_MATCH;
        }

        int minBuildY = chunk.getMinBuildHeight();
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        boolean hasMatchFilter = matchSourceBlocks != null && !matchSourceBlocks.isEmpty();
        boolean hasExcludeFilter = excludeSourceBlocks != null && !excludeSourceBlocks.isEmpty();
        boolean hasLeaseBlocks = leaseProtectedBlocks != null && !leaseProtectedBlocks.isEmpty();
        boolean modified = false;

        for (int sIdx = 0; sIdx < sections.length; sIdx++) {
            LevelChunkSection section = sections[sIdx];
            if (section == null) {
                continue;
            }
            if (skipAirSource && section.hasOnlyAir()) {
                continue;
            }
            int secBottomY = minBuildY + (sIdx << 4);
            int secTopY = secBottomY + 15;
            if (secTopY < minWorldY || secBottomY > maxWorldY) {
                continue;
            }
            if (hasMatchFilter && !section.maybeHas(st -> st != null && matchSourceBlocks.containsKey(st.getBlock()))) {
                continue;
            }

            for (int ly = 0; ly < 16; ly++) {
                int wy = secBottomY + ly;
                if (wy < minWorldY || wy > maxWorldY) {
                    continue;
                }
                double dy = wy - cy;
                for (int lx = 0; lx < 16; lx++) {
                    int wx = baseX + lx;
                    double dx = wx - cx;
                    for (int lz = 0; lz < 16; lz++) {
                        int wz = baseZ + lz;
                        double dz = wz - cz;
                        if (!WorldOpsGeometry.isPointInsideVolume(shape, dx, dy, dz, radius, innerRadius, halfHeight, 0.0)) {
                            continue;
                        }
                        BlockState cur = section.getBlockState(lx, ly, lz);
                        if (cur == null) {
                            continue;
                        }
                        if (skipAirSource && cur.isAir()) {
                            continue;
                        }
                        Block curBlk = cur.getBlock();
                        if (hasMatchFilter && !matchSourceBlocks.containsKey(curBlk)) {
                            continue;
                        }
                        if (hasExcludeFilter && excludeSourceBlocks.containsKey(curBlk)) {
                            continue;
                        }
                        if (hasLeaseBlocks && leaseProtectedBlocks.containsKey(curBlk)) {
                            continue;
                        }
                        scratchPos.set(wx, wy, wz);
                        if (protection != null && protection.isProtected(level, scratchPos, cur)) {
                            continue;
                        }
                        BlockState next = targetPalette.pickDeterministic(wx, wy, wz, seed);
                        if (next == cur) {
                            continue;
                        }
                        if (undoJournal != null) {
                            undoJournal.recordBeforeWrite(wx, wy, wz, cur);
                        }
                        level.setBlock(scratchPos, next, 2);
                        modified = true;
                    }
                }
            }
        }
        return modified ? STATUS_MODIFIED : STATUS_NO_MATCH;
    }

    /**
     * 贴地单坐标列放置内核（复用 {@link ServerWorldQueries#findLoadedSurfaceYOrMinValue} 零阻塞寻高）。
     *
     * @return {@link #STATUS_MODIFIED} / {@link #STATUS_NO_MATCH} / {@link #STATUS_UNLOADED}
     */
    public static int placeSurfaceContourColumn(
            ServerLevel level,
            int x,
            int z,
            int refY,
            int searchUp,
            int searchDown,
            int thickness,
            int surfaceOffset,
            CompiledWeightedPalette targetPalette,
            long seed,
            WorldOpsProtectionPolicy protection,
            WorldOpsUndoJournal undoJournal,
            BlockPos.MutableBlockPos scratchPos
    ) {
        int surfaceY = ServerWorldQueries.findLoadedSurfaceYOrMinValue(level, x, z, refY, searchUp, searchDown);
        if (surfaceY == Integer.MIN_VALUE) {
            return STATUS_UNLOADED;
        }
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight() - 1;
        int layers = Math.max(1, thickness);
        boolean modified = false;

        for (int d = 0; d < layers; d++) {
            int ty = surfaceY + surfaceOffset - d;
            if (ty < minY || ty > maxY) {
                continue;
            }
            scratchPos.set(x, ty, z);
            BlockState cur = level.getBlockState(scratchPos);
            if (protection != null && protection.isProtected(level, scratchPos, cur)) {
                continue;
            }
            // 表层上方偏移层仅填充空气或替换表层本体，避免粗暴掏空深层建筑
            if (cur.isAir() || d == 0 || ty <= surfaceY) {
                BlockState next = targetPalette.pickDeterministic(x, ty, z, seed);
                if (next != cur) {
                    if (undoJournal != null) {
                        undoJournal.recordBeforeWrite(x, ty, z, cur);
                    }
                    level.setBlock(scratchPos, next, 3);
                    modified = true;
                }
            }
        }
        return modified ? STATUS_MODIFIED : STATUS_NO_MATCH;
    }

    /**
     * 零反射展开原版/数据包 {@code .nbt} 结构模板为紧凑待放批次（支持旋转、镜像、居中与地表贴合）。
     */
    public static PreparedStructureBatch extractStructurePlacements(
            ServerLevel level,
            ResourceLocation templateId,
            int originX,
            int originY,
            int originZ,
            Rotation rotation,
            Mirror mirror,
            boolean ignoreAir,
            boolean centerHorizontally,
            boolean snapToSurface,
            int surfaceOffsetY
    ) {
        if (level == null || templateId == null) {
            return null;
        }
        Optional<StructureTemplate> opt = level.getStructureManager().get(templateId);
        if (opt.isEmpty()) {
            return null;
        }
        StructureTemplate template = opt.get();
        Vec3i rawSize = template.getSize();
        if (rawSize.getX() <= 0 || rawSize.getY() <= 0 || rawSize.getZ() <= 0) {
            return null;
        }

        CompoundTag saved = template.save(new CompoundTag());
        ListTag paletteTag = saved.getList(StructureTemplate.PALETTE_TAG, Tag.TAG_COMPOUND);
        if (paletteTag.isEmpty()) {
            ListTag palettesTag = saved.getList(StructureTemplate.PALETTE_LIST_TAG, Tag.TAG_LIST);
            if (!palettesTag.isEmpty()) {
                paletteTag = palettesTag.getList(0);
            }
        }
        if (paletteTag.isEmpty()) {
            return null;
        }

        var blockLookup = level.holderLookup(Registries.BLOCK);
        BlockState[] palette = new BlockState[paletteTag.size()];
        for (int i = 0; i < paletteTag.size(); i++) {
            BlockState st = NbtUtils.readBlockState(blockLookup, paletteTag.getCompound(i));
            palette[i] = st.mirror(mirror).rotate(rotation);
        }

        ListTag blocksTag = saved.getList(StructureTemplate.BLOCKS_TAG, Tag.TAG_COMPOUND);
        if (blocksTag.isEmpty()) {
            return null;
        }

        int baseOriginY = originY;
        if (snapToSurface) {
            int sy = ServerWorldQueries.findLoadedSurfaceYOrMinValue(level, originX, originZ, originY, 96, 64);
            if (sy != Integer.MIN_VALUE) {
                baseOriginY = sy + 1 + surfaceOffsetY;
            }
        } else {
            baseOriginY += surfaceOffsetY;
        }

        Vec3i rotSize = template.getSize(rotation);
        int shiftX = centerHorizontally ? -(rotSize.getX() / 2) : 0;
        int shiftZ = centerHorizontally ? -(rotSize.getZ() / 2) : 0;
        BlockPos zeroPivot = BlockPos.ZERO;

        int maxCount = blocksTag.size();
        long[] posLongs = new long[maxCount];
        BlockState[] states = new BlockState[maxCount];
        CompoundTag[] nbts = new CompoundTag[maxCount];
        int outCount = 0;

        for (int i = 0; i < maxCount; i++) {
            CompoundTag entry = blocksTag.getCompound(i);
            int stateIdx = entry.getInt(StructureTemplate.BLOCK_TAG_STATE);
            if (stateIdx < 0 || stateIdx >= palette.length) {
                continue;
            }
            BlockState state = palette[stateIdx];
            if (state == null) {
                continue;
            }
            if (ignoreAir && state.isAir()) {
                continue;
            }
            if (state.is(Blocks.STRUCTURE_VOID)) {
                continue;
            }
            ListTag posList = entry.getList(StructureTemplate.BLOCK_TAG_POS, Tag.TAG_INT);
            if (posList.size() < 3) {
                continue;
            }
            BlockPos local = new BlockPos(posList.getInt(0), posList.getInt(1), posList.getInt(2));
            BlockPos transformed = StructureTemplate.transform(local, mirror, rotation, zeroPivot);
            int wx = originX + shiftX + transformed.getX();
            int wy = baseOriginY + transformed.getY();
            int wz = originZ + shiftZ + transformed.getZ();
            posLongs[outCount] = BlockPos.asLong(wx, wy, wz);
            states[outCount] = state;
            nbts[outCount] = entry.contains(StructureTemplate.BLOCK_TAG_NBT, Tag.TAG_COMPOUND)
                    ? entry.getCompound(StructureTemplate.BLOCK_TAG_NBT).copy()
                    : null;
            outCount++;
        }

        if (outCount == 0) {
            return null;
        }
        return new PreparedStructureBatch(
                outCount == maxCount ? posLongs : Arrays.copyOf(posLongs, outCount),
                outCount == maxCount ? states : Arrays.copyOf(states, outCount),
                outCount == maxCount ? nbts : Arrays.copyOf(nbts, outCount),
                outCount
        );
    }

    /**
     * 按每 tick 数量与纳秒截止时间预算，分帧写入结构待放批次，返回更新后的索引游标。
     */
    public static int applyStructureBatch(
            ServerLevel level,
            PreparedStructureBatch batch,
            int cursor,
            int maxBlocks,
            long deadlineNs,
            boolean loadBlockEntityNbt,
            WorldOpsProtectionPolicy protection,
            WorldOpsUndoJournal undoJournal,
            BlockPos.MutableBlockPos scratchPos
    ) {
        if (level == null || batch == null || cursor >= batch.count) {
            return batch != null ? batch.count : 0;
        }
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight() - 1;
        int idx = cursor;
        int placed = 0;

        while (idx < batch.count && placed < maxBlocks) {
            if (placed > 0 && System.nanoTime() >= deadlineNs) {
                break;
            }
            long packed = batch.posLongs[idx];
            BlockState next = batch.states[idx];
            CompoundTag nbt = batch.blockEntityNbts[idx];
            idx++;

            int wx = BlockPos.getX(packed);
            int wy = BlockPos.getY(packed);
            int wz = BlockPos.getZ(packed);
            if (wy < minY || wy > maxY) {
                continue;
            }
            if (level.getChunkSource().getChunkNow(wx >> 4, wz >> 4) == null) {
                continue;
            }
            scratchPos.set(wx, wy, wz);
            BlockState cur = level.getBlockState(scratchPos);
            if (protection != null && protection.isProtected(level, scratchPos, cur)) {
                continue;
            }
            if (undoJournal != null) {
                undoJournal.recordBeforeWrite(wx, wy, wz, cur);
            }
            level.setBlock(scratchPos, next, 2);
            if (loadBlockEntityNbt && nbt != null) {
                BlockEntity be = level.getBlockEntity(scratchPos);
                if (be != null) {
                    CompoundTag copy = nbt.copy();
                    copy.putInt("x", wx);
                    copy.putInt("y", wy);
                    copy.putInt("z", wz);
                    be.load(copy);
                    be.setChanged();
                }
            }
            placed++;
        }
        return idx;
    }
}
