// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.mixin.client;

import dev.epiphy.api.objectmodel.EomIntrusiveness;
import dev.epiphy.api.objectmodel.EomMixinSide;
import dev.epiphy.api.objectmodel.EomNode;
import dev.epiphy.api.objectmodel.EomScope;
import dev.epiphy.api.objectmodel.V7Envelope;
import dev.epiphy.surface2d.client.hook.GuiInterceptionHooks;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 2D 界面单槽位夹心与活跃界面纹理重映射受管信封（{@link V7Envelope} + 方法级 {@link EomNode}）。
 *
 * <p>选型与已知边界（工程宪章 §5）：容器级背景与整体前景采用 Forge 原生事件；此处将单槽位前后夹心对（共享 {@code faultGroup = "slot_sandwich_pair"}）
 * 与 {@code innerBlit} 贴图替换对（共享 {@code faultGroup = "gui_blit_remap"}）分别声明为独立方法级节点，确保成对钩子共进退的同时，两类功能互不连坐。</p>
 */
@V7Envelope(
    format = 7,
    owner = "epiphy_surface2d",
    programId = "gui_interception",
    defaultScope = EomScope.ISOLATED,
    defaultFaultTripThreshold = 3,
    side = EomMixinSide.CLIENT
)
public final class Surface2DGuiMixins {

    private Surface2DGuiMixins() {}

    @Mixin(AbstractContainerScreen.class)
    public static abstract class AbstractContainerScreenSlotMixin {

        @EomNode(
            id = "slot_before",
            targetPoint = "minecraft.container_screen.render_slot_head",
            isolatedSlots = {"container_screen.render_slot_head"},
            intrusiveness = EomIntrusiveness.OBSERVE,
            faultGroup = "slot_sandwich_pair",
            isHostBaseline = true
        )
        @Inject(
            method = "renderSlot(Lnet/minecraft/client/gui/GuiGraphics;Lnet/minecraft/world/inventory/Slot;)V",
            at = @At("HEAD")
        )
        private void epiphySurface2d$beforeRenderSlot(GuiGraphics guiGraphics, Slot slot, CallbackInfo ci) {
            if (!GuiInterceptionHooks.hasContainerListeners) return;
            GuiInterceptionHooks.dispatchBeforeSlot((AbstractContainerScreen<?>) (Object) this, guiGraphics, slot);
        }

        @EomNode(
            id = "slot_after",
            targetPoint = "minecraft.container_screen.render_slot_return",
            isolatedSlots = {"container_screen.render_slot_return"},
            intrusiveness = EomIntrusiveness.OBSERVE,
            faultGroup = "slot_sandwich_pair",
            isHostBaseline = true
        )
        @Inject(
            method = "renderSlot(Lnet/minecraft/client/gui/GuiGraphics;Lnet/minecraft/world/inventory/Slot;)V",
            at = @At("RETURN")
        )
        private void epiphySurface2d$afterRenderSlot(GuiGraphics guiGraphics, Slot slot, CallbackInfo ci) {
            if (!GuiInterceptionHooks.hasContainerListeners) return;
            GuiInterceptionHooks.dispatchAfterSlot((AbstractContainerScreen<?>) (Object) this, guiGraphics, slot);
        }
    }

    @Mixin(GuiGraphics.class)
    public static abstract class GuiGraphicsMixin {

        @EomNode(
            id = "inner_blit_plain",
            targetPoint = "minecraft.gui_graphics.inner_blit_plain",
            isolatedSlots = {"gui_graphics.inner_blit_plain"},
            intrusiveness = EomIntrusiveness.WRAP,
            faultGroup = "gui_blit_remap",
            isHostBaseline = true
        )
        @ModifyVariable(
            method = "innerBlit(Lnet/minecraft/resources/ResourceLocation;IIIIIFFFF)V",
            at = @At("HEAD"),
            ordinal = 0,
            argsOnly = true
        )
        private ResourceLocation epiphySurface2d$remapInnerBlitPlain(ResourceLocation atlasLocation) {
            if (!GuiInterceptionHooks.hasTextureRemaps) return atlasLocation;
            return GuiInterceptionHooks.remapTexture(atlasLocation);
        }

        @EomNode(
            id = "inner_blit_tinted",
            targetPoint = "minecraft.gui_graphics.inner_blit_tinted",
            isolatedSlots = {"gui_graphics.inner_blit_tinted"},
            intrusiveness = EomIntrusiveness.WRAP,
            faultGroup = "gui_blit_remap",
            isHostBaseline = true
        )
        @ModifyVariable(
            method = "innerBlit(Lnet/minecraft/resources/ResourceLocation;IIIIIFFFFFFFF)V",
            at = @At("HEAD"),
            ordinal = 0,
            argsOnly = true
        )
        private ResourceLocation epiphySurface2d$remapInnerBlitTinted(ResourceLocation atlasLocation) {
            if (!GuiInterceptionHooks.hasTextureRemaps) return atlasLocation;
            return GuiInterceptionHooks.remapTexture(atlasLocation);
        }
    }
}
