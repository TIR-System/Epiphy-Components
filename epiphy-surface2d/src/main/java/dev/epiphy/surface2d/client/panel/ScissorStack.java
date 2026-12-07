// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel;

import net.minecraft.client.gui.GuiGraphics;

/**
 * 面向通用 GUI 控制面板嵌套视口的无装箱整型轴对齐矩形裁剪栈。
 *
 * <p>工作机制与已知边界：
 * <ul>
 *   <li>对外统一接收无歧义的 {@code (x, y, width, height)} 矩形参数，内部转换为 {@code [x0, y0, x1, y1]} 右下边界并与父级视口求交集后调用 {@link GuiGraphics#enableScissor(int, int, int, int)}；</li>
 *   <li>每次 {@link #pushRect} 必须与 {@code finally} 块中的 {@link #pop} 成对出现；{@link #resetAll} 用于渲染熔断捕获时的栈水位兜底清零；</li>
 *   <li>已知边界：底层委托 {@link GuiGraphics#enableScissor(int, int, int, int)} 执行屏幕轴对齐硬件裁剪，不支持旋转视口的多边形斜向裁剪。</li>
 * </ul>
 */
public final class ScissorStack {

    private int[] boundsStack = new int[64];
    private int depth = 0;

    /**
     * 按左上角坐标 {@code (x, y)} 与宽高 {@code (width, height)} 压入一层屏幕空间裁剪矩形（自动与父级裁剪框求交集）。
     *
     * @return 若求交后的可视宽高均大于 0 则返回 {@code true}；即便返回 {@code false}，调用方仍须在 {@code finally} 中配对调用 {@link #pop}。
     */
    public boolean pushRect(GuiGraphics graphics, int x, int y, int width, int height) {
        int w = Math.max(0, width);
        int h = Math.max(0, height);
        int ix0 = x;
        int iy0 = y;
        int ix1 = x + w;
        int iy1 = y + h;

        if (depth > 0) {
            int parentBase = (depth - 1) * 4;
            ix0 = Math.max(ix0, boundsStack[parentBase]);
            iy0 = Math.max(iy0, boundsStack[parentBase + 1]);
            ix1 = Math.min(ix1, boundsStack[parentBase + 2]);
            iy1 = Math.min(iy1, boundsStack[parentBase + 3]);
        }
        if (ix1 < ix0) {
            ix1 = ix0;
        }
        if (iy1 < iy0) {
            iy1 = iy0;
        }

        int base = depth * 4;
        if (base + 4 > boundsStack.length) {
            int[] grown = new int[boundsStack.length * 2];
            System.arraycopy(boundsStack, 0, grown, 0, boundsStack.length);
            boundsStack = grown;
        }
        boundsStack[base] = ix0;
        boundsStack[base + 1] = iy0;
        boundsStack[base + 2] = ix1;
        boundsStack[base + 3] = iy1;
        depth++;

        if (graphics != null) {
            graphics.enableScissor(ix0, iy0, ix1, iy1);
        }
        return (ix1 > ix0) && (iy1 > iy0);
    }

    /**
     * 弹出栈顶裁剪框并恢复外层裁剪状态。
     */
    public void pop(GuiGraphics graphics) {
        if (depth <= 0) {
            return;
        }
        if (graphics != null) {
            graphics.disableScissor();
        }
        depth--;
    }

    public int currentDepth() {
        return depth;
    }

    /**
     * 将逻辑矩形 {@code (x, y, w, h)} 与当前激活的裁剪视口求交集，结果写入 {@code outXYWH[0..3]}。
     * 若当前无激活裁剪层则原样写入；若求交后面积为 0 则返回 {@code false}。
     */
    public boolean clipRectToActive(int x, int y, int w, int h, int[] outXYWH) {
        if (w <= 0 || h <= 0) {
            return false;
        }
        int x0 = x;
        int y0 = y;
        int x1 = x + w;
        int y1 = y + h;
        if (depth > 0) {
            int base = (depth - 1) * 4;
            x0 = Math.max(x0, boundsStack[base]);
            y0 = Math.max(y0, boundsStack[base + 1]);
            x1 = Math.min(x1, boundsStack[base + 2]);
            y1 = Math.min(y1, boundsStack[base + 3]);
        }
        if (x1 <= x0 || y1 <= y0) {
            return false;
        }
        outXYWH[0] = x0;
        outXYWH[1] = y0;
        outXYWH[2] = x1 - x0;
        outXYWH[3] = y1 - y0;
        return true;
    }

    /**
     * 判断屏幕坐标点 {@code (px, py)} 是否落在当前栈顶激活裁剪视口之内（无裁剪层时恒返回 {@code true}）。
     */
    public boolean containsPoint(int px, int py) {
        if (depth <= 0) {
            return true;
        }
        int base = (depth - 1) * 4;
        return px >= boundsStack[base]
                && px < boundsStack[base + 2]
                && py >= boundsStack[base + 1]
                && py < boundsStack[base + 3];
    }

    /**
     * 读取当前栈顶求交后的 {@code [x0, y0, x1, y1]} 边界拷贝（仅供测试断言）。
     */
    public int[] peekBoundsForTest() {
        if (depth <= 0) {
            return new int[]{0, 0, 0, 0};
        }
        int base = (depth - 1) * 4;
        return new int[]{boundsStack[base], boundsStack[base + 1], boundsStack[base + 2], boundsStack[base + 3]};
    }

    /**
     * 当子视图抛出未预期异常触发熔断时，将未闭合的裁剪层逐级安全弹出。
     */
    public void resetAll(GuiGraphics graphics) {
        while (depth > 0) {
            if (graphics != null) {
                try {
                    graphics.disableScissor();
                } catch (Throwable ignored) {
                }
            }
            depth--;
        }
    }
}
