// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.compat.curios;

import dev.epiphy.core.compat.CoreOptionalCompatModule;
import dev.epiphy.core.player.PlayerItemLookup;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import top.theillusivec4.curios.api.CuriosApi;
import top.theillusivec4.curios.api.type.capability.ICuriosItemHandler;
import top.theillusivec4.curios.api.type.inventory.ICurioStacksHandler;
import top.theillusivec4.curios.api.type.inventory.IDynamicStackHandler;

/**
 * Curios API 可选软兼容桥接器（编译期隔离于 {@code compat} 源码集，经 {@link CoreOptionalCompatModule} SPI 在检测到 {@code curios} 已加载时注册）。
 *
 * <p>已知边界：仅扫描标准 {@link ICuriosItemHandler#getCurios()} 主饰品栈（{@code getStacks()}），不扫描纯外观装饰槽（{@code getCosmeticStacks()}）。
 */
public final class CuriosCompatBridge implements CoreOptionalCompatModule {

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

    public CuriosCompatBridge() {}

    @Override
    public String requiredModId() {
        return "curios";
    }

    @Override
    public void registerIfNeeded() {
        registerStaticIfNeeded();
    }

    public static void registerStaticIfNeeded() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        PlayerItemLookup.registerExtraSlotScanner(CuriosCompatBridge::scanEquippedCurios);
    }

    private static String scanEquippedCurios(Player player, Set<String> normalizedTargetIds) {
        if (player == null || normalizedTargetIds.isEmpty()) {
            return null;
        }
        ICuriosItemHandler handler = CuriosApi.getCuriosInventory(player).orElse(null);
        if (handler == null) {
            return null;
        }
        for (Map.Entry<String, ICurioStacksHandler> entry : handler.getCurios().entrySet()) {
            ICurioStacksHandler stacksHandler = entry.getValue();
            if (stacksHandler == null) {
                continue;
            }
            IDynamicStackHandler stacks = stacksHandler.getStacks();
            if (stacks == null) {
                continue;
            }
            int slots = stacks.getSlots();
            for (int i = 0; i < slots; i++) {
                ItemStack stack = stacks.getStackInSlot(i);
                String id = PlayerItemLookup.extractItemId(stack);
                if (id != null && normalizedTargetIds.contains(id)) {
                    return id;
                }
            }
        }
        return null;
    }
}
