// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.mixin;

import dev.epiphy.core.world.BlockChangeHook;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 服务端方块变更底层观察钩子（非破坏性尾部 {@code @Inject}，仅观察不修改返回值）。
 *
 * 工作机制：
 * - 在 {@link LevelChunk#setBlockState} 返回前检查 {@link BlockChangeHook#hasActiveWatchers()}（单次 volatile 读）；
 * - 仅在服务端世界、旧状态与新状态确实发生变化且命中已关注方块集合时通知 {@link BlockChangeHook}，
 *   统一覆盖玩家放置/破坏、活塞推动、爆炸、火焰蔓延及第三方模组机器触发的方块变更。
 *
 * 已知边界：
 * - 不介入客户端渲染世界（`Level.isClientSide()`）；
 * - 若第三方模组绕过 `LevelChunk.setBlockState` 直接篡改底层 `LevelChunkSection` 调色板，需依赖区块加载时的渐进式段扫描兜底。
 */
@Mixin(LevelChunk.class)
public abstract class LevelChunkBlockChangeMixin {

    @Shadow
    @Final
    Level level;

    @Inject(method = "setBlockState", at = @At("RETURN"))
    private void epiphy$onBlockStateChanged(
        BlockPos pos,
        BlockState newState,
        boolean isMoving,
        CallbackInfoReturnable<BlockState> cir
    ) {
        if (!BlockChangeHook.hasActiveWatchers()) {
            return;
        }
        if (this.level == null || this.level.isClientSide() || !(this.level instanceof ServerLevel serverLevel)) {
            return;
        }
        BlockState oldState = cir.getReturnValue();
        if (oldState == null || oldState.getBlock() == newState.getBlock()) {
            return;
        }
        BlockChangeHook.onServerBlockChanged(serverLevel, pos, oldState, newState);
    }
}
