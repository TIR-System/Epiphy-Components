# Epiphyllum oxypetalum [昙]（Epiphy Object Model / EOM）使用指南与受管 Mixin 示范手册

> **定位**：本文档专门介绍 **Epiphyllum oxypetalum [昙]**（工程全称 **`Epiphy Object Model`**，简称 **`EOM`**）的三层结构设计、面向 Java Mixin 的专用包装语法（**`@V7Envelope` 顶层程序信封 + `static @Mixin` 宿主载体 + 方法级 `@EomNode` 织入节点**）、与标准 V7 协议（`object_model@1`）的同构关系，以及完整的多宿主/多方法写法案例。  
> **关联文档**：[主 README](../README.md) · [五层控制总线架构规范](control-bus-architecture-proposal.md) · [AI 协作宪章](../AGENTS.md)  
> **许可证声明 (License)**：本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)。

---

## 1. 核心分层思想：为什么采用「信封 ➔ 宿主 ➔ 方法节点」三层结构？

一个完整的模组功能（例如 3D 物品叠加渲染）通常不会只修改单个方法——它往往需要同时介入 `ModelManager` 的烘焙阶段、`ItemRenderer` 的局部缓冲借还，以及渲染尾部的自定义图层追加。如果把槽位、侵入度与熔断阈值粗粒度地挂在外层类上，会导致不同宿主和不同方法的槽位无法分别声明、DAG 前后置关系互相锁死，且单个边缘方法报错会连坐关停整套功能。

因此，EOM 严格对齐标准 V7 清单的层次，将专用语法划分为**各司其职的三层**，同时保证被包裹的 Mixin 代码与官方 SpongePowered Mixin + MixinExtras 写法完全一致：

1. **第一层 — 程序级顶层信封（`@V7Envelope`）**：
   - 标注在顶层 `final` 封装类上，仅承载程序级元信息：`format = 7`、`owner`、`programId`，以及供内部节点缺省继承的 `defaultScope`、`defaultFaultTripThreshold`、`defaultOnMissingDep` 与 `side`；
   - 顶层封装类内的 `private static` 字段与辅助方法天然构成跨多个内部 `@Mixin` 共享的私有局部作用域（对应 V7 的 `$locals`），无需对外暴露 `public` 辅助类。
2. **第二层 — 目标宿主定位层（`static @Mixin` 内部类）**：
   - 一个 `@V7Envelope` 内可封装任意多个 `static @Mixin(Target.class)` 内部类；
   - 内部类由 `EomMixinPluginBase.getMixins()` 根据包路径与当前运行端（Client / Dedicated Server）自动发现并注入加载，**外部 `.mixins.json` 只需保留空的 `"mixins": [], "client": []` 引导壳，无需重复手抄内部类名**。
3. **第三层 — 方法级织入节点（`@EomNode`）**：
   - 下沉标注在每一个具体的注入方法（`@Inject`、`@WrapMethod`、`@WrapOperation`、`@ModifyVariable` 等）上，合成独立全局标识 `<owner>:<programId>/<nodeId>`；
   - 每个 `@EomNode` 独立声明**本次织入**的 `targetPoint`、`isolatedSlots`、`intrusiveness`、`exclusiveSlot`、`before / after` 拓扑边及独立的 `EomFastGate` 整数开关槽与熔断计数；
   - 对于必须共进退的成对钩子（如 `HEAD` 压栈与 `RETURN` 弹栈），可通过可选的 `faultGroup = "..."` 显式绑定同一开关槽，既保证成对安全，又不连累同信封或同类下的其他独立方法。

---

## 2. 编译与运行全链路机制

```mermaid
flowchart LR
    SRC["单文件 @V7Envelope 封装类<br/>├── static @Mixin 宿主 A (方法级 @EomNode)<br/>└── static @Mixin 宿主 B (方法级 @EomNode)"]
    AP["javac 编译期<br/>EomMixinAnnotationProcessor<br/>校验注入方法必标 @EomNode、禁 @Overwrite<br/>产出 META-INF/epiphy/eom-nodes/*"]
    DISC["类转换准备期 (EomMixinPluginBase)<br/>getMixins() 按 Side 自动发现内部 @Mixin<br/>阶段 A 五级准入仲裁 + 阶段 B Kahn DAG 排序"]
    WEAVE["织入后期 (postApply · EomMixinBytecodeWeaver)<br/>按方法级 @EomNode / @MixinRenamed 精确匹配<br/>为每个方法织入独立 slotId 门禁与异常捕获回退"]
    BUS["运行期控制总线 (ControlBusSpi.eomRegistry)<br/>支持按单节点/owner 热撤销、单方法或 faultGroup 熔断<br/>与 /epiphy debug 白盒决策树导出"]

    SRC --> AP --> DISC --> WEAVE --> BUS
```

---

## 3. 与 V7 同构的四级生效域（默认非全局）

| 作用域 (`EomScope`) | 默认行为与隔离边界 | 必填约束与审计行为 |
| :--- | :--- | :--- |
| **`ISOLATED`** *(默认)* | 仅在声明模块自身的隔离空间生效，拒绝外部模块触碰该节点保护的槽位 | **对应 `@EomNode` 必须在 `isolatedSlots` 显式列出非空最小保护槽位**，漏填在编译期直接报错 |
| **`COMPOSABLE`** | 允许其他受管节点向内叠加组合，同时可通过 `sealedSlots` 锁定局部不可变槽位 | 未列入 `sealedSlots` 的槽位开放给下游节点拼入或包裹 |
| **`SCOPED`** | 同级显式协同：① 声明 `exportTag` 供宿主通过 `optInTags` 主动拉取；② 通过 `targetModules` 定向推送 | 若既未被任何在场节点主动拉取，也未匹配在场目标模块，阶段 A 自动将该方法节点置为非活跃 |
| **`GLOBAL`** | 对受管范围内非 `ISOLATED` / 非 `sealed` 的兼容目标生效 | 无需手动在配置界面开启，常规业务不推荐使用；采纳时自动记录 `[EOM][WARN]` 审计条目 |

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
```java
package com.example.mymod.mixin.client;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.epiphy.api.objectmodel.EomIntrusiveness;
import dev.epiphy.api.objectmodel.EomMixinSide;
import dev.epiphy.api.objectmodel.EomNode;
import dev.epiphy.api.objectmodel.EomScope;
import dev.epiphy.api.objectmodel.V7Envelope;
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
    defaultScope = EomScope.ISOLATED,
    defaultFaultTripThreshold = 3,
    side = EomMixinSide.CLIENT
)
public final class Item3DOverlayV7 {
    private Item3DOverlayV7() {}

    // 信封内跨宿主共享的私有状态（对应 V7 $locals，不向外部暴露 public 字段）
    private static volatile boolean modelCacheReady = false;

    // 宿主 1：介入模型管理器（只读观察 OBSERVE）
    @Mixin(ModelManager.class)
    public static abstract class BakeryHooks {

        @EomNode(
            id = "bake_ready_observer",
            targetPoint = "minecraft.model_manager.bake_tail",
            isolatedSlots = {"model_manager.bake_tail"},
            intrusiveness = EomIntrusiveness.OBSERVE,
            after = {"other_mod:bakery_prepare/init"}
        )
        @Inject(method = "close", at = @At("HEAD"))
        private void onManagerReset(CallbackInfo ci) {
            modelCacheReady = false;
        }
    }

    // 宿主 2：介入物品渲染器（缓冲包裹 WRAP 与尾部追加 APPEND 拥有各自独立的槽位、拓扑与熔断计数）
    @Mixin(ItemRenderer.class)
    public static abstract class RenderHooks {

        @EomNode(
            id = "isolated_buffer_lease",
            targetPoint = "minecraft.item_renderer.render_buffer",
            isolatedSlots = {"item_renderer.buffer_lease"},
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

        @EomNode(
            id = "tail_layer_append",
            targetPoint = "minecraft.item_renderer.tail_overlay",
            isolatedSlots = {"item_renderer.tail_overlay"},
            intrusiveness = EomIntrusiveness.APPEND,
            before = {"other_mod:hud_glint/post_pass"},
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
            if (!modelCacheReady) return;
            // 若本方法连续报错达 5 次，仅自动旁路 tail_layer_append，不会连坐关停 wrapBuffer 或 BakeryHooks
        }
    }
}
```

---

### 示范 2：成对钩子的 `faultGroup` 共进退绑定（互不连累其他功能）

仓库真实落点参考：[Surface2DGuiMixins.java](../epiphy-surface2d/src/main/java/dev/epiphy/surface2d/mixin/client/Surface2DGuiMixins.java)。

当 `HEAD` 与 `RETURN` 两个方法存在配对状态关系（如进入时设置标记/压栈、退出时复位/弹栈）时，为它们指定相同的 `faultGroup` 即可绑定同一快速开关槽，同时与同信封下的贴图替换节点保持隔离：

```java
@V7Envelope(
    format = 7,
    owner = "example_mod",
    programId = "gui_interception",
    defaultScope = EomScope.ISOLATED,
    side = EomMixinSide.CLIENT
)
public final class GuiInterceptionV7 {
    private GuiInterceptionV7() {}

    private static final ThreadLocal<Boolean> IN_SLOT_PASS = ThreadLocal.withInitial(() -> Boolean.FALSE);

    @Mixin(AbstractContainerScreen.class)
    public static abstract class SlotMixin {

        @EomNode(
            id = "slot_before",
            isolatedSlots = {"container_screen.render_slot_head"},
            intrusiveness = EomIntrusiveness.OBSERVE,
            faultGroup = "slot_sandwich_pair" // 与 slot_after 绑定共进退
        )
        @Inject(method = "renderSlot", at = @At("HEAD"))
        private void beforeSlot(GuiGraphics g, Slot slot, CallbackInfo ci) {
            IN_SLOT_PASS.set(Boolean.TRUE);
        }

        @EomNode(
            id = "slot_after",
            isolatedSlots = {"container_screen.render_slot_return"},
            intrusiveness = EomIntrusiveness.OBSERVE,
            faultGroup = "slot_sandwich_pair"
        )
        @Inject(method = "renderSlot", at = @At("RETURN"))
        private void afterSlot(GuiGraphics g, Slot slot, CallbackInfo ci) {
            IN_SLOT_PASS.set(Boolean.FALSE);
        }
    }

    @Mixin(GuiGraphics.class)
    public static abstract class BlitMixin {

        @EomNode(
            id = "blit_remap",
            isolatedSlots = {"gui_graphics.inner_blit"},
            intrusiveness = EomIntrusiveness.WRAP // 未归入 slot_sandwich_pair，独立计错与开关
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

---

### 示范 3：跨模块协同叠加、「准入仲裁」与「DAG 执行拓扑」分离（`COMPOSABLE` + `SCOPED`）

在 `@EomNode` 中，Java 单元素数组语法允许直接简写 `scope = EomScope.COMPOSABLE` 或 `scope = EomScope.SCOPED`（覆盖外层 `@V7Envelope.defaultScope`），并结合官方 MixinExtras 的 `@Share(value = "...", namespace = "...")` 跨类传递调用栈数据：

```java
// 上游宿主信封
@V7Envelope(format = 7, owner = "host_ui", programId = "panel_pipeline", side = EomMixinSide.CLIENT)
public final class HostPanelPipelineV7 {
    private HostPanelPipelineV7() {}

    @Mixin(Screen.class)
    public static abstract class BackdropMixin {

        @EomNode(
            id = "backdrop_base",
            targetPoint = "host_ui.panel.backdrop",
            scope = EomScope.COMPOSABLE,
            intrusiveness = EomIntrusiveness.OBSERVE,
            sealedSlots = {"panel.root_matrix"},
            optInTags = {"addon.backdrop_glow"},
            sharedStateKeys = {"panel_alpha"},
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
// 下游扩展信封：参与 exclusiveSlot = "backdrop.post_effect" 裁决，并在 DAG 中声明排在宿主节点之后执行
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
            after = {"host_ui:panel_pipeline/backdrop_base"},
            onMissingDep = EomMissingDepPolicy.SKIP,
            sharedStateKeys = {"panel_alpha"}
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

### 示范 4：在标准 V7 清单中使用 `on: "object_model@1"`（冷路径多继承与动态管控）

在 KubeJS 脚本或 Kotlin `V7Program.create` 中，可通过 `on: "object_model@1"` 向同一 `eomRegistry` 提交受管单元或执行冷路径字段多继承展平：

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
        scope: 'SCOPED',
        intrusiveness: 'APPEND',
        targetModules: ['epiphy_surface2d'],
        exclusiveSlot: 'theme.palette',
        coldParents: ['epiphy_surface2d:dark_base', 'epiphy_surface2d:thin_border'],
        coldFields: {
          borderColor: '#E89B24',
          backgroundOpacity: 0.92
        }
      }
    }
  ]
})
```

---

## 5. 编译期静态校验与各官方注解自动回退表

### 5.1 `javac` 编译期强制拦截项（`EomMixinAnnotationProcessor`）
1. `@V7Envelope` 内所有带注入注解（`@Inject`、`@Modify*`、`@Redirect`、`@Wrap*`）的方法**必须标注 `@EomNode`**（漏标直接在编译期报错，杜绝信封内出现未受管的暗门钩子；`@Shadow`、`@Unique` 普通辅助方法及 `@Accessor` / `@Invoker` 无需标注）；
2. 有效 `scope == ISOLATED` 的 `@EomNode` 必须声明非空 `isolatedSlots`；
3. 信封内的 `@Mixin` 类必须声明为 `static`，且同一信封内的 `@EomNode.id` 不可重复；
4. **信封内严禁出现 `@Overwrite`**（若确需无条件全局强覆盖，必须移出 `@V7Envelope` 编写裸 Mixin 并遵守工程宪章 §5.3 豁免规范）。

### 5.2 方法级 `postApply` 自动旁路与异常回退表

| 方法使用的官方注解 | 该 `@EomNode` 落选、被撤销或熔断后的首部旁路动作 | 运行期抛异常时的保护动作 |
| :--- | :--- | :--- |
| `@Inject(..., CallbackInfo)` | 首部直接 `return;` 跳过本方法，同类其他节点与原方法照常运行 | 捕获 `Throwable` 递增本节点（或所属 `faultGroup`）故障计数并安全 `return;` |
| `@Inject(..., CallbackInfoReturnable<R>)` | 首部直接 `return;`（不触发 `setReturnValue`），保留原返回值 | 捕获 `Throwable` 递增故障计数并安全 `return;` |
| `@ModifyVariable` / `@ModifyArg` / `@ModifyReturnValue` / `@ModifyExpressionValue` | 首部直接原样返回输入的首个原值参数 | 捕获 `Throwable` 递增故障计数并原样返回输入的首个原值参数 |
| `@WrapMethod` / `@WrapOperation` | 首部自动将业务入参封装并调用 `original.call(...)` 直通原始实现 | 参见下方「已知边界 1」 |
| `@Accessor` / `@Invoker` | 纯字段/方法访问接口桥，保持原样 | 无额外包装 |

---

## 6. 运行期诊断与已知边界说明

- **白盒决策树查询**：游戏内可执行 `/epiphy debug module bus`，或在代码/脚本中调用 `ControlBusHolder.requireCurrent().eomRegistry.exportAllDecisionTrees()` / `EpiphyNative.getEomDecisionTrees()`，按 `<owner>:<programId>/<nodeId>` 查看每个方法级节点的准入结果与淘汰原因码。
- **已知边界（Limitations）**：
  1. **`@WrapMethod` / `@WrapOperation` 的异常归属边界**：包装方法内部会调用 `original.call(...)` 执行原版或下游逻辑，织入器不会对其笼统包裹全方法范围的 `catch (Throwable)`，防止被包裹的原版方法自身正常抛出的异常被误计入当前 `@EomNode` 的故障次数；渲染矩阵栈平衡仍建议搭配 `PoseStackWatermark` 或局部 `try / finally`。
  2. **构建配置前置**：使用 `@V7Envelope` + `@EomNode` 的子模块须在 `build.gradle.kts` 中配置 `annotationProcessor(project(":epiphy-api"))` 与 `annotationProcessor(project(":epiphy-object-model"))`。
  3. **跨目标方法织入次序与热开关分工**：`EomMixinPluginBase.shouldApplyMixin` 在某内部 `@Mixin` 类下属全部节点均落选时直接跳过整类织入；部分胜出、部分落选或运行期动态调用 `revokeUnit("owner:programId/nodeId")` 时，通过独立 `EomFastGate` 整数槽在下一次方法进入时即时旁路对应方法。
  4. **热调用路径多继承暂未启用**：多继承特性当前仅在冷路径针对预设与配置字段求值展平，运行期热调用多继承仍作为远期演进方向保留。
