// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.v7

import java.util.Locale

/**
 * V7 声明式协议的强类型能力标识单一真值源。
 *
 * 模块注册（`EpiphyModuleDescriptor`）、合法操作矩阵（[V7OperationMatrix]）、
 * 执行器注册（[V7ProgramRuntime]）与可用性探针（`EpiphyBridgeRegistry`）均应引用本枚举常量
 * 并通过 [normalizeId] 统一规范化大小写，消除手写裸字符串与跨层大小写不一致导致的失效。
 *
 * 已知边界：
 * - [presetOnly] 为 `true` 的能力仅用于 `define.presets[].capability` 归属校验，不能在 `run[].on` 中直接作为执行步骤目标。
 */
enum class V7Capability(
    val id: String,
    val ownerModId: String,
    val clientOnly: Boolean,
    /** 仅用于 `define.presets[].capability` 归属标注的能力（不在 `run[].on` 矩阵中直接派发）。 */
    val presetOnly: Boolean = false
) {
    FX3D_ITEM(
        id = "fx3d.item",
        ownerModId = "epiphy_fx3d",
        clientOnly = true
    ),
    FX3D_WORLD(
        id = "fx3d.world",
        ownerModId = "epiphy_fx3d",
        clientOnly = false
    ),
    FX3D_POINT_INSTANCE(
        id = "fx3d.point_instance",
        ownerModId = "epiphy_fx3d",
        clientOnly = false,
        presetOnly = true
    ),
    SURFACE2D_HUD(
        id = "surface2d.hud",
        ownerModId = "epiphy_surface2d",
        clientOnly = false
    ),
    SURFACE2D_BLOCK(
        id = "surface2d.block",
        ownerModId = "epiphy_surface2d",
        clientOnly = false
    ),
    AUDIO_FIELD(
        id = "audio.field",
        ownerModId = "epiphy_audio",
        clientOnly = false
    ),
    WORLD_OPS(
        id = "world.ops",
        ownerModId = "epiphy_worldops",
        clientOnly = false
    ),
    BUS_SIGNAL(
        id = "bus.signal",
        ownerModId = "epiphy",
        clientOnly = false
    ),
    BUS_COORD(
        id = "bus.coord",
        ownerModId = "epiphy",
        clientOnly = false
    ),
    OBJECT_MODEL(
        id = "object_model",
        ownerModId = "epiphy",
        clientOnly = false
    );

    companion object {
        private val BY_NORMALIZED_ID: Map<String, V7Capability> =
            entries.associateBy { normalizeId(it.id) }

        /** 全链路唯一能力/域名规范化规则（`trim + Locale.ROOT lowercase`）。 */
        @JvmStatic
        fun normalizeId(raw: String): String = raw.trim().lowercase(Locale.ROOT)

        @JvmStatic
        fun findById(raw: String?): V7Capability? {
            if (raw.isNullOrBlank()) return null
            return BY_NORMALIZED_ID[normalizeId(raw)]
        }
    }
}
