// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.i18n;

import dev.epiphy.api.bus.ControlBusHolder;
import dev.epiphy.api.bus.ControlBusSpi;
import dev.epiphy.api.i18n.BusTextCatalog;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerPlayer;

/**
 * 对接控制总线 {@link BusTextCatalog} 与原版 {@link Component} 的双端安全本地化桥接工具（纯 Java 17 实现，零客户端专属类引用）。
 *
 * <p>工作机制：
 * <ol>
 *   <li>模块启动时调用 {@link #registerModuleBundle(String, String, ClassLoader)} 将自身语言包登记至控制总线统一拼合目录；</li>
 *   <li>向命令源或玩家发送消息时，根据目标 {@link ServerPlayer#getLanguage()}（控制台与无头测试取系统语种）从总线拼合目录解析回退文本，
 *       并构造 {@link Component#translatableWithFallback(String, String, Object...)}，兼顾客户端本地资源包覆盖与纯服务端/控制台可读输出。</li>
 * </ol>
 *
 * <p>已知边界：
 * <ul>
 *   <li>当客户端连接专用服务端但尚未完成首次客户端设置包（{@code ClientInformationPacket}）同步时，{@code player.getLanguage()} 默认为 {@code "en_us"}。</li>
 * </ul>
 */
public final class BusMessages {

    private BusMessages() {}

    public static BusTextCatalog catalog() {
        ControlBusSpi bus = ControlBusHolder.INSTANCE.currentOrNull();
        return bus != null ? bus.getTextCatalog() : BusTextCatalog.sharedBootstrapCatalog();
    }

    public static int registerModuleBundle(String ownerModuleId, String resourceNamespace, ClassLoader classLoader) {
        return catalog().registerModuleResources(ownerModuleId, resourceNamespace, classLoader);
    }

    public static String localeOf(CommandSourceStack source) {
        if (source != null && source.isPlayer()) {
            ServerPlayer player = source.getPlayer();
            if (player != null) {
                return localeOf(player);
            }
        }
        return BusTextCatalog.systemLocaleCode();
    }

    public static String localeOf(ServerPlayer player) {
        if (player == null) {
            return BusTextCatalog.systemLocaleCode();
        }
        try {
            String lang = player.getLanguage();
            if (lang != null && !lang.isBlank()) {
                return BusTextCatalog.normalizeLocale(lang);
            }
        } catch (Throwable ignored) {
        }
        return BusTextCatalog.BASELINE_LOCALE;
    }

    public static String text(String locale, String key, Object... args) {
        return catalog().translate(locale, key, args);
    }

    public static String textForSource(CommandSourceStack source, String key, Object... args) {
        return catalog().translate(localeOf(source), key, args);
    }

    public static String systemText(String key, Object... args) {
        return catalog().translateSystem(key, args);
    }

    public static MutableComponent forSource(CommandSourceStack source, String key, Object... args) {
        String fallback = textForSource(source, key, args);
        return Component.translatableWithFallback(key, fallback, args);
    }

    public static MutableComponent forPlayer(ServerPlayer player, String key, Object... args) {
        String fallback = text(localeOf(player), key, args);
        return Component.translatableWithFallback(key, fallback, args);
    }

    public static MutableComponent ui(String key, Object... args) {
        String fallback = systemText(key, args);
        return Component.translatableWithFallback(key, fallback, args);
    }

    public static void send(CommandSourceStack source, String key, Object... args) {
        if (source == null) return;
        MutableComponent msg = forSource(source, key, args);
        source.sendSuccess(() -> msg, false);
    }
}
