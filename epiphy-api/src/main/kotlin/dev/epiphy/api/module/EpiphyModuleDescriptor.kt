// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.module

import dev.epiphy.api.v7.V7Capability
import java.util.concurrent.ConcurrentHashMap

/**
 * Epiphy 模块化体系的模块元信息描述符（不依赖任何 Minecraft / Forge 类型）。
 *
 * 各同级功能模块（如 `epiphy_surface2d`、`epiphy_fx3d` 等）在加载时向 [EpiphyModuleRegistry] 登记自身版本、
 * 所提供的能力契约主版本集合（[capabilityContracts]）与兼容标签；所有能力 ID 在存储与查询时统一经
 * [V7Capability.normalizeId] 做小写规范化，保证全链路大小写语义一致。
 *
 * 已知边界：
 * - [EpiphyModuleRegistry] 仅维护当前 JVM 进程内的内存登记快照，不执行跨网络端版本握手，且未显式声明 `capabilityContracts` 的静态能力默认视为契约主版本 `1`。
 */
data class EpiphyModuleDescriptor(
    val moduleId: String,
    val displayName: String,
    val version: String,
    val capabilities: Set<String> = emptySet(),
    val capabilityContracts: Map<String, Set<Int>> = emptyMap()
) {
    private val normalizedCapabilities: Set<String>
    private val normalizedContracts: Map<String, Set<Int>>

    init {
        require(moduleId.isNotBlank()) { "moduleId must not be blank" }
        require(version.isNotBlank()) { "version must not be blank" }
        val normCaps = LinkedHashSet<String>(capabilities.size)
        for (c in capabilities) {
            val n = V7Capability.normalizeId(c)
            require(n.isNotEmpty()) { "Capability id in module '$moduleId' must not be blank" }
            normCaps.add(n)
        }
        val normContracts = LinkedHashMap<String, Set<Int>>(capabilityContracts.size)
        for ((capId, versions) in capabilityContracts) {
            val n = V7Capability.normalizeId(capId)
            require(n.isNotEmpty()) { "Capability id in module '$moduleId' must not be blank" }
            require(versions.isNotEmpty() && versions.all { it >= 1 }) {
                "Capability '$capId' in module '$moduleId' must declare positive major versions, got $versions"
            }
            normContracts[n] = versions.toSet()
        }
        normalizedCapabilities = normCaps
        normalizedContracts = normContracts
    }

    /** 合并规范化后的静态能力名与带契约版本的能力名，保证旧查询接口与新契约表同源且大小写一致。 */
    val allCapabilityIds: Set<String>
        get() = if (normalizedContracts.isEmpty()) normalizedCapabilities else (normalizedCapabilities + normalizedContracts.keys)

    fun supportedMajors(capabilityId: String): Set<Int> {
        val norm = V7Capability.normalizeId(capabilityId)
        normalizedContracts[norm]?.let { return it }
        return if (norm in normalizedCapabilities) setOf(1) else emptySet()
    }
}

/**
 * 跨模块在场状态与能力契约查询注册表（线程安全，能力 ID 统一经 [V7Capability.normalizeId] 规范化）。
 */
object EpiphyModuleRegistry {
    private val modules = ConcurrentHashMap<String, EpiphyModuleDescriptor>()

    fun register(descriptor: EpiphyModuleDescriptor) {
        modules[V7Capability.normalizeId(descriptor.moduleId)] = descriptor
    }

    internal fun unregisterForTest(moduleId: String) {
        modules.remove(V7Capability.normalizeId(moduleId))
    }

    fun isLoaded(moduleId: String): Boolean =
        modules.containsKey(V7Capability.normalizeId(moduleId))

    fun get(moduleId: String): EpiphyModuleDescriptor? =
        modules[V7Capability.normalizeId(moduleId)]

    fun snapshotAll(): List<EpiphyModuleDescriptor> =
        modules.values.sortedBy { it.moduleId }

    fun hasCapability(capability: String): Boolean {
        val norm = V7Capability.normalizeId(capability)
        if (norm.isEmpty()) return false
        return modules.values.any { norm in it.allCapabilityIds }
    }

    /**
     * 主版本精确匹配：查询是否有已加载模块声明支持指定能力与契约主版本。
     */
    fun supportsCapability(capability: String, requiredMajor: Int): Boolean {
        val norm = V7Capability.normalizeId(capability)
        if (norm.isEmpty() || requiredMajor < 1) return false
        return modules.values.any { requiredMajor in it.supportedMajors(norm) }
    }

    fun supportedMajors(capability: String): Set<Int> {
        val norm = V7Capability.normalizeId(capability)
        if (norm.isEmpty()) return emptySet()
        val out = LinkedHashSet<Int>()
        for (mod in modules.values) {
            out.addAll(mod.supportedMajors(norm))
        }
        return out
    }

    fun findProviderModule(capability: String): EpiphyModuleDescriptor? {
        val norm = V7Capability.normalizeId(capability)
        if (norm.isEmpty()) return null
        return modules.values.firstOrNull { norm in it.allCapabilityIds }
    }
}
