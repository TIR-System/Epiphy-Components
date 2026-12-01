// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.hook;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.epiphy.client.util.PoseStackWatermark;
import dev.epiphy.client.util.RenderFaultCircuitBreaker;
import kotlin.Unit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.Slot;
import net.minecraftforge.client.event.ContainerScreenEvent;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.eventbus.api.IEventBus;

import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * 2D 界面分层挂载与会话级纹理重映射中心（纯 Java 17 实现，与 {@code Surface2DGuiMixins} 保持统一 Java 读法与极早期类加载稳定）。
 *
 * <p>钩子选型与工作机制（工程宪章 §5）：
 * <ol>
 *   <li><b>容器背景后与前景层（采用 Forge 原生事件）</b>：通过 {@link ContainerScreenEvent.Render.Background} 与
 *       {@link ContainerScreenEvent.Render.Foreground} 分发背景夹心层与前景层；在 {@code Foreground} 事件内通过独立压栈平移
 *       {@code (-guiLeft, -guiTop, 0)}，使前后两层回调统一对齐屏幕绝对坐标系 {@code (0, 0)}；</li>
 *   <li><b>非容器类普通界面夹心（采用 Forge 原生事件）</b>：通过 {@link ScreenEvent.BackgroundRendered} 与
 *       {@link ScreenEvent.Render.Post} 分发普通 {@link Screen} 的背景后与控件后夹心层；</li>
 *   <li><b>单槽位物品图标底/顶夹心（采用轻量 {@code AbstractContainerScreenSlotMixin}）</b>：因 Forge 未提供单槽位级渲染事件，
 *       仅对该处保留 {@code HEAD} / {@code RETURN} 钩子，无监听器时由 {@link #hasContainerListeners} 布尔位短路；</li>
 *   <li><b>按活跃界面隔离的纹理重映射（{@code WeakHashMap<Object, Map<ResourceLocation, ResourceLocation>>}）</b>：
 *       按当前 {@link Screen} 实例独立保存映射表，支持嵌套界面互不覆盖，界面关闭或回收时自动失效；无活跃映射时由 {@link #hasTextureRemaps} 布尔位短路。</li>
 * </ol>
 *
 * <p>已知边界：
 * <ul>
 *   <li>纹理重映射作用于绑定 {@link Screen} 生命周期内的 {@code GuiGraphics.innerBlit} 调用；若同一界面上其他模组绘制了相同源路径的贴图，也会应用该映射。</li>
 * </ul>
 */
public final class GuiInterceptionHooks {

    public static final GuiInterceptionHooks INSTANCE = new GuiInterceptionHooks();

    public interface ContainerPassListener {
        default void onAfterBackground(AbstractContainerScreen<?> screen, GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {}
        default void onBeforeSlot(AbstractContainerScreen<?> screen, GuiGraphics graphics, Slot slot) {}
        default void onAfterSlot(AbstractContainerScreen<?> screen, GuiGraphics graphics, Slot slot) {}
        default void onAfterForeground(AbstractContainerScreen<?> screen, GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {}
    }

    public interface GeneralScreenPassListener {
        default void onAfterScreenBackground(Screen screen, GuiGraphics graphics) {}
        default void onAfterScreenRender(Screen screen, GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {}
    }

    private static final CopyOnWriteArrayList<ContainerPassListener> CONTAINER_LISTENERS = new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<GeneralScreenPassListener> SCREEN_LISTENERS = new CopyOnWriteArrayList<>();
    private static final Map<Object, ConcurrentHashMap<ResourceLocation, ResourceLocation>> REMAPS_BY_SCREEN = new WeakHashMap<>();

    /** 供无头单元测试覆盖当前活跃 Screen 探测逻辑；生产环境下保持为 null，默认读取 {@code Minecraft.getInstance().screen}。 */
    public static volatile Supplier<Object> activeScreenSupplierForTest = null;

    public static final RenderFaultCircuitBreaker circuitBreaker = new RenderFaultCircuitBreaker(
        "EpiphySurface2D",
        "GuiInterceptionHooks",
        8,
        5_000L,
        null
    );

    public static volatile boolean hasContainerListeners = false;
    public static volatile boolean hasScreenListeners = false;
    public static volatile boolean hasTextureRemaps = false;

    private GuiInterceptionHooks() {}

    public static RenderFaultCircuitBreaker getCircuitBreaker() {
        return circuitBreaker;
    }

    public static void registerForgeEvents(IEventBus forgeBus) {
        forgeBus.addListener(GuiInterceptionHooks::onContainerRenderBackground);
        forgeBus.addListener(GuiInterceptionHooks::onContainerRenderForeground);
        forgeBus.addListener(GuiInterceptionHooks::onGeneralScreenBackgroundRendered);
        forgeBus.addListener(GuiInterceptionHooks::onGeneralScreenRenderPost);
        forgeBus.addListener(GuiInterceptionHooks::onScreenClosingEvent);
    }

    private static Object resolveCurrentActiveScreen() {
        Supplier<Object> testSupplier = activeScreenSupplierForTest;
        if (testSupplier != null) {
            return testSupplier.get();
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            return mc != null ? mc.screen : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static float readFrameTimeSafe() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return mc != null ? mc.getFrameTime() : 0.0f;
        } catch (Throwable ignored) {
            return 0.0f;
        }
    }

    private static boolean computeHasNonEmptyRemapsLocked() {
        for (ConcurrentHashMap<ResourceLocation, ResourceLocation> table : REMAPS_BY_SCREEN.values()) {
            if (table != null && !table.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    public static void registerListener(ContainerPassListener listener) {
        if (listener == null) return;
        CONTAINER_LISTENERS.addIfAbsent(listener);
        hasContainerListeners = !CONTAINER_LISTENERS.isEmpty();
    }

    public static void unregisterListener(ContainerPassListener listener) {
        if (listener == null) return;
        CONTAINER_LISTENERS.remove(listener);
        hasContainerListeners = !CONTAINER_LISTENERS.isEmpty();
    }

    public static void registerScreenListener(GeneralScreenPassListener listener) {
        if (listener == null) return;
        SCREEN_LISTENERS.addIfAbsent(listener);
        hasScreenListeners = !SCREEN_LISTENERS.isEmpty();
    }

    public static void unregisterScreenListener(GeneralScreenPassListener listener) {
        if (listener == null) return;
        SCREEN_LISTENERS.remove(listener);
        hasScreenListeners = !SCREEN_LISTENERS.isEmpty();
    }

    public static void resetCircuitBreaker() {
        circuitBreaker.reset();
    }

    public static synchronized void setTextureRemap(ResourceLocation original, ResourceLocation replacement) {
        if (original == null || replacement == null) return;
        Object currentScreen = resolveCurrentActiveScreen();
        if (currentScreen == null) return;
        ConcurrentHashMap<ResourceLocation, ResourceLocation> table =
            REMAPS_BY_SCREEN.computeIfAbsent(currentScreen, ignored -> new ConcurrentHashMap<>());
        table.put(original, replacement);
        hasTextureRemaps = computeHasNonEmptyRemapsLocked();
    }

    public static synchronized void clearTextureRemap(ResourceLocation original) {
        if (original == null) return;
        Object currentScreen = resolveCurrentActiveScreen();
        if (currentScreen != null) {
            ConcurrentHashMap<ResourceLocation, ResourceLocation> table = REMAPS_BY_SCREEN.get(currentScreen);
            if (table != null) {
                table.remove(original);
                if (table.isEmpty()) {
                    REMAPS_BY_SCREEN.remove(currentScreen);
                }
            }
        } else {
            for (ConcurrentHashMap<ResourceLocation, ResourceLocation> table : REMAPS_BY_SCREEN.values()) {
                if (table != null) {
                    table.remove(original);
                }
            }
        }
        hasTextureRemaps = computeHasNonEmptyRemapsLocked();
    }

    public static synchronized void clearAllTextureRemaps() {
        REMAPS_BY_SCREEN.clear();
        hasTextureRemaps = false;
    }

    public static synchronized void onScreenClosing(Object closingScreen) {
        if (closingScreen == null) {
            clearAllTextureRemaps();
        } else {
            REMAPS_BY_SCREEN.remove(closingScreen);
            hasTextureRemaps = computeHasNonEmptyRemapsLocked();
        }
    }

    public static ResourceLocation remapTexture(ResourceLocation original) {
        if (!hasTextureRemaps || original == null) return original;
        Object currentScreen = resolveCurrentActiveScreen();
        if (currentScreen == null) return original;
        ConcurrentHashMap<ResourceLocation, ResourceLocation> table;
        synchronized (GuiInterceptionHooks.class) {
            table = REMAPS_BY_SCREEN.get(currentScreen);
        }
        if (table == null) return original;
        ResourceLocation mapped = table.get(original);
        return mapped != null ? mapped : original;
    }

    private static void onContainerRenderBackground(ContainerScreenEvent.Render.Background event) {
        if (!hasContainerListeners || circuitBreaker.isTripped()) return;
        dispatchAfterBackground(event.getContainerScreen(), event.getGuiGraphics(), event.getMouseX(), event.getMouseY(), readFrameTimeSafe());
    }

    private static void onContainerRenderForeground(ContainerScreenEvent.Render.Foreground event) {
        if (!hasContainerListeners || circuitBreaker.isTripped()) return;
        AbstractContainerScreen<?> screen = event.getContainerScreen();
        GuiGraphics graphics = event.getGuiGraphics();
        PoseStack pose = graphics.pose();
        float partialTick = readFrameTimeSafe();
        pose.pushPose();
        try {
            pose.translate(-screen.getGuiLeft(), -screen.getGuiTop(), 0.0f);
            dispatchAfterForeground(screen, graphics, event.getMouseX(), event.getMouseY(), partialTick);
        } finally {
            pose.popPose();
        }
    }

    private static void onGeneralScreenBackgroundRendered(ScreenEvent.BackgroundRendered event) {
        if (!hasScreenListeners || circuitBreaker.isTripped()) return;
        Screen screen = event.getScreen();
        if (screen instanceof AbstractContainerScreen<?>) return;
        GuiGraphics graphics = event.getGuiGraphics();
        for (GeneralScreenPassListener l : SCREEN_LISTENERS) {
            PoseStackWatermark.INSTANCE.runGuarded(graphics.pose(), circuitBreaker, "afterScreenBg", () -> {
                l.onAfterScreenBackground(screen, graphics);
                return Unit.INSTANCE;
            });
        }
    }

    private static void onGeneralScreenRenderPost(ScreenEvent.Render.Post event) {
        if (!hasScreenListeners || circuitBreaker.isTripped()) return;
        Screen screen = event.getScreen();
        if (screen instanceof AbstractContainerScreen<?>) return;
        GuiGraphics graphics = event.getGuiGraphics();
        int mouseX = event.getMouseX();
        int mouseY = event.getMouseY();
        float partialTick = event.getPartialTick();
        for (GeneralScreenPassListener l : SCREEN_LISTENERS) {
            PoseStackWatermark.INSTANCE.runGuarded(graphics.pose(), circuitBreaker, "afterScreenPost", () -> {
                l.onAfterScreenRender(screen, graphics, mouseX, mouseY, partialTick);
                return Unit.INSTANCE;
            });
        }
    }

    private static void onScreenClosingEvent(ScreenEvent.Closing event) {
        onScreenClosing(event.getScreen());
    }

    public static void dispatchAfterBackground(
        AbstractContainerScreen<?> screen,
        GuiGraphics graphics,
        int mouseX,
        int mouseY,
        float partialTick
    ) {
        if (!hasContainerListeners || circuitBreaker.isTripped()) return;
        for (ContainerPassListener l : CONTAINER_LISTENERS) {
            PoseStackWatermark.INSTANCE.runGuarded(graphics.pose(), circuitBreaker, "afterBackground", () -> {
                l.onAfterBackground(screen, graphics, mouseX, mouseY, partialTick);
                return Unit.INSTANCE;
            });
        }
    }

    public static void dispatchBeforeSlot(AbstractContainerScreen<?> screen, GuiGraphics graphics, Slot slot) {
        if (!hasContainerListeners || circuitBreaker.isTripped()) return;
        String ctx = "beforeSlot#" + slot.index;
        for (ContainerPassListener l : CONTAINER_LISTENERS) {
            PoseStackWatermark.INSTANCE.runGuarded(graphics.pose(), circuitBreaker, ctx, () -> {
                l.onBeforeSlot(screen, graphics, slot);
                return Unit.INSTANCE;
            });
        }
    }

    public static void dispatchAfterSlot(AbstractContainerScreen<?> screen, GuiGraphics graphics, Slot slot) {
        if (!hasContainerListeners || circuitBreaker.isTripped()) return;
        String ctx = "afterSlot#" + slot.index;
        for (ContainerPassListener l : CONTAINER_LISTENERS) {
            PoseStackWatermark.INSTANCE.runGuarded(graphics.pose(), circuitBreaker, ctx, () -> {
                l.onAfterSlot(screen, graphics, slot);
                return Unit.INSTANCE;
            });
        }
    }

    public static void dispatchAfterForeground(
        AbstractContainerScreen<?> screen,
        GuiGraphics graphics,
        int mouseX,
        int mouseY,
        float partialTick
    ) {
        if (!hasContainerListeners || circuitBreaker.isTripped()) return;
        for (ContainerPassListener l : CONTAINER_LISTENERS) {
            PoseStackWatermark.INSTANCE.runGuarded(graphics.pose(), circuitBreaker, "afterForeground", () -> {
                l.onAfterForeground(screen, graphics, mouseX, mouseY, partialTick);
                return Unit.INSTANCE;
            });
        }
    }
}
