# Surface2D 全域 GUI 安全接管、现代交互与 V7 预设流通演进规划

> **文档定位**：规划 `epiphy-surface2d` 在已完成基础 2D 渲染与控制面板基座（阶段归档见 [`docs/archive/surface2d-consolidation-and-control-panel-roadmap.md`](archive/surface2d-consolidation-and-control-panel-roadmap.md)，控制台/Studio 收尾与 EOM 行为类编译器规划见 [`next-stage-evolution-roadmap.md`](next-stage-evolution-roadmap.md)）之后的下一代演进路线——以 EOM 受管 Mixin 与行为编译器为安全与可回退地基，实现对游戏内绝大多数 GUI 的非破坏式接管重绘、统一现代视觉与交互体系，并依托 V7 声明式协议与快捷导出/导入机制建立可自由流通的纯数据界面预设生态。  
> **当前状态**：`PROPOSAL / DETAILED ROADMAP`（架构设计、风险排查、V7 契约草案与分阶段推进表定稿，尚未进入编码阶段）。  
> **关联规范**：[`.agent/rules/epiphy-engineering-charter.md`](../.agent/rules/epiphy-engineering-charter.md) · [`docs/next-stage-evolution-roadmap.md`](next-stage-evolution-roadmap.md) · [`docs/eom-guide-and-examples.md`](eom-guide-and-examples.md) · [`docs/control-bus-architecture-proposal.md`](control-bus-architecture-proposal.md)  
> **许可证声明 (License)**：本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)。

---

## 1. 演进愿景与核心三元闭环

传统的游戏内界面改造方案通常难以兼顾以下三个目标：
1. **安全可控与跨 Mod 共存**：使用 `@Overwrite` 或粗暴替换 `Screen` 实例极易与其他向菜单注入按钮的 Mod 冲突；一旦渲染抛异常或用户导入了损坏配置，菜单可能直接黑屏、失焦或死锁，无法点开设置与退出按钮；
2. **统一现代视觉与现代交互**：多数改造停留在“换贴图 + 挪动矩形按钮”，难以把全游戏分散的界面统一为同一套视觉语言，也难以支持实景世界舞台、边缘渐变与局部模糊、非矩形几何构图、快捷键直达徽标、实时数据与红点角标绑定以及连贯的状态机微动效；
3. **低门槛创作与自由流通**：若想做出接近现代商业游戏水准的暂停菜单、主菜单、功能中枢或容器界面，往往需要独立编写客户端 Java/Kotlin Mod，导致优秀界面方案无法像主题包或配置码那样在玩家、整合包作者与 UI 创作者之间流通与复用。

Epiphy 现有底座天然具备将这三者打通的结构条件，构成正向三元闭环：

```mermaid
flowchart LR
    EOM["EOM 受管对象模型<br/>五档仲裁 · 方法级熔断 · 运行期撤销 · 瞬时原版回退"]
    S2D["epiphy-surface2d 通用 GUI 接管宿主<br/>非破坏式控件采集 · 三档接管 · 实景舞台 · 现代矢量原语 · 预编译布局核"]
    V7["V7 声明式契约 & 快捷导出/导入<br/>surface2d.theme@1 · surface2d.screen@1 · 分享码 / 预设包 / 试跑沙盒"]
    ECO["玩家 / 整合包作者 / UI 创作者生态<br/>零代码改造游戏界面 · 安全预检 · 自由分享与组合"]

    EOM -- "保障接管安全、仲裁与零损回退" --> S2D
    S2D -- "统一渲染、布局、数据绑定与动作路由" --> V7
    V7 -- "纯数据导入导出与权限校验" --> ECO
    ECO -- "产出可流通预设反哺全游戏统一体验" --> S2D
```

---

## 2. 核心架构机制详设

遵循工程宪章「底层机制 ➔ 通用能力 ➔ 下游案例」单向分层原则，将目标体验拆解为六组通用引擎机制，严禁在通用层硬编码任何特定游戏风格文案或固定界面内容。

### 2.1 机制一：基于 EOM 的非破坏式 GUI 接管、三档模式与三级回退

> [自绘界面接管与热编辑提案](eom-behavior-forking.md)说明何时能停止原绘制、如何保留业务状态。下文的当帧回退仅适用于可安全重试的路径。若已产生不可重复的副作用，须在下次安全进入时恢复。

#### A. 三档接管模式（避免“一刀切”破坏容器与输入法）

不同类型的游戏界面内部状态复杂度差异巨大，因此预设必须声明目标界面的接管模式（`takeoverMode`）：

| 接管模式 | 适用界面类型 | 视图层处理 | 输入与交互处理 | 典型例子 |
| :--- | :--- | :--- | :--- | :--- |
| **`FULL_REPLACE`** | 纯导航、按钮、信息展示型界面 | 接管背景与全部界面绘制；被绑定原生控件视觉隐藏，未绑定第三方按钮归入「扩展收纳槽」 | 接管鼠标/键盘/滚轮；点击动作转发至 `NativeWidgetProxy` 或声明式动作路由 | `PauseScreen`（ESC 暂停菜单）、`TitleScreen`（主菜单）、自定义功能总览页 |
| **`HYBRID_CHROME`** | 含原生槽位、输入框、复杂滚动列表的界面 | 重绘背景舞台、外框、页签、按钮与装饰层；**保留原生 `Slot` 物品渲染、鼠标抓取 `carried` 物品、`EditBox` 光标与第三方侧栏避让区** | 先派发自绘壳层按钮，再将槽位点击、Shift 移动、数字键换槽、IME 文本输入透传给原生 `Screen` | `InventoryScreen`、`AbstractContainerScreen`、`OptionsScreen` |
| **`DECORATE_ONLY`** | 深度自定义渲染的第三方 Mod 界面 | 仅在前后景叠加统一边缘装饰、角标或快捷栏，不替换原界面主体 | 仅响应新增悬浮装饰控件的热区，其余事件原样透传 | 第三方自绘技能树/配置屏 |

#### B. 非破坏式控件采集与四级确定性指纹识别

在 `Screen.init()` 尾部通过纯 Java 17 受管 `@EomNode` 钩子（配合 `@Accessor` 接口，零运行时反射）扫描 `Screen` 已注册的 `AbstractWidget` 列表，生成 `NativeWidgetProxy`：

1. **第一级（翻译键指纹，最高优先级）**：若按钮文案为 `TranslatableContents`，提取其稳定键名（如 `menu.returnToGame`、`menu.options`、`menu.disconnect`、`gui.advancements`、`gui.stats`、`fml.menu.mods`），自动映射为标准语义键 `vanilla.<key>`；切换中英文或增减其他 Mod 均不漂移；
2. **第二级（显式语义注册）**：允许其他模块或可选兼容桥经 `epiphy-api` 为自定义控件声明明确语义 ID；
3. **第三级（类归属 + 局部顺序兜底）**：对第三方 Mod 使用纯字面量构造的按钮，在冷路径 `init()` 中按其实现类包名/加载器归属推导 `modId`，生成 `mod.<modId>.widget.<ordinal>`；
4. **第四级（扩展收纳槽兜底）**：任何未被当前 V7 预设显式绑定的原生或第三方按钮，**绝不静默丢弃**，自动收集进预设声明的 `overflow_dock`（可折叠抽屉或收纳栏），统一套用当前主题外观并保留原点击回调、`active` 状态与 `Tooltip`。

#### C. 非破坏式接管与三级回退时序

```mermaid
sequenceDiagram
    participant MC as Minecraft Screen
    participant EOM as EOM FastGate (@EomNode)
    participant Host as Surface2D TakeoverHost
    participant Proxy as NativeWidgetProxy
    participant Orig as 原版 Screen 逻辑

    MC->>EOM: Screen.init() 尾部
    EOM->>Host: 槽位启用 & 非逃生态 -> 采集控件并匹配 V7 预设
    Host->>Proxy: 为所有原生/第三方按钮建立代理与语义键

    loop 每帧渲染 (基于 System.nanoTime 真实挂钟)
        MC->>EOM: Screen.render(guiGraphics, mx, my, partialTick)
        alt 节点熔断 / 紧急逃生键激活 / 无匹配预设
            EOM-->>Orig: 整数槽即时旁路 -> 直接运行原版渲染
        else 接管生效
            EOM->>Host: 执行 Stage 背景 + 预编译布局树渲染
            alt 渲染期抛出异常
                Host->>EOM: 记录故障计数 & 触发 RenderFaultCircuitBreaker
                EOM-->>Orig: 立即退回原版渲染 (当帧不黑屏/不死锁)
            end
        end
    end

    MC->>Host: mouseClicked / keyPressed
    Host->>Proxy: 命中绑定节点 -> 转发原版按钮 onPress() 或执行声明式动作
    Proxy->>Orig: 执行原生游戏行为 (返回游戏/打开设置/第三方Mod功能)
```

三级安全回退防线：
1. **EOM 方法级熔断与运行期撤销**：`init`、`render`、`mouseClicked`、`keyPressed` 归属同一 `faultGroup`，任一环连续异常达阈值即整组旁路退回原版，且可在控制台 EOM 拓扑图内手动一键撤销；
2. **本地试跑倒计时回滚**：玩家启用新导入预设时强制进入 **15 秒试跑确认态**（顶层悬浮不受预设遮挡的独立确认条），若预设布局异常导致无法点击确认，15 秒倒计时结束自动回滚至上一可用预设；
3. **底层紧急逃生键**：硬编码在接管宿主管线最前方的安全组合键（如 `Ctrl + Shift + Backspace`，不接受任何预设拦截或覆盖），按下立即全局暂停接管并还原原生界面。

---

### 2.2 机制二：实景舞台、背景后处理与现代 2D 视觉原语

#### A. 实景舞台策略（Stage Policy）与暂停时钟解耦

- **实景世界直出**：允许跳过原版 `Screen.renderBackground` 的统一灰黑遮罩，直接以实时 3D 世界作为底层画布；
- **渐变衬底与暗角**：支持顶部条带、底部 Dock 衬底、四角或径向 Alpha 暗化渐变，保证边缘文字、键帽与图标在亮/暗场景下均清晰可读；
- **单帧共享降采样背景模糊（Backdrop Blur）**：
  - 基于 `FboCachePool` 维护 1/4 分辨率乒乓缓冲，单帧最多执行一次 2-Pass Dual-Kawase 降采样模糊；
  - 同一画面内所有毛玻璃面板/卡片共享该模糊纹理，按自身屏幕 UV 采样并通过模板或 Alpha 遮罩裁成斜切/圆角外轮廓，避免每张卡片重复模糊拖垮 GPU 带宽；
  - 检测到第三方光影包（Iris / Oculus）修改帧缓冲绑定或 `Fabulous` 管线不兼容时，自动降级为纯色半透明衬底并上报遥测状态；
- **可选打开界面期相机构图过渡**：
  - 声明式配置 `cameraFraming`（目标偏移、轻微缩放、平滑入场/退场时长），严格仅作用于客户端渲染视角层（`ViewportEvent.ComputeCameraAngles` / 局部渲染偏移），**绝不修改 `LocalPlayer` 真实朝向或发送网络包**；
  - 在 `Screen` 关闭、异常回退、玩家受击或逃生键触发时无条件归零复原；
- **真实挂钟驱动（解耦单人暂停）**：
  - 单人模式打开 `PauseScreen` 会冻结世界 Tick 与 `partialTick`；所有界面动效（入场错峰、悬停位移、轨道线缓慢旋转、红点呼吸）一律采用 `System.nanoTime()` 单调时间（单帧 `dt` 上限钳制为 `100 ms`），确保单人暂停时动效依然流畅自然。

#### B. 现代几何与视觉原语扩展（基于 `SmoothVectorRenderer`）

在保留现有 `rect`、`sprite`、`nine_slice`、`item`、`text` 的基础上，扩展通用纯 Java 17 渲染原语：

| 原语类型 | 核心能力 | 典型用途 |
| :--- | :--- | :--- |
| `chamfer_panel` / `trapezoid_card` | 独立四角圆角/斜切角、倾斜平行四边形边、抗锯齿描边、线性渐变填充、可选共享模糊底图采样 | 边角信息卡片、右下角斜切主入口卡、悬浮按钮 |
| `arc_orbit` | 大半径圆弧、双层同心弧、端点光点、刻度线、慢速相位旋转 | 全屏构图引导轨道线、边角仪表感装饰 |
| `vector_icon` | 内置通用精简线性矢量图标集 + 资源包自定义单色图标着色 | 顶部/底部功能栏图标（无需强依赖外部贴图即可开箱生效） |
| `badge` & `keycap` | 红点提示、数字角标（`99+` 自动截断）、动态键帽徽标（自动读取玩家当前 `KeyMapping` 真实按键名） | 未读提示、快捷键直达标识 |
| `avatar_view` | 客户端安全渲染玩家皮肤头像或受控实体缩略预览（带裁剪框） | 玩家状态卡、角色概览槽 |
| `masked_image` | 按任意斜切/圆角/多边形 Alpha 遮罩裁切横幅或背景图 | 不规则横幅入口卡、装饰立绘/场景缩略卡 |

#### C. 性能敏感型背景模糊策略

- 单人暂停态（世界画面静止）下，降采样模糊底图仅在进入界面或窗口尺寸变化时生成一次并持续复用，稳态帧不重复执行模糊 Pass；
- 联机或世界实时运行态下，支持可配置的模糊刷新分频（默认按需或低频更新降采样纹理）与静态缓存，避免每帧重复拷贝全屏颜色缓冲；
- 若当前预设未声明 `backdropBlur: true` 或所有毛玻璃节点均不可见，不分配模糊 FBO，亦不触发主缓冲拷贝。

#### D. 主题令牌系统（`$theme.*`）

将色彩、透明度、描边宽、切角尺寸、字体层级、默认模糊半径与标准缓动曲线收敛为 `$theme.*` 令牌。同一份界面布局预设只需切换主题预设（`surface2d.theme@1`），即可在深色毛玻璃、冷白工业、低对比暗夜等多种风格之间一键切换。

---

### 2.3 机制三：纯 Java 17 预编译响应式布局核与现代交互状态机

#### A. 加载期编译展平（满足宪章 §1.3 热路径低开销要求）

严禁在 `render()` 帧循环中遍历 `Map<String, Any?>`、解析单位字符串或执行正则匹配。所有 `surface2d.theme@1` 与 `surface2d.screen@1` 清单在加载或热重载期一次性经 `ScreenPlanCompiler` 编译为不可变的纯 Java 17 紧凑结构体 `CompiledScreenPlan`：
- 扁平化节点数组（`nodeType[]`、`parentIdx[]`、`anchorBits[]`、`argbColor[]`、`layoutFloatBuf[]`）；
- 仅在窗口尺寸、`guiScale` 或条件显隐结果发生变更时置脏重算布局坐标表；
- 支持 **9 点锚定 + 安全区边距 + `Row / Column / Dock / Stack` 弹性容器 + 响应式断点（`compact / standard / wide`）**；
- 当窗口宽度不足时，Dock/工具栏支持按节点优先级自动折叠溢出项至展开抽屉，避免小窗或高 `guiScale` 下按钮重叠。

#### B. 交互状态机与声明式动作路由

- **完整交互态**：每个可交互节点持有 `idle / hover / pressed / focused / disabled / active` 状态及独立 `TrackInterpolator` 槽位；支持全键盘焦点遍历（`Tab` / 方向键 / `Enter` / `Esc`）与阻尼滚轮；
- **强类型纯数据动作白名单（`ActionSpec`，零脚本代码）**：
  - `native.proxy_click`：触发指定语义键对应的原版或第三方 Mod 按钮；
  - `screen.open` / `screen.back` / `screen.close`：跳转已注册的标准界面或关闭当前界面；
  - `ui.toggle_drawer` / `ui.switch_tab` / `ui.set_local_flag`：切换预设内部抽屉、二级浮层或局部视图页签；
  - `keybind.invoke`：触发指定已注册 `KeyMapping` 的绑定功能（同步显示实时键帽提示）；
  - `v7.trigger`：触发同包内已校验的客户端 V7 视觉/音频模板；
  - `command.dispatch`：向服务端发送受控指令请求（**导入预检高危标记项**，默认需玩家显式信任且在服务端经 `core-bus` 权限阀裁决）。

---

### 2.4 机制四：声明式只读数据绑定与红点供给

1. **`Surface2DDataProvider` SPI（落于 `epiphy-api`）**：
   - 各模块或外部扩展按命名空间向 `Surface2DDataRegistry` 注册只读数据快照提供者，维护单调递增的 `revision: Long`；
   - **内置原版安全源**（由 `epiphy-surface2d` 提供）：`player.name`、`player.uuid`、`player.health`、`player.max_health`、`player.level`、`net.ping_ms`、`world.dim`、`world.day_time`、`client.fps`、`screen.overflow_count`；
   - **外部扩展源**（零横向耦合）：其他 Mod、数据包或 KubeJS（经纯数据通道）可上报自定义业务键值（如 `badge.<key>`、`status.<key>`、`banner.<key>`），引擎层不预置任何具体业务名词；
2. **受限纯数据条件与插值**：
   - 支持 `{key}` / `{key:0.0}` 轻量格式化插值（仅在对应 `revision` 变化时刷新缓存字符串，每帧零拼接）；
   - 条件属性（`visibleWhen`、`enabledWhen`、`badgeWhen`）采用受限静态 AST（仅允许 `==`, `!=`, `>`, `>=`, `<`, `<=`, `&&`, `||`, `!` 与常量/数据键），严禁循环、函数调用或任意代码求值。

---

### 2.5 机制五：V7 声明式契约草案与快捷导出-导入流通体系

#### A. V7 契约草案（纯通用结构示意）

```json
{
  "format": 7,
  "owner": "example_ui_pack",
  "programId": "modern_pause_layout",
  "defaults": {
    "common": { "namespace": "example_ui_pack" }
  },
  "run": [
    {
      "on": "surface2d.theme",
      "op": "define",
      "target": "example_ui_pack:slate_glass",
      "params": {
        "tokens": {
          "panelBg": "#88141A24",
          "panelBorder": "#66D8E4F2",
          "accent": "#FF5BA8D6",
          "textPrimary": "#FFF4F7FA",
          "textMuted": "#B3B8C4D4",
          "chamferPx": 8,
          "blurRadius": 6,
          "hoverMs": "140 ms"
        }
      }
    },
    {
      "on": "surface2d.screen",
      "op": "bind",
      "target": "vanilla.pause",
      "params": {
        "takeoverMode": "full_replace",
        "theme": "example_ui_pack:slate_glass",
        "stage": {
          "hideVanillaDim": true,
          "edgeVignette": { "bottomHeight": "18%", "bottomAlpha": 0.65, "topHeight": "14%", "topAlpha": 0.45 },
          "backdropBlur": { "enabled": true, "fallbackBg": "#CC12161E" },
          "cameraFraming": { "enabled": true, "yawOffsetDeg": 12.0, "zoomDelta": -0.6, "transition": "260 ms" }
        },
        "root": {
          "type": "stack",
          "children": [
            {
              "id": "orbit_decor",
              "type": "arc_orbit",
              "anchor": "bottom_right",
              "radius": "38%",
              "strokeColor": "#44FFFFFF",
              "rotateSpeed": "2 deg/s"
            },
            {
              "id": "profile_card",
              "type": "chamfer_panel",
              "anchor": "top_left",
              "margin": [16, 16],
              "width": 220,
              "height": 56,
              "backdropBlur": true,
              "children": [
                { "type": "avatar_view", "source": "player.self", "size": 40 },
                { "type": "text", "bind": "{player.name}", "color": "$theme.textPrimary" },
                { "type": "text", "bind": "Lv.{player.level}", "color": "$theme.textMuted" }
              ]
            },
            {
              "id": "top_quick_bar",
              "type": "row",
              "anchor": "top_right",
              "margin": [16, 16],
              "gap": 10,
              "children": [
                {
                  "type": "icon_button",
                  "icon": "epiphy:settings",
                  "keycapFromAction": true,
                  "action": { "type": "native.proxy_click", "widget": "vanilla.menu.options" }
                },
                {
                  "type": "icon_button",
                  "icon": "epiphy:close",
                  "action": { "type": "native.proxy_click", "widget": "vanilla.menu.returnToGame" }
                }
              ]
            },
            {
              "id": "bottom_dock",
              "type": "dock",
              "anchor": "bottom_center",
              "margin": [0, 14],
              "gap": 18,
              "children": [
                {
                  "type": "dock_item",
                  "icon": "epiphy:trophy",
                  "labelKey": "gui.advancements",
                  "action": { "type": "native.proxy_click", "widget": "vanilla.gui.advancements" }
                },
                {
                  "type": "dock_item",
                  "icon": "epiphy:book",
                  "labelKey": "gui.stats",
                  "action": { "type": "native.proxy_click", "widget": "vanilla.gui.stats" }
                },
                {
                  "type": "overflow_dock",
                  "icon": "epiphy:grid",
                  "visibleWhen": "screen.overflow_count > 0"
                }
              ]
            },
            {
              "id": "corner_telemetry",
              "type": "text",
              "anchor": "bottom_left",
              "margin": [16, 10],
              "bind": "{net.ping_ms}ms",
              "color": "$theme.textMuted"
            }
          ]
        }
      }
    }
  ]
}
```

#### B. 快捷导出-导入三轨流通与安全预检

| 流通形式 | 格式规范 | 适用场景 | 安全与校验策略 |
| :--- | :--- | :--- | :--- |
| **剪贴板分享码** | `epiphy-v7ui:v1:<base64url(gzip(canonical_json))>`（压缩上限 64 KB，解压硬限 512 KB） | 玩家群、论坛、视频简介一键复制粘贴分享纯布局与主题 | 强制限制解压比防炸弹；`PureDataGuard` 白名单校验；缺失自定义贴图自动回退内置矢量图标 |
| **单文件预设** | `<gameDir>/epiphy-data/ui-presets/<id>.epiphy-ui.json` | 本地长期保存、热切换、控制台预设管理列表 | 路径沙盒校验（严禁越出 `ui-presets/` 与写入 `saves/`）；原子写盘 |
| **资源包 / 数据包随附** | `assets/<ns>/epiphy_ui/*.json` + 同包贴图/字体资源 | 整合包作者与完整美术主题包分发 | 复用原版资源包加载生命周期与 `/reload`；遵循 RAL 1.6 r3 源码与美术权属分离 |

**导入前预检（Import Preflight）必查四项**：
1. 契约结构、节点总数（硬限如 512 节点）、嵌套深度（硬限如 16 层）与量纲单位合法性；
2. 目标 `Screen` 冲突检查（当前是否已有另一启用预设或外部 UI Mod 占用同一目标屏）；
3. 可选依赖与缺失贴图清单（提示哪些按钮将自动隐藏或回退占位图标，绝不静默崩溃）；
4. 高危动作审查（若预设包含 `command.dispatch`，显著高亮列出每条待执行指令，默认锁定禁用，须由玩家手动逐条勾选放行）。

### 2.6 机制六：性能敏感型拦截与最小开销渲染原则

GUI 接管运行在客户端每帧渲染热路径上，必须对 CPU 提交开销、GPU 像素填充率（Overdraw）、显存占用与 GC 分配保持高度敏感。所有拦截与替换实现遵循以下四条硬性设计原则：

1. **未被更改的部分绝不重绘、绝不接入额外管线**：
   - 未匹配任何启用预设的 `Screen`，在入口仅执行一次 `EomFastGate` 整数槽与活跃接管表的空值检查即直接返回原版路径，不创建上下文对象、不碰 FBO；
   - 在 `HYBRID_CHROME` 混合模式或局部样式覆写中，未被预设声明改动的原生控件与区域原样放行给原生渲染器，绝不重复包装或二次重绘；
   - 严禁把静态内容当动态内容每帧重画：将界面树按变更频率拆分为 **静态保留层（Static Retained Layer）** 与 **动态交互层（Dynamic Active Layer）**——静态背景、固定卡片框架、未变更文字与矢量装饰经 `FboCachePool` 离线烘焙为单张缓存纹理，稳态帧仅以单次四边形纹理贴图输出；仅当窗口缩放、主题切换或对应数据 `revision` 变动时重绘脏区域；动态交互层只提交当前处于动画、悬停态或实时跳数中的极少数节点。
2. **已拦截的部分绝不占用渲染空间与像素填充率（真短路剔除）**：
   - **禁止“移出屏幕外”或“拿新面板覆盖遮挡”式伪隐藏**：此类做法仍会触发原版控件的顶点构建、字体绘制、Alpha 混合与全屏 Overdraw；
   - **背景遮罩真短路**：预设启用 `hideVanillaDim` 时，经受管 Mixin 在 `Screen.renderBackground` 入口直接短路跳过原版全屏渐变遮罩提交，直接省去整屏一次全覆盖片元填充；
   - **被接管原生控件真短路**：被 `NativeWidgetProxy` 接管的原版 `AbstractWidget` 在 `renderables` 循环中被直接跳过 `widget.render(...)`，不再生成任何顶点、DrawCall 或文本批次，将原本属于原版控件的渲染与显存预算完整腾出给现代 UI；
   - **不可见与屏外子树早剪枝**：对 `visibleWhen == false`、`alpha <= 0.001` 或包围盒落于裁剪视口外的节点整枝跳过，不计算动效轨道、不刷新文本缓存、不提交顶点。
3. **已修改部分采用最高效的原生合批路径**：
   - 同 `RenderType` 的矢量几何（斜切卡片、描边、圆弧、角标）统一合并进入单次 `BufferBuilder` 批次提交，减少 `ShaderInstance` 切换与状态冲洗；
   - 文本统一复用 `NativeTextBatchEngine` 分桶合批，并按数据 `revision` 缓存已排版字形序列；
   - 离开被接管界面或经过短 TTL 闲置后立即释放该界面专属的静态层 FBO 与降采样模糊 FBO，避免长驻显存浪费。
4. **可量化遥测与回退降级闭环**：
   - 复用 `EpiphyRenderPerfReporter` 记录关键实测指标（绑定运行环境五元组）：`ui_takeover_skipped_vanilla_widgets`（真短路跳过的原版控件数）、`ui_takeover_static_cache_hit_ratio`（静态保留层缓存命中率）、`ui_takeover_blur_us`、`ui_takeover_draw_calls` 与 `ui_takeover_frame_cpu_us`；
   - 若单帧接管提交耗时持续超出可配置软阈值，自动关闭高填充率特性（依次降级模糊 ➔ 装饰轨道动画 ➔ 回退静态纯色衬底），在最小性能损失下维持稳定帧率与清晰观感。

---

## 3. 已排查的九类关键工程风险与应对方案

在进入编码前，预先锁定以下九类容易导致返工、掉帧或崩溃的真实工程隐患及对应化解策略：

| 编号 | 风险与隐患描述 | 工程应对方案 | 归属阶段 |
| :--- | :--- | :--- | :--- |
| **R1** | 原版 `Button` 无固定 ID，按钮顺序随 Mod 变化、文字随语言变化，导致预设绑定错位 | 采用「翻译键 ➔ 显式注册 ➔ 类归属+序数 ➔ `overflow_dock` 收纳」四级确定性指纹识别 | G1 |
| **R2** | 容器界面（背包/箱子）与含 `EditBox` 界面直接全量吞噬事件，导致无法拖拽物品、中文输入法候选框错位或 JEI/EMI 侧栏被盖住 | 拆分 `FULL_REPLACE` / `HYBRID_CHROME` / `DECORATE_ONLY` 三档模式；容器与输入框类强制走混合透传并暴露侧栏避让区 | G1 / G4 |
| **R3** | 单人模式打开 `PauseScreen` 冻结世界 Tick 与 `partialTick`，动效卡死或相机偏移污染玩家真实视角 | UI 动效全部基于 `System.nanoTime()` 真实单调挂钟；相机过渡仅修改客户端渲染视角矩阵且异常/关闭/受击必复原 | G2 |
| **R4** | 多张毛玻璃卡片分别跑背景模糊导致 GPU 带宽骤增，或在 Iris/Oculus 光影与 Fabulous 模式下黑屏 | 单帧全局仅生成一张 1/4 分辨率 2-Pass Dual-Kawase 共享模糊底图（单人暂停态仅生成一次复用，联机可分频）；冲突管线自动回退纯色渐变衬底 | G2 |
| **R5** | 每帧解析 Map、拼接数据绑定字符串或反射读取 MC 字段，导致高 GC 与掉帧（违反宪章 §1.3） | 加载期编译展平为纯 Java 17 紧凑数组 `CompiledScreenPlan`；脏标记重算布局；数据按 `revision` 惰性刷新缓存；零运行时反射（全用 `@Accessor`） | G1 / G3 |
| **R6** | 4K、带鱼屏（21:9/32:9）、小窗（854×480）及不同 `guiScale` 下现代边缘布局重叠越界 | 9 点锚定 + 安全区 + `compact/standard/wide` 响应式断点 + Dock 低优先级项自动折叠进溢出抽屉 | G3 |
| **R7** | 社区分享的损坏/恶意预设遮挡退出按钮、携带压缩炸弹或诱导执行高危服务端指令 | 解压比与载荷硬限 + `PureDataGuard` 强白名单 + 15 秒本地试跑未确认自动回滚 + 高危指令默认锁定 + 底层硬编码紧急逃生键 | G0 / G1 / G5 |
| **R8** | 与 FancyMenu、ModernUI 等其他界面改造 Mod 同时接管同一 `Screen` 产生重影冲突 | EOM 命名接管点 + `ForeignMixinAuditor` 外部冲突探测 + `PREFER_EPIPHY / YIELD_TO_FOREIGN / PER_SCREEN_OVERRIDE` 可配退避策略 | G1 / G4 |
| **R9** | 伪隐藏原版背景与按钮导致整屏重复 Overdraw，或把静态界面每帧全量重绘造成无谓 CPU/GPU 浪费 | 执行真短路剔除（跳过原版 `renderBackground` 与已接管控件 `widget.render`）；未改部分不重绘；已改部分拆分「静态保留层 FBO 缓存 + 动态交互层合批」，离屏资源用毕即释放 | G1 / G2 / G3 |

---

## 4. 模块归属与架构边界约束

| 模块 | 新增/扩展内容 | 必须坚守的架构红线 |
| :--- | :--- | :--- |
| `epiphy-api` | `V7Capability.SURFACE2D_THEME` / `SURFACE2D_SCREEN`、纯数据布局/主题/动作 IR、`Surface2DDataProvider` SPI、受限条件 AST、分享码编解码与 `V7CanonicalExporter` 扩展 | 零 Minecraft/Forge/GL 依赖；无运行时渲染或文件 I/O 实现 |
| `epiphy-object-model` | 复用 `@V7Envelope` / `@EomNode` / `faultGroup` / `EomFastGate`；按需补齐按接管域一键查询与批量旁路开关辅助方法 | 保持纯 Java 17 零前置库，零 Kotlin 与游戏类依赖 |
| `epiphy-core` | `<gameDir>/epiphy-data/ui-presets/` 目录沙盒与原子存储接入 | 不承接 2D 渲染或 UI 控件逻辑；严守零反射白名单 |
| `epiphy-surface2d` | 纯 Java 17 EOM 接管 Mixin 与 `@Accessor`、`NativeWidgetProxy`、三档接管宿主、共享降采样模糊与实景舞台、`SmoothVectorRenderer` 几何扩展、纯 Java 17 `ScreenPlanCompiler` 与响应式布局核、动作路由器、试跑回滚沙盒与 Studio GUI 画布 | 零横向依赖 `bus` / `fx3d` / `audio` / `worldops`；严格双端隔离（服务端字节码零客户端类引用）；热路径零反射、零每帧重分配 |
| `epiphy-bus` | 审核预设中 `command.dispatch` 请求（遵循 `NativePermissionValve`）并支持经控制总线运行期撤销特定接管节点 | 客户端输入不可信，所有服务端意图必须经服务端真实身份核验 |

---

## 5. 分阶段详细实现推进表（Stage G0 — G6）

> **推进原则**：每阶段都必须产出可独立验证的工程闭环与自动化测试门禁；上一阶段未达成全部退出条件（Exit Criteria）前，不跳过进入下一阶段。

### Stage G0 — 契约骨架、纯数据 IR 与安全基线（状态：`PENDING`）
- **核心目标**：在不触碰任何原版 `Screen` Mixin 的前提下，先在 `:epiphy-api` 与 `:epiphy-core` 落稳强类型协议与安全边界。
- **具体交付物**：
  1. 在 `epiphy-api` 注册 `V7Capability.SURFACE2D_THEME`（`surface2d.theme`）与 `V7Capability.SURFACE2D_SCREEN`（`surface2d.screen`）及其 `V7OperationMatrix` 规则；
  2. 定义纯数据模型：`UiThemeSpec`、`UiScreenBindingSpec`、`UiTakeoverMode`、`UiStagePolicy`、`UiNodeSpec`（含布局、视觉、交互与动作）、`UiActionSpec`、`UiConditionExpr`（受限无副作用静态 AST）；
  3. 定义 `Surface2DDataProvider` 与 `Surface2DDataRegistry` SPI；
  4. 实现 `UiPresetShareCodec`（`epiphy-v7ui:v1:...` 压缩编解码 + 解压体积硬限 + `PureDataGuard` 强校验）；
  5. 在 `EpiphyDataManager` 划定 `<gameDir>/epiphy-data/ui-presets/` 安全沙盒目录。
- **退出门禁（Exit Criteria）**：
  - `:epiphy-api:test` 覆盖合法清单解析、超深嵌套/超额节点/解压炸弹拦截、受限条件求值与分享码往返等价；
  - `EngineeringCharterGuardTest` 确认 `:epiphy-api` 零 MC/GL 符号泄漏。

### Stage G1 — EOM 受管接管核与 `PauseScreen` 标杆闭环（状态：`PENDING`）
- **核心目标**：打通 EOM 安全接管、四级控件指纹采集、第三方按钮收纳与三级回退，以原版 ESC 暂停菜单（`PauseScreen`）完成首个真机可运行闭环。
- **具体交付物**：
  1. 在 `epiphy-surface2d` 编写纯 Java 17 `@V7Envelope` + `@EomNode` 受管接管 Mixin（`ScreenTakeoverV7Mixin.java`）及纯 `@Accessor` 接口（获取 `Screen.renderables` / `children`，零反射）；
  2. 实现 `NativeWidgetHarvester`（四级确定性指纹识别）与 `NativeWidgetProxy`；
  3. 实现 `ScreenTakeoverHost`（状态管理、EOM `faultGroup` 熔断联动、`RenderFaultCircuitBreaker` 接入、硬编码底层紧急逃生键 `Ctrl + Shift + Backspace`）；
  4. 注册 `surface2d.theme@1` 与 `surface2d.screen@1` 原生 V7 执行器，完成 `PauseScreen` 基础接管演示与溢出按钮收纳抽屉。
- **退出门禁（Exit Criteria）**：
  - 故障注入测试：向接管渲染器注入必抛异常，验证单帧自动熔断并完整恢复原版 `PauseScreen`；
  - 真短路剔除验证：验证启用 `hideVanillaDim` 与控件接管后，被拦截的原版 `renderBackground` 与已代理控件 `widget.render(...)` 调用次数均为 `0`，未接管 `Screen` 零额外对象分配；
  - 第三方注入回归：向 `PauseScreen` 注入未声明的模拟 Mod 按钮，验证其自动出现在 `overflow_dock` 且点击触发原回调；
  - 控制台 EOM 拓扑图正确展示接管节点、槽位状态与运行期热开关；
  - `BytecodeSafetyGuardTest` 验证双端隔离与零新增反射。

### Stage G2 — 实景舞台、局部背景模糊与现代矢量原语（状态：`PENDING`）
- **核心目标**：将 2D 视觉表达升级至现代游戏 UI 水准，支持实景背景、单帧共享毛玻璃模糊、非矩形几何构图与主题令牌。
- **具体交付物**：
  1. 实景舞台管线：可配置隐藏原版灰幕、边缘/径向渐变暗角、单帧共享 1/4 分辨率 Dual-Kawase 局部模糊（附光影包/Fabulous 自动降级与开关）；
  2. 扩展 `SmoothVectorRenderer`（纯 Java 17）：斜切多边形/梯形卡片、大半径矢量圆弧/轨道装饰线、矢量图标库（内置基础通用线性图标集）、角标（红点/计数/动态键帽）与不规则区域遮罩图片；
  3. 落地 `$theme.*` 令牌解析与热替换；
  4. 实现可选客户端渲染层相机构图平滑过渡（严格零玩家实体状态修改，关闭/异常/受击必复原）与 `System.nanoTime()` 单调时钟解耦。
- **退出门禁（Exit Criteria）**：
  - 多分辨率（1080p / 2K / 超宽屏）与 `guiScale` 切换下视觉边缘清晰、无 FBO/Blend 泄漏；
  - 单人暂停态验证模糊底图仅生成 1 次且稳态帧不重复模糊；关闭界面后离屏 FBO 按期释放；
  - 光影包开启时自动降级不黑屏、不污染场景深度；
  - 单人模式暂停界面下入场/轨道/悬停动效正常推进。

### Stage G3 — 预编译响应式布局核、只读数据绑定与现代交互状态机（状态：`PENDING`）
- **核心目标**：以零热路径分配的纯 Java 17 预编译布局引擎驱动完整现代交互体验。
- **具体交付物**：
  1. 实现 `ScreenPlanCompiler`（加载期展平 `CompiledScreenPlan`）与 `ResponsiveLayoutSolver`（9 点锚定、安全区、`Row/Column/Dock/Stack`、`compact/standard/wide` 断点与溢出自动折叠）；
  2. 接入内置原版只读数据源（玩家名/头像/等级/血量、延迟、维度/时间、FPS、溢出按钮计数）与扩展 `Surface2DDataProvider` 订阅、`revision` 惰性文本缓存与受限条件求值；
  3. 实现交互状态机（`idle/hover/pressed/focused/disabled/active` 缓动、`TrackInterpolator` 错峰进出场、二级抽屉与页签切换、全键盘焦点遍历、平滑阻尼滚轮、实时同步 `KeyMapping` 的快捷键直达与键帽显示）。
- **退出门禁（Exit Criteria）**：
  - 纯 JVM 基准与单测验证：窗口尺寸不变时每帧跳过布局重算、数据无变化时跳过字符串重拼、稳态帧静态保留层 FBO 缓存命中且不可见子树零顶点提交；
  - 窗口动态缩放至 854×480 及 3440×1440 时零控件越界重叠；
  - 遥测报告准确输出 `ui_takeover_skipped_vanilla_widgets`、`ui_takeover_static_cache_hit_ratio`、`ui_takeover_draw_calls` 与 CPU 耗时分位数；
  - 修改原版或 Mod 快捷键后，界面键帽与直达按键同步生效。

### Stage G4 — 全域主流 GUI 扩展与跨 Mod 共存硬化（状态：`PENDING`）
- **核心目标**：将接管能力从 `PauseScreen` 安全推广至主菜单、设置、背包与标准容器，并妥善处理第三方 UI Mod 共存。
- **具体交付物**：
  1. 完善 `FULL_REPLACE` 对 `TitleScreen`（主菜单）与自定义功能中枢屏的支持；
  2. 落地 `HYBRID_CHROME` 模式：支持 `InventoryScreen`、`AbstractContainerScreen` 与 `OptionsScreen`（保留原生槽位拖拽、`carried` 物品、`EditBox` 输入法候选框与 JEI/EMI 侧栏避让区）；
  3. 接入 `ForeignMixinAuditor` 同类冲突探测与共存退避策略（`PREFER_EPIPHY` / `YIELD_TO_FOREIGN` / `PER_SCREEN_OVERRIDE`）；
  4. 提供一套纯数据 V7 官方示范预设包（作为可选外部示例资产，零代码硬编码）。
- **退出门禁（Exit Criteria）**：
  - 背包与标准箱子容器在 `HYBRID_CHROME` 模式下，全部原版物品操作（拖放、拆分、Shift 移动、数字键换槽、搜索框输入）与 JEI/EMI 侧栏共存正常；
  - 检测到冲突外部 UI Mod 且配置为礼让模式时，自动旁路并记录明确日志；
  - `EngineeringCharterGuardTest` 反倒灌守卫确认通用源码零业务/示例词泄漏。

### Stage G5 — V7 快捷导出-导入、安全预检与试跑回滚沙盒（状态：`PENDING`）
- **核心目标**：让玩家与整合包作者能够安全、零门槛地导出、分享、导入与热切换界面预设。
- **具体交付物**：
  1. 在 `EpiphyControlPanelScreen` 新增「界面预设中心」分页：列出已加载预设、支持按 `Screen` 粒度单独开关、叠层优先级排序与主题独立混搭；
  2. 打通三轨导入导出：剪贴板一键复制/粘贴分享码（`epiphy-v7ui:v1:...`）、`epiphy-data/ui-presets/*.epiphy-ui.json` 文件管理、资源包 `assets/<ns>/epiphy_ui/` 自动热加载；
  3. 落地「导入前四项安全预检弹窗」与「15 秒本地试跑确认倒计时（超时未确认自动回滚）」；
  4. 扩展 `V7CanonicalExporter`，支持将运行中预设差分规范化反向导出为干净可读的 V7 JSON。
- **退出门禁（Exit Criteria）**：
  - 自动化往返测试：`预设 IR ➔ V7CanonicalExporter ➔ 分享码 ➔ 导入校验 ➔ 编译 IR` 语义完全等价；
  - 恶意输入回归：畸形 JSON、超额解压比、越权目录、未授权 `command.dispatch` 均被正确拦截或锁定；
  - 试跑倒计时未确认时自动恢复上一可用界面，无状态残留。

### Stage G6 — Studio 所见即所得可视化 GUI 编辑器（状态：`PENDING`）
- **核心目标**：免除手写 JSON 的配置门槛，让创作者在游戏内实时画布上直观搭出并导出整套现代界面预设。
- **具体交付物**：
  1. 复用既有 Studio 控制台框架扩展「GUI 界面编排画布」模式：支持实时预览目标 `Screen` 舞台、鼠标直接拖拽节点与 9 点锚点吸附、实时调节斜切/圆角/颜色令牌/模糊度与动效时长；
  2. 提供「可视化绑定面板」：直接从当前 `Screen` 采集到的 `NativeWidgetProxy` 列表与 `Surface2DDataRegistry` 键列表中点选绑定动作与数据，无需手敲语义键名；
  3. 支持一键导出为剪贴板分享码、单文件 `.epiphy-ui.json` 或整合包资源包目录结构；
  4. 补齐中英双语（`en_us.json` / `zh_cn.json`）编辑器本地化文案与创作者文档。
- **退出门禁（Exit Criteria）**：
  - 零手写 JSON 即可在游戏内完成一套现代暂停菜单的排版、样式定制、动作绑定并一键分享至另一客户端无损复现；
  - 全仓所有子工程 `clean check build`、双语零死键门禁、反射白名单与全量 ABI 链接守卫全部通过。

---

## 6. 已知边界与显式不目标（Known Limitations & Non-Goals）

1. **不对深度自绘第三方 Mod 界面承诺自动换肤**：遵循原版 `Screen` / `AbstractWidget` / `AbstractContainerScreen` 体系的界面可稳定采集与接管；完全绕过原版控件树、在 `render()` 中直接手绘 OpenGL/ImGui 交互热区的第三方界面默认透传，仅在显式编写适配规则时介入。
2. **光影管线下局部背景模糊的自动降级**：若第三方光影修改主帧缓冲绑定顺序导致背景抓取不安全，自动回退至半透明渐变衬底，优先保证场景渲染正确性与帧率稳定。
3. **预设层严禁内嵌可执行脚本或浏览器内核**：V7 界面预设始终保持纯数据声明，不引入内置 JS/Lua 解释器或 CEF/HTML 渲染引擎，以保障社区分享码的安全边界、低内存占用与可预测帧耗时。
4. **严格界定预设产出物与随附私人美术的授权及商业边界**：本模块仅提供通用渲染原语与纯数据规范；本项目已明示启用 **RAL v1.6（r7）与独立生态附加条款 [`RAL-ECO-MC v1.0`](../LICENSE-ECO-MC.md)**（`RAL-1.6 WITH RAL-ECO-MC-1.0`，依据向下传染与生效许可条件及主协议第 6.6 条实质重于形式原则），基于本项目的 V7 界面预设产出物适用开源并明确禁止直接盈利；若涉及私人美术资源，同样适用 [`CONTRIBUTING.md`](../CONTRIBUTING.md) §6.2 两档授权条款，严禁「预设免费、配套贴图付费」等解耦拆包收费、严禁公开有偿定制或要求捐赠后获取、严禁加密或绑定私人改版代码（单纯非商业成果展示不算宣传私人定制；与 Epiphy 无实质依赖的独立作品不受禁止捆绑美术收费约束）；若未获授权沿用其他商业游戏、项目、字体或音乐的受保护具体表达（正常美术风格借鉴及原开发方公开 EULA 明确允许二创 / Mod 盈利的情形除外），禁止任何付费定制并须署名「同人二创项目」。
5. **玩家主权不可被预设覆盖**：任何整合包或服务端预设均不得禁用玩家的底层紧急逃生快捷键、15 秒试跑回滚保护或本地性能降级开关（模糊/相机过渡开关）。
