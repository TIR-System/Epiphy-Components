// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.preset

import java.util.concurrent.ConcurrentHashMap

/**
 * 跨阶段向上预设注册表（Startup -> Server / Client 共享）。
 * 支持静态不可变预设对象与按调用上下文动态生成的工厂预设。
 *
 * 已知边界：
 * - 底层采用无上限 `ConcurrentHashMap`，适用于启动期或数据重载期登记有限数量的命名预设，不应在每帧或每次事件中动态创建临时预设键；工厂闭包内部若持有可变外部状态需由调用方自行保证线程安全；
 * - 若 [globalRedirectResolver] 启用了冷路径 EOM 预设重定向，仅按最大 8 跳有界解析，检测到环路或超出跳数上限时回退原始 `id` 而不无限递归。
 */
class PresetRegistry<T : Any>(val domain: String) {
    private sealed interface Entry<T : Any> {
        data class StaticValue<T : Any>(val value: T) : Entry<T>
        data class DynamicFactory<T : Any>(val factory: (Map<String, Any?>) -> T) : Entry<T>
    }

    private val entries = ConcurrentHashMap<String, Entry<T>>()

    private fun normalizeKey(id: String): String = id.trim()

    private fun resolveRedirectedKey(initialKey: String): String {
        val resolver = globalRedirectResolver ?: return initialKey
        var cur = initialKey
        var hops = 0
        val visited = HashSet<String>(4)
        visited.add(initialKey)
        while (hops < 8) {
            val next = resolver.resolve(domain, cur)?.trim()?.takeIf { it.isNotEmpty() } ?: return cur
            if (!visited.add(next)) {
                return initialKey
            }
            cur = next
            hops++
        }
        return initialKey
    }

    fun register(id: String, preset: T) {
        val key = normalizeKey(id)
        require(key.isNotEmpty()) { "Preset id in domain '$domain' must not be blank" }
        entries[key] = Entry.StaticValue(preset)
    }

    fun registerFactory(id: String, factory: (Map<String, Any?>) -> T) {
        val key = normalizeKey(id)
        require(key.isNotEmpty()) { "Preset factory id in domain '$domain' must not be blank" }
        entries[key] = Entry.DynamicFactory(factory)
    }

    fun unregister(id: String): Boolean = entries.remove(normalizeKey(id)) != null

    fun has(id: String): Boolean {
        val key = normalizeKey(id)
        if (key.isEmpty()) return false
        return entries.containsKey(resolveRedirectedKey(key))
    }

    fun resolve(id: String, params: Map<String, Any?> = emptyMap()): T? {
        val key = normalizeKey(id)
        if (key.isEmpty()) return null
        val targetKey = resolveRedirectedKey(key)
        return when (val entry = entries[targetKey]) {
            is Entry.StaticValue -> entry.value
            is Entry.DynamicFactory -> entry.factory(params)
            null -> null
        }
    }

    fun listIds(): List<String> = entries.keys.sorted()

    fun clear() {
        entries.clear()
    }

    fun interface RedirectResolver {
        fun resolve(domain: String, presetId: String): String?
    }

    companion object {
        private val domains = ConcurrentHashMap<String, PresetRegistry<Any>>()

        /** 可选的冷路径预设重定向解析器（由 EOM 编译内核在活跃引擎切换时挂载）。 */
        @Volatile
        var globalRedirectResolver: RedirectResolver? = null

        @JvmStatic
        fun setRedirectResolver(resolver: RedirectResolver?) {
            globalRedirectResolver = resolver
        }

        @Suppress("UNCHECKED_CAST")
        @JvmStatic
        fun <T : Any> domain(name: String): PresetRegistry<T> {
            val norm = name.trim().lowercase()
            require(norm.isNotEmpty()) { "Preset domain must not be blank" }
            return domains.computeIfAbsent(norm) { PresetRegistry(norm) } as PresetRegistry<T>
        }
    }
}
