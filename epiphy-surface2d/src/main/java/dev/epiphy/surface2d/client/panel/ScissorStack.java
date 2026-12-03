// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel;

import net.minecraft.client.gui.GuiGraphics;

/**
 * 面向自绘控制面板嵌套视口的无装箱整型轴对齐矩形裁剪栈。
 *
 * <p>工作机制与已知边界：
 * <ul>
 *   <li>使用固定扩容的原始 {@code int[]} 数组维护嵌套 {@code [x0, y0, x1, y1]} 交集矩形，避免每帧创建临时矩形对象；</li>
 *   <li>每次 {@link #push} 必须与 {@code finally} 块中的 {@link #pop} 成对出现；{@link #resetAll} 用于渲染熔断捕获时的栈水位兜底清零；</li>
 *   <li>已知边界：底层委托 {@link GuiGraphics#enableScissor(int, int, int, int)} 执行屏幕轴对齐硬件裁剪，不支持旋转视口的多边形斜向裁剪。</li>
 * </ul>
 */
public final class ScissorStack {

    private int[] boundsStack = new int[64];
    private int depth = 0;

    /**
     * 压入一层屏幕空间裁剪框（自动与父级裁剪框求交集），并立即更新 {@link GuiGraphics} 裁剪状态。
     *
     * @return 若求交后的可视宽高均大于 0 则返回 {@code true}；即便返回 {@code false}，调用方仍须在 {@code finally} 中配对调用 {@link #pop}。
     */
    public boolean push(GuiGraphics graphics, int x0, int y0, int x1, int y1) {
        int ix0 = x0;
        int iy0 = y0;
        int ix1 = x1;
        int iy1 = y1;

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

        graphics.enableScissor(ix0, iy0, ix1, iy1);
        return (ix1 > ix0) && (iy1 > iy0);
    }

    /**
     * 弹出栈顶裁剪框并恢复外层裁剪状态。
     */
    public void pop(GuiGraphics graphics) {
        if (depth <= 0) {
            return;
        }
        graphics.disableScissor();
        depth--;
    }

    public int currentDepth() {
        return depth;
    }

    /**
     * 当子视图抛出未预期异常触发熔断时，将未闭合的裁剪层逐级安全弹出。
     */
    public void resetAll(GuiGraphics graphics) {
        while (depth > 0) {
            try {
                graphics.disableScissor();
            } catch (Throwable ignored) {
            }
            depth--;
        }
    }
}
