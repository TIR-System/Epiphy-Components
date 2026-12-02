// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.mixin;

import dev.epiphy.objectmodel.weave.EomMixinPluginBase;

/**
 * {@code epiphy-audio} 独立模块的 Mixin 配置插件（继承 {@link EomMixinPluginBase}，统一接入 EOM 受管准入与门禁织入管线）。
 *
 * 已知边界：
 * - 当前模块仅包含客户端字段 {@code @Accessor} 访问器接口；后续若引入任何方法级行为注入 Mixin，须包裹在 {@code @V7Envelope} + {@code @EomNode} 内由本插件自动织入。
 */
public final class EpiphyAudioMixinPlugin extends EomMixinPluginBase {
    @Override
    protected boolean expectsManagedEnvelopes() {
        return false;
    }
}
