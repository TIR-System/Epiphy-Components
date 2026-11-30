// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.hook

import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.objectmodel.EomIntrusiveness
import dev.epiphy.api.objectmodel.EomScope
import dev.epiphy.api.objectmodel.EomUnitSpec
import dev.epiphy.client.util.PoseStackWatermark
import dev.epiphy.client.util.RenderFaultCircuitBreaker
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.inventory.Slot
import net.minecraftforge.client.event.ContainerScreenEvent
import net.minecraftforge.client.event.ScreenEvent
import net.minecraftforge.eventbus.api.IEventBus
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 2D 界面分层挂载与会话级纹理重映射中心（对齐工程宪章 §5「Mixin 与 Forge 钩子选型原则」）。
 *
 * 钩子选型与工作机制：
 * 1. **容器背景后与前景层（零 Mixin，采用 Forge 原生事件）**：
 *    - 通过 `ContainerScreenEvent.Render.Background` 在 `renderBg` 之后、槽位绘制之前分发背景夹心层（屏幕绝对坐标系）；
 *    - 通过 `ContainerScreenEvent.Render.Foreground` 在槽位与容器标题标签绘制之后、鼠标拖拽物品与悬浮提示绘制之前分发前景层；
 *      由于 Forge 触发 `Foreground` 时已执行 `pose.translate(guiLeft, guiTop, 0)`，分发器会在包裹的 `pushPose / popPose` 内先平移 `(-guiLeft, -guiTop, 0)`，
 *      使 `onAfterForeground` 与 `onAfterBackground` 保持一致的**屏幕绝对坐标系 `(0, 0)`**；
 * 2. **非容器类普通界面夹心（零 Mixin，解锁路线图 P2-1）**：
 *    - 通过 `ScreenEvent.BackgroundRendered` 在普通 `Screen` 背景渲染完成后、按钮等小部件绘制前分发背景夹心层；
 *    - 通过 `ScreenEvent.Render.Post` 在普通 `Screen` 控件绘制完成后分发前景层；
 * 3. **单槽位物品图标底/顶真夹心（采用轻量 `AbstractContainerScreenSlotMixin`）**：
 *    - 因 Forge 未提供单槽位 `renderSlot` 级事件，仅对该处保留 `HEAD` / `RETURN` 钩子以支持物品图标下方的衬底与上方的角标；
 * 4. **多界面隔离纹理重映射（`WeakHashMap<Any, Map<ResourceLocation, ResourceLocation>>`）**：
 *    - 按活跃 `Screen` 实例独立保存纹理映射表，支持嵌套界面互不覆盖，界面关闭或垃圾回收时自动失效；无活跃映射时由 `volatile boolean` 一步短路。
 *
 * 已知边界：
 * - 纹理重映射作用于绑定 `Screen` 生命周期内的 `GuiGraphics.innerBlit` 调用；若同一界面上其他模组绘制了相同源路径的贴图，也会应用该映射。
 */
object GuiInterceptionHooks {
    const val EOM_TARGET_SLOT_SANDWICH: String = "surface2d.mixin.slot_sandwich"
    const val EOM_UNIT_SLOT_SANDWICH: String = "epiphy_surface2d:slot_sandwich"
    const val EOM_TARGET_GUI_TEXTURE_REMAP: String = "surface2d.mixin.gui_texture_remap"
    const val EOM_UNIT_GUI_TEXTURE_REMAP: String = "epiphy_surface2d:gui_texture_remap"

    fun registerEomMixinUnits() {
        val eom = ControlBusHolder.currentOrNull()?.eomRegistry ?: return
        eom.registerUnitsBatch(
            listOf(
                EomUnitSpec(
                    unitId = EOM_UNIT_SLOT_SANDWICH,
                    owner = "epiphy_surface2d",
                    targetPoint = EOM_TARGET_SLOT_SANDWICH,
                    scope = EomScope.ISOLATED,
                    intrusiveness = EomIntrusiveness.OBSERVE,
                    isolatedSlots = setOf("container_screen.render_slot"),
                    isHostBaseline = true
                ),
                EomUnitSpec(
                    unitId = EOM_UNIT_GUI_TEXTURE_REMAP,
                    owner = "epiphy_surface2d",
                    targetPoint = EOM_TARGET_GUI_TEXTURE_REMAP,
                    scope = EomScope.ISOLATED,
                    intrusiveness = EomIntrusiveness.WRAP,
                    isolatedSlots = setOf("gui_graphics.inner_blit"),
                    isHostBaseline = true
                )
            )
        )
    }

    private fun isEomUnitPermitted(targetPoint: String, unitId: String): Boolean {
        val eom = ControlBusHolder.currentOrNull()?.eomRegistry ?: return true
        val plan = eom.getPlan(targetPoint) ?: return true
        return plan.containsAdmittedUnit(unitId)
    }

    interface ContainerPassListener {
        fun onAfterBackground(screen: AbstractContainerScreen<*>, graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {}
        fun onBeforeSlot(screen: AbstractContainerScreen<*>, graphics: GuiGraphics, slot: Slot) {}
        fun onAfterSlot(screen: AbstractContainerScreen<*>, graphics: GuiGraphics, slot: Slot) {}
        fun onAfterForeground(screen: AbstractContainerScreen<*>, graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {}
    }

    interface GeneralScreenPassListener {
        fun onAfterScreenBackground(screen: Screen, graphics: GuiGraphics) {}
        fun onAfterScreenRender(screen: Screen, graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {}
    }

    private val containerListeners = CopyOnWriteArrayList<ContainerPassListener>()
    private val screenListeners = CopyOnWriteArrayList<GeneralScreenPassListener>()
    private val remapsByScreen = WeakHashMap<Any, ConcurrentHashMap<ResourceLocation, ResourceLocation>>()

    /** 供无头单元测试覆盖当前活跃 Screen 探测逻辑；生产环境下保持为 null，默认读取 `Minecraft.getInstance()?.screen`。 */
    @Volatile
    internal var activeScreenSupplierForTest: (() -> Any?)? = null

    val circuitBreaker = RenderFaultCircuitBreaker(
        module = "EpiphySurface2D",
        channelTag = "GuiInterceptionHooks",
        tripThreshold = 8
    )

    @Volatile
    @JvmField
    var hasContainerListeners: Boolean = false

    @Volatile
    @JvmField
    var hasScreenListeners: Boolean = false

    @Volatile
    @JvmField
    var hasTextureRemaps: Boolean = false

    fun registerForgeEvents(forgeBus: IEventBus) {
        forgeBus.addListener(::onContainerRenderBackground)
        forgeBus.addListener(::onContainerRenderForeground)
        forgeBus.addListener(::onGeneralScreenBackgroundRendered)
        forgeBus.addListener(::onGeneralScreenRenderPost)
        forgeBus.addListener(::onScreenClosingEvent)
    }

    private fun resolveCurrentActiveScreen(): Any? {
        val testSupplier = activeScreenSupplierForTest
        if (testSupplier != null) return testSupplier.invoke()
        return runCatching { Minecraft.getInstance()?.screen }.getOrNull()
    }

    @JvmStatic
    fun registerListener(listener: ContainerPassListener) {
        if (!containerListeners.contains(listener)) {
            containerListeners.add(listener)
            hasContainerListeners = containerListeners.isNotEmpty()
        }
    }

    @JvmStatic
    fun unregisterListener(listener: ContainerPassListener) {
        containerListeners.remove(listener)
        hasContainerListeners = containerListeners.isNotEmpty()
    }

    @JvmStatic
    fun registerScreenListener(listener: GeneralScreenPassListener) {
        if (!screenListeners.contains(listener)) {
            screenListeners.add(listener)
            hasScreenListeners = screenListeners.isNotEmpty()
        }
    }

    @JvmStatic
    fun unregisterScreenListener(listener: GeneralScreenPassListener) {
        screenListeners.remove(listener)
        hasScreenListeners = screenListeners.isNotEmpty()
    }

    @JvmStatic
    fun resetCircuitBreaker() {
        circuitBreaker.reset()
    }

    @JvmStatic
    @Synchronized
    fun setTextureRemap(original: ResourceLocation, replacement: ResourceLocation) {
        val currentScreen = resolveCurrentActiveScreen() ?: return
        val table = remapsByScreen.getOrPut(currentScreen) { ConcurrentHashMap() }
        table[original] = replacement
        hasTextureRemaps = remapsByScreen.values.any { it.isNotEmpty() }
    }

    @JvmStatic
    @Synchronized
    fun clearTextureRemap(original: ResourceLocation) {
        val currentScreen = resolveCurrentActiveScreen()
        if (currentScreen != null) {
            val table = remapsByScreen[currentScreen]
            table?.remove(original)
            if (table != null && table.isEmpty()) {
                remapsByScreen.remove(currentScreen)
            }
        } else {
            for (table in remapsByScreen.values) {
                table.remove(original)
            }
        }
        hasTextureRemaps = remapsByScreen.values.any { it.isNotEmpty() }
    }

    @JvmStatic
    @Synchronized
    fun clearAllTextureRemaps() {
        remapsByScreen.clear()
        hasTextureRemaps = false
    }

    @JvmStatic
    @Synchronized
    fun onScreenClosing(closingScreen: Any?) {
        if (closingScreen == null) {
            clearAllTextureRemaps()
        } else {
            remapsByScreen.remove(closingScreen)
            hasTextureRemaps = remapsByScreen.values.any { it.isNotEmpty() }
        }
    }

    @JvmStatic
    fun remapTexture(original: ResourceLocation): ResourceLocation {
        if (!hasTextureRemaps) return original
        if (!isEomUnitPermitted(EOM_TARGET_GUI_TEXTURE_REMAP, EOM_UNIT_GUI_TEXTURE_REMAP)) return original
        val currentScreen = resolveCurrentActiveScreen() ?: return original
        val table = synchronized(this) { remapsByScreen[currentScreen] } ?: return original
        return table[original] ?: original
    }

    private fun onContainerRenderBackground(event: ContainerScreenEvent.Render.Background) {
        if (!hasContainerListeners || circuitBreaker.isTripped) return
        val partialTick = runCatching { Minecraft.getInstance().frameTime }.getOrDefault(0f)
        dispatchAfterBackground(event.containerScreen, event.guiGraphics, event.mouseX, event.mouseY, partialTick)
    }

    private fun onContainerRenderForeground(event: ContainerScreenEvent.Render.Foreground) {
        if (!hasContainerListeners || circuitBreaker.isTripped) return
        val screen = event.containerScreen
        val graphics = event.guiGraphics
        val pose = graphics.pose()
        val partialTick = runCatching { Minecraft.getInstance().frameTime }.getOrDefault(0f)
        // Forge 触发 ContainerScreenEvent.Render.Foreground 时矩阵已偏移至 (guiLeft, guiTop)，
        // 在独立压栈内归一化回屏幕绝对坐标系，与 onAfterBackground 保持坐标语义一致。
        pose.pushPose()
        try {
            pose.translate(-screen.guiLeft.toFloat(), -screen.guiTop.toFloat(), 0f)
            dispatchAfterForeground(screen, graphics, event.mouseX, event.mouseY, partialTick)
        } finally {
            pose.popPose()
        }
    }

    private fun onGeneralScreenBackgroundRendered(event: ScreenEvent.BackgroundRendered) {
        if (!hasScreenListeners || circuitBreaker.isTripped) return
        val screen = event.screen
        if (screen is AbstractContainerScreen<*>) return
        for (l in screenListeners) {
            PoseStackWatermark.runGuarded(event.guiGraphics.pose(), circuitBreaker, "afterScreenBg") {
                l.onAfterScreenBackground(screen, event.guiGraphics)
            }
        }
    }

    private fun onGeneralScreenRenderPost(event: ScreenEvent.Render.Post) {
        if (!hasScreenListeners || circuitBreaker.isTripped) return
        val screen = event.screen
        if (screen is AbstractContainerScreen<*>) return
        for (l in screenListeners) {
            PoseStackWatermark.runGuarded(event.guiGraphics.pose(), circuitBreaker, "afterScreenPost") {
                l.onAfterScreenRender(screen, event.guiGraphics, event.mouseX, event.mouseY, event.partialTick)
            }
        }
    }

    private fun onScreenClosingEvent(event: ScreenEvent.Closing) {
        onScreenClosing(event.screen)
    }

    @JvmStatic
    fun dispatchAfterBackground(screen: AbstractContainerScreen<*>, graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        if (!hasContainerListeners || circuitBreaker.isTripped) return
        for (l in containerListeners) {
            PoseStackWatermark.runGuarded(graphics.pose(), circuitBreaker, "afterBackground") {
                l.onAfterBackground(screen, graphics, mouseX, mouseY, partialTick)
            }
        }
    }

    @JvmStatic
    fun dispatchBeforeSlot(screen: AbstractContainerScreen<*>, graphics: GuiGraphics, slot: Slot) {
        if (!hasContainerListeners || circuitBreaker.isTripped) return
        if (!isEomUnitPermitted(EOM_TARGET_SLOT_SANDWICH, EOM_UNIT_SLOT_SANDWICH)) return
        for (l in containerListeners) {
            PoseStackWatermark.runGuarded(graphics.pose(), circuitBreaker, "beforeSlot#${slot.index}") {
                l.onBeforeSlot(screen, graphics, slot)
            }
        }
        if (circuitBreaker.isTripped) {
            ControlBusHolder.currentOrNull()?.eomRegistry?.recordUnitRuntimeFault(EOM_UNIT_SLOT_SANDWICH, tripThreshold = 1)
        }
    }

    @JvmStatic
    fun dispatchAfterSlot(screen: AbstractContainerScreen<*>, graphics: GuiGraphics, slot: Slot) {
        if (!hasContainerListeners || circuitBreaker.isTripped) return
        if (!isEomUnitPermitted(EOM_TARGET_SLOT_SANDWICH, EOM_UNIT_SLOT_SANDWICH)) return
        for (l in containerListeners) {
            PoseStackWatermark.runGuarded(graphics.pose(), circuitBreaker, "afterSlot#${slot.index}") {
                l.onAfterSlot(screen, graphics, slot)
            }
        }
        if (circuitBreaker.isTripped) {
            ControlBusHolder.currentOrNull()?.eomRegistry?.recordUnitRuntimeFault(EOM_UNIT_SLOT_SANDWICH, tripThreshold = 1)
        }
    }

    @JvmStatic
    fun dispatchAfterForeground(screen: AbstractContainerScreen<*>, graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        if (!hasContainerListeners || circuitBreaker.isTripped) return
        for (l in containerListeners) {
            PoseStackWatermark.runGuarded(graphics.pose(), circuitBreaker, "afterForeground") {
                l.onAfterForeground(screen, graphics, mouseX, mouseY, partialTick)
            }
        }
    }
}
