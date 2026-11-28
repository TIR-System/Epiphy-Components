// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.mixin.client;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.epiphy.fx3d.item.Item3DRenderHooks;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 物品 3D 自定义图层挂载与可重入单物品局部缓冲隔离 Mixin（注入 {@link ItemRenderer#render}）。
 *
 * <p>选型说明（工程宪章 §5）：Forge {@code IClientItemExtensions} 仅能在物品自身构造期覆写，无法为任意原版或第三方已注册物品动态追加 3D 图层；
 * 故此处使用 {@link WrapMethod} 在真实 {@code try / finally} 块内按需借还局部缓冲槽，并以非排他 {@link Inject} 追加自定义图层。</p>
 */
@Mixin(ItemRenderer.class)
public abstract class ItemRendererMixin {

    @WrapMethod(
        method = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V"
    )
    private void epiphyFx3d$wrapRenderWithIsolatedBuffer(
        ItemStack itemStack,
        ItemDisplayContext displayContext,
        boolean leftHand,
        PoseStack poseStack,
        MultiBufferSource buffer,
        int combinedLight,
        int combinedOverlay,
        BakedModel model,
        Operation<Void> original
    ) {
        MultiBufferSource leasedOrOuter = Item3DRenderHooks.hasBoundItems
            ? Item3DRenderHooks.acquireIsolatedRenderBuffer(itemStack, model, buffer)
            : buffer;
        try {
            original.call(itemStack, displayContext, leftHand, poseStack, leasedOrOuter, combinedLight, combinedOverlay, model);
        } finally {
            if (leasedOrOuter != buffer) {
                Item3DRenderHooks.releaseIsolatedRenderBuffer(leasedOrOuter);
            }
        }
    }

    @Inject(
        method = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/vertex/PoseStack;translate(FFF)V",
            shift = At.Shift.AFTER
        ),
        cancellable = true
    )
    private void epiphyFx3d$handleRenderBaseOverride(
        ItemStack itemStack,
        ItemDisplayContext displayContext,
        boolean leftHand,
        PoseStack poseStack,
        MultiBufferSource buffer,
        int combinedLight,
        int combinedOverlay,
        BakedModel model,
        CallbackInfo ci
    ) {
        if (!Item3DRenderHooks.hasBoundItems) return;
        if (!Item3DRenderHooks.shouldRenderBaseModel(itemStack)) {
            try {
                Item3DRenderHooks.dispatchCustomLayers(
                    itemStack,
                    displayContext,
                    leftHand,
                    poseStack,
                    buffer,
                    combinedLight,
                    combinedOverlay,
                    model
                );
            } finally {
                poseStack.popPose();
            }
            ci.cancel();
        }
    }

    @Inject(
        method = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V",
        slice = @Slice(
            from = @At(
                value = "INVOKE",
                target = "Lnet/minecraft/client/renderer/BlockEntityWithoutLevelRenderer;renderByItem(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;II)V"
            )
        ),
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/vertex/PoseStack;popPose()V",
            shift = At.Shift.BEFORE
        )
    )
    private void epiphyFx3d$renderItem3DOverlay(
        ItemStack itemStack,
        ItemDisplayContext displayContext,
        boolean leftHand,
        PoseStack poseStack,
        MultiBufferSource buffer,
        int combinedLight,
        int combinedOverlay,
        BakedModel model,
        CallbackInfo ci
    ) {
        if (!Item3DRenderHooks.hasBoundItems) return;
        Item3DRenderHooks.dispatchCustomLayers(
            itemStack,
            displayContext,
            leftHand,
            poseStack,
            buffer,
            combinedLight,
            combinedOverlay,
            model
        );
    }
}
