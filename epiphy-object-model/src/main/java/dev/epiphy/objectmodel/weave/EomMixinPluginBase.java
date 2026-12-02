// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.weave;

import dev.epiphy.objectmodel.runtime.EomFastGate;
import dev.epiphy.objectmodel.runtime.EomManagedNodeDescriptor;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 面向 {@code @V7Envelope} + 方法级 {@code @EomNode} 的标准 {@link IMixinConfigPlugin} 基类（纯 Java 17 实现，与下游模块 Mixin 插件及 {@code @Mixin} 类保持统一 Java 读法体验）。
 *
 * <p>工作机制与已知边界：
 * <ul>
 *   <li>{@link #onLoad(String)}：扫描类路径中的 {@code META-INF/epiphy/eom-nodes.index}，加载方法级 {@code @EomNode} 描述符并执行阶段 A/B 预编译；</li>
 *   <li>{@link #getMixins()}：根据当前 {@code mixinPackage} 与 {@link MixinEnvironment.Side} 自动发现并返回所有属于 {@code @V7Envelope} 内部的 {@code static @Mixin} 类；</li>
 *   <li>{@link #postApply(String, ClassNode, String, IMixinInfo)}：调用 {@link EomMixinBytecodeWeaver#weaveMergedNodeMethods} 按单个方法节点织入独立的整数槽开关与节点故障策略；</li>
 *   <li>已知边界：Sponge Mixin 对通过 {@link #getMixins()} 动态返回的 Mixin 不会回调 {@link #shouldApplyMixin(String, String)}；因此 {@code @V7Envelope} 内部类下属的节点即使在阶段 A 落选，依然会交由 {@link #postApply} 织入并在首部由 {@link EomFastGate} 开关槽（初始 {@code false}）精确旁路，同时保留运行期控制总线重编译后热激活的能力。</li>
 * </ul>
 */
public class EomMixinPluginBase implements IMixinConfigPlugin {

    private volatile String mixinPackagePrefix = "";

    protected final String getMixinPackagePrefix() {
        return mixinPackagePrefix;
    }

    @Override
    public void onLoad(String mixinPackage) {
        this.mixinPackagePrefix = (mixinPackage != null) ? mixinPackage : "";
        EomFastGate.ensureClasspathDescriptorsLoaded(getClass().getClassLoader());
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        List<EomManagedNodeDescriptor> nodes = EomFastGate.nodesForMixinClass(mixinClassName);
        if (nodes.isEmpty()) {
            return true;
        }
        for (EomManagedNodeDescriptor node : nodes) {
            if (EomFastGate.isSlotActive(node.slotId)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    /**
     * 模块是否预期包含由 `@V7Envelope` + `@EomNode` 声明的受管 Mixin 类。
     * 仅携带纯 `@Accessor` / `@Invoker` 接口的模块可覆写返回 {@code false} 以抑制空索引告警。
     */
    protected boolean expectsManagedEnvelopes() {
        return true;
    }

    @Override
    public List<String> getMixins() {
        String pkg = this.mixinPackagePrefix;
        if (pkg == null || pkg.isBlank()) {
            return null;
        }
        boolean isClient = true;
        try {
            isClient = MixinEnvironment.getDefaultEnvironment().getSide() != MixinEnvironment.Side.SERVER;
        } catch (Throwable ignored) {
        }
        List<String> discovered = EomFastGate.discoverRelativeMixinClasses(pkg, isClient);
        if (discovered.isEmpty()) {
            if (expectsManagedEnvelopes()) {
                int totalIndexed = EomFastGate.allLoadedNodes().size();
                System.err.println(
                    "[Epiphy/EOM][WARN] EomMixinPluginBase(" + pkg + ", side=" + (isClient ? "CLIENT" : "SERVER") + ") "
                        + "discovered 0 managed Mixin classes (total indexed @EomNode=" + totalIndexed + "). "
                        + "If this module declares @V7Envelope/@EomNode classes, verify build.gradle.kts configures "
                        + "annotationProcessor(project(\":epiphy-object-model\")) "
                        + "and that META-INF/epiphy/eom-nodes.index is present in the JAR."
                );
            }
            return null;
        }
        return new ArrayList<>(discovered);
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        List<EomManagedNodeDescriptor> nodes = EomFastGate.nodesForMixinClass(mixinClassName);
        if (nodes.isEmpty()) {
            return;
        }
        EomMixinBytecodeWeaver.weaveMergedNodeMethods(targetClass, mixinClassName, nodes);
    }
}
