package dev.epiphy.worldops;

import dev.epiphy.worldops.kernel.NativeWorldOpsKernels;
import dev.epiphy.worldops.kernel.WorldOpsProtectionPolicy;
import dev.epiphy.worldops.kernel.WorldOpsUndoJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import java.util.ArrayList;
import java.util.List;

/** Standalone audit of production batching. The fixture supplies observations, never the traversal algorithm. */
public final class StructureBudgetAudit {
    enum Input { READY, OFFLINE, PROTECTED, OUTSIDE, MISSING, MIXED }
    private static final class Surface implements NativeWorldOpsKernels.WorldMutationSurface {
        final Input input;
        int writes;
        Surface(Input input) { this.input = input; }
        public int getMinBuildHeight() { return 0; }
        public int getMaxBuildHeight() { return 128; }
        public boolean isChunkLoaded(int x, int z) {
            return input != Input.OFFLINE && (input != Input.MIXED || x != 0);
        }
        public int findLoadedSurfaceYOrMinValue(int x,int z,int y,int up,int down) {
            throw new AssertionError("Unexpected height query");
        }
        public BlockState getBlockState(int x,int y,int z,BlockPos.MutableBlockPos pos) {
            return input == Input.MISSING ? null : Blocks.AIR.defaultBlockState();
        }
        public boolean isProtected(WorldOpsProtectionPolicy policy,int x,int y,int z,BlockState state,BlockPos.MutableBlockPos pos) {
            return input == Input.PROTECTED;
        }
        public boolean setBlock(int x,int y,int z,BlockState state,int flags,BlockPos.MutableBlockPos pos) {
            writes++;
            return true;
        }
    }

    public static void main(String[] args) {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        List<String> failures = new ArrayList<>();
        for (Input input : Input.values()) {
            int y = input == Input.OUTSIDE ? 150 : 60;
            BlockState stone = Blocks.STONE.defaultBlockState();
            var batch = new NativeWorldOpsKernels.PreparedStructureBatch(
                new long[]{BlockPos.asLong(0,y,0),BlockPos.asLong(16,y,0),BlockPos.asLong(32,y,0)},
                new BlockState[]{stone,stone,stone},new CompoundTag[3],3);
            for (boolean expired : new boolean[]{false,true}) {
                int limit = expired ? 3 : 1;
                Surface surface = new Surface(input);
                var journal = new WorldOpsUndoJournal(1L,"minecraft:overworld","review",8);
                int cursor = NativeWorldOpsKernels.applyStructureBatch(surface,batch,0,limit,
                    expired ? Long.MIN_VALUE : Long.MAX_VALUE,false,null,journal,new BlockPos.MutableBlockPos());
                String sample=input+" expired="+expired+" cursor="+cursor+" writes="+surface.writes+" journal="+journal.size();
                System.out.println(sample);
                // Permit one progress step on an expired deadline, even when the entry was skipped.
                if (cursor > 1 || cursor < 0 || (!expired && cursor != 1)
                        || surface.writes != (input == Input.READY ? cursor : 0) || journal.size() != surface.writes)
                    failures.add(sample);
            }
        }
        if (!failures.isEmpty()) throw new AssertionError("Scan budget or write accounting violated: "+failures);
    }
}
