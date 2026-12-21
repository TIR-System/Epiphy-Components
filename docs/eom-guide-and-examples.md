# Epiphyllum oxypetalum [昙]（Epiphy Object Model / EOM）使用指南与受管 Mixin 示范手册

> **定位**：本文档专门介绍 **Epiphyllum oxypetalum [昙]**（工程全称 **`Epiphy Object Model`**，简称 **`EOM`**）的三层结构设计、面向 Java Mixin 的专用包装语法（**`@V7Envelope` 顶层程序信封 + `static @Mixin` 宿主载体 + 方法级 `@EomNode` 织入节点**）、与标准 V7 协议（`object_model@1`）及冷路径对象模型（预设重定向、注入点重定义、多继承展平、类间关系图与非线性 DAG 汇合）的协同关系，以及完整用法示范。  
> **关联文档**：[主 README](../README.md) · [五层控制总线架构规范](control-bus-architecture-proposal.md) · [AI 协作宪章](../AGENTS.md)  
> **许可证声明 (License)**：本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)。

---

## 0. 首屏速查：`EomIntrusiveness` 仲裁顺序与回退返回值契约

### 0.1 侵入度分级与互斥仲裁胜负规则（谁能覆盖谁？）

阶段 A 仅对存在互斥关系的节点（同 `exclusiveSlot`、`conflictsWith` 或 `replacesUnits`）裁决去留，结果与注册顺序无关，依次按以下四级决胜：

1. **主权等级（高者胜）**：`HOST_BASELINE (5)` > `OPT_IN (4)` > `TARGETED (3)` > `PEER (2)` > `GLOBAL (1)`；
2. **侵入度温和度（`rank` 小者胜）**：同主权下，温和观察/追加优先于覆盖改写（**例外**：若一方显式声明 `replacesUnits` 包含对方，则跳过本级，直接进入第 3 级）；
3. **仲裁权重（`arbitrationPriority` 高者胜）**；
4. **决胜兜底**：默认按 `unitId` 字典序确定性决胜并记录 `[EOM][TIE-BREAK]`（或按 `FAIL_ON_TIE` 显式抛错）。

**阶段 A 如何处理冲突**。支配方向决定谁优先，互斥关系决定谁不能共存。即便只有 C 的护盾能阻止 A，选中 A 后也必须排除 C。不同所有者间的单向护盾、显式冲突、替换和独占槽都遵循这一规则。

1. 优先接纳没有入边的节点，排除与它互斥的所有节点，移除这些节点的支配边。落选者的护盾随之失效。
2. 若剩余节点都有入边，对**当前剩余图**做 Tarjan 强连通分量分解。仅从无外部入边的分量中按主权、仲裁权重、温和度和 `unitId` 选出破环者。移除节点后重新从第一步判断。
3. 例如 A → B → C → A 中若 A 破环胜出，B 被 A 支配，C 与 A 互斥。C 的淘汰原因是 `LOST_SHIELD_CYCLE`。仅剩 A 和 C 参与时，C 的单向护盾优先，A 落选。

每次破环都记录 `[EOM][CYCLE-BREAK]` 与当前分量大小。调用方可通过 `CompiledDispatchPlan.arbitrationTrace()` 读取不可变的 `List<EomArbitrationRecord>` 白盒决策链（包含 `unitId`、`sovereignty`、`outcome`、`reasonCode`、`dominatedByUnitId`、`cycleBroken` 与 `detail`）。

| `EomIntrusiveness` | `rank` | 典型适用场景 | 同主权普通冲突胜负 | 常见配套提醒 |
| :--- | :---: | :--- | :--- | :--- |
| **`OBSERVE`** | `1` | 只读监听、埋点、缓存失效（`@Inject` 无副作用） | 最温和，普通互斥中优先保留 | 无额外限制 |
| **`APPEND`** *(默认)* | `2` | 尾部图层追加、扩展逻辑拼入（`@Inject`） | 仅次于 `OBSERVE` | 无额外限制 |
| **`WRAP`** | `3` | 包裹原调用、局部缓冲借还、条件放行（`@WrapMethod` / `@WrapOperation` / `@WrapWithCondition`） | 优先于 `REPLACE` / `REWIRE` | 建议明确 `sealedSlots` |
| **`REPLACE`** | `4` | 替代原版分支或模型渲染（`@Inject(cancellable = true)`） | 低于 `OBSERVE / APPEND / WRAP`（显式 `replacesUnits` 除外） | `COMPOSABLE` 下未配 `sealedSlots` 时编译期输出 `WARNING` |
| **`REWIRE`** | `5` | 重定向/改写上游管线流向 | 侵入性最高，同主权普通冲突中默认最先让步 | 同上；建议显式声明 `replacesUnits` 与 `sealedSlots` |

### 0.2 各类 Mixin 注解的旁路与熔断回退契约（精确返回值）

| 注解类型 | 槽位关闭（落选 / 撤销 / 已熔断）时的首部旁路行为 | 抛未捕获异常：`SWALLOW_AND_FALLBACK` *(默认)* | 抛未捕获异常：`RECORD_AND_RETHROW` | 签名与织入前提 |
| :--- | :--- | :--- | :--- | :--- |
| **`@Inject(..., CallbackInfo)`** | 直接 `return;`（跳过注入体） | 计数并 `return;` | 计数并原样 `throw` | `void` 返回值；`cancellable = true` 时编译期提示评估 `RECORD_AND_RETHROW` |
| **`@Inject(..., CallbackInfoReturnable<R>)`** | 直接 `return;`（不修改原版返回值） | 计数并 `return;` | 计数并原样 `throw` | `void` 返回值 |
| **`@WrapWithCondition`** | 直接返回 **`true`**（放行原方法调用） | 计数并返回 **`true`** | 计数并原样 `throw` | 返回类型必须为 `boolean` |
| **`@ModifyVariable` / `@ModifyArg` / `@ModifyReturnValue` / `@ModifyExpressionValue`** | 原样返回 **首个输入参数 `arg[0]`** | 计数并原样返回 **`arg[0]`** | 计数并原样 `throw` | **首参擦除类型必须等于返回类型**；否则编译期 `WARNING` 且织入期跳过并输出 `[EOM][WARN]` |
| **`@WrapMethod` / `@WrapOperation`** | 封装前 `opParamIdx` 个入参并直通调用 **`original.call(...)`** | 仅首部旁路，**不包裹全方法 `try/catch`**（避免误杀原版自身异常） | 同左 | 方法参数含 `Operation<R>` |
| **`@Accessor` / `@Invoker`** | 不织入，保持原样 | 无 | 无 | 无需标注 `@EomNode` |

> **致命错误不吞没**：无论采用何种 `faultPolicy`，`VirtualMachineError` 与 `LinkageError` 在 `EomFastGate.onMethodFault` 中一律原样重抛。

---

### 引擎交接与撤销

默认引擎在冷路径生成不可变发布快照，包含准入顺序、未准入标记以及全局展平后的注入与预设重定向。把已编译引擎切为主引擎，与先切换再注册同样的单元，应得到相同结果。热路径的槽位判断只读取一次快照并检查数组。

- `bindEngine` 保留原引擎作后备。`unbindEngine` 回退时恢复后备引擎自己的故障计数。新主引擎不会继承前任的熔断。手动旁路属于槽位，切换引擎不会取消它。
- `setPrimaryEngine` 进行独占交接。先让候选引擎接收缺少的描述符，编译成功后才转交发布权。失败时原引擎仍可继续注册、撤销。重复发现已有描述符不会清除其撤销记录。
- `GovernedControlBus.allowOwner` 允许所有者重新申请。原任务、窗口、被撤销单元不会自动恢复。预设作者需显式重新提交希望启用的程序。
- 独立 SPI 实现需通过 `exportAllPlans()` 提供完整计划，并自行保证批量注册失败时回滚。交接时从计划中已准入单元的原始声明重新生成全局快照。多个独立查询可能跨越一次发布，调用方不可把它们当作同一事务读取。


## 1. 核心分层思想：为什么采用「信封 ➔ 宿主 ➔ 方法节点」三层结构？

一个完整的模组功能（例如 3D 物品叠加渲染）通常不会只修改单个方法——它往往需要同时介入 `ModelManager` 的烘焙阶段、`ItemRenderer` 的局部缓冲借还，以及渲染尾部的自定义图层追加。如果把槽位、侵入度与故障阈值粗粒度地挂在外层类上，会导致不同宿主和不同方法的槽位无法分别声明、前后置关系互相锁死，且单个边缘方法报错会连坐关停整套功能。

因此，EOM 严格对齐标准 V7 清单的层次，将专用语法划分为**各司其职的三层**，同时保证被包裹的 Mixin 代码与官方 SpongePowered Mixin + MixinExtras 写法完全一致：

1. **第一层 — 程序级顶层信封（`@V7Envelope`）**：
   - 标注在顶层 `final` 封装类上，仅承载程序级元信息：`format = 7`、`owner`、`programId`，以及供内部节点缺省继承的 `defaultScope`（默认 `EomScope.COMPOSABLE`）、`defaultFaultTripThreshold`、`defaultOnFault`、`defaultOnMissingDep` 与 `side`；
   - **重要约束（Mixin 包边界与 nestmate 限制）**：由于 `@V7Envelope` 封装类位于 `.mixins.json` 声明的 `mixinPackage` 内且与目标类并非同一 JVM nest，合并进目标类的字节码一旦引用外层类非常量字段或静态辅助方法，Sponge `MixinProcessor` 会抛出 `IllegalClassLoadError`。因此外层信封除私有无参构造器、编译期常量（`static final` 基本类型/`String`）及内部 `static @Mixin` 类外，不得声明非常量字段或静态辅助方法（违规将在 `javac` 编译期被 `EomMixinAnnotationProcessor` 直接拦截）；跨内部 `@Mixin` 共享的运行时状态应置于 `mixinPackage` 之外的普通宿主状态类，或利用 MixinExtras `@Share` 传递。
2. **第二层 — 目标宿主定位层（`static @Mixin` 内部类）**：
   - 一个 `@V7Envelope` 内可封装任意多个 `static @Mixin(Target.class)` 内部类；
   - 内部类由 `EomMixinPluginBase.getMixins()` 根据包路径与当前运行端（Client / Dedicated Server）自动发现并注入加载，**仅含受管信封的模块可在外部 `.mixins.json` 保留空的 `"mixins": [], "client": []` 引导壳**；若功能模块同时携带未包裹在 `@V7Envelope` 内的纯顶层 `@Accessor` / `@Invoker` 接口（如 `:epiphy-audio` 的声道访问器），这些纯接口不会由 `getMixins()` 自动发现，须继续显式列于 `.mixins.json` 的 `"client"` / `"mixins"` 数组中。
3. **第三层 — 方法级织入节点（`@EomNode`）**：
   - 下沉标注在每一个具体的注入方法（`@Inject`、`@WrapMethod`、`@WrapOperation`、`@WrapWithCondition`、`@ModifyVariable` 等）上，合成独立全局标识 `<owner>:<programId>/<nodeId>`；
   - 每个 `@EomNode` 独立声明**本次织入**的 `targetPoint`、`scope`、`sealedSlots` / `isolatedSlots`、`intrusiveness`、`exclusiveSlot`、`before / after / mergeGroup`、`onFault`（`SWALLOW_AND_FALLBACK` 或 `RECORD_AND_RETHROW`），以及冷路径多继承（`coldParents`、`coldFields`）、预设重定向（`presetRedirects`）、注入点重定义（`injectionRedirects`）和类间关系补丁（`relationPatches`）；
   - 对于必须共进退的成对钩子（如 `HEAD` 与 `RETURN`），可通过可选的 `faultGroup = "..."` 显式绑定同一开关槽；组内任一成员熔断或撤销后，仅当组内全部成员均处于激活态时该共享槽才允许开启，不会因另一成员所属目标点重编译而错误重开。

---

## 2. 编译与运行全链路机制

```mermaid
flowchart LR
    SRC["单文件 @V7Envelope 封装类<br/>├── static @Mixin 宿主 A (方法级 @EomNode)<br/>└── static @Mixin 宿主 B (方法级 @EomNode)"]
    AP["javac 编译期<br/>EomMixinAnnotationProcessor<br/>校验 @EomNode、禁 @Overwrite/@Redirect 与外层非常量成员<br/>产出 META-INF/epiphy/eom-nodes/*"]
    DISC["类转换准备期 (EomMixinPluginBase)<br/>getMixins() 按 Side 自动发现内部 @Mixin<br/>阶段 A 按归属五档仲裁 + 阶段 B Kahn DAG 预编译"]
    WEAVE["织入后期 (postApply · EomMixinBytecodeWeaver)<br/>按 @EomNode / @MixinRenamed 精确匹配各合并方法<br/>织入独立 slotId 门禁与逐节点 faultPolicy 处理"]
    BUS["可选控制总线与预设中心联动 (ControlBusSpi.eomBridge)<br/>无 core/bus 时独立运行；在场时支持按 owner 热撤销、<br/>PresetRegistry 冷重定向与决策树导出"]

    SRC --> AP --> DISC --> WEAVE --> BUS
```

---

## 3. 与 V7 同构的四级生效域（默认 `COMPOSABLE`）

| 作用域 (`EomScope`) | 默认行为与隔离边界 | 必填约束与审计行为 |
| :--- | :--- | :--- |
| **`COMPOSABLE`** *(默认)* | 允许外部受管节点向内叠加组合、键合多继承或改写冷模型关系，同时可通过 `sealedSlots` 锁定局部不可变槽位 | 若同时使用 `REPLACE` 或 `REWIRE` 侵入度却未声明 `sealedSlots`，编译期输出 `WARNING` 提示 |
| **`ISOLATED`** | 仅在声明模块自身的最小隔离槽位生效，拒绝低/同主权的外部模块触碰保护槽位 | **对应 `@EomNode` 必须在 `isolatedSlots` 显式列出非空最小保护槽位**，漏填在编译期直接报错；外部非宿主模块不会压过真实宿主（`HOST_BASELINE`） |
| **`SCOPED`** | 同级显式协同：① 声明 `exportTag` 供宿主通过 `optInTags` 主动拉取；② 通过 `targetModules` 定向推送 | 若既未被任何在场节点主动拉取，也未匹配在场目标模块，阶段 A 自动将该方法节点置为非活跃 |
| **`GLOBAL`** | 对受管范围内非 `ISOLATED` / 非 `sealed` 的兼容目标生效 | 无需手动在配置界面开启，常规业务不推荐使用；采纳时自动记录 `[EOM][WARN]` 审计条目，主权低于 `HOST_BASELINE / OPT_IN / TARGETED / PEER` |

---

## 4. 标准用法示范（由浅入深）

### 示范 1：同一信封涵盖多个宿主类与多个不同性质的注入方法

仓库真实落点参考：[Fx3DItemRenderMixins.java](../epiphy-fx3d/src/main/java/dev/epiphy/fx3d/mixin/client/Fx3DItemRenderMixins.java)。

#### 第一步：配置极简引导桩（无需手填内部 Mixin 类名）
`MyModMixinPlugin.java` 直接继承 `EomMixinPluginBase`，`mymod.mixins.json` 保持空类列表：
```json
{
  "required": true,
  "minVersion": "0.8.5",
  "package": "com.example.mymod.mixin",
  "compatibilityLevel": "JAVA_17",
  "plugin": "com.example.mymod.mixin.MyModMixinPlugin",
  "refmap": "mymod.refmap.json",
  "mixins": [],
  "client": []
}
```

#### 第二步：编写 `@V7Envelope` + 多宿主 `static @Mixin` + 方法级 `@EomNode`
注意跨宿主共享状态类 `ItemOverlayHooks` 放在 `com.example.mymod.client`（`mixinPackage` 之外），而非 `@V7Envelope` 内部：
```java
package com.example.mymod.mixin.client;

import com.example.mymod.client.ItemOverlayHooks;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.epiphy.objectmodel.api.EomFaultPolicy;
import dev.epiphy.objectmodel.api.EomIntrusiveness;
import dev.epiphy.objectmodel.api.EomMixinSide;
import dev.epiphy.objectmodel.api.EomNode;
import dev.epiphy.objectmodel.api.EomScope;
import dev.epiphy.objectmodel.api.V7Envelope;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.ModelManager;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@V7Envelope(
    format = 7,
    owner = "example_mod",
    programId = "item_3d_overlay",
    defaultScope = EomScope.COMPOSABLE,
    defaultFaultTripThreshold = 3,
    side = EomMixinSide.CLIENT
)
public final class Item3DOverlayV7 {
    private Item3DOverlayV7() {}

    // 宿主 1：介入模型管理器（只读观察 OBSERVE）
    @Mixin(ModelManager.class)
    public static abstract class BakeryHooks {

        @EomNode(
            id = "bake_ready_observer",
            targetPoint = "minecraft.model_manager.bake_tail",
            intrusiveness = EomIntrusiveness.OBSERVE
        )
        @Inject(method = "close", at = @At("HEAD"))
        private void onManagerReset(CallbackInfo ci) {
            ItemOverlayHooks.resetCacheFlag();
        }
    }

    // 宿主 2：介入物品渲染器
    // sealedSlots 仅封存缓冲租借与基础模型覆盖；appendOverlay 对下游默认保持开放可组合
    @Mixin(ItemRenderer.class)
    public static abstract class RenderHooks {

        @EomNode(
            id = "sealed_buffer_lease",
            targetPoint = "minecraft.item_renderer.render_buffer",
            sealedSlots = {"item_renderer.buffer_lease"},
            intrusiveness = EomIntrusiveness.WRAP
        )
        @WrapMethod(
            method = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V"
        )
        private void wrapBuffer(
            ItemStack stack,
            ItemDisplayContext ctx,
            boolean leftHand,
            PoseStack pose,
            MultiBufferSource buffer,
            int light,
            int overlay,
            BakedModel model,
            Operation<Void> original
        ) {
            original.call(stack, ctx, leftHand, pose, buffer, light, overlay, model);
        }

        // 涉及 PoseStack 或 cancellable 取消逻辑时，显式使用 RECORD_AND_RETHROW，避免吞异常后状态栈失衡
        @EomNode(
            id = "base_override",
            targetPoint = "minecraft.item_renderer.base_model",
            sealedSlots = {"item_renderer.base_model_gate"},
            intrusiveness = EomIntrusiveness.REPLACE,
            onFault = EomFaultPolicy.RECORD_AND_RETHROW
        )
        @Inject(
            method = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V",
            at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack;translate(FFF)V", shift = At.Shift.AFTER),
            cancellable = true
        )
        private void replaceBaseModel(
            ItemStack stack,
            ItemDisplayContext ctx,
            boolean leftHand,
            PoseStack pose,
            MultiBufferSource buffer,
            int light,
            int overlay,
            BakedModel model,
            CallbackInfo ci
        ) {
            if (!ItemOverlayHooks.shouldSkipVanillaModel(stack)) return;
            try {
                ItemOverlayHooks.renderReplacement(stack, ctx, pose, buffer, light, overlay);
            } finally {
                pose.popPose();
                ci.cancel();
            }
        }

        @EomNode(
            id = "tail_layer_append",
            targetPoint = "minecraft.item_renderer.tail_overlay",
            intrusiveness = EomIntrusiveness.APPEND,
            faultTripThreshold = 5
        )
        @Inject(
            method = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V",
            at = @At("TAIL")
        )
        private void appendOverlay(
            ItemStack stack,
            ItemDisplayContext ctx,
            boolean leftHand,
            PoseStack pose,
            MultiBufferSource buffer,
            int light,
            int overlay,
            BakedModel model,
            CallbackInfo ci
        ) {
            ItemOverlayHooks.renderTailLayer(stack, pose, buffer, light, overlay);
        }
    }
}
```

---

### 示范 2：成对钩子的 `faultGroup` 共进退绑定与 `@WrapWithCondition`

仓库真实落点参考：[Surface2DGuiMixins.java](../epiphy-surface2d/src/main/java/dev/epiphy/surface2d/mixin/client/Surface2DGuiMixins.java)。

当 `HEAD` 与 `RETURN` 两个方法存在配对状态关系（如进入时推进局部上下文、退出时弹回上下文）时，将外部状态持有类（`SlotPassContext`）放在 `mixinPackage` 之外，并在两个 `@EomNode` 上指定相同的 `faultGroup`：

```java
@V7Envelope(
    format = 7,
    owner = "example_mod",
    programId = "gui_interception",
    defaultScope = EomScope.COMPOSABLE,
    side = EomMixinSide.CLIENT
)
public final class GuiInterceptionV7 {
    private GuiInterceptionV7() {}

    @Mixin(AbstractContainerScreen.class)
    public static abstract class SlotMixin {

        @EomNode(
            id = "slot_before",
            sealedSlots = {"container_screen.render_slot_head"},
            intrusiveness = EomIntrusiveness.OBSERVE,
            faultGroup = "slot_sandwich_pair" // 与 slot_after 共享开关槽，取组内成员状态逻辑与
        )
        @Inject(method = "renderSlot", at = @At("HEAD"))
        private void beforeSlot(GuiGraphics g, Slot slot, CallbackInfo ci) {
            SlotPassContext.enter();
        }

        @EomNode(
            id = "slot_after",
            sealedSlots = {"container_screen.render_slot_return"},
            intrusiveness = EomIntrusiveness.OBSERVE,
            faultGroup = "slot_sandwich_pair"
        )
        @Inject(method = "renderSlot", at = @At("RETURN"))
        private void afterSlot(GuiGraphics g, Slot slot, CallbackInfo ci) {
            SlotPassContext.exit();
        }
    }

    @Mixin(GuiGraphics.class)
    public static abstract class BlitMixin {

        @EomNode(
            id = "blit_remap",
            sealedSlots = {"gui_graphics.inner_blit"},
            intrusiveness = EomIntrusiveness.WRAP // 未归入 slot_sandwich_pair，独立开关
        )
        @ModifyVariable(
            method = "innerBlit(Lnet/minecraft/resources/ResourceLocation;IIIIIFFFF)V",
            at = @At("HEAD"),
            ordinal = 0,
            argsOnly = true
        )
        private ResourceLocation remapBlit(ResourceLocation atlas) {
            return atlas;
        }
    }
}
```

若信封内使用了 `@WrapWithCondition` 条件拦截注入点，节点被撤销、熔断或抛异常回退时，`EomMixinBytecodeWeaver` 会自动返回 `true`，使原目标调用继续正常执行。

---

### 示范 3：跨模块协同叠加（默认 `COMPOSABLE` + `SCOPED` + 主权保护）

主权优先级在阶段 A 按真实归属分级：**`HOST_BASELINE` > `OPT_IN` > `TARGETED` > `PEER` > `GLOBAL`**。外部模块即使显式声明 `ISOLATED` 也不能抢注拦截真实宿主。

```java
// 上游宿主信封（epiphy_host 对 host_ui.* 拥有 HOST_BASELINE 主权）
@V7Envelope(format = 7, owner = "host_ui", programId = "panel_pipeline", side = EomMixinSide.CLIENT)
public final class HostPanelPipelineV7 {
    private HostPanelPipelineV7() {}

    @Mixin(Screen.class)
    public static abstract class BackdropMixin {

        @EomNode(
            id = "backdrop_base",
            targetPoint = "host_ui.panel.backdrop",
            intrusiveness = EomIntrusiveness.OBSERVE,
            sealedSlots = {"panel.root_matrix"},
            optInTags = {"addon.backdrop_glow"},
            isHostBaseline = true
        )
        @Inject(method = "renderBackground", at = @At("HEAD"))
        private void writeSharedAlpha(
            GuiGraphics g,
            CallbackInfo ci,
            @Share(value = "panel_alpha", namespace = "host_ui_panel") LocalFloatRef alphaRef
        ) {
            alphaRef.set(0.85f);
        }
    }
}
```

```java
// 下游扩展信封：主动导出标签被宿主 opt-in，拥有 OPT_IN 主权，高于普通 GLOBAL / PEER 竞争者
@V7Envelope(format = 7, owner = "glow_addon", programId = "amber_glow", side = EomMixinSide.CLIENT)
public final class GlowAddonV7 {
    private GlowAddonV7() {}

    @Mixin(Screen.class)
    public static abstract class GlowMixin {

        @EomNode(
            id = "apply_glow",
            targetPoint = "host_ui.panel.backdrop",
            scope = EomScope.SCOPED,
            intrusiveness = EomIntrusiveness.APPEND,
            exportTag = "addon.backdrop_glow",
            exclusiveSlot = "backdrop.post_effect",
            arbitrationPriority = 15,
            onMissingDep = EomMissingDepPolicy.SKIP
        )
        @Inject(method = "renderBackground", at = @At("TAIL"))
        private void readSharedAlphaAndDraw(
            GuiGraphics g,
            CallbackInfo ci,
            @Share(value = "panel_alpha", namespace = "host_ui_panel") LocalFloatRef alphaRef
        ) {
            float alpha = alphaRef.get();
        }
    }
}
```

---

### 示范 3.5：面向 Kotlin 开发者的 `@V7Envelope` 薄转发伴生约定（可选）

`epiphy-object-model` 本身保持纯 Java 17 零前置（不依赖 Kotlin 运行时），而业务模块若使用 Kotlin 编写，推荐采用 **「Java `@V7Envelope` 薄转发壳 + `mixinPackage` 外 Kotlin 顶层函数文件」** 的伴生约定：

1. **Java `@V7Envelope` 仅作极薄声明与转发层**：只保留 `@Mixin`、`@EomNode`、方法签名及单行委托调用，不写业务分支与可变状态；
2. **业务逻辑抽离至 `mixinPackage` 之外的 Kotlin 顶层函数或服务类**：利用 `@file:JvmName("...")` 提供干净的静态方法名，供 Java Mixin 壳直接调用。

```java
// src/main/java/com/example/mymod/mixin/client/HudOverlayMixins.java（仅作薄转发壳）
@V7Envelope(format = 7, owner = "example_mod", programId = "hud_overlay", side = EomMixinSide.CLIENT)
public final class HudOverlayMixins {
    private HudOverlayMixins() {}

    @Mixin(Gui.class)
    public static abstract class GuiMixin {
        @EomNode(id = "render_tail", targetPoint = "minecraft.gui.render_tail", intrusiveness = EomIntrusiveness.APPEND)
        @Inject(method = "render", at = @At("TAIL"))
        private void exampleMod$onGuiRenderTail(GuiGraphics graphics, float partialTick, CallbackInfo ci) {
            HudOverlayHooks.onGuiRenderTail(graphics, partialTick);
        }
    }
}
```

```kotlin
// src/main/kotlin/com/example/mymod/client/HudOverlayHooks.kt（位于 mixinPackage 之外）
@file:JvmName("HudOverlayHooks")
package com.example.mymod.client

import net.minecraft.client.gui.GuiGraphics

fun onGuiRenderTail(graphics: GuiGraphics, partialTick: Float) {
    // 在此编写完整的 Kotlin 业务逻辑，可自由使用顶层函数、inline 扩展与不可变数据模型
}
```

该约定的实际工程收益：
- **规避 Mixin 合成方法敏感问题**：避免 Kotlin 编译器在 `@Mixin` 类内生成默认参数 `$default`、伴生对象 `INSTANCE` 字段或合成桥接方法引发 Mixin 校验异常；
- **便于开发期热重载（HotSwap）**：`@Mixin` 类结构在修改业务实现时无需变动，仅需重载普通 Kotlin 顶层类的方法体即可生效。

---

### 示范 4：冷路径对象模型完整能力（预设重定向、注入点重定义、跨目标多继承、类关系改写与非线性 DAG 汇合）

通过 V7 清单 `on: "object_model@1"`（或在 `@EomNode` 上直接声明对应注解属性），可以在冷路径编排完整的对象模型变换：

```javascript
EpiphyControlBus.submitV7({
  format: 7,
  owner: 'pack_tweaks',
  programId: 'ui_theme_inheritance',
  run: [
    {
      on: 'object_model@1',
      op: 'register',
      target: 'pack_tweaks:high_contrast_panel',
      params: {
        targetPoint: 'surface2d.panel.theme',
        // 默认 COMPOSABLE，支持拼入、预设重定向与跨目标冷多继承
        targetModules: ['epiphy_surface2d'],
        mergeGroup: 'panel_theme_pipeline',
        coldParents: ['epiphy_surface2d:dark_base', 'epiphy_other:border_preset'],
        coldFields: {
          borderColor: '#E89B24',
          backgroundOpacity: 0.92
        },
        presetRedirects: [
          'fx3d.material:vanilla_amber->pack_tweaks_amber_v2'
        ],
        injectionRedirects: {
          'epiphy_fx3d.item.render': 'pack_tweaks.item.custom_render'
        },
        relationPatches: [
          'REPLACE_PARENT:epiphy_surface2d:card_base:epiphy_surface2d:old_frame->pack_tweaks:high_contrast_panel',
          'LINK_EDGE:pack_tweaks:high_contrast_panel->epiphy_fx3d:halo_ring@companion'
        ]
      }
    }
  ]
})
```

当 `DefaultEomEngine` 激活时：
1. **预设重定向**会自动同步到 `PresetRegistry.globalRedirectResolver`，调用 `PresetRegistry.domain(...).resolve(...)` 时无需业务代码感知即按有界（最多 8 跳防环）链路跳转到新预设；撤销对应单元或所有者时自动恢复原预设；
2. **跨目标冷多继承**会跨 `targetPoint` 在 `globalCatalog` 中解析父类字段并线性化祖先链；若引用了未注册或已被淘汰的父节点，会在编译结果记录明确 `[EOM][WARN]`（或当子单元设置 `onMissingDep = FAIL` 时直接拒绝编译）；
3. **类间关系改写与对象图**：通过 `engine.getObjectGraph()` 查询任意节点改写后的直接父节点、祖先链、展平字段与分类有向连接边；
4. **非线性 DAG 拓扑调用与归约器预绑定**：
   - 常规调用：`plan.executeTopology(stateArray, arguments, mergeCombinators, baselineCall)` 按 Kahn 拓扑序执行多分支，在执行任意处理器之前一次性以 $O(K)$ 完成 `mergeCombinators` 键去空白规范化与重复键冲突校验（存在冲突时立即抛出 `IllegalArgumentException`，不产生部分副作用），并保留 `mergeCombinators = null` 时的直接源码兼容；
   - 高频热路径预绑定：在冷路径或初始化阶段调用 `CompiledDispatchPlan.BoundCombinators bound = plan.bindCombinators(mergeCombinators)`，随后热路径直接调用 `plan.executeBoundTopology(stateArray, arguments, bound, baselineCall)`，按预编译序号数组直接索引归约器（不同 `CompiledDispatchPlan` 间误用 `BoundCombinators` 会抛出 `IllegalArgumentException`）；
   - **`EomMergeCombinator` 只读快照契约（迁移说明见 [`docs/migration-ledger.md`](migration-ledger.md) `MIG-EOM-003`）**：传入 `EomMergeCombinator.merge(groupName, branchResults)` 的 `branchResults` 为只读不可变视图（`Collections.unmodifiableMap`），对其调用 `put` / `remove` / `clear` 会抛出 `UnsupportedOperationException`。若自定义归约器需要增删改字段，应先复制为可变映射再处理：

```java
// 冷路径预绑定（每个 CompiledDispatchPlan 编译发布后绑定一次）
CompiledDispatchPlan.BoundCombinators bound = plan.bindCombinators(Map.of(
    "sum_group", (group, branches) -> {
        // branchResults 为只读视图；需要修改时先复制到局部可变映射
        Map<String, Object> copy = new LinkedHashMap<>(branches);
        copy.put("_mergedBy", group);
        return copy;
    }
));

// 热路径复用
EomExecutionContext ctx = plan.executeBoundTopology(stateArray, arguments, bound, baselineCall);
```

---

## 5. 编译期静态校验与各官方注解自动回退表

### 5.1 `javac` 编译期强制拦截项（`EomMixinAnnotationProcessor`）
1. 外层 `@V7Envelope` 类不得声明非常量字段（非 `static final` 编译期常量）或任何静态/实例辅助方法（`C1` 防护）；
2. `@V7Envelope` 内所有带注入注解（`@Inject`、`@Modify*`、`@Wrap*`）的方法**必须标注 `@EomNode`**（漏标直接在编译期报错；`@Shadow`、`@Unique` 内部辅助方法及 `@Accessor` / `@Invoker` 无需标注），且同一 `@Mixin` 类下 `@EomNode` 方法不得同名重载；
3. 显式声明有效 `scope == ISOLATED` 的 `@EomNode` 必须声明非空 `isolatedSlots`；`COMPOSABLE` 下含 `REPLACE` / `REWIRE` 且未声明 `sealedSlots` 时给出编译期警告；
4. 涉及 `@Inject(..., cancellable = true)` 且采用默认 `SWALLOW_AND_FALLBACK` 时给出警告建议评估是否需要 `RECORD_AND_RETHROW`；
5. 信封内的 `@Mixin` 类必须声明为 `static`，同一信封内的 `@EomNode.id` 不可重复；
6. **信封内严禁出现 `@Overwrite` 与 `@Redirect`**（需替代调用时改用 MixinExtras `@WrapOperation`，若确需全局覆盖请移出 `@V7Envelope` 并遵守工程宪章 §5.3 豁免规范）。

### 5.2 方法级 `postApply` 自动旁路与故障策略表

| 方法使用的官方注解 | 该 `@EomNode` 落选、被撤销或熔断后的首部旁路动作 | 运行期抛异常时的默认保护动作（可配 `onFault`） |
| :--- | :--- | :--- |
| `@Inject(..., CallbackInfo)` | 首部直接 `return;` 跳过本方法 | `SWALLOW_AND_FALLBACK`：记录计数并 `return;`；`RECORD_AND_RETHROW`：计数并向上 `throw` |
| `@Inject(..., CallbackInfoReturnable<R>)` | 首部直接 `return;`（保留原返回值） | 同上 |
| `@WrapWithCondition` | 首部直接返回 `true`（放行原始方法调用） | `SWALLOW_AND_FALLBACK`：记录计数并返回 `true`；`RECORD_AND_RETHROW`：计数并向上 `throw` |
| `@ModifyVariable` / `@ModifyArg` / `@ModifyReturnValue` / `@ModifyExpressionValue` | 首部原样返回首个输入参数 | `SWALLOW_AND_FALLBACK`：记录计数并返回首个输入参数；`RECORD_AND_RETHROW`：计数并向上 `throw` |
| `@WrapMethod` / `@WrapOperation` | 首部封装入参并直通调用 `original.call(...)` | 参见下方「已知边界 1」 |
| `@Accessor` / `@Invoker` | 纯字段/方法访问接口桥，保持原样 | 无额外包装 |

---

## 6. 运行期诊断与已知边界说明

- **白盒决策树查询与跨环境检视快照**：游戏内可执行 `/epiphy debug module bus`，或按下 `Num Lock`（或 `/epiphy surface2d panel eom`）在控制面板拓扑页查看由 `CoreEomPanelContributors` 接入的清单列表、整体结构全景与单点聚焦链拓扑，以及按治理撤销与运行故障解耦维护的 `EomFastGate` 双锁存器槽位控制与独立熔断复位；代码与未来外部工具可直接调用纯 Java 17 跨环境检视器 `dev.epiphy.objectmodel.inspect.EomInspectionSnapshot` / `EomInspectionJsonExporter`（`eom.inspect@1`，含顶层 `managedHooks` 字段）或 `DefaultEomEngine.exportAllDecisionTrees()` 查看准入结果、淘汰原因、DAG 前驱边、预设/注入点重定向及对象关系图。
- **已知边界（Limitations）**：
  1. **`@WrapMethod` / `@WrapOperation` 的异常归属边界**：包装方法内部会调用 `original.call(...)` 执行原版或下游逻辑，织入器不会对其笼统包裹全方法范围的 `catch (Throwable)`，防止被包裹的原版方法自身正常抛出的异常被误计入当前 `@EomNode` 的故障次数。
  2. **Sponge Mixin `getMixins()` 与 `shouldApplyMixin` 边界**：Sponge Mixin 0.8.5 在 `MixinConfig.prepare` 阶段对通过插件 `getMixins()` 返回的类传入 `ignorePlugin = true`，不会调用 `shouldApplyMixin`。阶段 A 落选节点的失效机制是通过 `EomFastGate` 初始将对应 `slotId` 设为 `false`，由 `postApply` 织入的方法首部开关即时旁路（也支持运行期动态热恢复，且熔断复位不会清除治理层撤销记录）。
  3. **两条路径的 DAG 拓扑与 Stage B 承载接口边界**：`@EomNode` 上的 `before / after / around / mergeGroup / sharedStateKeys / injectionRedirects` 会参与冷路径阶段 B 拓扑编译与依赖缺失检查（`SKIP / DEGRADE / FAIL`），并在编译发布时同步写入 `EomFastGate` 的阶段 B 运行期承载接口（`getUnitOrderRank`、`resolveActiveInjectionRedirect` 及线程局部 `putSharedState` / `getSharedState` / `clearSharedState`）；同时引擎在全目标维度强制 `unitId` 全局唯一，并拒绝外部不可信 Map 伪造 `isHostBaseline = true`。针对原版目标类同一注入点的 Java Mixin 物理织入相对次序仍由 Mixin 自身目标位置与优先级决定，非线性多分支 `mergeGroup` 归约通过 `CompiledDispatchPlan.executeTopology(...)` 或预绑定入口 `CompiledDispatchPlan.bindCombinators(...)` + `CompiledDispatchPlan.executeBoundTopology(...)` 执行（传给 `EomMergeCombinator` 的 `branchResults` 为只读快照，变更记录见 [`migration-ledger.md`](migration-ledger.md) `MIG-EOM-003`）。
  4. **字节码栈帧处理边界**：Sponge Mixin 0.8.5 `TreeTransformer` 读取目标类时展开帧（`EXPAND_FRAMES`）并在写出时重算栈帧（`COMPUTE_MAXS | COMPUTE_FRAMES`），离线单测与运行期织入行为均以此为准。
  5. **纯 Java 零前置边界与构建配置缺失症状**：`epiphy-object-model` 全模块采用纯 Java 17 编写，不依赖 Kotlin 标准库，也不依赖 `epiphy-api`、`epiphy-core` 或 `epiphy-bus`（与 `core` / `bus` 保持可选软联动，不会产生“前置依赖前置”）。使用 `@V7Envelope` + `@EomNode` 的子模块只需在 `build.gradle.kts` 中配置 `annotationProcessor(project(":epiphy-object-model"))`；`epiphy-core` 运行期 Jar 不打包处理器 SPI，防止污染未显式启用的下游工程。若漏配该注解处理器，编译期不会生成 `META-INF/epiphy/eom-nodes.index`，启动时 `EomMixinPluginBase.getMixins()` 会因未发现任何受管节点而返回 `null`（零 Mixin 加载）并输出 `[Epiphy/EOM][WARN]` 告警，请优先核对 Jar 内是否包含 `META-INF/epiphy/eom-nodes.index`。
  6. **语义分层（物理织入与槽位激活独立、撤销与 `bytecodeWoven` 语义边界）**：通过 `EomMixinPluginBase` 自动发现的内部 Mixin 即使在阶段 A 仲裁落选，仍会完成物理字节码织入，但方法入口由 `EomFastGate` 整数槽（初始 `false`）即时旁路；判断节点是否真正生效以决策树或 `EomFastGate.isSlotActive(slotId)` 为准。当前 EOM 的“撤销”仅表示治理层禁用对应 `unitId` / `owner` 并在重编译发布后关闭其 `EomFastGate` 整数槽（并非运行期行为链分叉或动态改写字节码）；此外，`EomInspectionSnapshot` 中的 `bytecodeWoven` 字段是基于 `META-INF/epiphy/eom-nodes.index` 是否存在对应受管描述符（`desc != null`）的静态/索引期推断，并非通过 JVM Instrumentation 实测目标类字节码已完成加载期织入。

---

## 7. 运行时前提与既定演进顺序

> [行为分叉与伪动态调用提案](eom-behavior-forking.md)讨论如何扩展现有治理能力。以下手册和提案分别描述当前边界与待验证的设计。

### 7.1 运行时基线与非目标边界
- **底层 Mixin 运行时**：本项目运行期由 **Sinytra MixinBooster** 提供 **Fabric Mixin**（含配套 `MixinExtras`），后续物理排序与织入能力均以该运行时基线为准。
- **游戏内治理边界**：Mixin 物理织入发生在类加载期；游戏内调试/控制面板对 Mixin 织入结构与决策树保持**只读查看**，不提供运行期修改物理织入结构的能力（运行期仅控制已织入的 `EomFastGate` 开关槽与熔断复位）。
- **`epiphy-core` 迁移定位**：将 `epiphy-core` 剩余 Mixin 迁入 EOM 属于可选自举优化，不构成硬依赖（移除 EOM 仅使治理与精细熔断能力降级）。
- **明确不列入当前目标的范围**：
  - **运行期动态改类 / 热替换字节码**：归类为远期卫星目标，现阶段不考虑（高版本 JDK 对动态挂载 Java Agent 趋于收紧，不作为前提假设）。
  - **强行治理外部未接入 EOM 的第三方 Mod Mixin**：不在设计目标内；对外部第三方 Mixin 仅保留只读反向审计与冲突告警。

### 7.2 演进排期权威去向（`SUPERSEDED ➔ next-stage-evolution-roadmap.md`）

> 本手册只作为**当前已实现 EOM 能力与已知边界**的使用参考，不再单独维护独立的 `P0 ➔ P4` 迭代排序。原 §7.2 列出的五项演进工作（物理注入顺序控制与 `@AnchorPoint`、`epiphy-core` 自举与专属行为检视界面、多继承强类型契约、`injectionRedirects` 字节码打通、`@WrapMethod`/`@WrapOperation` 原版异常剥离熔断）均已统一收编至现行唯一排期源 [**下一阶段演进总纲 · 轨道 B（Stage E0 — E4）**](next-stage-evolution-roadmap.md#34-轨道-b-分阶段推进表stage-e0--e4)；按需运行期行为分叉实验计划见 [行为分叉与热编辑提案](eom-behavior-forking.md)。
