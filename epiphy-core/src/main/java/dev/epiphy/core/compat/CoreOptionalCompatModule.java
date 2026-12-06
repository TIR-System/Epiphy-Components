// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.compat;

/**
 * `epiphy-core` 内部可选软兼容扩展 SPI（通过 {@link java.util.ServiceLoader} 发现 `src/compat` 下的软兼容实现，
 * 避免 `main` 源码集反向引用第三方模组或使用 {@code Class.forName} 反射拉起桥接类）。
 *
 * <p>已知边界：实现类构造函数不得直接触碰可选第三方模组类，必须在 {@link #registerIfNeeded()} 中
 * （且仅当 {@link #requiredModId()} 已加载时）才引用对应第三方 API。</p>
 */
public interface CoreOptionalCompatModule {

    /** 该软兼容模块依赖的可选 Forge modId（如 {@code "curios"}）。 */
    String requiredModId();

    /** 在确认目标可选模组已加载后执行一次性幂等注册。 */
    void registerIfNeeded();
}
