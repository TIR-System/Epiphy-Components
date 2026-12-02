// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.player;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;

/**
 * 原生玩家状态与多栏位物品匹配检索工具（主手、副手、主背包及可选扩展栏位 SPI）。
 *
 * <p>设计契约：
 * <ul>
 *   <li>{@code main} 源码集不直接依赖 Curios 等外部饰品模组；外部饰品栏扫描通过 {@link ExtraSlotScanner} SPI
 *       在 {@code compat} 源码集按需注册；</li>
 *   <li>物品 ID 统一经 {@link ForgeRegistries#ITEMS} 强类型解析比对，不依赖 {@code ItemStack.toString()} 字符串截断。</li>
 * </ul>
 *
 * <p>已知边界：
 * <ul>
 *   <li>仅匹配物品注册表 ID（{@code namespace:path}），不执行深层自定义 NBT 标签谓词过滤；</li>
 *   <li>未安装或未注册扩展栏位提供器时，{@link #SCOPE_EXTRA_SLOTS} 标志位安全退化为空操作。</li>
 * </ul>
 */
public final class PlayerItemLookup {

    public static final int SCOPE_MAIN_HAND = 1;
    public static final int SCOPE_OFF_HAND = 2;
    public static final int SCOPE_INVENTORY = 4;
    public static final int SCOPE_EXTRA_SLOTS = 8;
    public static final int SCOPE_ALL = SCOPE_MAIN_HAND | SCOPE_OFF_HAND | SCOPE_INVENTORY | SCOPE_EXTRA_SLOTS;

    @FunctionalInterface
    public interface ExtraSlotScanner {
        String findMatchingItemId(Player player, Set<String> normalizedTargetIds);
    }

    private static final CopyOnWriteArrayList<ExtraSlotScanner> EXTRA_SCANNERS = new CopyOnWriteArrayList<>();

    private PlayerItemLookup() {}

    public static void registerExtraSlotScanner(ExtraSlotScanner scanner) {
        if (scanner != null && !EXTRA_SCANNERS.contains(scanner)) {
            EXTRA_SCANNERS.add(scanner);
        }
    }

    public static boolean isCreative(Player player) {
        return player != null && player.isCreative();
    }

    public static boolean isSpectator(Player player) {
        return player != null && player.isSpectator();
    }

    public static String extractItemId(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        ResourceLocation key = ForgeRegistries.ITEMS.getKey(stack.getItem());
        return key != null ? key.toString() : null;
    }

    public static boolean isHoldingMainHand(Player player, String expectedItemId) {
        if (player == null || expectedItemId == null) {
            return false;
        }
        String normExpected = normalizeItemId(expectedItemId);
        if (normExpected == null) {
            return false;
        }
        String held = extractItemId(player.getMainHandItem());
        return normExpected.equals(held);
    }

    public static String findFirstMatchingItemId(
            Player player,
            Collection<String> candidateItemIds,
            int scopeMask,
            boolean skipCreative
    ) {
        if (player == null || candidateItemIds == null || candidateItemIds.isEmpty() || scopeMask == 0) {
            return null;
        }
        if (skipCreative && player.isCreative()) {
            return null;
        }
        Set<String> targets = new LinkedHashSet<>(candidateItemIds.size());
        for (String raw : candidateItemIds) {
            String norm = normalizeItemId(raw);
            if (norm != null) {
                targets.add(norm);
            }
        }
        if (targets.isEmpty()) {
            return null;
        }

        if ((scopeMask & SCOPE_MAIN_HAND) != 0) {
            String mainId = extractItemId(player.getMainHandItem());
            if (mainId != null && targets.contains(mainId)) {
                return mainId;
            }
        }

        if ((scopeMask & SCOPE_OFF_HAND) != 0) {
            String offId = extractItemId(player.getOffhandItem());
            if (offId != null && targets.contains(offId)) {
                return offId;
            }
        }

        if ((scopeMask & SCOPE_INVENTORY) != 0) {
            Inventory inv = player.getInventory();
            int size = inv.getContainerSize();
            for (int i = 0; i < size; i++) {
                String slotId = extractItemId(inv.getItem(i));
                if (slotId != null && targets.contains(slotId)) {
                    return slotId;
                }
            }
        }

        if ((scopeMask & SCOPE_EXTRA_SLOTS) != 0 && !EXTRA_SCANNERS.isEmpty()) {
            for (ExtraSlotScanner scanner : EXTRA_SCANNERS) {
                try {
                    String found = scanner.findMatchingItemId(player, targets);
                    if (found != null) {
                        return found;
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        return null;
    }

    public static String normalizeItemId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.indexOf(':') >= 0 ? trimmed : ("minecraft:" + trimmed);
    }
}
