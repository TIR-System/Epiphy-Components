// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.Locale;

/**
 * 冷路径上游预设重定向声明：将 {@code domain} 下的 {@code fromPresetId} 解析重定向至 {@code toPresetId}。
 */
public record EomPresetRedirect(String domain, String fromPresetId, String toPresetId) {

    public EomPresetRedirect {
        if (domain == null || domain.isBlank()) {
            throw new IllegalArgumentException("EomPresetRedirect.domain must not be blank");
        }
        if (fromPresetId == null || fromPresetId.isBlank()) {
            throw new IllegalArgumentException("EomPresetRedirect.fromPresetId must not be blank");
        }
        if (toPresetId == null || toPresetId.isBlank()) {
            throw new IllegalArgumentException("EomPresetRedirect.toPresetId must not be blank");
        }
    }

    public String normalizedDomain() {
        return domain.trim().toLowerCase(Locale.ROOT);
    }

    public String cleanFrom() {
        return fromPresetId.trim();
    }

    public String cleanTo() {
        return toPresetId.trim();
    }
}
