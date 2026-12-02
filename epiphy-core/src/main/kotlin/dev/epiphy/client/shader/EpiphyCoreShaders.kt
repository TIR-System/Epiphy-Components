// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client.shader

import com.mojang.blaze3d.shaders.Uniform
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.VertexFormat
import com.mojang.logging.LogUtils
import net.minecraft.client.renderer.ShaderInstance
import net.minecraft.resources.ResourceLocation
import net.minecraftforge.client.event.RegisterShadersEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 客户端通用 `ShaderInstance` 注册与 `Uniform` 引用预缓存中心（通过 Forge `RegisterShadersEvent` 统一加载并缓存）。
 *
 * 模块边界说明：
 * - `epiphy-core` 仅提供跨模块共享的着色器注册、资源重载实例化与诊断查询基础设施，不包含任何特定 2D 或 3D 业务着色器；
 * - 各同级渲染模块（如 `epiphy-surface2d` 的 `epiphy:ui_masked_fill`、`epiphy-fx3d` 的自定义材质着色器）在各自初始化阶段调用 [registerShaderSpec] 注册。
 *
 * 已知边界：
 * - `RegisterShadersEvent` 在客户端启动及资源包重载时触发；每次着色器完成重新实例化或卸载失效句柄时会递增 [reloadEpoch]，供下游渲染通道按世代号刷新句柄缓存；
 * - 若模块晚于首次着色器编译阶段调用动态注册，需等待下一次资源重载后方会实例化生效。
 */
object EpiphyCoreShaders {
    private val LOGGER = LogUtils.getLogger()

    data class CompiledShaderHandle(
        val id: ResourceLocation,
        val instance: ShaderInstance,
        val uniforms: Map<String, Uniform>
    ) {
        fun uniform(name: String): Uniform? = uniforms[name]
    }

    private data class ShaderSpec(
        val id: ResourceLocation,
        val format: VertexFormat,
        val uniformNames: List<String>
    )

    private val specs = ConcurrentHashMap<ResourceLocation, ShaderSpec>()
    private val loadedShaders = ConcurrentHashMap<ResourceLocation, CompiledShaderHandle>()
    private val shaderEpoch = AtomicInteger(1)

    @JvmStatic
    fun reloadEpoch(): Int = shaderEpoch.get()

    @JvmStatic
    fun registerShaderSpec(id: ResourceLocation, format: VertexFormat, uniformNames: List<String> = emptyList()) {
        specs[id] = ShaderSpec(id, format, uniformNames)
    }

    @JvmStatic
    fun registerDynamicShader(idStr: String, formatName: String?, uniformNames: List<String>): Boolean {
        val rl = ResourceLocation.tryParse(if (':' in idStr) idStr.trim() else "epiphy:${idStr.trim()}") ?: return false
        val fmt = when (formatName?.trim()?.uppercase()) {
            "NEW_ENTITY" -> DefaultVertexFormat.NEW_ENTITY
            "POSITION_COLOR" -> DefaultVertexFormat.POSITION_COLOR
            "POSITION_COLOR_TEX_LIGHTMAP" -> DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP
            else -> DefaultVertexFormat.POSITION_COLOR_TEX
        }
        specs[rl] = ShaderSpec(rl, fmt, uniformNames)
        return true
    }

    @JvmStatic
    fun getShader(id: ResourceLocation): CompiledShaderHandle? = loadedShaders[id]

    @JvmStatic
    fun getShaderByString(idStr: String): CompiledShaderHandle? {
        val rl = ResourceLocation.tryParse(if (':' in idStr) idStr.trim() else "epiphy:${idStr.trim()}") ?: return null
        return loadedShaders[rl]
    }

    @JvmStatic
    fun listRegisteredShaderIds(): List<String> = specs.keys.map { it.toString() }.sorted()

    @JvmStatic
    fun getShaderDiagnostics(): Map<String, Map<String, Any?>> {
        val out = LinkedHashMap<String, Map<String, Any?>>()
        for ((id, spec) in specs) {
            val loaded = loadedShaders[id]
            val hasAllUniforms = loaded != null && spec.uniformNames.all { loaded.uniforms.containsKey(it) }
            out[id.toString()] = mapOf(
                "id" to id.toString(),
                "registered" to true,
                "loaded" to (loaded != null),
                "hasUniforms" to hasAllUniforms,
                "uniformsFound" to (loaded?.uniforms?.keys?.toList() ?: emptyList<String>())
            )
        }
        return out
    }

    internal fun onRegisterShaders(event: RegisterShadersEvent) {
        for ((id, spec) in specs) {
            runCatching {
                val inst = ShaderInstance(event.resourceProvider, id, spec.format)
                event.registerShader(inst) { loaded ->
                    val uMap = LinkedHashMap<String, Uniform>()
                    for (uName in spec.uniformNames) {
                        loaded.getUniform(uName)?.let { uMap[uName] = it }
                    }
                    val handle = CompiledShaderHandle(id, loaded, uMap)
                    loadedShaders[id] = handle
                    shaderEpoch.incrementAndGet()
                    LOGGER.debug("[EpiphyShaders] Loaded core shader '{}' (cachedUniforms={})", id, uMap.keys)
                }
            }.onFailure { err ->
                loadedShaders.remove(id)
                shaderEpoch.incrementAndGet()
                LOGGER.warn("[EpiphyShaders] Failed to register core shader '{}', stale handle cleared and fallback will apply: {}", id, err.toString())
            }
        }
    }
}
