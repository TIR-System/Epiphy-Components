// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.objectmodel

/**
 * 受管 Mixin 信封与宿主类的运行端归属声明（与 V7 端侧门控语义保持一致）。
 */
enum class EomMixinSide {
    /** 根据包路径（如 `.client.` / `.server.`）自动推导。 */
    AUTO,
    COMMON,
    CLIENT,
    SERVER
}

/**
 * Epiphyllum oxypetalum [昙]（Epiphy Object Model / EOM）的顶层 V7 程序级信封注解。
 *
 * 三层结构分工与已知边界：
 * 1. **程序级外层信封（[V7Envelope]）**：标注在顶层 `final` 封装类上，声明 `format = 7`、`owner`、`programId` 与信封级缺省策略（`defaultScope`、`defaultFaultTripThreshold`、`defaultOnMissingDep`）；外层类的 `private static` 成员天然充当跨内部宿主类共享的私有局部状态（对应 V7 的 `$locals`）；
 * 2. **宿主定位层（内部 `static @Mixin` 类）**：一个信封内部可封装任意多个 `static @Mixin` 类（如同时覆盖 `ModelManager`、`ItemRenderer`、`GuiGraphics`），由 `EomMixinPluginBase.getMixins()` 按端自动发现并加载，无需在外部 `.mixins.json` 中重复手抄类名；
 * 3. **方法级织入节点（[EomNode]）**：下沉标注在每一个具体的官方注入方法（`@Inject`、`@WrapMethod`、`@WrapOperation`、`@ModifyVariable` 等）上，独立承载该次织入的槽位、侵入度、互斥槽、DAG `before/after` 拓扑边及独立熔断计数；
 * 4. **已知边界**：信封内部严禁使用 `@Overwrite`（运行期无原始实现可供旁路回退），且所有注入方法均须显式标注 [EomNode]，遗漏或违规将在 `javac` 编译期直接报错阻断。
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class V7Envelope(
    /** 协议主格式号（固定为 `7`，与标准 V7 清单对齐）。 */
    val format: Int = 7,

    /** 归属模块命名空间（如 `"epiphy_fx3d"`）。 */
    val owner: String,

    /** 信封程序局部标识（与 [owner] 及方法级 [EomNode.id] 组合为 `<owner>:<programId>/<nodeId>`）。 */
    val programId: String,

    /** 供下属 [EomNode] 缺省继承的默认作用域（默认 [EomScope.ISOLATED]）。 */
    val defaultScope: EomScope = EomScope.ISOLATED,

    /** 供下属 [EomNode] 缺省继承的连续未捕获异常熔断阈值（默认 `3`）。 */
    val defaultFaultTripThreshold: Int = 3,

    /** 供下属 [EomNode] 缺省继承的 DAG 缺失依赖策略（默认 [EomMissingDepPolicy.DEGRADE]）。 */
    val defaultOnMissingDep: EomMissingDepPolicy = EomMissingDepPolicy.DEGRADE,

    /** 信封默认运行端归属（默认 [EomMixinSide.AUTO]）。 */
    val side: EomMixinSide = EomMixinSide.AUTO
)

/**
 * 下沉至单个具体 Mixin 注入方法上的 EOM 方法级受管织入节点声明。
 *
 * 设计契约与已知边界：
 * - 每个标注了 [EomNode] 的注入方法作为一个独立的仲裁与拓扑节点（`<owner>:<programId>/<id>`），拥有独立的 `EomFastGate` 整数开关槽与异常计数器；
 * - 若同一信封内的成对钩子（如 `HEAD` 压栈与 `RETURN` 弹栈）必须共进退，可显式指定相同的非空 [faultGroup]，使其共享同一开关槽与熔断状态而不连累信封内的其他节点；
 * - Java 端填写 [scope] 或 [onMissingDep] 时可直接利用单元素数组语法简写（例如 `scope = EomScope.SCOPED`），留空时自动继承外层 [V7Envelope] 的缺省值。
 */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.PROPERTY_SETTER)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class EomNode(
    /** 节点在当前 [V7Envelope] 内的唯一局部标识（合成全局标识 `<owner>:<programId>/<id>`）。 */
    val id: String,

    /** 参与准入仲裁与 Kahn DAG 拓扑排序的目标点标识；留空时默认采用 `<owner>:<programId>/<id>`。 */
    val targetPoint: String = "",

    /** 节点生效域；留空 `[]` 时自动继承外层 [V7Envelope.defaultScope]（Java 单值可直接写 `scope = EomScope.COMPOSABLE`）。 */
    val scope: Array<EomScope> = [],

    /** 本次具体织入的行为侵入性等级（用于阶段 A 第三顺位裁决）。 */
    val intrusiveness: EomIntrusiveness = EomIntrusiveness.APPEND,

    /** 阶段 A 第四顺位互斥仲裁权重（仅裁决互斥去留，不打乱无关节点的执行顺序）。 */
    val arbitrationPriority: Int = 10,

    /** 当有效 `scope == ISOLATED` 时，本方法必须显式声明的非空最小隔离槽位列表。 */
    val isolatedSlots: Array<String> = [],

    /** 当有效 `scope == COMPOSABLE` 时，本方法封存禁止外部覆盖的槽位列表。 */
    val sealedSlots: Array<String> = [],

    /** 本方法触碰的目标槽位集合（用于阶段 A 检测是否侵入其他节点的 `ISOLATED` / `sealed` 保护槽）。 */
    val touchedSlots: Array<String> = [],

    /** 当有效 `scope == SCOPED` 时向外导出的能力标签。 */
    val exportTag: String = "",

    /** 主动拉取（Opt-In）的外部 `SCOPED` 标签列表。 */
    val optInTags: Array<String> = [],

    /** 当有效 `scope == SCOPED` 时定向推送的目标模块 `owner` 列表。 */
    val targetModules: Array<String> = [],

    /** 显式拒绝接入的特定节点列表。 */
    val deniedUnits: Array<String> = [],

    /** 显式拒绝接入的特定所有者命名空间列表。 */
    val deniedOwners: Array<String> = [],

    /** 本方法参与排他竞争的槽位名（同一 `targetPoint` 上同名 `exclusiveSlot` 在阶段 A 择一胜出）。 */
    val exclusiveSlot: String = "",

    /** 显式替代的目标节点列表。 */
    val replacesUnits: Array<String> = [],

    /** 显式互斥冲突的节点列表。 */
    val conflictsWith: Array<String> = [],

    /** 阶段 B Kahn DAG 拓扑前置边：本方法节点排在指定节点之前执行。 */
    val before: Array<String> = [],

    /** 阶段 B Kahn DAG 拓扑后置边：本方法节点排在指定节点之后执行。 */
    val after: Array<String> = [],

    /** 阶段 B Kahn DAG 拓扑环绕边。 */
    val around: Array<String> = [],

    /** 阶段 B 依赖缺失策略；留空 `[]` 时继承外层 [V7Envelope.defaultOnMissingDep]。 */
    val onMissingDep: Array<EomMissingDepPolicy> = [],

    /** 本方法声明参与跨节点共享或授权审计的状态键列表。 */
    val sharedStateKeys: Array<String> = [],

    /** 连续未捕获异常熔断阈值；为 `-1` 时继承外层 [V7Envelope.defaultFaultTripThreshold]，为 `0` 时关闭本节点的自动异常熔断。 */
    val faultTripThreshold: Int = -1,

    /** 可选共进退故障分组名：同一信封内填写相同非空 `faultGroup` 的成对方法共享同一快速开关槽与熔断计数。 */
    val faultGroup: String = "",

    /** 标记为目标宿主模块自身的基线节点。 */
    val isHostBaseline: Boolean = false
)
