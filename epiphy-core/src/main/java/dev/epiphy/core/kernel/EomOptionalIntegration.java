// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.kernel;

import dev.epiphy.api.bus.EomGovernanceBridge;
import dev.epiphy.api.preset.PresetRegistry;
import dev.epiphy.core.EpiphyRuntime;
import dev.epiphy.objectmodel.DefaultEomEngine;
import dev.epiphy.objectmodel.EomPlanCompiler;
import dev.epiphy.objectmodel.api.CompiledDispatchPlan;
import dev.epiphy.objectmodel.runtime.EomFastGate;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * {@code epiphy-core} 与独立纯 Java 前置库 {@code epiphy-object-model} 之间的可选软联动适配器。
 *
 * <p>设计契约与已知边界：
 * <ul>
 *   <li>{@code epiphy-object-model} 不依赖 {@code epiphy-api}、{@code epiphy-core} 或 {@code epiphy-bus}；</li>
 *   <li>本类先通过 {@link Class#forName(String, boolean, ClassLoader)} 探测 {@code epiphy-object-model} 是否在场，
 *       仅在确认存在时才通过静态内部持有类触发符号绑定（挂载 {@code PresetRegistry} 重定向钩子、日志诊断槽与 {@link EomGovernanceBridge}）；</li>
 *   <li>已知边界：若运行环境未安装 {@code epiphy-object-model}，{@link #createBridgeIfPresent()} 返回 {@code null}，
 *       {@code object_model@1} 静态步骤与控制总线 EOM 决策树导出将自动退化为空操作。</li>
 * </ul>
 */
public final class EomOptionalIntegration {

    public static final String ENGINE_CLASS_NAME = "dev.epiphy.objectmodel.DefaultEomEngine";

    private EomOptionalIntegration() {}

    public static boolean isEomPresent(ClassLoader loader) {
        ClassLoader effective = loader != null ? loader : EomOptionalIntegration.class.getClassLoader();
        try {
            Class.forName(ENGINE_CLASS_NAME, false, effective);
            return true;
        } catch (ClassNotFoundException | LinkageError ex) {
            return false;
        }
    }

    /** Optional extension kept out of the standalone API and free of EOM class references. */
    public interface RecoverableBridge extends EomGovernanceBridge {
        void allowFutureRegistrations(String owner);
    }

    public static EomGovernanceBridge createBridgeIfPresent() {
        return createBridgeIfPresent(EomOptionalIntegration.class.getClassLoader());
    }

    public static EomGovernanceBridge createBridgeIfPresent(ClassLoader loader) {
        if (!isEomPresent(loader)) {
            return null;
        }
        return PresentHolder.createBridge();
    }

    public static List<Class<?>> collectGuardedEomClasses(ClassLoader loader) {
        if (!isEomPresent(loader)) {
            return Collections.emptyList();
        }
        return PresentHolder.guardedClasses();
    }

    private static final class PresentHolder {
        static {
            EomFastGate.setPresetRedirectBridge(resolver -> {
                if (resolver == null) {
                    PresetRegistry.setRedirectResolver(null);
                } else {
                    PresetRegistry.setRedirectResolver(resolver::apply);
                }
            });
            EomFastGate.setDiagnosticSink(msg -> {
                try {
                    EpiphyRuntime.warnRateLimited("EpiphyEOM", "FastGate", msg, 5_000L);
                } catch (Throwable ignored) {
                }
            });
        }

        static EomGovernanceBridge createBridge() {
            final DefaultEomEngine engine = new DefaultEomEngine(false);
            return new RecoverableBridge() {
                @Override
                public void allowFutureRegistrations(String owner) {
                    engine.allowFutureRegistrations(owner);
                }

                @Override
                public Map<String, Object> registerUnitFromMap(String defaultOwner, String rawId, Map<?, ?> raw) {
                    CompiledDispatchPlan plan = engine.registerUnitFromMap(defaultOwner, rawId, raw);
                    return plan.toDecisionTreeMap();
                }

                @Override
                public boolean revokeUnit(String unitId) {
                    return engine.revokeUnit(unitId);
                }

                @Override
                public int revokeOwner(String owner) {
                    return engine.revokeOwner(owner);
                }

                @Override
                @SuppressWarnings({"unchecked", "rawtypes"})
                public Map<String, Map<String, Object>> exportAllDecisionTrees() {
                    return (Map) engine.exportAllDecisionTrees();
                }

                @Override
                public void activateAsPrimary(ClassLoader classLoader) {
                    EomFastGate.ensureClasspathDescriptorsLoaded(classLoader);
                    EomFastGate.setPrimaryEngine(engine);
                }

                @Override
                public void unbind() {
                    EomFastGate.unbindEngine(engine);
                }
            };
        }

        static List<Class<?>> guardedClasses() {
            return List.of(EomPlanCompiler.class, EomFastGate.class);
        }
    }
}
