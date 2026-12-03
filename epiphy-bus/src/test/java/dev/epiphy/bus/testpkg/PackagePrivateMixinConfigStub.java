// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus.testpkg;

import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;

import java.util.Set;

/**
 * 用于模拟 Sponge Mixin 包级私有 {@code org.spongepowered.asm.mixin.transformer.MixinConfig} 的测试工厂。
 * 实现类本身故意保持 package-private（非 public），复现跨包直接 {@code inner.getClass().getMethod("getTargets").invoke(inner)}
 * 抛出 {@link IllegalAccessException} 的 JVM 访问控制边界。
 */
public final class PackagePrivateMixinConfigStub {
    private PackagePrivateMixinConfigStub() {
    }

    public static IMixinConfig createHiddenImpl(String name, Set<String> targets) {
        return new HiddenMixinConfigImpl(name, targets);
    }

    static final class HiddenMixinConfigImpl implements IMixinConfig {
        private final String name;
        private final Set<String> targets;

        HiddenMixinConfigImpl(String name, Set<String> targets) {
            this.name = name;
            this.targets = Set.copyOf(targets);
        }

        @Override
        public MixinEnvironment getEnvironment() {
            return null;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public String getMixinPackage() {
            return "dev.epiphy.mixin";
        }

        @Override
        public int getPriority() {
            return 1000;
        }

        @Override
        public IMixinConfigPlugin getPlugin() {
            return null;
        }

        @Override
        public boolean isRequired() {
            return true;
        }

        @Override
        public Set<String> getTargets() {
            return targets;
        }

        @Override
        public <V> void decorate(String key, V value) {
        }

        @Override
        public boolean hasDecoration(String key) {
            return false;
        }

        @Override
        public <V> V getDecoration(String key) {
            return null;
        }
    }
}
