// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

/**
 * 受管 Mixin 信封与宿主类的运行端归属声明。
 */
public enum EomMixinSide {
    /** 根据包路径（如 {@code .client.} / {@code .server.}）自动推导。 */
    AUTO,
    COMMON,
    CLIENT,
    SERVER
}
