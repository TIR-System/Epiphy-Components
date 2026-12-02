// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Epiphyllum oxypetalum [昙]（Epiphy Object Model / EOM）的顶层受管信封注解。
 *
 * <p>三层结构分工与已知边界：
 * <ol>
 *   <li><b>程序级外层信封（{@link V7Envelope}）</b>：标注在顶层 {@code final} 封装类上，声明 {@code format = 7}、{@code owner}、
 *       {@code programId} 与信封级缺省策略（{@code defaultScope = COMPOSABLE}、{@code defaultFaultTripThreshold}、
 *       {@code defaultOnFault}、{@code defaultOnMissingDep}）；</li>
 *   <li><b>宿主定位层（内部 {@code static @Mixin} 类）</b>：一个信封内部可封装任意多个 {@code static @Mixin} 类，
 *       由 {@code EomMixinPluginBase.getMixins()} 按端自动发现并加载，无需在外部 {@code .mixins.json} 中重复手抄类名；</li>
 *   <li><b>方法级织入节点（{@link EomNode}）</b>：下沉标注在每一个具体的注入方法（{@code @Inject}、{@code @WrapMethod}、
 *       {@code @WrapOperation}、{@code @WrapWithCondition}、{@code @ModifyVariable} 等）上，独立承载该次织入的槽位、
 *       侵入度、拓扑边、冷对象模型声明与独立故障策略；</li>
 *   <li><b>已知边界</b>：外层信封类位于 {@code mixinPackage} 内且在运行期与宿主类并不属于同一 JVM nest，
 *       不得在外层信封上声明非常量字段或静态辅助方法（跨类状态请放置在 {@code mixinPackage} 之外的普通宿主类，或结合 {@code @Share} 传递）；
 *       信封内部严禁使用 {@code @Overwrite} 与 {@code @Redirect}。</li>
 * </ol>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface V7Envelope {
    /** 协议主格式号（默认 {@code 7}）。 */
    int format() default 7;

    /** 归属模块命名空间（如 {@code "epiphy_fx3d"}）。 */
    String owner();

    /** 信封程序局部标识（与 {@link #owner()} 及方法级 {@link EomNode#id()} 组合为 {@code <owner>:<programId>/<nodeId>}）。 */
    String programId();

    /** 供下属 {@link EomNode} 缺省继承的默认作用域（默认 {@link EomScope#COMPOSABLE}）。 */
    EomScope defaultScope() default EomScope.COMPOSABLE;

    /** 供下属 {@link EomNode} 缺省继承的连续未捕获异常熔断阈值（默认 {@code 3}）。 */
    int defaultFaultTripThreshold() default 3;

    /** 供下属 {@link EomNode} 缺省继承的故障抛出/回退策略（默认 {@link EomFaultPolicy#SWALLOW_AND_FALLBACK}）。 */
    EomFaultPolicy defaultOnFault() default EomFaultPolicy.SWALLOW_AND_FALLBACK;

    /** 供下属 {@link EomNode} 缺省继承的 DAG 缺失依赖策略（默认 {@link EomMissingDepPolicy#DEGRADE}）。 */
    EomMissingDepPolicy defaultOnMissingDep() default EomMissingDepPolicy.DEGRADE;

    /** 信封默认运行端归属（默认 {@link EomMixinSide#AUTO}）。 */
    EomMixinSide side() default EomMixinSide.AUTO;
}
