// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.mixin.client;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.epiphy.objectmodel.api.EomFaultPolicy;
import dev.epiphy.objectmodel.api.EomIntrusiveness;
import dev.epiphy.objectmodel.api.EomMixinSide;
import dev.epiphy.objectmodel.api.EomNode;
import dev.epiphy.objectmodel.api.EomScope;
import dev.epiphy.objectmodel.api.V7Envelope;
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
 * 物品 3D 自定义图层挂载与可重入单物品局部缓冲隔离受管信封（{@link V7Envelope} + 方法级 {@link EomNode}）。
 *
 * <p>选型与已知边界（工程宪章 §5）：Forge {@code IClientItemExtensions} 仅能在物品自身构造期覆写，无法为任意原版或第三方已注册物品动态追加 3D 图层；
 * 此处将缓冲借还（{@code WRAP}）、原模型条件跳过（{@code REPLACE}）与尾部图层追加（{@code APPEND}）下沉为三个独立的方法级 {@code @EomNode}，
 * 拥有各自独立的槽位声明与独立异常熔断计数，互不连坐；仅拦截标准 {@code ItemRenderer#render} 入口，绕过该入口的第三方纯自定义渲染器不会被本钩子捕获。</p>
 */
@V7Envelope(
    format = 7,
    owner = "epiphy_fx3d",
    programId = "item_3d_overlay",
    defaultScope = EomScope.COMPOSABLE,
    defaultFaultTripThreshold = 3,
    side = EomMixinSide.CLIENT
)
public final class Fx3DItemRenderMixins {

    private Fx3DItemRenderMixins() {}

    @Mixin(ItemRenderer.class)
    public static abstract class ItemRendererMixin {

        @EomNode(
            id = "isolated_buffer_lease",
            targetPoint = "minecraft.item_renderer.render_buffer",
            sealedSlots = {"item_renderer.buffer_lease"},
            intrusiveness = EomIntrusiveness.WRAP,
            isHostBaseline = true
        )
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

        @EomNode(
            id = "base_model_override",
            targetPoint = "minecraft.item_renderer.base_model",
            sealedSlots = {"item_renderer.base_model_gate"},
            intrusiveness = EomIntrusiveness.REPLACE,
            onFault = EomFaultPolicy.RECORD_AND_RETHROW,
            isHostBaseline = true
        )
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
                    ci.cancel();
                }
            }
        }

        @EomNode(
            id = "custom_layer_append",
            targetPoint = "minecraft.item_renderer.tail_overlay",
            intrusiveness = EomIntrusiveness.APPEND,
            isHostBaseline = true
        )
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
}
