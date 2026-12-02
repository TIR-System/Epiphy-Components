// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.bridge

/**
 * 跨模块原生加速域（Accelerator）的强类型契约清单。
 *
 * 将此前散落在 `epiphy-core`、`epiphy-surface2d`、`epiphy-fx3d` 与 KubeJS 门面中的裸字符串约定收拢为单一来源：
 * - 每个域绑定其所属 `ownerModId`、`clientOnly` 运行端约束与可读摘要；
 * - 当脚本或跨模块调用方请求某个缺失域时，可基于本枚举输出指向具体未安装模组或运行端错误的诊断信息，而非静默返回 `null`。
 *
 * 已知边界：
 * - 本枚举仅收录官方跨模块契约域；外部自定义扩展域名可通过字符串重载注册，但不享受基于 `ownerModId` 的静态缺失归因提示。
 */
enum class AcceleratorDomain(
    val domainId: String,
    val ownerModId: String,
    val clientOnly: Boolean,
    val summary: String,
    val contractMajor: Int = 1
) {
    AUDIO_CLIENT_ACCESS(
        domainId = "audio.clientAccess",
        ownerModId = "epiphy_audio",
        clientOnly = true,
        summary = "Client spatial audio & subtitle access"
    ),
    SHADER_REGISTRY(
        domainId = "shader.registry",
        ownerModId = "epiphy",
        clientOnly = true,
        summary = "Core ShaderInstance registry & diagnostics"
    ),
    DEBUG_RENDER_PERF(
        domainId = "debug.renderPerf",
        ownerModId = "epiphy",
        clientOnly = true,
        summary = "Render performance 5-tuple telemetry reporter"
    ),
    SURFACE2D_FBO(
        domainId = "surface2d.fbo",
        ownerModId = "epiphy_surface2d",
        clientOnly = true,
        summary = "Offscreen FBO cache pool"
    ),
    SURFACE2D_FBO_COMPOSITOR(
        domainId = "surface2d.fboCompositor",
        ownerModId = "epiphy_surface2d",
        clientOnly = true,
        summary = "Layered 2D FBO compositor"
    ),
    SURFACE2D_GUI_HOOKS(
        domainId = "surface2d.guiHooks",
        ownerModId = "epiphy_surface2d",
        clientOnly = true,
        summary = "Container & Screen GUI layer hooks"
    ),
    SURFACE2D_ACCEL(
        domainId = "surface2d.accel",
        ownerModId = "epiphy_surface2d",
        clientOnly = true,
        summary = "Native Surface2D & per-char text batch engine"
    ),
    SURFACE2D_WORLD_RAYCAST(
        domainId = "surface2d.worldRaycast",
        ownerModId = "epiphy_surface2d",
        clientOnly = true,
        summary = "World-space 2D plane raycast helper"
    ),
    FX3D_WORLD_BATCH(
        domainId = "fx3d.worldBatch",
        ownerModId = "epiphy_fx3d",
        clientOnly = true,
        summary = "World-space 3D primitive batch renderer"
    ),
    FX3D_ITEM_HOOKS(
        domainId = "fx3d.itemHooks",
        ownerModId = "epiphy_fx3d",
        clientOnly = true,
        summary = "ItemRenderer 3D interception hooks"
    ),
    FX3D_ITEM_BRIDGE(
        domainId = "fx3d.itemBridge",
        ownerModId = "epiphy_fx3d",
        clientOnly = true,
        summary = "Declarative 3D item & material bridge"
    ),
    FX3D_MESH_BUILDER(
        domainId = "fx3d.meshBuilder",
        ownerModId = "epiphy_fx3d",
        clientOnly = true,
        summary = "Procedural 3D item mesh builder"
    );

    companion object {
        private val BY_ID: Map<String, AcceleratorDomain> =
            entries.associateBy { it.domainId.trim().lowercase(java.util.Locale.ROOT) }

        @JvmStatic
        fun findById(domainId: String?): AcceleratorDomain? {
            if (domainId.isNullOrBlank()) return null
            return BY_ID[domainId.trim().lowercase(java.util.Locale.ROOT)]
        }

        @JvmStatic
        fun allKnownOwnerModIds(): Set<String> = entries.mapTo(LinkedHashSet()) { it.ownerModId }
    }
}
