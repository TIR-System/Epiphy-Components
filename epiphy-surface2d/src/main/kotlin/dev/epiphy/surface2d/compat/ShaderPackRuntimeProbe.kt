// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.compat

import dev.epiphy.surface2d.client.panel.OverviewRuntimeSampler.ShaderPackState
import net.minecraftforge.fml.ModList
import java.lang.reflect.Method

/**
 * 可选光影模组（Oculus / Iris）运行态活跃状态软探针。
 *
 * 架构与已知边界：
 * - 严格隔离于 `dev.epiphy.surface2d.compat` 包内，以 `by lazy` 惰性解析一次 `IrisApi.getInstance()` 与 `isShaderPackInUse()` 方法句柄；
 * - 已知边界：若外部光影模组未来破坏 `net.irisshaders.iris.api.v0.IrisApi` 二进制签名，探针将安全退回 `false`，不影响任何主流程。
 */
internal object ShaderPackRuntimeProbe {

    private val cachedHandle: Pair<Any, Method>? by lazy {
        runCatching {
            val apiCls = Class.forName(
                "net.irisshaders.iris.api.v0.IrisApi",
                false,
                ShaderPackRuntimeProbe::class.java.classLoader
            )
            val inst = apiCls.getMethod("getInstance").invoke(null) ?: return@runCatching null
            val checkMethod = apiCls.getMethod("isShaderPackInUse")
            inst to checkMethod
        }.getOrNull()
    }

    fun probe(modList: ModList?): Pair<ShaderPackState, String> {
        val hasOculus = modList?.isLoaded("oculus") == true
        val hasIris = modList?.isLoaded("iris") == true
        if (!hasOculus && !hasIris) {
            return ShaderPackState.NOT_INSTALLED to ""
        }
        val label = if (hasOculus) "Oculus" else "Iris"
        val active = isIrisShaderPackActive()
        return (if (active) ShaderPackState.ACTIVE else ShaderPackState.INSTALLED_INACTIVE) to label
    }

    private fun isIrisShaderPackActive(): Boolean {
        val (inst, method) = cachedHandle ?: return false
        return runCatching { method.invoke(inst) as? Boolean }.getOrNull() ?: false
    }
}
