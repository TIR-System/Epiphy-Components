// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops;

import dev.epiphy.api.world.WorldOpsGeometry;
import dev.epiphy.worldops.kernel.NativeWorldOpsKernels;
import dev.epiphy.worldops.kernel.WorldOpsProtectionPolicy;
import dev.epiphy.worldops.kernel.WorldOpsUndoJournal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 横向审计 NativeWorldOpsKernels 全部四个兄弟空间写入内核的正向写入与撤销记账闭环契约：
 * 1. Control：当底层世界写入生效且状态真实改变时，四个内核均更新世界状态、记录精确的写前->写后跃迁，并可无冲突完整回滚；
 * 2. 幂等同态契约：当目标状态与世界现有状态相同时，不得产生 cur -> cur 的无效撤销记录或虚假写入计数；
 * 3. 写入结果闭环契约：在底层写入尚未确认生效前不得落定不可回退的日志；当底层拒绝变更（世界方块未改变）时，
 *    撤销日志不得残留幽灵跃迁记录，列级内核亦不得谎报 STATUS_MODIFIED。
 */
public final class KernelWriteContractAudit {

    private static final class GridSurface implements NativeWorldOpsKernels.WorldMutationSurface, WorldOpsUndoJournal.BlockRestoreAdapter {
        final Map<Long, BlockState> blocks = new HashMap<>();
        final BlockState defaultState;
        final boolean acceptWrites;
        final WorldOpsUndoJournal observedJournal;
        int setCalls = 0;
        int actualMutations = 0;
        boolean recordedBeforeWriteApplied = false;

        GridSurface(BlockState defaultState, boolean acceptWrites, WorldOpsUndoJournal observedJournal) {
            this.defaultState = defaultState;
            this.acceptWrites = acceptWrites;
            this.observedJournal = observedJournal;
        }

        void put(int x, int y, int z, BlockState state) {
            blocks.put(BlockPos.asLong(x, y, z), state);
        }

        BlockState stateAt(int x, int y, int z) {
            return blocks.getOrDefault(BlockPos.asLong(x, y, z), defaultState);
        }

        @Override
        public int getMinBuildHeight() {
            return 0;
        }

        @Override
        public int getMaxBuildHeight() {
            return 128;
        }

        @Override
        public boolean isChunkLoaded(int chunkX, int chunkZ) {
            return true;
        }

        @Override
        public int findLoadedSurfaceYOrMinValue(int x, int z, int refY, int searchUp, int searchDown) {
            int top = Math.min(127, refY + Math.max(0, searchUp));
            int bot = Math.max(0, refY - Math.max(0, searchDown));
            for (int y = top; y >= bot; y--) {
                BlockState st = stateAt(x, y, z);
                if (st != null && !st.isAir()) {
                    return y;
                }
            }
            return Math.max(0, Math.min(127, refY));
        }

        @Override
        public BlockState getBlockState(int x, int y, int z, BlockPos.MutableBlockPos scratchPos) {
            return stateAt(x, y, z);
        }

        @Override
        public boolean isProtected(WorldOpsProtectionPolicy protection, int x, int y, int z, BlockState cur, BlockPos.MutableBlockPos scratchPos) {
            return protection != null && protection.isProtected(null, scratchPos.set(x, y, z), cur);
        }

        @Override
        public boolean setBlock(int x, int y, int z, BlockState nextState, int flags, BlockPos.MutableBlockPos scratchPos) {
            setCalls++;
            if (observedJournal != null && observedJournal.size() > actualMutations) {
                recordedBeforeWriteApplied = true;
            }
            if (!acceptWrites) {
                return false;
            }
            BlockState prev = stateAt(x, y, z);
            if (prev != nextState) {
                blocks.put(BlockPos.asLong(x, y, z), nextState);
                actualMutations++;
                return true;
            }
            return false;
        }

        @Override
        public BlockState getCurrentState(int x, int y, int z) {
            return stateAt(x, y, z);
        }

        @Override
        public boolean applyOldState(int x, int y, int z, BlockState oldState) {
            if (!acceptWrites) {
                return false;
            }
            blocks.put(BlockPos.asLong(x, y, z), oldState);
            return true;
        }
    }

    public static void main(String[] args) {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        Blocks.WATER.defaultBlockState().initCache();

        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState glass = Blocks.GLASS.defaultBlockState();
        var glassPalette = new NativeWorldOpsKernels.CompiledWeightedPalette(new BlockState[]{glass}, new int[]{1});
        var stonePalette = new NativeWorldOpsKernels.CompiledWeightedPalette(new BlockState[]{stone}, new int[]{1});
        var scratch = new BlockPos.MutableBlockPos();
        List<String> failures = new ArrayList<>();

        // === 1. Control: 四个兄弟写入内核在可写表面上的正向变更与逆向回滚闭环 ===
        {
            var jFluid = new WorldOpsUndoJournal(1L, "minecraft:overworld", "audit", 16);
            var sFluid = new GridSurface(air, true, null);
            sFluid.put(2, 64, 2, water);
            int stFluid = NativeWorldOpsKernels.purgeChunkColumnFluids(
                    sFluid, 0, 0, 2.0, 64.0, 2.0, 4.0, 4.0, 60, 68,
                    WorldOpsGeometry.VolumeShape.SPHERE, 60, new IdentityHashMap<Block, Boolean>(), jFluid, scratch);
            if (stFluid != NativeWorldOpsKernels.STATUS_MODIFIED || !sFluid.stateAt(2, 64, 2).isAir() || jFluid.size() != 1) {
                throw new AssertionError("Control failed for purgeChunkColumnFluids");
            }
            var rbFluid = jFluid.rollbackBatchWithAdapter(sFluid, jFluid.size(), 16, Long.MAX_VALUE);
            if (rbFluid.restored() != 1 || sFluid.stateAt(2, 64, 2) != water) {
                throw new AssertionError("Control rollback failed for purgeChunkColumnFluids");
            }

            var jRep = new WorldOpsUndoJournal(2L, "minecraft:overworld", "audit", 16);
            var sRep = new GridSurface(air, true, null);
            sRep.put(4, 64, 4, stone);
            int stRep = NativeWorldOpsKernels.replaceChunkColumnBlocks(
                    sRep, 0, 0, 4.0, 64.0, 4.0, 2.0, 0.0, 2.0, 62, 66,
                    WorldOpsGeometry.VolumeShape.SPHERE, new IdentityHashMap<>(), new IdentityHashMap<>(),
                    true, glassPalette, 7L, null, null, jRep, scratch);
            if (stRep != NativeWorldOpsKernels.STATUS_MODIFIED || sRep.stateAt(4, 64, 4) != glass || jRep.size() != 1) {
                throw new AssertionError("Control failed for replaceChunkColumnBlocks");
            }
            if (jRep.rollbackBatchWithAdapter(sRep, jRep.size(), 16, Long.MAX_VALUE).restored() != 1 || sRep.stateAt(4, 64, 4) != stone) {
                throw new AssertionError("Control rollback failed for replaceChunkColumnBlocks");
            }

            var jCon = new WorldOpsUndoJournal(3L, "minecraft:overworld", "audit", 16);
            var sCon = new GridSurface(air, true, null);
            sCon.put(5, 64, 5, stone);
            int stCon = NativeWorldOpsKernels.placeSurfaceContourColumn(
                    sCon, 5, 5, 64, 8, 8, 1, 0, glassPalette, 7L, null, jCon, scratch);
            if (stCon != NativeWorldOpsKernels.STATUS_MODIFIED || sCon.stateAt(5, 64, 5) != glass || jCon.size() != 1) {
                throw new AssertionError("Control failed for placeSurfaceContourColumn");
            }
            if (jCon.rollbackBatchWithAdapter(sCon, jCon.size(), 16, Long.MAX_VALUE).restored() != 1 || sCon.stateAt(5, 64, 5) != stone) {
                throw new AssertionError("Control rollback failed for placeSurfaceContourColumn");
            }

            var jStr = new WorldOpsUndoJournal(4L, "minecraft:overworld", "audit", 16);
            var sStr = new GridSurface(air, true, null);
            var batch = new NativeWorldOpsKernels.PreparedStructureBatch(
                    new long[]{BlockPos.asLong(6, 64, 6)}, new BlockState[]{glass}, new CompoundTag[1], 1);
            int curStr = NativeWorldOpsKernels.applyStructureBatch(sStr, batch, 0, 4, Long.MAX_VALUE, false, null, jStr, scratch);
            if (curStr != 1 || sStr.stateAt(6, 64, 6) != glass || jStr.size() != 1) {
                throw new AssertionError("Control failed for applyStructureBatch");
            }
            if (jStr.rollbackBatchWithAdapter(sStr, jStr.size(), 16, Long.MAX_VALUE).restored() != 1 || sStr.stateAt(6, 64, 6) != air) {
                throw new AssertionError("Control rollback failed for applyStructureBatch");
            }
            System.out.println("Control: all 4 spatial write kernels mutate and roll back cleanly when writes succeed");
        }

        // === 2. 幂等同态契约 (cur == next)：横向比对 replace / contour / structure ===
        {
            var jRepSame = new WorldOpsUndoJournal(10L, "minecraft:overworld", "audit", 16);
            var sRepSame = new GridSurface(air, true, jRepSame);
            sRepSame.put(4, 64, 4, stone);
            int stRepSame = NativeWorldOpsKernels.replaceChunkColumnBlocks(
                    sRepSame, 0, 0, 4.0, 64.0, 4.0, 2.0, 0.0, 2.0, 62, 66,
                    WorldOpsGeometry.VolumeShape.SPHERE, new IdentityHashMap<>(), new IdentityHashMap<>(),
                    true, stonePalette, 7L, null, null, jRepSame, scratch);
            if (stRepSame != NativeWorldOpsKernels.STATUS_NO_MATCH || jRepSame.size() != 0) {
                failures.add("replaceChunkColumnBlocks same-state no-op recorded transition: status=" + stRepSame + " journal=" + jRepSame.size());
            }

            var jConSame = new WorldOpsUndoJournal(11L, "minecraft:overworld", "audit", 16);
            var sConSame = new GridSurface(air, true, jConSame);
            sConSame.put(5, 64, 5, stone);
            int stConSame = NativeWorldOpsKernels.placeSurfaceContourColumn(
                    sConSame, 5, 5, 64, 8, 8, 1, 0, stonePalette, 7L, null, jConSame, scratch);
            if (stConSame != NativeWorldOpsKernels.STATUS_NO_MATCH || jConSame.size() != 0) {
                failures.add("placeSurfaceContourColumn same-state no-op recorded transition: status=" + stConSame + " journal=" + jConSame.size());
            }

            var jStrSame = new WorldOpsUndoJournal(12L, "minecraft:overworld", "audit", 16);
            var sStrSame = new GridSurface(air, true, jStrSame);
            sStrSame.put(6, 64, 6, stone);
            var sameBatch = new NativeWorldOpsKernels.PreparedStructureBatch(
                    new long[]{BlockPos.asLong(6, 64, 6)}, new BlockState[]{stone}, new CompoundTag[1], 1);
            NativeWorldOpsKernels.applyStructureBatch(sStrSame, sameBatch, 0, 4, Long.MAX_VALUE, false, null, jStrSame, scratch);
            System.out.println("Idempotent same-state placement: replaceJournal=" + jRepSame.size()
                    + " contourJournal=" + jConSame.size() + " structureJournal=" + jStrSame.size() + " structureMutations=" + sStrSame.actualMutations);
            if (jStrSame.size() != 0 || sStrSame.setCalls != 0) {
                failures.add("applyStructureBatch recorded no-op transition or redundant write when cur == next: journal="
                        + jStrSame.size() + " setCalls=" + sStrSame.setCalls);
            }
        }

        // === 3. 写入结果闭环契约：当底层写入未生效（方块未改变）时，全部 4 个兄弟内核均不得残留撤销记录或谎报 STATUS_MODIFIED ===
        {
            var jFluidRej = new WorldOpsUndoJournal(20L, "minecraft:overworld", "audit", 16);
            var sFluidRej = new GridSurface(air, false, jFluidRej);
            sFluidRej.put(2, 64, 2, water);
            int stFluidRej = NativeWorldOpsKernels.purgeChunkColumnFluids(
                    sFluidRej, 0, 0, 2.0, 64.0, 2.0, 4.0, 4.0, 60, 68,
                    WorldOpsGeometry.VolumeShape.SPHERE, 60, new IdentityHashMap<>(), jFluidRej, scratch);
            if (stFluidRej == NativeWorldOpsKernels.STATUS_MODIFIED || jFluidRej.size() != 0 || sFluidRej.recordedBeforeWriteApplied) {
                failures.add("purgeChunkColumnFluids lacked write-result closed loop: status=" + stFluidRej
                        + " journal=" + jFluidRej.size() + " preLogged=" + sFluidRej.recordedBeforeWriteApplied);
            }

            var jRepRej = new WorldOpsUndoJournal(21L, "minecraft:overworld", "audit", 16);
            var sRepRej = new GridSurface(air, false, jRepRej);
            sRepRej.put(4, 64, 4, stone);
            int stRepRej = NativeWorldOpsKernels.replaceChunkColumnBlocks(
                    sRepRej, 0, 0, 4.0, 64.0, 4.0, 2.0, 0.0, 2.0, 62, 66,
                    WorldOpsGeometry.VolumeShape.SPHERE, new IdentityHashMap<>(), new IdentityHashMap<>(),
                    true, glassPalette, 7L, null, null, jRepRej, scratch);
            if (stRepRej == NativeWorldOpsKernels.STATUS_MODIFIED || jRepRej.size() != 0 || sRepRej.recordedBeforeWriteApplied) {
                failures.add("replaceChunkColumnBlocks lacked write-result closed loop: status=" + stRepRej
                        + " journal=" + jRepRej.size() + " preLogged=" + sRepRej.recordedBeforeWriteApplied);
            }

            var jConRej = new WorldOpsUndoJournal(22L, "minecraft:overworld", "audit", 16);
            var sConRej = new GridSurface(air, false, jConRej);
            sConRej.put(5, 64, 5, stone);
            int stConRej = NativeWorldOpsKernels.placeSurfaceContourColumn(
                    sConRej, 5, 5, 64, 8, 8, 1, 0, glassPalette, 7L, null, jConRej, scratch);
            if (stConRej == NativeWorldOpsKernels.STATUS_MODIFIED || jConRej.size() != 0 || sConRej.recordedBeforeWriteApplied) {
                failures.add("placeSurfaceContourColumn lacked write-result closed loop: status=" + stConRej
                        + " journal=" + jConRej.size() + " preLogged=" + sConRej.recordedBeforeWriteApplied);
            }

            var jStrRej = new WorldOpsUndoJournal(23L, "minecraft:overworld", "audit", 16);
            var sStrRej = new GridSurface(air, false, jStrRej);
            var rejBatch = new NativeWorldOpsKernels.PreparedStructureBatch(
                    new long[]{BlockPos.asLong(6, 64, 6)}, new BlockState[]{glass}, new CompoundTag[1], 1);
            NativeWorldOpsKernels.applyStructureBatch(sStrRej, rejBatch, 0, 4, Long.MAX_VALUE, false, null, jStrRej, scratch);
            if (jStrRej.size() != 0 || sStrRej.recordedBeforeWriteApplied) {
                failures.add("applyStructureBatch lacked write-result closed loop: journal=" + jStrRej.size()
                        + " preLogged=" + sStrRej.recordedBeforeWriteApplied);
            }
            System.out.println("Rejected write check: fluidJournal=" + jFluidRej.size() + " replaceJournal=" + jRepRej.size()
                    + " contourJournal=" + jConRej.size() + " structureJournal=" + jStrRej.size());
        }

        if (!failures.isEmpty()) {
            throw new AssertionError("Spatial write closed-loop contract violated across sibling kernels:\n  - "
                    + String.join("\n  - ", failures));
        }
    }
}
