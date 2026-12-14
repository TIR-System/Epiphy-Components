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
 *       按每 tick 预算分帧放置并支持旋转、镜像、地表贴合、保护基线与撤销记账；</li>
 *   <li>全部四个生产写入点统一调用 {@link WorldOpsUndoJournal#recordTransition(int, int, int, BlockState, BlockState)} 同时记录修改前与预期修改后状态，
 *       供回滚阶段精确识别作业完成后的玩家/外部方块改动。</li>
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
     * 空间批处理单步执行统计（正向写入与逆向回滚共用一致的结果分类语义）。
     */
    public record SpatialStepResult(
            int nextCursor,
            int scanned,
            int modified,
            int skippedNoMatch,
            int skippedProtectedOrOutOfBounds,
            int deferredUnloaded,
            int writeFailed
    ) {}

    /**
     * 供服务端 {@link ServerLevel} 生产路径与无头内核回归测试共用的零反射区块读写切面。
     * 所有四个写入内核均基于本接口执行真实几何裁剪、状态推导，且仅在 {@link #setBlock} 确认返回 {@code true} 后才写入 {@link WorldOpsUndoJournal#recordTransition}。
     */
    public interface WorldMutationSurface {
        int getMinBuildHeight();

        int getMaxBuildHeight();

        boolean isChunkLoaded(int chunkX, int chunkZ);

        /**
         * 返回已加载区块列的 {@link LevelChunkSection} 数组；若未采用原生 {@link LevelChunkSection}（如内存网格表面）可返回 {@code null}，
         * 内核将自动通过 {@link #sectionMayContainFluid} / {@link #sectionIsOnlyAir} / {@link #getBlockState} 走相同逐坐标路径。
         */
        default LevelChunkSection[] getNativeChunkSections(int chunkX, int chunkZ) {
            return null;
        }

        default boolean sectionIsOnlyAir(int chunkX, int chunkZ, int secBottomY) {
            return false;
        }

        default boolean sectionMayContainFluid(int chunkX, int chunkZ, int secBottomY) {
            return true;
        }

        default boolean sectionMayContainMatch(int chunkX, int chunkZ, int secBottomY, IdentityHashMap<Block, Boolean> matchMap) {
            return true;
        }

        int findLoadedSurfaceYOrMinValue(int x, int z, int refY, int searchUp, int searchDown);

        BlockState getBlockState(int x, int y, int z, BlockPos.MutableBlockPos scratchPos);

        boolean isProtected(WorldOpsProtectionPolicy protection, int x, int y, int z, BlockState cur, BlockPos.MutableBlockPos scratchPos);

        boolean setBlock(int x, int y, int z, BlockState nextState, int flags, BlockPos.MutableBlockPos scratchPos);

        default void applyBlockEntityNbt(int x, int y, int z, CompoundTag nbt, BlockPos.MutableBlockPos scratchPos) {}
    }

    public static WorldMutationSurface forServerLevel(ServerLevel level) {
        return new ServerLevelMutationSurface(level);
    }

    private static final class ServerLevelMutationSurface implements WorldMutationSurface {
        private final ServerLevel level;

        ServerLevelMutationSurface(ServerLevel level) {
            this.level = level;
        }

        @Override
        public int getMinBuildHeight() {
            return level.getMinBuildHeight();
        }

        @Override
        public int getMaxBuildHeight() {
            return level.getMaxBuildHeight();
        }

        @Override
        public boolean isChunkLoaded(int chunkX, int chunkZ) {
            return level.getChunkSource().getChunkNow(chunkX, chunkZ) != null;
        }

        @Override
        public LevelChunkSection[] getNativeChunkSections(int chunkX, int chunkZ) {
            LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
            return chunk != null ? chunk.getSections() : null;
        }

        @Override
        public int findLoadedSurfaceYOrMinValue(int x, int z, int refY, int searchUp, int searchDown) {
            return ServerWorldQueries.findLoadedSurfaceYOrMinValue(level, x, z, refY, searchUp, searchDown);
        }

        @Override
        public BlockState getBlockState(int x, int y, int z, BlockPos.MutableBlockPos scratchPos) {
            scratchPos.set(x, y, z);
            return level.getBlockState(scratchPos);
        }

        @Override
        public boolean isProtected(WorldOpsProtectionPolicy protection, int x, int y, int z, BlockState cur, BlockPos.MutableBlockPos scratchPos) {
            if (protection == null) {
                return false;
            }
            scratchPos.set(x, y, z);
            return protection.isProtected(level, scratchPos, cur);
        }

        @Override
        public boolean setBlock(int x, int y, int z, BlockState nextState, int flags, BlockPos.MutableBlockPos scratchPos) {
            scratchPos.set(x, y, z);
            return level.setBlock(scratchPos, nextState, flags) || level.getBlockState(scratchPos) == nextState;
        }

        @Override
        public void applyBlockEntityNbt(int x, int y, int z, CompoundTag nbt, BlockPos.MutableBlockPos scratchPos) {
            scratchPos.set(x, y, z);
            BlockEntity be = level.getBlockEntity(scratchPos);
            if (be != null) {
                CompoundTag copy = nbt.copy();
                copy.putInt("x", x);
                copy.putInt("y", y);
                copy.putInt("z", z);
                be.load(copy);
                be.setChanged();
            }
        }
    }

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

        public PreparedStructureBatch(long[] posLongs, BlockState[] states, CompoundTag[] blockEntityNbts, int count) {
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
        return purgeChunkColumnFluids(
                forServerLevel(level),
                chunkX,
                chunkZ,
                cx,
                cy,
                cz,
                radius,
                rimShellRSq,
                minWorldY,
                maxWorldY,
                shape,
                cylFloorY,
                excludedBlocks,
                undoJournal,
                scratchPos
        );
    }

    public static int purgeChunkColumnFluids(
            WorldMutationSurface surface,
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
        if (!surface.isChunkLoaded(chunkX, chunkZ)) {
            return STATUS_UNLOADED;
        }
        LevelChunkSection[] sections = surface.getNativeChunkSections(chunkX, chunkZ);
        int minBuildY = surface.getMinBuildHeight();
        int maxBuildY = surface.getMaxBuildHeight();
        int sectionCount = sections != null ? sections.length : Math.max(0, (maxBuildY - minBuildY) >> 4);
        if (sectionCount == 0) {
            return STATUS_NO_MATCH;
        }

        double rSq = radius * radius;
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

        for (int sIdx = 0; sIdx < sectionCount; sIdx++) {
            LevelChunkSection section = sections != null ? sections[sIdx] : null;
            int secBottomY = minBuildY + (sIdx << 4);
            int secTopY = secBottomY + 15;
            if (sections != null) {
                if (section == null || section.hasOnlyAir()) {
                    continue;
                }
            } else if (surface.sectionIsOnlyAir(chunkX, chunkZ, secBottomY)) {
                continue;
            }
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
            if (section != null) {
                if (!section.maybeHas(HAS_FLUID_PREDICATE)) {
                    continue;
                }
            } else if (!surface.sectionMayContainFluid(chunkX, chunkZ, secBottomY)) {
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
                        BlockState state = section != null
                                ? section.getBlockState(lx, ly, lz)
                                : surface.getBlockState(wx, wy, wz, scratchPos);
                        if (state == null || state.getFluidState().isEmpty()) {
                            continue;
                        }
                        if (hasExcluded && excludedBlocks.containsKey(state.getBlock())) {
                            continue;
                        }
                        int setFlags = horizSq > rimShellRSq ? 3 : 2;
                        BlockState nextState = state.hasProperty(BlockStateProperties.WATERLOGGED)
                                ? state.setValue(BlockStateProperties.WATERLOGGED, Boolean.FALSE)
                                : airState;
                        if (nextState == state) {
                            continue;
                        }
                        if (surface.setBlock(wx, wy, wz, nextState, setFlags, scratchPos)) {
                            hadFluid = true;
                            if (undoJournal != null) {
                                undoJournal.recordTransition(wx, wy, wz, state, nextState);
                            }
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
        return replaceChunkColumnBlocks(
                forServerLevel(level),
                chunkX,
                chunkZ,
                cx,
                cy,
                cz,
                radius,
                innerRadius,
                halfHeight,
                minWorldY,
                maxWorldY,
                shape,
                matchSourceBlocks,
                excludeSourceBlocks,
                skipAirSource,
                targetPalette,
                seed,
                protection,
                leaseProtectedBlocks,
                undoJournal,
                scratchPos
        );
    }

    public static int replaceChunkColumnBlocks(
            WorldMutationSurface surface,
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
        if (!surface.isChunkLoaded(chunkX, chunkZ)) {
            return STATUS_UNLOADED;
        }
        LevelChunkSection[] sections = surface.getNativeChunkSections(chunkX, chunkZ);
        int minBuildY = surface.getMinBuildHeight();
        int maxBuildY = surface.getMaxBuildHeight();
        int sectionCount = sections != null ? sections.length : Math.max(0, (maxBuildY - minBuildY) >> 4);
        if (sectionCount == 0) {
            return STATUS_NO_MATCH;
        }

        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        boolean hasMatchFilter = matchSourceBlocks != null && !matchSourceBlocks.isEmpty();
        boolean hasExcludeFilter = excludeSourceBlocks != null && !excludeSourceBlocks.isEmpty();
        boolean hasLeaseBlocks = leaseProtectedBlocks != null && !leaseProtectedBlocks.isEmpty();
        boolean modified = false;

        for (int sIdx = 0; sIdx < sectionCount; sIdx++) {
            LevelChunkSection section = sections != null ? sections[sIdx] : null;
            int secBottomY = minBuildY + (sIdx << 4);
            int secTopY = secBottomY + 15;
            if (sections != null) {
                if (section == null) {
                    continue;
                }
                if (skipAirSource && section.hasOnlyAir()) {
                    continue;
                }
            } else if (skipAirSource && surface.sectionIsOnlyAir(chunkX, chunkZ, secBottomY)) {
                continue;
            }
            if (secTopY < minWorldY || secBottomY > maxWorldY) {
                continue;
            }
            if (hasMatchFilter) {
                if (section != null) {
                    if (!section.maybeHas(st -> st != null && matchSourceBlocks.containsKey(st.getBlock()))) {
                        continue;
                    }
                } else if (!surface.sectionMayContainMatch(chunkX, chunkZ, secBottomY, matchSourceBlocks)) {
                    continue;
                }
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
                        BlockState cur = section != null
                                ? section.getBlockState(lx, ly, lz)
                                : surface.getBlockState(wx, wy, wz, scratchPos);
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
                        if (surface.isProtected(protection, wx, wy, wz, cur, scratchPos)) {
                            continue;
                        }
                         BlockState next = targetPalette.pickDeterministic(wx, wy, wz, seed);
                        if (next == cur) {
                            continue;
                        }
                        if (surface.setBlock(wx, wy, wz, next, 2, scratchPos)) {
                            if (undoJournal != null) {
                                undoJournal.recordTransition(wx, wy, wz, cur, next);
                            }
                            modified = true;
                        }
                    }
                }
            }
        }
        return modified ? STATUS_MODIFIED : STATUS_NO_MATCH;
    }

    /**
     * 支持柱内断点恢复与单帧方块扫描配额的体积替换切片内核（nextCursor == -1 表示当前区块柱已全部扫描完毕）。
     */
    public static SpatialStepResult replaceChunkColumnSlice(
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
            int startCellOffset,
            int maxScanBlocks,
            long deadlineNs,
            WorldOpsUndoJournal undoJournal,
            BlockPos.MutableBlockPos scratchPos
    ) {
        return replaceChunkColumnSlice(
                forServerLevel(level),
                chunkX,
                chunkZ,
                cx,
                cy,
                cz,
                radius,
                innerRadius,
                halfHeight,
                minWorldY,
                maxWorldY,
                shape,
                matchSourceBlocks,
                excludeSourceBlocks,
                skipAirSource,
                targetPalette,
                seed,
                protection,
                leaseProtectedBlocks,
                startCellOffset,
                maxScanBlocks,
                deadlineNs,
                undoJournal,
                scratchPos
        );
    }

    public static SpatialStepResult replaceChunkColumnSlice(
            WorldMutationSurface surface,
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
            int startCellOffset,
            int maxScanBlocks,
            long deadlineNs,
            WorldOpsUndoJournal undoJournal,
            BlockPos.MutableBlockPos scratchPos
    ) {
        if (!surface.isChunkLoaded(chunkX, chunkZ)) {
            return new SpatialStepResult(-1, 1, 0, 0, 0, 1, 0);
        }
        LevelChunkSection[] sections = surface.getNativeChunkSections(chunkX, chunkZ);
        int minBuildY = surface.getMinBuildHeight();
        int maxBuildY = surface.getMaxBuildHeight();
        int sectionCount = sections != null ? sections.length : Math.max(0, (maxBuildY - minBuildY) >> 4);
        if (sectionCount == 0) {
            return new SpatialStepResult(-1, 0, 0, 0, 0, 0, 0);
        }
        int effMinY = Math.max(minBuildY, minWorldY);
        int effMaxY = Math.min(minBuildY + (sectionCount << 4) - 1, Math.min(maxBuildY - 1, maxWorldY));
        if (effMinY > effMaxY) {
            return new SpatialStepResult(-1, 0, 0, 0, 0, 0, 0);
        }

        int totalCells = (effMaxY - effMinY + 1) << 8;
        int idx = Math.max(0, startCellOffset);
        if (idx >= totalCells) {
            return new SpatialStepResult(-1, 0, 0, 0, 0, 0, 0);
        }

        int limit = Math.max(1, maxScanBlocks);
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        boolean hasMatchFilter = matchSourceBlocks != null && !matchSourceBlocks.isEmpty();
        boolean hasExcludeFilter = excludeSourceBlocks != null && !excludeSourceBlocks.isEmpty();
        boolean hasLeaseBlocks = leaseProtectedBlocks != null && !leaseProtectedBlocks.isEmpty();

        int scanned = 0;
        int modified = 0;
        int skippedNoMatch = 0;
        int skippedProtected = 0;
        int writeFailed = 0;

        while (idx < totalCells && scanned < limit) {
            if (scanned > 0 && System.nanoTime() >= deadlineNs) {
                break;
            }
            int wy = effMinY + (idx >>> 8);
            int sIdx = (wy - minBuildY) >> 4;
            int secBottomY = minBuildY + (sIdx << 4);
            LevelChunkSection section = (sections != null && sIdx >= 0 && sIdx < sections.length) ? sections[sIdx] : null;

            if ((idx & 0xFF) == 0) {
                boolean skipEntireSection = false;
                if (sections != null) {
                    if (section == null || (skipAirSource && section.hasOnlyAir())) {
                        skipEntireSection = true;
                    } else if (hasMatchFilter && !section.maybeHas(st -> st != null && matchSourceBlocks.containsKey(st.getBlock()))) {
                        skipEntireSection = true;
                    }
                } else {
                    if (skipAirSource && surface.sectionIsOnlyAir(chunkX, chunkZ, secBottomY)) {
                        skipEntireSection = true;
                    } else if (hasMatchFilter && !surface.sectionMayContainMatch(chunkX, chunkZ, secBottomY, matchSourceBlocks)) {
                        skipEntireSection = true;
                    }
                }
                if (skipEntireSection) {
                    int secTopY = Math.min(effMaxY, secBottomY + 15);
                    int layersToSkip = Math.max(1, secTopY - wy + 1);
                    idx += layersToSkip << 8;
                    scanned++;
                    skippedNoMatch++;
                    continue;
                }
            }

            int withinLayer = idx & 0xFF;
            int lx = (withinLayer >>> 4) & 15;
            int lz = withinLayer & 15;
            int ly = wy - secBottomY;
            idx++;
            scanned++;

            int wx = baseX + lx;
            int wz = baseZ + lz;
            if (!WorldOpsGeometry.isPointInsideVolume(shape, wx - cx, wy - cy, wz - cz, radius, innerRadius, halfHeight, 0.0)) {
                skippedNoMatch++;
                continue;
            }
            BlockState cur = section != null
                    ? section.getBlockState(lx, ly, lz)
                    : surface.getBlockState(wx, wy, wz, scratchPos);
            if (cur == null || (skipAirSource && cur.isAir())) {
                skippedNoMatch++;
                continue;
            }
            Block curBlk = cur.getBlock();
            if (hasMatchFilter && !matchSourceBlocks.containsKey(curBlk)) {
                skippedNoMatch++;
                continue;
            }
            if (hasExcludeFilter && excludeSourceBlocks.containsKey(curBlk)) {
                skippedNoMatch++;
                continue;
            }
            if (hasLeaseBlocks && leaseProtectedBlocks.containsKey(curBlk)) {
                skippedProtected++;
                continue;
            }
            if (surface.isProtected(protection, wx, wy, wz, cur, scratchPos)) {
                skippedProtected++;
                continue;
            }
            BlockState next = targetPalette.pickDeterministic(wx, wy, wz, seed);
            if (next == cur) {
                skippedNoMatch++;
                continue;
            }
            if (surface.setBlock(wx, wy, wz, next, 2, scratchPos)) {
                if (undoJournal != null) {
                    undoJournal.recordTransition(wx, wy, wz, cur, next);
                }
                modified++;
            } else {
                writeFailed++;
            }
        }
        int nextOffset = idx >= totalCells ? -1 : idx;
        return new SpatialStepResult(nextOffset, scanned, modified, skippedNoMatch, skippedProtected, 0, writeFailed);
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
        return placeSurfaceContourColumn(
                forServerLevel(level),
                x,
                z,
                refY,
                searchUp,
                searchDown,
                thickness,
                surfaceOffset,
                targetPalette,
                seed,
                protection,
                undoJournal,
                scratchPos
        );
    }

    public static int placeSurfaceContourColumn(
            WorldMutationSurface surface,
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
        int surfaceY = surface.findLoadedSurfaceYOrMinValue(x, z, refY, searchUp, searchDown);
        if (surfaceY == Integer.MIN_VALUE) {
            return STATUS_UNLOADED;
        }
        int minY = surface.getMinBuildHeight();
        int maxY = surface.getMaxBuildHeight() - 1;
        int layers = Math.max(1, thickness);
        boolean modified = false;

        for (int d = 0; d < layers; d++) {
            int ty = surfaceY + surfaceOffset - d;
            if (ty < minY || ty > maxY) {
                continue;
            }
            BlockState cur = surface.getBlockState(x, ty, z, scratchPos);
            if (cur == null || surface.isProtected(protection, x, ty, z, cur, scratchPos)) {
                continue;
            }
            // 表层上方偏移层仅填充空气或替换表层本体，避免粗暴掏空深层建筑
            if (cur.isAir() || d == 0 || ty <= surfaceY) {
                BlockState next = targetPalette.pickDeterministic(x, ty, z, seed);
                if (next != cur && surface.setBlock(x, ty, z, next, 3, scratchPos)) {
                    if (undoJournal != null) {
                        undoJournal.recordTransition(x, ty, z, cur, next);
                    }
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
        if (level == null) {
            return batch != null ? batch.count : 0;
        }
        return applyStructureBatch(
                forServerLevel(level),
                batch,
                cursor,
                maxBlocks,
                deadlineNs,
                loadBlockEntityNbt,
                protection,
                undoJournal,
                scratchPos
        );
    }

    public static int applyStructureBatch(
            WorldMutationSurface surface,
            PreparedStructureBatch batch,
            int cursor,
            int maxBlocks,
            long deadlineNs,
            boolean loadBlockEntityNbt,
            WorldOpsProtectionPolicy protection,
            WorldOpsUndoJournal undoJournal,
            BlockPos.MutableBlockPos scratchPos
    ) {
        if (surface == null || batch == null || cursor >= batch.count) {
            return batch != null ? batch.count : 0;
        }
        return applyStructureBatchDetailed(
                surface,
                batch,
                cursor,
                maxBlocks,
                deadlineNs,
                loadBlockEntityNbt,
                protection,
                undoJournal,
                scratchPos
        ).nextCursor();
    }

    public static SpatialStepResult applyStructureBatchDetailed(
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
        if (level == null) {
            int end = batch != null ? batch.count : 0;
            return new SpatialStepResult(end, 0, 0, 0, 0, 0, 0);
        }
        return applyStructureBatchDetailed(
                forServerLevel(level),
                batch,
                cursor,
                maxBlocks,
                deadlineNs,
                loadBlockEntityNbt,
                protection,
                undoJournal,
                scratchPos
        );
    }

    public static SpatialStepResult applyStructureBatchDetailed(
            WorldMutationSurface surface,
            PreparedStructureBatch batch,
            int cursor,
            int maxBlocks,
            long deadlineNs,
            boolean loadBlockEntityNbt,
            WorldOpsProtectionPolicy protection,
            WorldOpsUndoJournal undoJournal,
            BlockPos.MutableBlockPos scratchPos
    ) {
        if (surface == null || batch == null || cursor >= batch.count) {
            int end = batch != null ? batch.count : 0;
            return new SpatialStepResult(end, 0, 0, 0, 0, 0, 0);
        }
        int minY = surface.getMinBuildHeight();
        int maxY = surface.getMaxBuildHeight() - 1;
        int limit = Math.max(1, maxBlocks);
        int idx = Math.max(0, cursor);
        int scanned = 0;
        int modified = 0;
        int skippedNoMatch = 0;
        int skippedProtectedOrBounds = 0;
        int deferredUnloaded = 0;
        int writeFailed = 0;

        while (idx < batch.count && scanned < limit) {
            if (scanned > 0 && System.nanoTime() >= deadlineNs) {
                break;
            }
            long packed = batch.posLongs[idx];
            BlockState next = batch.states[idx];
            CompoundTag nbt = batch.blockEntityNbts[idx];
            idx++;
            scanned++;

            int wx = BlockPos.getX(packed);
            int wy = BlockPos.getY(packed);
            int wz = BlockPos.getZ(packed);
            if (wy < minY || wy > maxY) {
                skippedProtectedOrBounds++;
                continue;
            }
            if (!surface.isChunkLoaded(wx >> 4, wz >> 4)) {
                deferredUnloaded++;
                continue;
            }
            BlockState cur = surface.getBlockState(wx, wy, wz, scratchPos);
            if (cur == null || next == null) {
                skippedNoMatch++;
                continue;
            }
            if (surface.isProtected(protection, wx, wy, wz, cur, scratchPos)) {
                skippedProtectedOrBounds++;
                continue;
            }
            if (cur == next) {
                skippedNoMatch++;
                continue;
            }
            if (surface.setBlock(wx, wy, wz, next, 2, scratchPos)) {
                if (undoJournal != null) {
                    undoJournal.recordTransition(wx, wy, wz, cur, next);
                }
                if (loadBlockEntityNbt && nbt != null) {
                    surface.applyBlockEntityNbt(wx, wy, wz, nbt, scratchPos);
                }
                modified++;
            } else {
                writeFailed++;
            }
        }
        return new SpatialStepResult(idx, scanned, modified, skippedNoMatch, skippedProtectedOrBounds, deferredUnloaded, writeFailed);
    }
}
