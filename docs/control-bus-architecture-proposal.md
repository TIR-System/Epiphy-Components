# Epiphy 五层受控总线与多维连接架构推荐书 (Control-Bus & Multi-Path Architecture Proposal)

> **文档定位**：面向当前及后续工程演进的架构设计规范（Architecture Specification），定义「通用薄契约集 ➔ 核心 + 对象模型编译核 ➔ 控制总线 ➔ 功能模块 ➔ 实现模块」纵深防御体系、引导故障隔离回滚机制，以及跨阶层特权窗口、自下而上反馈链路与横向协同中介机制。  
> **状态**：已核准架构基准（`ARCH_BASELINE` · 约束分层边界与安全红线；具体迭代排期与里程碑排序以 [`docs/next-stage-evolution-roadmap.md`](next-stage-evolution-roadmap.md) 为准）  
> **核心术语说明**：本文中的 **`Epiphyllum oxypetalum` [昙]** 为受管对象模型与冲突仲裁拓扑层的正式代号，工程全称为 **`Epiphy Object Model`（简称 `EOM`）**，对应独立纯 JVM 子模块 `:epiphy-object-model`、面向 Java Mixin 的三层包装语法（`@V7Envelope` + `static @Mixin` + 方法级 `@EomNode`）与 V7 目标能力标识 `object_model@1`（具体写法示范见 [`docs/eom-guide-and-examples.md`](eom-guide-and-examples.md)；该缩写与软件版本生命周期终止 `EOL / End-of-Life` 完全解耦）。  
> **许可证声明 (License)**：本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)。

---

## 1. 演进动机与核心架构不变量

在早期过渡阶段，核心模块为了快速打通 KubeJS 与原生渲染热路径，采用了“桥接中心直接向脚本返回底层加速器实例（`EpiphyNative.get*`）+ 权限阀作为独立旁路组件按需调用”的结构。这种结构在功能验证期很轻便，但存在三处长期隐患：

1. **治理可被绕过**：只要外部脚本或附属模块拿到了底层引擎的公开对象引用，就能绕开配额核算、所有者（`owner`）命名空间隔离与权限吊销，直接向渲染或音频队列刷入未受控状态；
2. **核心职责过宽**：核心底座同时承担了底层基础设施与对外 API 分发职责，一旦外部直接依赖核心内部类，后续重构存储或调度机制容易引发破坏性连锁反应；
3. **纯单向分层的热路径死角**：若机械地将所有调用改为“每次操作都逐层穿过审批网关”，在高频渲染提交（如每帧读取着色器句柄、帧时钟同步、遥测写入）场景下会引入明显的锁竞争与调用延迟；同时底层异常熔断、硬件状态变化与同级功能协同也缺乏规范的反向及横向通路。

为此，推荐将整体工程演进为**「默认受控审批 + 受限多维通道」的五层防御性架构**，并确立以下五条架构不变量：

1. **核心对外静默原则**：`[核心]` 退居为纯基础设施内核，除受限的日志记录与只读诊断快照外，不向外部脚本、数据包或第三方调用方直接提供业务可调用 API。
2. **控制总线唯一咽喉与严格管辖边界原则**：原“权限阀”升级为全局 **`[控制总线]`**。所有对 **Epiphy 自身能力与接口** 的注册（`define`）、静态绑定（`bind`）、动态触发（`open / push / emit / play`）、增量更新（`patch`）与撤销请求，均视作不可信输入统一进入控制总线，完成身份鉴权、命名空间审查、配额核算与审计留痕后再向下放行。**控制总线只管辖 Epiphy 自身提供的接口与能力，绝不越界拦截、劫持或干预 KubeJS 原生 API、原版机制或其他 Mod 自带的功能。**
3. **编译依赖倒置原则**：运行期控制流自上而下审批下放，而编译期模块依赖自下而上单向指向契约与总线层，确保各功能模块与可选实现模块支持按需分散安装与单包聚合双形态。
4. **受控多维连接原则**：在标准单向下放通路之外，架构显式提供三类受控连接工具——**跨阶层特权直连窗口**、**自下而上状态/故障反馈通道**与**无硬耦合横向协同中介**，兼顾安全边界与渲染热路径效率。
5. **世代号（Epoch）即时可吊销原则**：任何经控制总线审批下放的常驻绑定或跨层特权直连窗口，均绑定单调递增的吊销世代号；权限变更、配置拉黑、模块重载或熔断跳闸时，总线可在下一次窗口访问或作用域进入时立即使对应句柄失效，不受调用方跨帧缓存句柄引用的影响。

### 1.1 五条架构不变量的自动化机检守卫映射

为防止架构不变量仅停留在文档层面，每条原则均绑定 `./gradlew check` 中不依赖游戏客户端启动即可运行的自动化守卫：

| 不变量编号 | 自动化机检守卫（测试与构建门禁） | 验证方式与拦截条件 |
| :--- | :--- | :--- |
| **① 核心对外静默与握手故障隔离** | `ControlBusGovernanceAndValveTest` & `BytecodeSafetyGuardTest` | 校验标准受控模式（`core-bus` 且未传 `-Depiphy.devMode=true`）下 `EpiphyNative.get* / require*` 拒绝裸获取；校验 `CoreKernelBridge.claimKernelBridge` 仅允许单次认领；校验当 `epiphy-bus` 在场但握手抛异常时锁定 `FAULT_QUARANTINED`（严禁静默降级为 `core-lite`） |
| **② 总线唯一咽喉与管辖边界** | `ControlBusGovernanceAndValveTest` | 校验外部 V7 清单尝试提交 `on = "bus.signal"` 时被 `INTERNAL_MODULE_ONLY` 规则直接拦截；校验权限阀与总线仅处理 `epiphy` 自身能力域，不注册针对原版或其他 Mod 指令/方块事件的全局拦截器 |
| **③ 编译依赖倒置与薄契约隔离** | `:epiphy-bundle:verifyModularArchitectureAndBundle` | **前置非空基数自检**（强制断言各模块扫描类数大于最小预期基数，严防空目录/空 Jar 导致 0 行静默通过）后扫描字节码常量池与 Gradle 配置：强制 `epiphy-api` 不含 `EOM` 编译器实现类、`epiphy-object-model` 纯 Java 17 零子工程依赖、`epiphy-core` 零引用 `bus/surface2d/fx3d/audio/worldops`、同级功能模块零横向引用且不经 `api(...)` 传递暴露依赖 |
| **④ 受控多维连接与无装箱约束** | `ControlBusAndEomKernelTest` & `BytecodeSafetyGuardTest` | 校验 `requestDirectWindow` 在 `featureId` 或 `reason` 为空时直接抛异常拒绝、签发时强制写入审计记录；校验顶层 `inline` `withDirectCore` 在字节码层无 `Function1` 分配与 `Long.valueOf` 装箱退化；校验 `bus.coord` 递推跳数超过 `MAX_HOP_DEPTH = 4` 时自动截断环路 |
| **⑤ 世代号即时可吊销与 EOM 熔断** | `ControlBusGovernanceAndValveTest` & `EomPlanCompilerTest` | 模拟调用方将 `DirectCoreWindow` 存入字段跨帧复用并跳过帧首检查，断言一旦控制总线递增 `epoch`，下一次方法调用或 `withDirectCore` 立即拒绝访问；同时校验 `EOM` 受管单元撤销或运行期连续抛异常后即时从激活快照摘除 |

---

## 2. 五层职责边界与全向连接拓扑

### 2.1 架构拓扑图（正向审批流 + 三类受控连接通道）

```mermaid
flowchart TB
    EXT["外部调用方（不可信输入边界）<br/>KubeJS 脚本 / DataPack 清单 / 网络同步帧 / 管理员指令"]

    subgraph T1_API["[1. 通用薄契约集] (epiphy-api · 纯契约 Thin Contract，不含编译器实现)"]
        API_IR["V7 纯数据 IR & object_model@1 / 量纲系统 / ControlBusSpi / DirectCoreWindow / EomGovernanceBridge"]
    end

    subgraph T2_CORE["[2. 核心 + 独立纯 Java EOM 库] (epiphy-core + 独立零前置 epiphy-object-model)"]
        CORE_INFRA["原子外置存储 / 存档分叉检测 / 异步限频日志 / 通用着色器池 / 全服唯一 NativeBlockTrackerService / 遥测槽 / EOM 五级仲裁与 Kahn DAG 编译核"]
    end

    subgraph T3_BUS["[3. 控制总线] (epiphy-bus 独立子模块 · 唯一外部入口与对接枢纽)"]
        BUS_GATE["对接 Core 与各功能模块 / 三态权限阀与撤销墓碑 / V7 契约与配额审查 / 按功能审批的特权窗口 / 横向协同中介"]
    end

    subgraph T4_FEAT["[4. 功能模块] (领域状态机与业务编排层)"]
        F_S2D["Surface2D 编排层 (epiphy-surface2d)<br/>(面板队列 / 打字机与淡出状态机)"]
        F_FX3D["FX3D 编排层 (epiphy-fx3d)<br/>(物品绑定表 / 空间特效实例池)"]
        F_AUD["Audio 编排层 (epiphy-audio)<br/>(声场球簇合并 / 距离衰减状态机)"]
        F_WOP["WorldOps 编排层 (epiphy-worldops)<br/>(纯服务端分帧空间批处理与撤销)"]
    end

    subgraph T5_IMPL["[5. 实现模块] (硬件管线与可选第三方兼容驱动层)"]
        I_S2D["原版 Font 图集分桶 / FBO 池<br/>可选: ModernUI SDF 适配"]
        I_FX3D["4 槽局部缓冲 / NEW_ENTITY 发射器<br/>可选: Oculus/Iris 光影降级适配"]
        I_AUD["OpenAL 声道 Accessor 驱动 (epiphy-audio)<br/>原版 BGM 暂停避让驱动"]
    end

    %% 标准正向控制流
    EXT == "提交请求 (V7 Manifest / 指令)" ==> BUS_GATE
    BUS_GATE == "1. 审批通过后下放 (ApprovedContext)" ==> F_S2D & F_FX3D & F_AUD & F_WOP
    F_S2D ==> I_S2D
    F_FX3D ==> I_FX3D
    F_AUD ==> I_AUD
    BUS_GATE -. "受控读写外置安全配置与审计流" .-> CORE_INFRA

    %% 三类非单向受控连接工具
    I_S2D & I_FX3D -. "A. 跨阶层特权直连窗口 (DirectCoreWindow + Epoch 校验)<br/>帧内直读 ShaderInstance / 帧时钟 / 写入遥测槽" .-> CORE_INFRA
    I_S2D & I_FX3D & I_AUD -. "B. 自下而上 V7 消息上报 (on=bus.signal, op=pipeline/trip/pressure/telemetry)<br/>复用 V7 语法上报熔断跳闸 / 光影切换 / FBO 压力" .-> BUS_GATE
    F_S2D <-. "C. 横向协同中介槽 (V7 on=bus.coord)<br/>共享不可变实体锚点快照 / 时间轴节拍信号" .-> F_FX3D
    F_FX3D <-. "C. 横向协同中介槽 (V7 on=bus.coord)" .-> F_AUD
```

### 2.2 各层准入与禁止事项表

| 层级 | 核心职责 | 允许暴露的内容 | 严格禁止的行为 |
| :--- | :--- | :--- | :--- |
| **1. 通用薄契约集**<br>(`epiphy-api`) | 纯声明数据结构、V7 模型与 `object_model@1`、量纲换算、跨层 SPI 薄接口（`ControlBusSpi` / `EomGovernanceBridge`） | 不可变数据类、纯函数工具、抽象接口 | 引入任何 Minecraft / Forge 类；塞入 `EOM` 编译器等重型实现；持有全局可变业务状态 |
| **2. 核心 + 对象模型编译核**<br>(`epiphy-core` + `epiphy-object-model`) | 外置原子存储、世界分叉隔离、异步日志、诊断中心、底层共享资源托管，以及纯 JVM 的 `Epiphy Object Model`（`EOM`）五级仲裁与 DAG 编译内核 | 面向外部的受限 `log / debug` 只读诊断接口；面向控制总线与持证特权窗口的内部受限视图 | 直接向脚本或外部暴露渲染、音频、方块操作等业务 API；握手故障时静默回退至 `core-lite` |
| **3. 控制总线**<br>(`epiphy-bus`) | 作为独立子模块对接 `epiphy-core` 与全部功能模块；承担唯一外部网关、三态权限审批、抗回滚墓碑、V7 校验与配额管控、按功能签发特权窗口及横向协同路由 | 统一的请求提交入口、状态查询探针、管理员授权/封禁/熔断指令（以及仅在开发者模式下开启的调试直通开关） | 在每帧顶点/字符内层循环中加锁阻塞；在客户端落盘保存权限安全配置；伪装已退役旧脚本的兼容壳 |
| **4. 功能模块**<br>(Feature) | 各领域的生命周期管理、队列优先级淘汰、动画时间轴与声明式编译（如 V7 3D 几何编译） | 向控制总线注册内部执行器与 `EOM` 受管单元；向实现模块定义驱动 SPI | 将内部状态机暴露为外部可直接调用的 `public` 单例；横向直接 `import` 其他功能模块类 |
| **5. 实现模块**<br>(Impl / Compat) | OpenGL 缓冲提交、FBO 分配、Forge 事件与受 `EOM` 兜底的薄 Mixin 跳板、OpenAL 声道读写、ModernUI / Oculus 可选兼容 | 向所属功能模块注册底层驱动实现 | 编写脱离 `EOM` 受管准入与熔断保护的裸功能 Mixin；未持有效特权窗口直读核心内部表 |

### 2.3 编译依赖倒置与双底座零分叉机制

为使各功能模块在 `core-bus`（完整受控底座）与 `core-lite`（不外借控制总线的极简底座）上均可零分叉运行，同时保持分散安装与聚合包双形态，将最小总线契约 **`ControlBusSpi`** 下沉至 `epiphy-api`：

```text
[可选第三方实现 compat] ──▶ [功能模块 + 默认原版实现] ──▶ [epiphy-api (含 ControlBusSpi + V7)]
                                                              ▲
                         [core-bus (core + bus 嵌合)] ────────┤  (二选一互斥安装, 同 modId = epiphy)
                         [core-lite (core + 极简直通桩)] ─────┘
```

各功能模块编译期仅面对 `ControlBusSpi` 与 V7 契约，不硬绑定 `epiphy-bus` 内部实现；启动期向当前在场底座提供的 `ControlBusSpi` 注册执行器与能力声明。

---

## 3. 三类非单向连接工具的防御性设计

单纯的“自上而下逐层转发”无法满足实时图形渲染与复杂异常恢复的需求。架构在守住总线主权的前提下，引入以下三套专用连接机制：

### 3.1 跨阶层连接：「特权直连窗口（Privileged Direct Window）」

#### 解决的痛点
部分高频底层操作（例如渲染线程每帧查询已编译的 `ShaderInstance` 与 `Uniform` 句柄、读取统一帧同步单调时钟、向 `RollingNanoSampler` 写入微秒级耗时样本）在单帧内会被触发数十至上千次。若每次访问都经过控制总线做权限查表与锁同步，会造成不必要的渲染线程延迟。

#### 准入原则（按功能生效，不按模块身份豁免）
特权直连窗口**不绑定模块特权白名单，而是严格按「具体功能需求」逐项生效**：
- 仅当某项具体功能确实需要直连 `[核心]`（例如常规经总线转发会产生显著延迟，且无其他合理替代方案）时，才允许使用该接口；
- 调用申请接口时**必须附带非空的显式原因说明（`reason`）与功能标识（`featureId`）**，控制总线在签发窗口时**强制将该功能标识、目标核心切面与显式原因输出至日志**（缺少原因说明的调用直接拒绝），确保每一处跨层直连都公开可查、受审可控。

#### 工作机制：「慢速审批建窗并记日志 ➔ 不外泄窄视图与逐次无锁世代校验 ➔ 世代号即时夺权」
1. **显式申请、强制日志留痕与不可外泄切面封装（Slow-Path Setup）**：
   - 具体功能点在初始化或静态绑定阶段，向 `[控制总线]` 提交 `WindowRequest(featureId, targetPrimitive, accessMode, reason)`（`featureId` 与 `reason` 均必填非空）；
   - 控制总线核验目标原语是否允许开窗、记录一条包含 `featureId / targetPrimitive / reason / epoch` 的正式日志后，签发 `DirectCoreWindow<Facet>` 封装器；**封装器绝不提供直接返回底层可变核心对象或裸 `Facet` 引用的 getter**，防止下游模块将内部对象缓存进成员字段绕过后续吊销检查。
2. **作用域内联回调、非泛型窄视图约束与逐次无锁世代校验（Fast-Path Access — 防跨帧缓存绕过与装箱退化）**：
   - 每个 `DirectCoreWindow<F : CoreWindowFacet>` 内部持有整型 `grantedEpoch` 与指向控制总线对应吊销槽的 `AtomicInteger` 引用；
   - **防泛型擦除与基本类型装箱退化**：① 所有允许开窗的核心窄视图统一继承无类型参数的密封标记接口 `CoreWindowFacet`（禁止在窄视图接口上再套二阶类型参数），避免桥接方法将参数或返回值擦除为 `Object`；② `ControlBusSpi.withDirectCore(window) { facet -> ... }` **定义为顶层 `inline` 扩展函数而非 `interface` 虚方法**——JVM 接口虚方法无法内联，若放在接口内会导致返回 `Long / Double / Int / Boolean` 的热路径闭包退化为 `Function1<Object, Object>` 触发逐帧装箱；顶层 `inline` 扩展在调用点直接展开为无锁整型比对（`grantedEpoch == slot.get()`）与具体窄视图接口调用，由 `BytecodeSafetyGuardTest` 强制校验编译产物无 `Function1` 与 `valueOf` 装箱指令。
3. **即时吊销与自动失效（Revocation & Kill-Switch）**：
   - 当管理员通过控制总线封禁某个 `owner`、执行 `/reload` 卸载清单、触发异常熔断或玩家退出当前世界时，控制总线原子递增对应吊销槽的 `epoch`；
   - 已签发出去的特权窗口在**下一次任意访问入口**比对失败后立即抛出已吊销异常或按策略返回空结果，即使调用方跨帧缓存了 `DirectCoreWindow` 字段且遗漏清理回调，也无法继续通过旧窗口操作核心资源。

```mermaid
sequenceDiagram
    participant Impl as 实现模块 (如 FX3D/Surface2D)
    participant Bus as 控制总线 (策略与吊销槽)
    participant Core as 核心受限原语 (Shader/Clock/Telemetry)

    Impl->>Bus: 1. 申请特权窗口 (requestDirectWindow: featureId + 非空 reason)
    Bus->>Bus: 校验策略并输出审计日志，分配 epoch = 42
    Bus-->>Impl: 2. 签发不外泄裸引用的 DirectCoreWindow (epoch=42)

    loop 每帧或逐次访问
        Impl->>Bus: 3. withDirectCore(window) { ... } 或调用窗口包装方法
        Bus->>Bus: 每次入口执行无锁 int 比对 (42 == slot.get())
        Bus->>Core: 校验通过后在受限作用域内转发至窄视图
    end

    Note over Bus: 管理员撤销权限 / 重载 / 熔断跳闸
    Bus->>Bus: 4. 原子递增 slot epoch -> 43
    Impl->>Bus: 即使跨帧缓存了 window 引用再次调用 -> (42 != 43) 立即拒绝访问
```

---

### 3.2 自下而上连接：「基于 V7 统一语法的上行消息上报（`bus.signal`）」

#### 解决的痛点
硬件异常与外部管线变化总是最先在最底层的 `[实现模块]` 发生（例如 OpenGL 离屏 FBO 分配失败、玩家在游戏运行中开启或关闭 Oculus/Iris 光影包、OpenAL 声道池耗尽、某个渲染通道连续抛异常触发 `RenderFaultCircuitBreaker` 跳闸）。纯单向下放结构会让上层状态机在底层已失效的情况下继续盲目派发任务。

#### 统一语法与防御性约束
为避免在体系内维护两套割裂的消息格式，**下游模块直接复用 V7 强类型纯数据语法向控制总线上报消息**，并叠加两项防御约束：

1. **统一 V7 上行操作矩阵（`on = "bus.signal"`）**：
   - `op = "pipeline"`：上报管线环境变更（如光影包激活状态切换、ModernUI SDF 后端就绪或回退、窗口分辨率变更），供上层功能模块在下一安全边界切换材质降级分支或刷新缓存；
   - `op = "trip"` / `op = "pressure"`：上报异常熔断跳闸（`CIRCUIT_BREAKER_TRIPPED`）或资源背压告警（如 FBO/声道利用率逼近上限），促使控制总线挂起故障能力域或临时收紧低优先级（`tier = low`）新推送配额；
   - `op = "telemetry"`：投递结构化告警与五元组采样摘要，底层队列满时执行有界丢弃并累加单调丢弃计数，不反向阻塞渲染线程或服务端主线程。
2. **调用方信任域隔离（防外部脚本伪造上行信号）**：
   - `bus.signal` 域虽然复用 V7 语法与校验管线，但在控制总线的 `on × op` 权限矩阵中标记为 **`INTERNAL_MODULE_ONLY`**；
   - 仅允许持有合法模块注册凭据的下游原生模块投递，外部 KubeJS 脚本或 DataPack 清单若尝试提交 `on = "bus.signal"`，控制总线在校验期直接拒绝，杜绝外部伪造全局熔断或假光影切换信号。
3. **只传不可变数据、不反向回调可变方法**：
   - 上行 V7 消息在锁外异步或按帧首安全边界消费，防止下层同步反调上层业务方法引发 AB-BA 锁顺序死锁。

---

### 3.3 横向连接：「基于 V7 中介域的受控协同槽（`bus.coord`）」

#### 解决的痛点
同级 `[功能模块]` 之间存在合理的跨领域协同诉求（例如：3D 空间特效与 2D 世界悬浮平面希望复用同一个实体的帧间插值坐标，或空间音频的节拍时间轴希望同步驱动 2D 界面脉冲）。若让 `epiphy-surface2d` 与 `epiphy-fx3d` 直接互相引用对方的类，就会打破“可单独拆装任意模块”的边界。

#### 防御性约束与工作机制
1. **契约沉入能力集，路由收归控制总线（`on = "bus.coord"`）**：
   - 共享数据结构定义为 `[通用能力集]`（`epiphy-api`）中的纯不可变值对象（如 `SharedEntityAnchor`、`BeatSyncSignal`）；
   - 同级功能模块通过 V7 语法的 `on = "bus.coord"`（`op = "snapshot"` 写入只读黑板 / `op = "publish"` 发布单向信令）经控制总线交换不可变数据；若生产方或订阅方模块未安装，读取返回空值、发布退化为空操作。
2. **防无限递归（Ping-Pong 环路阻断）**：
   - 横向信令派发器维护线程局部递推深度计数（例如上限 `MAX_HOP_DEPTH = 4`），一旦出现模块 A 触发模块 B、模块 B 又反向触发模块 A 的循环振荡，达到深度上限即截断并记录诊断告警。

---

## 4. 纵深防御边界：双端分权与防绕过机制

将控制总线立为唯一网关后，需要在运行期与字节码层面配套防绕过措施，避免“架构图上过了总线，代码里随意直连”：

### 4.1 服务端总线 vs 客户端总线分权
- **服务端控制总线（仅限 Epiphy 自身接口的权威安全主权）**：
  - 接管原 `EpiphyPermissionValve` 对 **Epiphy 自身服务端能力** 的治理职责：权限阀布尔放行/拒绝裁决（`AccessDecision.allowed: Boolean`）配合按名授权两步确认令牌（`namegrant` pending token）、真实 `ServerPlayer` 与 OP 列表核验（不信任可被命令修饰符伪造的 `CommandSourceStack.hasPermission`）、外置 `<gameDir>/epiphy-data/` 下的 `permissions.json` 与抗存档回滚 `revocations.json` 墓碑校验；
  - 仅审批调用 Epiphy 自身接口的请求（例如 Epiphy 自己的 `EpiphyWorldOps` 批处理接口、Epiphy 跨客户端广播与配置操作），未获批请求直接拦截并写入审计记录；**不触碰、不拦截 KubeJS 原生 API 或其他 Mod 自带的方块、实体与命令功能**。
- **客户端控制总线（本地沙箱与预算门卫）**：
  - 不在客户端存储任何安全权限文件；
  - 负责核验服务端下发同步帧的协议合法性、校验客户端本地脚本提交的 V7 清单、强制执行单屏 `cost <= 600` 与单步 `cost <= 24` 预算配额、管理本地特权窗口吊销，并在退出存档或资源重载时统一清扫会话状态。

### 4.2 本地脚本/数据包的准入策略与遗留直通接口门控
1. **本地脚本与数据包「合规即适用」原则**：
   - 本地 KubeJS 脚本与 DataPack 清单均随整合包以源码可见形态存在，风险边界透明可控；
   - 只要**不执行裸调用**（即通过控制总线的受控协议/API 提交，不反射或类加载刺穿内部实现类），且满足命名空间隔离与 `cost` 配额限制，**安装即自动放行适用**，无需人工逐项点选审批；
   - 权限阀拦截（显式授权/默认拒绝 + `namegrant` 待确认令牌）与抗回滚撤销墓碑聚焦于：运行期玩家/实体的高权限敏感操作、管理员显式配置的 `owner` / 能力封禁名单，以及异常越界行为。
2. **遗留 `EpiphyNative.get* / require*` 直通引用的 JVM 启动参数门控**：
   - 直接获取底层加速器/引擎实例引用的旧版直通接口在标准受控发行包中**默认关闭**；
   - **唯一开启方式为显式传入 JVM 启动参数（如 `-Depiphy.devMode=true`）**，不写入随整合包分发的 `config/*.toml`，避免作者调试后打包发布时误将直通口带入玩家环境；启用时在启动日志输出明确提示。
3. **`CapabilityAvailability` 六态枚举的调用方消费行为矩阵**：
   - `checkCapabilityAvailability(domainId, requiredMajor)` 产出的六种状态由控制总线派发入口（`submitV7Batch / triggerRuntime`）与桥接网关（`require* / get*`）统一按以下规则消费，避免状态枚举悬空为纯诊断字段：

| 可用性状态 (`CapabilityAvailability`) | 触发原因 | 强依赖路径行为 (`loadBatch` / `require*`) | 可选/跨端容错路径行为 (双端共用清单 / `get*`) |
| :--- | :--- | :--- | :--- |
| **`AVAILABLE`** | 模块已加载、主版本匹配且执行器/后端已就绪 | **放行派发 (`PROCEED`)** | **放行派发 (`PROCEED`)** |
| **`CLIENT_ONLY_ON_SERVER`** | 在 Dedicated Server 上触达客户端专属视听能力 | 桥接 `require*` **抛异常指明运行端错误 (`FAIL`)**；双端共享 V7 清单在服务端侧**跳过客户端专属步骤并记单次调试提示 (`SKIP_SIDE`)** | **安全跳过返回空值 (`SKIP_SIDE`)**，不刷错误日志 |
| **`MODULE_MISSING`** | 提供该能力的子模组未安装 | **拒绝并抛出指明缺失 `ownerModId` 的异常/校验错误 (`FAIL`)** | **降级返回 `null` 并输出一次性 `warnOnce` 提示 (`DEGRADE`)** |
| **`VERSION_MISMATCH`** | 请求的 `@major` 不在已安装模块声明集合内 | **校验期拒绝加载并列出当前支持的主版本集合 (`FAIL`)** | **拒绝并返回空值，输出版本不兼容告警 (`FAIL`)** |
| **`EXECUTOR_NOT_REGISTERED`** | 子模组已安装但尚未向总线注册对应 `V7CapabilityExecutor` | **拒绝加载并报错 (`FAIL`)**，阻断“模块在场却静默丢弃步骤” | **拒绝触发并记录未挂载执行器告警 (`FAIL`)** |
| **`NOT_BOOTSTRAPPED`** | 子模组在场但客户端/运行期引导尚未完成初始化 | **拒绝过早调用并指明生命周期阶段错误 (`FAIL`)** | **返回 `null` 并记录引导时序提示 (`DEGRADE`)** |

### 4.3 四道防绕过锁与「开发期分离、发行期嵌合」防冒用机制
1. **源码期双模块隔离 + 发行期 `core-bus` 嵌合与单次认领锁（Single-Claim Bootstrap）**：
   - 在 Gradle 工程中，`epiphy-core` 与 `epiphy-bus` 保持为**两个独立的编译子模块**，由编译器强制维持 `core` 不反向依赖 `bus` 的单向纯洁性；
   - 在构建发行产物时，将 `epiphy-core` 与 `epiphy-bus` **嵌合打包为统一的受控底座产物（`core-bus`）**；`epiphy-core` 内部桥接入口采用 `AtomicBoolean` 一次性认领槽（`claimKernelBridge`）并校验调用方模块身份，在底座自身引导阶段即于内部闭环完成唯一认领，阻断外部其他 Mod 伪造身份或抢注核心通道的可能。
   - **`core-lite` 极简发行形态（不外借控制总线）**：面向明确无需权限治理的场景单独构建 `core-lite` 发行 JAR，该产物**不包含也不外借 `epiphy-bus`**，仅内置极薄的 `ControlBusSpi` 无审批直通桩（显式标注缺失权限管理、默认开放 `EpiphyNative.get*`）；与 `core-bus` 共用同一 `modId = "epiphy"` 互斥防冲突，各功能模块无需任何代码分叉即可直接在 `core-lite` 上运行。
2. **模块可见性收紧**：`[功能模块]` 与 `[实现模块]` 的具体引擎类（如批渲染器、缓存池、声道控制器）逐步收敛为 Kotlin `internal` 或包级私有，对外移除可直接调用的 `public` 业务入口（现由 [`next-stage-evolution-roadmap.md`](next-stage-evolution-roadmap.md) Stage C4 持续推进收尾）。
3. **受控窗口与内部凭据校验**：原草案中的“密封审批凭证”在现行源码中落地为 **`DirectCoreWindow`（逐次 `epoch` 世代号校验）+ `InternalModuleCredential`（`bus.signal` 强制 `INTERNAL_MODULE_ONLY` 校验）+ `claimKernelBridge` 单次认领锁**（注：代码库不存在名为 `ApprovedDispatchContext` 的独立类）。
4. **脚本门面精简与带非空自检的字节码边界门禁**：
   - **当断则断，不背旧脚本兼容债**：明确发生架构断代时，不在控制总线上伪造已退役旧脚本的全局兼容壳，存量脚本直接升级改用 V7 声明语法与现代总线入口；
   - **严防模块边界守卫「0 行空集静默通过」**：在 CI 的 `verifyModularArchitectureAndBundle` 与各模块 `BytecodeSafetyGuardTest` 中，执行分裂包、反向引用或客户端类隔离扫描前，**必须先断言每个受检模块的已扫描 `.class` 数量达到预期最小正整数基数且提取出的常量池引用集非空**——若因构建路径变更或空 Jar 导致扫描集合为空，门禁立即失败报错，杜绝空集合循环静默通过。

### 4.4 裁判自身防篡改与可观测外部 Mixin 审计
真正防止仲裁逻辑被绕过的根基在于**「核心内部状态不提供易被注入覆盖的公开入口 + 引导期单次认领锁」**；若对一切命中 `dev.epiphy.*` 的外部 Mixin 无差别直接崩溃（Fail-Fast），会误伤整合包作者编写的良性兼容补丁或玩家开启的 `mixin.debug` 诊断工具。因此采用兼顾真实防篡改与生态兼容的分层机制：

1. **准备完成后的已注册 Mixin 配置反向审计 + Java 23 强封装兼容 + 逃生舱**：
   - Mixin 会把选中的配置从 `Mixins.getConfigs()` 待处理队列移除。宿主图和反向审计共用采集入口，从各阶段的注册名称取得已缓存的配置，并合并仍在队列中的配置。
   - **严防「0 行空集静默通过」**：Mixin 配置的 `getTargets()` 集合仅在 `MixinConfig.prepare()` 之后才会填充；反向审计必须在 Mixin 准备阶段完成后（如 `FMLCommonSetupEvent` 或首次运行期握手时）执行，且须经由公开接口 `IMixinConfig.getTargets()`（或公开父接口/公开类方法分派，严禁直接对包级私有实现类做反射 `invoke` 或强开私有字段以兼容 Java 21/23 JPMS 强封装），**首先断言 Epiphy 自身已知配置（如 `epiphy.mixins.json`）的 `getTargets()` 非空**——若连自身配置都读到空集，立即上报探针时序失效错误（并在单测中强制拦截空集输入），防止守卫静默空转；
   - **默认 `WARN` + `/epiphy debug` 明细披露 + 逃生舱**：当检测到非本底座配置将 `dev.epiphy.core.*`、`dev.epiphy.bus.*`、`dev.epiphy.api.*` 或 `dev.epiphy.objectmodel.*` 列为注入目标时，若未列入 `allowForeignMixin` 豁免名单，默认输出 `WARN` 级审计日志并在 `/epiphy debug` 的总线诊断段完整列出 `configName + targets`（仅当显式开启严格模式 `-Depiphy.strictForeignMixin=true` 时才升级为阻断异常）。
   - **脚本网关收口与生命周期边界**：面向 KubeJS 的 `EpiphyControlBus` 仅暴露受限网关 `KubeJsControlBusGateway`（严禁注册裸 `GovernedControlBus` 实例）；**纯 KubeJS 脚本格式的功能提供旧版（`legacy-kubejs` 分支）已明确 EOL，但通过 KubeJS 调用原生 Mod 暴露的受控接口仍长期受支持、欢迎贡献与反馈**（除非未来 KubeJS 本身不再作为新版 MC 主流脚本工具）。内建功能模块子命令统一采用 `PermissionPolicy.AUTHORIZED` 打通 `/epiphy auth grant` 细粒度作用域；多人专用服下的 `PermissionPolicy.CHEATS` 强制要求真实管理员权限，防止 0 级普通玩家越权；外置 `AtomicJsonStore` 损坏隔离锁同步落盘 `.corrupt.lock`，防止重启清空撤销墓碑。
2. **关键仲裁类的 Mixin 织入特征自检（可观测健康检查）**：
   - 对权限阀、墓碑校验器、特权窗口签发器及 EOM 拓扑编译器执行方法表自检，扫描是否存在 Mixin 织入合成方法前缀（`handler$`、`redirect$`、`wrapOperation$`、`md$`）；检出时写入总线安全健康检查告警，供管理员通过 `/epiphy debug` 即时定位。
3. **加载器层级隔离（独立平台期物理隔离）**：
   - 当后续将仲裁内核抽离为通用扩展库并通过 Forge `Jar-in-Jar` 的 `GAMELIBRARY` / `LIBRARY` 或 `ITransformationService` 层加载时，使核心仲裁类早于 `GAME` 层业务模组 Mixin 目标范围完成加载。

### 4.5 引导握手失败模式与 Fail-Closed 故障隔离回滚（禁止向 `core-lite` 静默降级）
仅描述正常引导与窗口吊销不足以覆盖运行期故障：若当前运行的是受控 `core-bus` 产物（类路径中存在 `epiphy-bus` 引导服务或实现类），但 `epiphy-bus` 在实例化、`claimKernelBridge()` 认领握手或外置安全存储初始化阶段抛出异常，若回退至 `core-lite` 直通桩将导致权限门禁在故障时静默敞开（Fail-Open）。因此强制执行以下故障状态机与回滚规则：

1. **物理区分「纯净 `core-lite` 发行包」与「`core-bus` 握手故障」**：
   - 仅当类路径中**完全不存在** `META-INF/services/dev.epiphy.core.kernel.BusBootstrapHook` 与 `dev.epiphy.bus.*` 实现类时，`CoreKernelBridge.ensureLiteFallbackIfUnclaimed()` 才允许进入 `PASSTHROUGH_CORE_LITE`；
   - 一旦探知 `epiphy-bus` 资源在场，任何尝试调用 `ensureLiteFallbackIfUnclaimed()` 的行为均直接抛出 `SecurityException` 阻断降级。
2. **握手异常时的原子回滚与 `FAULT_QUARANTINED`（故障隔离只读安全模式）**：
   - 若 `epiphy-bus` 引导抛出异常，或 `bootstrap()` 返回后未完成 `claimKernelBridge` 绑定，`CoreKernelBridge` 立即执行原子回滚（吊销半初始化阶段可能已分配的临时世代槽、清空未提交的批处理状态），并将全局总线锁定至内置的 **`QuarantinedSafeModeControlBus`**（`mode = FAULT_QUARANTINED`）：
     - **Fail-Closed 安全封锁**：`isDirectEngineAccessAllowed` 强制锁定为 `false`（即便传入 `-Depiphy.devMode=true` 亦不放行故障态直通），一切 `submitV7Batch`、`triggerV7Runtime` 与 `requestDirectWindow` 调用均直接拒绝并附带握手故障原因；
     - **保活宿主与可观测诊断**：不直接令整个 Minecraft 客户端/服务端崩溃退出，保留 `/epiphy debug`（或 `diagnosticsSnapshot()`）完整输出握手失败阶段、异常类型、堆栈摘要与修复指引，并在服务端日志与管理员进服时输出显著错误提示。

---

## 5. 物理模块布局与低成本演进路线建议

### 5.1 物理分包粒度（维持 `epiphy-api` 薄契约纯度 + 独立 `epiphy-object-model` 内核）
避免为尚未拆出的脚本功能提前虚设空壳工程，同时防止编译器实现撑胖公共契约包，物理子模块按职责切分如下：

- **`epiphy-api`**（`[1. 通用薄契约集]` · Thin Contract）：仅包含纯 JVM 声明式数据结构、V7 IR 与 `object_model@1` 能力契约、量纲契约、`V7CanonicalExporter`、通用 GUI 纯基座 SPI 契约（`dev.epiphy.api.panel.*`）、`ControlBusSpi`、`DirectCoreWindow<F : CoreWindowFacet>`、六态可用性决策枚举与可选软联动桥接口 **`EomGovernanceBridge`**（**不含 `EOM` 契约模型或编译器实现**，确保只想引入 V7/总线契约的第三方无需拖入整个仲裁与 DAG 编译器）；
- **`epiphy-object-model`**（**`Epiphyllum oxypetalum` [昙] · `Epiphy Object Model` / `EOM`** 独立纯 Java 17 零前置库）：零 Minecraft/Forge 依赖、零 Kotlin 标准库依赖、零 `epiphy-api/core/bus` 子工程依赖，独立承载 **`dev.epiphy.objectmodel.api.*` 契约模型、EOM 五级准入仲裁器、Kahn DAG 非线性拓扑排序与 `mergeGroup` 归约器、跨目标冷路径多继承展平器、预设重定向与类关系图编译器、`@V7Envelope` / `@EomNode` 注解处理器与 `postApply` 方法级快速门禁织入器**；对 `epiphy-core` 与 `epiphy-bus` 保持可选软联动，既可随底座嵌合，也可直接作为通用前置库独立发布而无需附带其他前置；
- **`epiphy-core` + `epiphy-bus`（源码双模块编译，发行提供 `core-bus` 标准底座与 `core-lite` 极简底座）**：
  - 开发期：`epiphy-core`（`[2. 核心]`，含全服唯一 `NativeBlockTrackerService`）与 `epiphy-bus`（`[3. 控制总线]`，含原生化的权限阀与控制治理行为）作为两个独立 Gradle 子模块分开编译与单测，核心对外仅留 `log / debug` 与单次认领槽；原脚本侧已实现原生化的 `Epiphy的-权限阀.js`、`Epiphy的-日志.js`、`Epiphy的-调试组件.js`、`Epiphy的-服务端核心.js`、`Epiphy的-Spec与通用工具.js`、`Epiphy的-平面渲染*.js`、`Epiphy的-空间特效*.js`、`Epiphy的-音频*.js` 均已正式退役并从 `main` 移除；
  - 打包期：将 `epiphy-core + epiphy-object-model + epiphy-bus` 嵌合为统一的 `core-bus` 标准受控底座 JAR，在引导期内部闭环完成唯一握手认领（握手失败则锁定至 `FAULT_QUARANTINED`）；同时由 `epiphy-core + epiphy-object-model` 构建不包含、不外借控制总线的轻量 `core-lite` JAR（显式标注无权限治理、默认开放 `get*`，两者共用 `modId = "epiphy"` 互斥）；
- **`epiphy-surface2d` / `epiphy-fx3d` / `epiphy-audio` / `epiphy-worldops`**（已拆分的同级独立功能模块，彼此零横向引用）：每个模块内部划清状态编排与底层驱动，完整承载双端 V7 执行器（`surface2d.*`、`fx3d.*`、`audio.field`、`world.ops`，其中 `epiphy-worldops` 为纯服务端、零 Mixin、零反射模块）；**凡功能模块引入的独立 Mixin（如容器槽位夹心、贴图重映射、物品渲染钩子）统一通过 `EomMixinPluginBase` 与 `@V7Envelope` / `@EomNode` 受管兜底**（纯 `@Accessor` 接口如 `:epiphy-audio` 显式列于 `.mixins.json`）；
- **`epiphy-bundle`**：通过 Forge Jar-in-Jar 将 `core-bus + epiphy-surface2d + epiphy-fx3d + epiphy-audio + epiphy-worldops + mixinextras-forge` 组装为单文件全量发行包，并同步产出独立 `core-bus`、`core-lite` 与纯 Java `epiphy-<ver>-object-model.jar`。

### 5.2 分阶段平滑演进路径（按当前仓库源码核对）

```mermaid
flowchart LR
    P1["阶段一<br/>控制总线 + 三类连接原语 + EOM 内核"]:::done --> P2["阶段二<br/>全量功能模块执行器 + 音频独立拆包"]:::done
    P2 --> P3["阶段三<br/>子指令权限阀收口 + 可见性收紧"]:::partial

    classDef done fill:#d9f2d9,stroke:#3c8d3c,color:#1b3d1b
    classDef partial fill:#fff1cc,stroke:#c99a1a,color:#4d3a00
    classDef todo fill:#eeeeee,stroke:#888888,color:#333333
```

> 图例：绿色 = 已完成；黄色 = 进行中；灰色 = 未开始。

1. **阶段一（已完成）：立住控制总线（原权限阀 + 控制行为）、三类连接原语与内部 EOM 内核**
   - 将原脚本侧 `EpiphyPermissionValve`（三态授权 + 抗回滚墓碑 + 真实玩家核验 + `namegrant` 二次确认 + `/epiphy` 命令中心）原生化迁入 `epiphy-bus`，并与 `V7ProgramRuntime`、六态消费矩阵及独立纯 Java `epiphy-object-model`（`EOM`）仲裁/DAG 编译器整合成受控总线；
   - 实现每次访问强制校验 `epoch` 的 `DirectCoreWindow`、`INTERNAL_MODULE_ONLY` 的 `bus.signal` 上行通道、`MAX_HOP_DEPTH = 4` 的 `bus.coord` 横向协同中介，以及准备后非空断言的 `ForeignMixinAuditor`，补齐五条不变量的机检守卫；
   - 功能模块 Mixin 统一接入 `EomMixinPluginBase` 与 `@V7Envelope` + 方法级 `@EomNode` 受管写法。
2. **阶段二（已完成）：全量功能模块执行器与独立模块落地**
   - `object_model@1`（`epiphy-core`）、`fx3d.item` 与 `fx3d.world`（`epiphy-fx3d`）、`surface2d.hud` 与 `surface2d.block`（`epiphy-surface2d`，已接通 `DirectCoreWindow` 快道）、`audio.field`（独立模块 `epiphy-audio`）、`world.ops`（纯服务端零 Mixin 零反射独立模块 `epiphy-worldops`）均已注册生效；原 2D、3D、音频与方块区块批处理纯 KubeJS 格式功能提供脚本已全部退役进入 EOL，物理方块追踪统一收口至 `epiphy-core` 的 `NativeBlockTrackerService`（通过 KubeJS 调原生 Mod 接口的网关仍长期受支持）。
3. **阶段三（进行中，已并入下一阶段总纲 Stage C4 收尾）：底层引擎可见性收紧**
   - 功能模块受管子指令（`/epiphy surface2d`、`/epiphy fx3d`、`/epiphy audio`、`/epiphy worldops`）已全部经 `ControlBusSpi` 统一接入 `NativePermissionValve`（见 [`docs/migration-ledger.md`](migration-ledger.md) `MIG-CMD-001 ~ 004`、`MIG-WOPS-001`）；剩余收口项为逐步收敛底层引擎类可见性，已同步登记至 [`docs/next-stage-evolution-roadmap.md`](next-stage-evolution-roadmap.md) Stage C4 统一收尾。

---

## 6. 已确认决策记录与下一层待讨论问题

### 6.1 已确认架构决策（2026-12-01）
1. **开发期双模块隔离、打包期嵌合发布（`core-bus`）+ 单次认领锁**：`epiphy-core` 与 `epiphy-bus` 在源码与编译期作为两个独立子模块维护边界，在打包发行时嵌合为 `core-bus` 底座并在引导期内部闭环完成 `claimKernelBridge()` 单次认领，阻断其他 Mod 冒用身份。
2. **支持功能模块在 `core-lite` 上零分叉运行**：`core-lite` 是不外借也不包含 `epiphy-bus` 的极简底座 JAR（明确缺失权限治理、默认开放 `EpiphyNative.get*`，与 `core-bus` 同 `modId = "epiphy"` 互斥）；最小总线契约 `ControlBusSpi` 下沉至 `epiphy-api`，使 `surface2d` / `fx3d` / `audio` 在两类底座上免分叉兼容。
3. **特权直连窗口按「具体功能需求」生效并强制日志留痕**：不设按模块豁免的特权名单；仅当具体功能确实无更优替代方案、必须直连核心以规避延迟时才允许调用，且调用时必须附带显式原因（`reason`）并在日志中输出审计记录。
4. **下游模块统一复用 V7 语法向总线上报消息**：自下而上的故障/背压/管线变更反馈（`on = "bus.signal"`）与横向协同（`on = "bus.coord"`）统一复用 V7 纯数据语法，不再另造二套协议；并在总线侧将 `bus.signal` 标记为 `INTERNAL_MODULE_ONLY`，防止外部脚本伪造系统熔断或环境信号。
5. **旧版 `EpiphyNative.get*` 直通引用仅通过 JVM 启动参数开启**：标准受控 `core-bus` 环境下默认关闭，仅通过显式 JVM 启动参数（如 `-Depiphy.devMode=true`）在开发排错环境启用，避免随整合包配置文件误发。
6. **本地脚本与数据包「不裸调即适用」**：由于本地脚本与数据包源码可见、风险可控，只要走控制总线受控接口而不裸调用内部类，安装后即自动生效适用。
7. **控制总线严格自限于 Epiphy 自身接口（不越界管辖外部 Mod）**：控制总线与三态权限阀仅约束通过 Epiphy 自身接口发起的能力调用（包括未来迁入的 Epiphy 自研高敏感能力模块）；对于 KubeJS 原生功能或其他 Mod 自带的方块修改、实体操作与命令执行，总线一律不触碰、不拦截。
8. **可观测防篡改审计与逃生舱机制**：`epiphy-core`、`epiphy-bus` 与 `epiphy-api` 通过内部状态收敛与引导期单次认领闭环防绕过，并在 Mixin `prepare()` 完成后对已注册配置执行带自身非空自检的反向审计。默认输出 `WARN` 并在 `/epiphy debug` 披露 `configName + targets`，支持 `allowForeignMixin` 豁免。
9. **准入仲裁结果与执行拓扑正交分离（独立纯 Java 零前置 `epiphy-object-model` 落地，保持双向可选松耦合）**：仲裁优先度仅用于裁决“互斥冲突时哪些节点有资格进入计划”，不直接决定幸存节点的运行先后顺序；获准入场节点的实际调用次序与分支汇合统一由显式 DAG 拓扑关系决定。`epiphy-object-model` 自包含全部纯 Java 契约与编译内核，不反向依赖 `epiphy-api/core/bus`，而 `epiphy-api` 仅保留可选软联动桥接口 `EomGovernanceBridge`，确保通用前置库不再拖带额外前置。
10. **功能模块独立 Mixin 统一使用内部 EOM 受管包裹语法**：`epiphy-surface2d`、`epiphy-fx3d`、`epiphy-audio` 等功能模块凡引入独立 Mixin，均须接入 `EomMixinPluginBase` 与注解处理器；行为注入类使用 `@V7Envelope` 顶层信封包裹 `static @Mixin` 并下沉声明方法级 `@EomNode`（默认 `COMPOSABLE` 作用域，支持 `sealedSlots` 或显式 `ISOLATED` 保护），纯 `@Accessor` 接口显式列于 `.mixins.json`。
11. **破坏性改动当断则断（上游不背无底线兼容债）**：当明确存在破坏性架构升级时，不再修改控制总线形态去伪装已退役旧脚本的兼容接口；已实现模组化的旧脚本直接从 `main` 删除，其余存量脚本主动对齐 V7 语法与现代总线接口。
12. **空间音频独立模块化落地**：空间音频双端调度与客户端 OpenAL `@Accessor` 访问器已完整拆分至独立子模块 `:epiphy-audio`（`modId = epiphy_audio`），原 KubeJS 音频脚本已退役删除，物理方块声源订阅 `epiphy-core` 的全服唯一 `NativeBlockTrackerService`。

---

## 7. 内部先行孵化与远期扩展：`Epiphyllum oxypetalum` [昙]（`Epiphy Object Model` / `EOM`）受管对象模型、仲裁与组合平台

### 7.1 生态定位：「高级语言之于汇编」与标准化扩展远景
原生 Mixin 提供了底层的字节码织入原语（类似汇编补丁），而 MixinExtras 强化了单点注入的表达力，但现有生态仍缺少一层标准的**跨模块冲突仲裁、准入控制、全局可观测、动态组合/撤销与跨 Mixin 状态共享平台**。

本能力规划分两步演进：
1. **内部孵化期**：先在 Epiphy 组件体系内部试炼成熟，仅对声明采用 V7 包装语法的受管单元生效，与外部普通原生 Mixin 和平共存、互不干扰；
2. **独立平台期**：验证稳定后，将 `core + bus` 中的纯 JVM 仲裁与组合内核剥离Minecraft 具体业务耦合，作为 **MixinExtras 之上的通用标准化扩展平台**对外发布。因此，仲裁器、DAG 拓扑编译器、跨 Mixin 状态槽分配器与决策树导出器从设计之初即保持零游戏业务类依赖。

### 7.2 默认可组合的四级生效域（避开原生 `@Shadow` 命名歧义）
借鉴现代 Hook 框架**「默认开放合规组合、显式声明隔离与封存边界」**的设计思路，同时避开原生 Mixin `@Shadow` 关键字的术语歧义，通过 `@V7Envelope` / `@EomNode` 或 V7 `object_model@1` 声明以下四级生效域：

| 生效域 | 默认属性与作用范围 | 准入与审计规则 |
| :--- | :--- | :--- |
| **`COMPOSABLE`**<br>*(默认)* | 允许外部受管模块向内拼入叠加、继承键合或改写冷模型关系，同时支持通过 `sealedSlots` 封存局部不可变基线 | 若同时使用 `REPLACE` / `REWIRE` 侵入度却未声明 `sealedSlots`，编译期输出警告提示 |
| **`ISOLATED`** | 仅在声明方自身的最小隔离槽位内生效，排斥外部模块的触碰叠加 | 必须显式声明非空 `isolatedSlots` 集合，编译期校验拦截空槽位；外部非宿主模块不能靠注册顺序抢注覆盖真实宿主的准入资格 |
| **`SCOPED`** | 同级显式协同：① 声明 `exportTag` 供其他模块主动拉取（`opt-in`）；② 通过 `targetModules` 定向指定目标模块生效 | 定向推送受接收方 `ISOLATED` / `sealedSlots` 与显式拒绝声明（`deny`）约束 |
| **`GLOBAL`** | 对受管范围内全部非 `ISOLATED` 的兼容目标生效 | 无需在配置界面手动开启，常规场景不推荐使用，生效时自动输出 `WARN` 级审计日志；主权档位低于 `HOST_BASELINE` / `OPT_IN` / `TARGETED` / `PEER` |

### 7.3 核心正交原则：「准入仲裁」与「执行拓扑」分离
传统 Mixin 兼容性混乱的一大根源，在于将**冲突胜负裁决**与**协作执行先后**混绑在同一个整数 `priority` 上（为了排在某模块之后执行而调整 `priority`，结果意外输掉了另一处互斥裁决；或为了抢赢控制权把 `priority` 拉满，结果破坏了正常的计算时序）。

本平台在冷路径编译时将两者拆分为**严格先后、职责正交的两个阶段**：

1. **阶段 A — 准入与冲突仲裁（决定“谁有资格进入计划”）**：
   - 仅针对同一目标点上的准入资格与互斥竞争（如 `replaces`、`conflictsWith` 或排他槽位争夺），按以下五级确定性仲裁序筛选出**获准节点集合（Admitted Set）**：
     1. **否定优先（`DENY > ALLOW`）**：命中高/同级主权的 `ISOLATED` 排他范围、`sealed` 封锁、宿主拒绝声明或控制总线撤销墓碑时直接淘汰；
     2. **声明主权优先（按真实归属与协同关系判定）**：`真实宿主基线 (HOST_BASELINE) > 主动拉取 (OPT_IN) > 定向推送 (TARGETED) > 默认同级单元 (PEER) > 受管全局 (GLOBAL)`；
     3. **行为侵入性分级**：按操作对原逻辑的侵入程度裁决（`只读观察 < 增量拼入 < 包装拦截 < 槽位替换 < 拓扑连接改写`）；
     4. **仲裁优先度表（`arbitrationPriority`）**：同级互斥时按声明权重裁决胜负（纯修改/补丁类操作默认处于最低档位）；**该权重仅决定互斥去留，不参与后续执行顺序排队**；
     5. **显式决胜策略**：前四级打平时按冲突策略报错或做确定性字典序裁决并输出冲突报告。
2. **阶段 B — DAG 执行拓扑编排（决定“获准节点如何执行”）**：
   - 输入仅为阶段 A 胜出的获准节点集合；
   - 依据节点声明的显式拓扑语义边（`before` / `after` / `around` / 非线性多分支 `mergeGroup` 汇合函数）构建执行有向无环图（DAG），并运行 Kahn 拓扑排序与环检测（若已声明依赖的目标节点在阶段 A 被淘汰，按节点声明的 `onMissingDep = skip | degrade | fail` 策略显式处理）；
   - 互不依赖的独立分支保持正交或按显式汇合算子组合，不再受 `arbitrationPriority` 数值大小干扰。

### 7.4 两条并行执行通路与冷路径对象模型边界
1. **`@V7Envelope` + 方法级 `@EomNode` 路线（Java Mixin 注入点治理）**：
   - 各业务注入方法经 `EomMixinAnnotationProcessor` 编译期校验后，在 `EomMixinPluginBase.postApply` 阶段由 `EomMixinBytecodeWeaver` 为单个方法织入独立整数槽 `EomFastGate.isSlotActive(slotId)` 旁路检查与可配置的故障处置策略（`SWALLOW_AND_FALLBACK` 或 `RECORD_AND_RETHROW`）；
   - **已验证边界**：Sponge Mixin 0.8.5 对 `getMixins()` 返回的类绕过 `shouldApplyMixin`，因此阶段 A 落选节点在方法入口通过开关槽（初始 `false`）实现旁路，并支持运行期热激活；同时原版 Java Mixin 方法体内的字节码触发顺序仍由 Mixin 注入点与目标方法位置决定，阶段 B DAG 拓扑主要用于 `CompiledDispatchPlan` 分派链与决策树校验。
2. **冷路径对象模型与 `CompiledDispatchPlan` 路线（`object_model@1` + `PresetRegistry`）**：
   - 冷路径对象模型在 `epiphy-object-model` 中统一执行 **阶段 A（仲裁）+ 阶段 B（Kahn DAG 拓扑）**：提供 `CompiledDispatchPlan.executeTopology(...)` 非线性多分支 `mergeGroup` 归约执行、跨 `targetPoint` 的冷路径字段多继承展平、类间关系补丁图（`CompiledObjectGraph`）、注入点重定义表，以及挂载到 `PresetRegistry.globalRedirectResolver` 的冷路径预设重定向解析与定长 `Object[]` 跨单元共享状态槽；
   - **远期演进边界**：类间关系改写与多继承字段求值目前全部在加载/重载冷路径完成展平，运行期不动态修改 JVM 类继承树（热调用动态组合方法分派树仍作为远期探索保留）。
