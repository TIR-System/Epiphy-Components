// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.item;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.epiphy.client.util.PoseStackWatermark;
import dev.epiphy.client.util.RenderFaultCircuitBreaker;
import kotlin.Unit;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * 原生物品 3D 图层挂载分发钩子（纯 Java 17 实现，与 {@code Fx3DItemRenderMixins} 保持统一 Java 读法与极早期类加载稳定）。
 *
 * <p>工作机制：
 * <ol>
 *   <li>使用 {@link IdentityHashMap} 按物品实例引用匹配已绑定渲染器；未绑定任何物品时，Mixin 入口读取 {@link #hasBoundItems} 布尔标志后直接返回；</li>
 *   <li>对启用了 {@code isolateBuffer = true} 的绑定物品，将单次绘制转导至 {@link NativeItem3DEngine} 的局部可重入 {@link MultiBufferSource.BufferSource}；</li>
 *   <li>分发自定义图层时通过 {@link PoseStackWatermark} 保证矩阵栈深度平衡，并由 {@link RenderFaultCircuitBreaker} 计数限频告警与超阈值熔断。</li>
 * </ol>
 *
 * <p>已知边界：
 * <ul>
 *   <li>当第三方光影模组传入非标准 {@link MultiBufferSource.BufferSource} 实现时，{@link #acquireIsolatedRenderBuffer} 会保留外部传入的缓冲实例以维持光影管线兼容。</li>
 * </ul>
 */
public final class Item3DRenderHooks {

    public static final Item3DRenderHooks INSTANCE = new Item3DRenderHooks();

    @FunctionalInterface
    public interface Item3DOverlayRenderer {
        void renderOverlay(
            ItemStack stack,
            ItemDisplayContext displayContext,
            boolean leftHand,
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            int combinedLight,
            int combinedOverlay,
            BakedModel bakedModel
        );
    }

    private record BoundItemEntry(
        boolean renderBase,
        boolean isolateBuffer,
        Item3DOverlayRenderer renderer
    ) {}

    private static final Map<Item, BoundItemEntry> REGISTRY =
        Collections.synchronizedMap(new IdentityHashMap<>());

    public static final RenderFaultCircuitBreaker circuitBreaker = new RenderFaultCircuitBreaker(
        "EpiphyItem3D",
        "Item3DRenderHooks",
        8,
        5_000L,
        null
    );

    public static volatile boolean hasBoundItems = false;

    private Item3DRenderHooks() {}

    public static RenderFaultCircuitBreaker getCircuitBreaker() {
        return circuitBreaker;
    }

    public static void bindItem(Item item, Item3DOverlayRenderer renderer) {
        bindItem(item, true, true, renderer);
    }

    public static void bindItem(
        Item item,
        boolean renderBase,
        boolean isolateBuffer,
        Item3DOverlayRenderer renderer
    ) {
        if (item == null || renderer == null) return;
        REGISTRY.put(item, new BoundItemEntry(renderBase, isolateBuffer, renderer));
        hasBoundItems = !REGISTRY.isEmpty();
    }

    public static void unbindItem(Item item) {
        if (item == null) return;
        REGISTRY.remove(item);
        hasBoundItems = !REGISTRY.isEmpty();
    }

    public static void clearAll() {
        REGISTRY.clear();
        hasBoundItems = false;
    }

    public static void resetCircuitBreaker() {
        circuitBreaker.reset();
    }

    public static boolean shouldRenderBaseModel(ItemStack stack) {
        if (!hasBoundItems || stack == null || stack.isEmpty()) return true;
        if (!NativeItem3DEngine.INSTANCE.getEnabled() || circuitBreaker.isTripped()) return true;
        BoundItemEntry entry = REGISTRY.get(stack.getItem());
        return entry == null || entry.renderBase();
    }

    public static MultiBufferSource acquireIsolatedRenderBuffer(
        ItemStack stack,
        BakedModel bakedModel,
        MultiBufferSource outerBuffer
    ) {
        if (!hasBoundItems || stack == null || stack.isEmpty() || !NativeItem3DEngine.INSTANCE.getEnabled() || circuitBreaker.isTripped()) {
            return outerBuffer;
        }
        BoundItemEntry entry = REGISTRY.get(stack.getItem());
        if (entry == null || !entry.isolateBuffer()) return outerBuffer;
        if (bakedModel != null && bakedModel.isCustomRenderer()) return outerBuffer;
        return NativeItem3DEngine.acquireIsolatedBufferSource(outerBuffer);
    }

    public static void releaseIsolatedRenderBuffer(MultiBufferSource leasedBuffer) {
        NativeItem3DEngine.releaseIsolatedBufferSource(leasedBuffer);
    }

    public static void dispatchCustomLayers(
        ItemStack stack,
        ItemDisplayContext displayContext,
        boolean leftHand,
        PoseStack poseStack,
        MultiBufferSource bufferSource,
        int combinedLight,
        int combinedOverlay,
        BakedModel bakedModel
    ) {
        if (!hasBoundItems || stack == null || stack.isEmpty() || circuitBreaker.isTripped()) return;
        BoundItemEntry entry = REGISTRY.get(stack.getItem());
        if (entry == null) return;
        PoseStackWatermark.INSTANCE.runGuarded(poseStack, circuitBreaker, String.valueOf(stack.getItem()), () -> {
            entry.renderer().renderOverlay(
                stack,
                displayContext,
                leftHand,
                poseStack,
                bufferSource,
                combinedLight,
                combinedOverlay,
                bakedModel
            );
            return Unit.INSTANCE;
        });
    }

    public static void dispatchAfterBaseItem(
        ItemStack stack,
        ItemDisplayContext displayContext,
        boolean leftHand,
        PoseStack poseStack,
        MultiBufferSource bufferSource,
        int combinedLight,
        int combinedOverlay,
        BakedModel bakedModel
    ) {
        dispatchCustomLayers(stack, displayContext, leftHand, poseStack, bufferSource, combinedLight, combinedOverlay, bakedModel);
    }
}
