// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.text;

import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.MultiBufferSource;

/**
 * 可选自定义字形捕获后端 SPI（例如由 `src/compat` 下的 ModernUI SDF 适配实现）。
 */
public interface GlyphCaptureBackend {

    /**
     * 返回当前字体引擎代数序号（当字体重载或缩放等级变更时递增，用于使当帧字形缓存同步刷新）。
     */
    int currentEpoch();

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
