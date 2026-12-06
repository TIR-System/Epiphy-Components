// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.mixin;

import dev.epiphy.objectmodel.weave.EomMixinPluginBase;

/**
 * {@code epiphy-surface2d} 独立模块的 Mixin 配置插件（直接继承 {@link EomMixinPluginBase} 自动执行 {@code @EomMixin} 准入仲裁与门禁织入）。
 *
 * <p>已知边界：仅在类加载与 Mixin 准备阶段运行；仲裁与门禁语义受 {@link EomMixinPluginBase} 的单次静态织入契约约束。</p>
 */
public final class EpiphySurface2DMixinPlugin extends EomMixinPluginBase {
}
