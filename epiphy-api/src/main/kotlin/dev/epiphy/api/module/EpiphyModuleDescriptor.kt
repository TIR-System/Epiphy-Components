// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.module

import java.util.concurrent.ConcurrentHashMap

/**
 * Epiphy 模块化体系的模块元信息描述符（不依赖任何 Minecraft / Forge 类型）。
 *
 * 各同级功能模块（如 `epiphy_surface2d`、`epiphy_fx3d` 等）在加载时向 [EpiphyModuleRegistry] 登记自身版本、
 * 所提供的能力契约主版本集合（[capabilityContracts]）与兼容标签，供配置中心、V7 加载器、诊断面板与桥接层统一查询。
 */
data class EpiphyModuleDescriptor(
    val moduleId: String,
    val displayName: String,
    val version: String,
    val capabilities: Set<String> = emptySet(),
    val capabilityContracts: Map<String, Set<Int>> = emptyMap()
) {
    init {
        require(moduleId.isNotBlank()) { "moduleId must not be blank" }
        require(version.isNotBlank()) { "version must not be blank" }
        for ((capId, versions) in capabilityContracts) {
            require(capId.isNotBlank()) { "Capability id in module '$moduleId' must not be blank" }
            require(versions.isNotEmpty() && versions.all { it >= 1 }) {
                "Capability '$capId' in module '$moduleId' must declare positive major versions, got $versions"
            }
        }
    }

    /** 合并静态能力名与带契约版本的能力名，保证旧查询接口与新契约表同源。 */
    val allCapabilityIds: Set<String>
        get() = if (capabilityContracts.isEmpty()) capabilities else (capabilities + capabilityContracts.keys)

    fun supportedMajors(capabilityId: String): Set<Int> {
        val norm = capabilityId.trim()
        capabilityContracts[norm]?.let { return it }
        return if (norm in capabilities) setOf(1) else emptySet()
    }
}

/**
 * 跨模块在场状态与能力契约查询注册表（线程安全）。
 */
object EpiphyModuleRegistry {
    private val modules = ConcurrentHashMap<String, EpiphyModuleDescriptor>()

    fun register(descriptor: EpiphyModuleDescriptor) {
        modules[descriptor.moduleId.trim().lowercase()] = descriptor
    }

    internal fun unregisterForTest(moduleId: String) {
        modules.remove(moduleId.trim().lowercase())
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
        return modules.values.any { norm in it.allCapabilityIds }
    }

    /**
     * 主版本精确匹配：查询是否有已加载模块声明支持指定能力与契约主版本。
     */
    fun supportsCapability(capability: String, requiredMajor: Int): Boolean {
        val norm = capability.trim()
        if (norm.isEmpty() || requiredMajor < 1) return false
        return modules.values.any { requiredMajor in it.supportedMajors(norm) }
    }

    fun supportedMajors(capability: String): Set<Int> {
        val norm = capability.trim()
        if (norm.isEmpty()) return emptySet()
        val out = LinkedHashSet<Int>()
        for (mod in modules.values) {
            out.addAll(mod.supportedMajors(norm))
        }
        return out
    }

    fun findProviderModule(capability: String): EpiphyModuleDescriptor? {
        val norm = capability.trim()
        if (norm.isEmpty()) return null
        return modules.values.firstOrNull { norm in it.allCapabilityIds }
    }
}
