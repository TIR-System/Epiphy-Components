// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.mixin;

import dev.epiphy.api.i18n.BusTextCatalog;
import net.minecraftforge.fml.loading.FMLLoader;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Epiphy Mixin 启动期守卫插件（纯 Java 17 实现）。
 * 负责在 ModLauncher 早期探测 Sinytra MixinBooster (Fabric Mixin 0.15+) 是否就位；
 * 若正式环境缺失前置，通过 {@link BusTextCatalog} 读取本地化缺失提示（未加载资源时回退标准英文诊断说明）。
 *
 * <p>已知边界：运行在类转换极早期，不依赖 Forge {@code ModList} 或客户端渲染线程。
 */
public final class EpiphyMixinPlugin implements IMixinConfigPlugin {
    private static final Logger LOGGER = LoggerFactory.getLogger("EpiphyMixinPlugin");
    private static volatile boolean mixinBoosterDetected = false;

    public static boolean isMixinBoosterActive() {
        return mixinBoosterDetected;
    }

    @Override
    public void onLoad(String mixinPackage) {
        BusTextCatalog.sharedBootstrapCatalog().registerModuleResources(
                "epiphy", "epiphy", EpiphyMixinPlugin.class.getClassLoader()
        );
        mixinBoosterDetected = probeFabricMixinRuntime();
        if (mixinBoosterDetected) {
            LOGGER.info("[Epiphy] Modern Fabric Mixin runtime (MixinBooster) detected for package '{}'.", mixinPackage);
        } else if (FMLLoader.isProduction()) {
            String key = "epiphy.core.error.missing_mixin_booster";
            String localized = BusTextCatalog.sharedBootstrapCatalog().translateSystem(key);
            String fallbackEn = "[Epiphy] Missing required dependency: Sinytra MixinBooster (org.sinytra.mixinbooster:mixin-booster)! "
                    + "Please install MixinBooster for Forge 1.20.1 so Fabric Mixin 0.15+ features can load safely.";
            String message = key.equals(localized) ? fallbackEn : (localized + "\n" + fallbackEn);
            LOGGER.error(message);
            throw new IllegalStateException(message);
        } else {
            LOGGER.warn("[Epiphy] MixinBooster (FabricUtil) not detected in dev/test transformation layer; running in non-production compatibility mode.");
        }
    }

    private static boolean probeFabricMixinRuntime() {
        try {
            Class.forName("org.spongepowered.asm.mixin.FabricUtil", false, EpiphyMixinPlugin.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException ignored) {
            return false;
        }
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
