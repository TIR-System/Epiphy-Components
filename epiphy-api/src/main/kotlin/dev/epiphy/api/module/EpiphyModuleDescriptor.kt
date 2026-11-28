// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.module

import java.util.concurrent.ConcurrentHashMap

/**
 * Epiphy 模块化体系的模块元信息描述符（不依赖任何 Minecraft / Forge 类型）。
 *
 * 各同级功能模块（如 `epiphy_surface2d`、`epiphy_fx3d` 等）在加载时向 [EpiphyModuleRegistry] 登记自身版本与能力集，
 * 供配置中心、诊断面板与脚本桥接层按需查询模块在场状态。
 */
data class EpiphyModuleDescriptor(
    val moduleId: String,
    val displayName: String,
    val version: String,
    val capabilities: Set<String> = emptySet()
) {
    init {
        require(moduleId.isNotBlank()) { "moduleId must not be blank" }
        require(version.isNotBlank()) { "version must not be blank" }
    }
}

/**
 * 跨模块在场状态与能力查询注册表（线程安全）。
 */
object EpiphyModuleRegistry {
    private val modules = ConcurrentHashMap<String, EpiphyModuleDescriptor>()

    fun register(descriptor: EpiphyModuleDescriptor) {
        modules[descriptor.moduleId.trim().lowercase()] = descriptor
    }

    fun isLoaded(moduleId: String): Boolean =
        modules.containsKey(moduleId.trim().lowercase())

    fun get(moduleId: String): EpiphyModuleDescriptor? =
        modules[moduleId.trim().lowercase()]

    fun snapshotAll(): List<EpiphyModuleDescriptor> =
        modules.values.sortedBy { it.moduleId }

    fun hasCapability(capability: String): Boolean {
        val norm = capability.trim()
        if (norm.isEmpty()) return false
        return modules.values.any { norm in it.capabilities }
    }
}
