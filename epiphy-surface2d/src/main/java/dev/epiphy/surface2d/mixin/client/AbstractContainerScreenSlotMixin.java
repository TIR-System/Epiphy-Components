// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.mixin.client;

import dev.epiphy.surface2d.client.hook.GuiInterceptionHooks;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 容器单槽位绘制（{@link AbstractContainerScreen#renderSlot}）底/顶夹心 Mixin。
 *
 * <p>遵循工程宪章 §5：容器级背景后与整体前景层已改用 Forge 原生 {@code ContainerScreenEvent.Render.Background / Foreground} 事件，
 * 本 Mixin 仅保留 Forge 事件未覆盖的单槽位 {@code renderSlot} 前后钩子，用于实现位于槽位 3D 物品图标下方的衬底与上方的角标。</p>
 */
@Mixin(AbstractContainerScreen.class)
public abstract class AbstractContainerScreenSlotMixin {

    @Inject(
        method = "renderSlot(Lnet/minecraft/client/gui/GuiGraphics;Lnet/minecraft/world/inventory/Slot;)V",
        at = @At("HEAD")
    )
    private void epiphySurface2d$beforeRenderSlot(GuiGraphics guiGraphics, Slot slot, CallbackInfo ci) {
        if (!GuiInterceptionHooks.hasContainerListeners) return;
        GuiInterceptionHooks.dispatchBeforeSlot((AbstractContainerScreen<?>) (Object) this, guiGraphics, slot);
    }

    @Inject(
        method = "renderSlot(Lnet/minecraft/client/gui/GuiGraphics;Lnet/minecraft/world/inventory/Slot;)V",
        at = @At("RETURN")
    )
    private void epiphySurface2d$afterRenderSlot(GuiGraphics guiGraphics, Slot slot, CallbackInfo ci) {
        if (!GuiInterceptionHooks.hasContainerListeners) return;
        GuiInterceptionHooks.dispatchAfterSlot((AbstractContainerScreen<?>) (Object) this, guiGraphics, slot);
    }
}
