// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.compat

/**
 * `epiphy-surface2d` 内部客户端软兼容扩展 SPI（使 `main` SourceSet 无需反向引用 `compat` 类即可按需启用 ModernUI 等软兼容适配）。
 *
 * 已知边界：通过 Java `ServiceLoader` 在客户端初始化期按需发现；未安装对应第三方模组时实现类必须安全返回 `false` 而不抛出 `NoClassDefFoundError`。
 */
interface Surface2DCompatModule {
    val id: String
    fun onClientSetup(): Boolean
}
