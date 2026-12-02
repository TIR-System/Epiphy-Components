// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 下沉至单个具体 Mixin 注入方法上的 EOM 方法级受管织入节点声明。
 *
 * <p>设计契约与已知边界：
 * <ul>
 *   <li>每个标注了 {@link EomNode} 的注入方法作为一个独立的仲裁与拓扑节点（{@code <owner>:<programId>/<id>}），
 *       拥有独立的 {@code EomFastGate} 整数开关槽与异常计数器；</li>
 *   <li>若同一信封内的成对钩子（如 {@code HEAD} 压栈与 {@code RETURN} 弹栈）需要共进退，可显式指定相同的非空 {@link #faultGroup()}，
 *       使其共享同一开关槽与熔断状态而不连累信封内的其他节点；</li>
 *   <li>涉及矩阵栈或 {@code cancellable} 取消语义的节点建议配置 {@code onFault = EomFaultPolicy.RECORD_AND_RETHROW}；</li>
 *   <li>已知边界：{@link #scope()}、{@link #onFault()} 与 {@link #onMissingDep()} 为最多单元素的可选覆盖数组，留空时自动继承外层 {@link V7Envelope} 的缺省值。</li>
 * </ul>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface EomNode {
    /** 节点在当前 {@link V7Envelope} 内的唯一局部标识（合成全局标识 {@code <owner>:<programId>/<id>}）。 */
    String id();

    /** 参与准入仲裁与 Kahn DAG 拓扑排序的目标点标识；留空时默认采用 {@code <owner>:<programId>/<id>}。 */
    String targetPoint() default "";

    /** 节点生效域；留空 {@code {}} 时自动继承外层 {@link V7Envelope#defaultScope()}（单值可直接写 {@code scope = EomScope.ISOLATED}）。 */
    EomScope[] scope() default {};

    /** 本次具体织入的行为侵入性等级（用于阶段 A 第三顺位裁决）。 */
    EomIntrusiveness intrusiveness() default EomIntrusiveness.APPEND;

    /** 阶段 A 第四顺位互斥仲裁权重（仅裁决互斥去留，不打乱无关节点的执行顺序）。 */
    int arbitrationPriority() default 10;

    /** 当有效 {@code scope == ISOLATED} 时，本方法必须显式声明的非空最小隔离槽位列表。 */
    String[] isolatedSlots() default {};

    /** 当有效 {@code scope == COMPOSABLE} 时，本方法封存禁止外部覆盖的槽位列表。 */
    String[] sealedSlots() default {};

    /** 本方法触碰的目标槽位集合（用于阶段 A 检测是否侵入其他节点的 {@code ISOLATED} / {@code sealed} 保护槽）。 */
    String[] touchedSlots() default {};

    /** 当有效 {@code scope == SCOPED} 时向外导出的能力标签。 */
    String exportTag() default "";

    /** 主动拉取（Opt-In）的外部 {@code SCOPED} 标签列表。 */
    String[] optInTags() default {};

    /** 当有效 {@code scope == SCOPED} 时定向推送的目标模块 {@code owner} 列表。 */
    String[] targetModules() default {};

    /** 显式拒绝接入的特定节点列表。 */
    String[] deniedUnits() default {};

    /** 显式拒绝接入的特定所有者命名空间列表。 */
    String[] deniedOwners() default {};

    /** 本方法参与排他竞争的槽位名（同一 {@code targetPoint} 上同名 {@code exclusiveSlot} 在阶段 A 择一胜出）。 */
    String exclusiveSlot() default "";

    /** 显式替代的目标节点列表。 */
    String[] replacesUnits() default {};

    /** 显式互斥冲突的节点列表。 */
    String[] conflictsWith() default {};

    /** 阶段 B Kahn DAG 拓扑前置边：本方法节点排在指定节点之前执行。 */
    String[] before() default {};

    /** 阶段 B Kahn DAG 拓扑后置边：本方法节点排在指定节点之后执行。 */
    String[] after() default {};

    /** 阶段 B Kahn DAG 拓扑环绕边。 */
    String[] around() default {};

    /** 非线性多分支 DAG 汇合归约组标识。 */
    String mergeGroup() default "";

    /** 阶段 B 依赖缺失策略；留空 {@code {}} 时继承外层 {@link V7Envelope#defaultOnMissingDep()}。 */
    EomMissingDepPolicy[] onMissingDep() default {};

    /** 本方法声明参与跨节点共享或授权审计的状态键列表。 */
    String[] sharedStateKeys() default {};

    /** 冷路径多继承父节点 ID 列表（支持跨 {@code targetPoint} 查找）。 */
    String[] coldParents() default {};

    /** 冷路径静态属性字段声明（格式 {@code "key=value"}）。 */
    String[] coldFields() default {};

    /** 冷路径上游预设重定向规则（格式 {@code "domain:fromPresetId->toPresetId"}）。 */
    String[] presetRedirects() default {};

    /** 冷路径注入点重定义映射（格式 {@code "fromTargetPoint->toTargetPoint"}）。 */
    String[] injectionRedirects() default {};

    /** 冷路径类间连接或继承关系改写指令（如 {@code "ADD_PARENT:obj->parent"} / {@code "REPLACE_PARENT:obj:old->new"} / {@code "LINK_EDGE:from->to@type"}）。 */
    String[] relationPatches() default {};

    /** 连续未捕获异常熔断阈值；为 {@code -1} 时继承外层 {@link V7Envelope#defaultFaultTripThreshold()}，为 {@code 0} 时关闭本节点的自动异常熔断。 */
    int faultTripThreshold() default -1;

    /** 节点异常故障处置策略；留空 {@code {}} 时继承外层 {@link V7Envelope#defaultOnFault()}。 */
    EomFaultPolicy[] onFault() default {};

    /** 可选共进退故障分组名：同一信封内填写相同非空 {@code faultGroup} 的成对方法共享同一快速开关槽与熔断计数。 */
    String faultGroup() default "";

    /** 标记为目标宿主模块自身的基线节点。 */
    boolean isHostBaseline() default false;
}
