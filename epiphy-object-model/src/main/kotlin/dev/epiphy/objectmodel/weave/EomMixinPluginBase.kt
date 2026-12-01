// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.weave

import dev.epiphy.objectmodel.runtime.EomFastGate
import org.objectweb.asm.tree.ClassNode
import org.spongepowered.asm.mixin.MixinEnvironment
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin
import org.spongepowered.asm.mixin.extensibility.IMixinInfo

/**
 * 面向 `@V7Envelope` + 方法级 `@EomNode` 的标准 `IMixinConfigPlugin` 基类。
 *
 * 工作机制与已知边界：
 * - [onLoad]：扫描类路径中的 `META-INF/epiphy/eom-nodes.index`，加载方法级 `@EomNode` 描述符并执行阶段 A/B 预编译；
 * - [getMixins]：根据当前 `mixinPackage` 与 `MixinEnvironment.Side` 自动发现并返回所有属于 `@V7Envelope` 内部的 `static @Mixin` 类，外部 `.mixins.json` 无需重复手抄类名列表；
 * - [postApply]：调用 [EomMixinBytecodeWeaver.weaveMergedNodeMethods] 按单个方法节点织入独立的整数槽开关与节点故障策略；
 * - 已知边界：Sponge Mixin 0.8.5 对通过 [getMixins] 自动发现的 Mixin 传入 `ignorePlugin = true` 并不会回调 [shouldApplyMixin]（仅手写在 `.mixins.json` 中的类触发 [shouldApplyMixin]）；因此 `@V7Envelope` 内部类下属的节点即使在阶段 A 落选，依然会交由 [postApply] 织入并在首部由 `EomFastGate` 开关槽（初始 `false`）精确旁路，同时保留运行期控制总线重编译后热激活的能力。
 */
open class EomMixinPluginBase : IMixinConfigPlugin {

    @Volatile
    protected var mixinPackagePrefix: String = ""
        private set

    override fun onLoad(mixinPackage: String) {
        mixinPackagePrefix = mixinPackage
        EomFastGate.ensureClasspathDescriptorsLoaded(javaClass.classLoader)
    }

    override fun getRefMapperConfig(): String? = null

    override fun shouldApplyMixin(targetClassName: String, mixinClassName: String): Boolean {
        val nodes = EomFastGate.nodesForMixinClass(mixinClassName)
        if (nodes.isEmpty()) return true
        return nodes.any { EomFastGate.isSlotActive(it.slotId) }
    }

    override fun acceptTargets(myTargets: MutableSet<String>, otherTargets: MutableSet<String>) {}

    override fun getMixins(): MutableList<String>? {
        val pkg = mixinPackagePrefix
        if (pkg.isBlank()) return null
        val isClient = runCatching {
            MixinEnvironment.getDefaultEnvironment().side != MixinEnvironment.Side.SERVER
        }.getOrDefault(true)
        val discovered = EomFastGate.discoverRelativeMixinClasses(pkg, isClient)
        if (discovered.isEmpty()) {
            val totalIndexed = EomFastGate.allLoadedNodes().size
            System.err.println(
                "[Epiphy/EOM][WARN] EomMixinPluginBase($pkg, side=${if (isClient) "CLIENT" else "SERVER"}) " +
                    "discovered 0 managed Mixin classes (total indexed @EomNode=$totalIndexed). " +
                    "If this module declares @V7Envelope/@EomNode classes, verify build.gradle.kts configures " +
                    "annotationProcessor(project(\":epiphy-api\")) and annotationProcessor(project(\":epiphy-object-model\")) " +
                    "and that META-INF/epiphy/eom-nodes.index is present in the JAR."
            )
            return null
        }
        return ArrayList(discovered)
    }

    override fun preApply(targetClassName: String, targetClass: ClassNode, mixinClassName: String, mixinInfo: IMixinInfo) {}

    override fun postApply(targetClassName: String, targetClass: ClassNode, mixinClassName: String, mixinInfo: IMixinInfo) {
        val nodes = EomFastGate.nodesForMixinClass(mixinClassName)
        if (nodes.isEmpty()) return
        EomMixinBytecodeWeaver.weaveMergedNodeMethods(targetClass, mixinClassName, nodes)
    }
}
