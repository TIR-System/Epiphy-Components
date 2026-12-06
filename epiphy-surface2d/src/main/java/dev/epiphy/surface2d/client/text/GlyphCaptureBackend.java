// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.text;

import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.MultiBufferSource;

/**
 * 可选自定义字形捕获与排版度量后端 SPI（例如由 `src/compat` 下的 ModernUI SDF 适配实现）。
 *
 * <p>已知边界：仅应在客户端渲染线程调用；当可选字形捕获后端未就绪或返回 {@code false} 时，调用方必须回退至原版 {@link Font} 路径。</p>
 */
public interface GlyphCaptureBackend {

    /**
     * 返回当前字体引擎代数序号（当字体重载或缩放等级变更时递增，用于使当帧字形缓存同步刷新）。
     */
    int currentEpoch();

    /**
     * 测量含原版样式码片段的浮点像素进位宽度；不支持或未就绪时返回负数以回退原版 {@link Font#width(String)}。
     */
    default float measureAdvance(Font font, String formattedText) {
        return -1.0f;
    }

    /**
     * 判断给定文本片段是否包含自带固有贴图色彩的彩色 Emoji。
     */
    default boolean hasColorEmoji(String rawText) {
        return false;
    }

    /**
     * 将单段富文本提交至捕获缓冲，若成功捕获则返回 {@code true}；返回 {@code false} 时回退至原版 {@link Font} 绘制捕获。
     */
    boolean captureGlyphs(
            Font font,
            String rawText,
            boolean seeThrough,
            boolean preferSdf,
            MultiBufferSource capturer,
            int sentinelR,
            int sentinelG,
            int sentinelB
    );
}
