// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.item

import dev.epiphy.client.shader.EpiphyCoreShaders
import net.minecraft.client.renderer.RenderType
import net.minecraft.resources.ResourceLocation

/**
 * 面向原生调用方与脚本层暴露的物品 3D 动态绑定桥接门面（仅在客户端注册至 `EpiphyBridgeRegistry`）。
 *
 * 工作机制：
 * 1. 支持两种输入形态：
 *    - 预编译紧凑顶点面片（`xyzUv` + `rgba`，兼容 KubeJS 脚本层 `EpiphyItem3DRenderer`）；
 *    - 声明式几何类型（`proceduralType`：`surface_overlay` / `ribbon_ring` / `ribbon_helix` / `sprite_cluster`），由原生 [ProceduralItemMeshBuilder] 直接烘焙顶点，无需外部脚本预先生成网格；
 * 2. 通过 [bindCompiledItemWithStatus] 如实返回挂载结果（`"BOUND"`、`"PENDING_REGISTRY"`、`"EMPTY_PASSES"`、`"INVALID_ID"`）；
 * 3. 混合模式交由 [NativeItem3DEngine.BlendMode.parseOrWarn] 显式解析，未知字符串输出一次性告警并回退至 `"translucent"`。
 *
 * 已知边界：
 * - 在注册早期阶段调用时，若目标物品尚未完成 Forge 注册表注入，方法会返回 `"PENDING_REGISTRY"`（布尔入口返回 `false`），待 `FMLClientSetupEvent` 触发 `rebindAllPending()` 完成挂载。
 */
object NativeItem3DBridge {

    /** 供无头单元测试替换 `RenderType` 构造逻辑，避免在未初始化 OpenGL 上下文时创建客户端 `RenderStateShard`。 */
    @Volatile
    internal var renderTypeFactoryOverrideForTest: ((
        shaderId: String?,
        texStr: String,
        blendMode: NativeItem3DEngine.BlendMode,
        blur: Boolean,
        cull: Boolean,
        depthWrite: Boolean,
        depthTest: Boolean
    ) -> RenderType)? = null

    fun setConfig(enabled: Boolean, overlaysEnabled: Boolean, geometryEnabled: Boolean, guiGlobalScale: Float) {
        NativeItem3DEngine.enabled = enabled
        NativeItem3DEngine.overlaysEnabled = overlaysEnabled
        NativeItem3DEngine.geometryEnabled = geometryEnabled
        NativeItem3DEngine.guiGlobalScale = guiGlobalScale
    }

    fun registerShader(shaderId: String, vertexFormat: String?, uniformNames: List<*>): Boolean {
        val names = uniformNames.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
        return EpiphyCoreShaders.registerDynamicShader(shaderId, vertexFormat, names)
    }

    /**
     * 向脚本层开放的受控声明式材质预设注册入口（不暴露原生 `RenderStateShard` / 裸 GL 回调）。
     */
    fun registerMaterial(id: String, spec: Map<*, *>): Boolean {
        val shaderId = spec["shader"]?.toString()?.takeIf { it.isNotBlank() }
        val texStr = spec["texture"]?.toString() ?: "epiphy:textures/effect/white_pixel.png"
        val blendMode = NativeItem3DEngine.BlendMode.parseOrWarn(spec["blend"]?.toString(), "material:$id")
        val blur = (spec["blur"] as? Boolean) ?: true
        val cull = (spec["cull"] as? Boolean) ?: false
        val depthTest = (spec["depthTest"] as? Boolean) ?: true
        val depthWrite = (spec["depthWrite"] as? Boolean) ?: false
        val vertexFormat = NativeItem3DEngine.MaterialVertexFormat.parseOrDefault(
            spec["vertexFormat"]?.toString(),
            NativeItem3DEngine.MaterialVertexFormat.POSITION_COLOR_TEX
        )
        return NativeItem3DEngine.registerMaterial(
            id = id,
            shaderId = shaderId,
            texture = texStr,
            blendMode = blendMode,
            blur = blur,
            cull = cull,
            depthTest = depthTest,
            depthWrite = depthWrite,
            vertexFormat = vertexFormat
        )
    }

    fun unregisterMaterial(id: String): Boolean = NativeItem3DEngine.unregisterMaterial(id)

    fun listMaterials(): List<String> = NativeItem3DEngine.listRegisteredMaterials()

    fun getShaderDiagnostics(): Map<String, Map<String, Any?>> = EpiphyCoreShaders.getShaderDiagnostics()

    fun unbindItem(itemId: String): Boolean = NativeItem3DEngine.unregisterItem(itemId)

    fun getStats(): Map<String, Any?> = NativeItem3DEngine.collectStats()

    @JvmOverloads
    fun bindCompiledItemWithStatus(
        itemId: String,
        speedMul: Double,
        attackExpand: Double,
        guiScale: Double,
        rawPasses: List<*>,
        flushBase: Boolean = true,
        renderBase: Boolean = true
    ): String {
        val cleanId = itemId.trim()
        if (cleanId.isEmpty() || ResourceLocation.tryParse(cleanId) == null) {
            return NativeItem3DEngine.BindStatus.INVALID_ID.name
        }
        val model = parseCompiledItemModel(cleanId, speedMul, attackExpand, guiScale, rawPasses, flushBase, renderBase)
        if (model.passes.isEmpty() || model.totalVertices <= 0) {
            return NativeItem3DEngine.BindStatus.EMPTY_PASSES.name
        }
        return NativeItem3DEngine.registerCompiledItemWithStatus(model).name
    }

    @JvmOverloads
    fun bindCompiledItemFromJs(
        itemId: String,
        speedMul: Double,
        attackExpand: Double,
        guiScale: Double,
        rawPasses: List<*>,
        flushBase: Boolean = true,
        renderBase: Boolean = true
    ): Boolean =
        bindCompiledItemWithStatus(itemId, speedMul, attackExpand, guiScale, rawPasses, flushBase, renderBase) ==
            NativeItem3DEngine.BindStatus.BOUND.name

    internal fun parseCompiledItemModel(
        cleanId: String,
        speedMul: Double,
        attackExpand: Double,
        guiScale: Double,
        rawPasses: List<*>,
        flushBase: Boolean,
        renderBase: Boolean
    ): NativeItem3DEngine.CompiledItemModel {
        val bakedPasses = ArrayList<NativeItem3DEngine.BakedPass>(rawPasses.size)
        var overlayCount = 0
        var geomCount = 0
        var totalVerts = 0

        for (rawPass in rawPasses) {
            val map = rawPass as? Map<*, *> ?: continue
            val passId = map["id"]?.toString() ?: "layer"
            val procType = map["proceduralType"]?.toString()?.trim()?.lowercase()
            val category = map["category"]?.toString()
                ?: if (procType == "surface_overlay") "overlay" else "geometry"
            val isOverlay = (category == "overlay")
            val visibleIn = map["visibleIn"]?.toString() ?: "all"

            val rawMat = map["material"]
            val matMap = rawMat as? Map<*, *> ?: emptyMap<Any?, Any?>()
            val presetId = (rawMat as? String)?.takeIf { it.isNotBlank() }
                ?: matMap["preset"]?.toString()?.takeIf { it.isNotBlank() }
            val preset = NativeItem3DEngine.getMaterialSpec(presetId)

            val shaderId = matMap["shader"]?.toString()?.takeIf { it.isNotBlank() } ?: preset?.shaderId
            val texStr = matMap["texture"]?.toString()?.takeIf { it.isNotBlank() }
                ?: preset?.texture
                ?: "epiphy:textures/effect/white_pixel.png"
            val defaultBlend = if (isOverlay) NativeItem3DEngine.BlendMode.TRANSLUCENT else NativeItem3DEngine.BlendMode.ADDITIVE
            val blendMode = if (matMap.containsKey("blend")) {
                NativeItem3DEngine.BlendMode.parseOrWarn(matMap["blend"]?.toString(), "$cleanId/$passId")
            } else {
                preset?.blendMode ?: defaultBlend
            }
            // 表面贴合覆层默认采用点采样（blur=false）与深度写入/即时刷写，防止像素遮罩双线性晕染溢出并保证后方轨道层被深度正确遮挡
            val blur = (matMap["blur"] as? Boolean) ?: preset?.blur ?: !isOverlay
            val cull = (matMap["cull"] as? Boolean) ?: preset?.cull ?: false
            val depthTest = (matMap["depthTest"] as? Boolean) ?: preset?.depthTest ?: true
            val depthWrite = (matMap["depthWrite"] as? Boolean) ?: preset?.depthWrite ?: isOverlay
            val flushAfter = (matMap["flushAfter"] as? Boolean) ?: (isOverlay && (shaderId != null || depthWrite))

            val trMap = map["transform"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
            val trMode = trMap["mode"]?.toString() ?: "identity"

            val xyzUv: FloatArray
            val rgba: IntArray

            val rawVerts = map["xyzUv"] as? List<*>
            val rawCols = map["rgba"] as? List<*>
            if (rawVerts != null && rawCols != null) {
                val vertCount = rawCols.size
                if (vertCount == 0 || (vertCount and 3) != 0 || rawVerts.size < vertCount * 5) continue

                val parsedXyzUv = FloatArray(vertCount * 5)
                var finiteOk = true
                for (i in parsedXyzUv.indices) {
                    val f = (rawVerts[i] as? Number)?.toFloat() ?: Float.NaN
                    if (!f.isFinite()) {
                        finiteOk = false
                        break
                    }
                    parsedXyzUv[i] = f
                }
                if (!finiteOk) continue

                val parsedRgba = IntArray(vertCount)
                for (i in 0 until vertCount) {
                    parsedRgba[i] = (rawCols[i] as? Number)?.toLong()?.toInt() ?: -1
                }
                xyzUv = parsedXyzUv
                rgba = parsedRgba
            } else if (!procType.isNullOrEmpty()) {
                val baked = bakeProceduralMeshFromMap(procType, map, bakeAroundOrigin = (trMode != "identity")) ?: continue
                xyzUv = baked.vertexXyzUv
                rgba = baked.vertexRgba
            } else {
                continue
            }

            val trSpec = NativeItem3DEngine.TransformSpec(
                mode = trMode,
                cx = numF(trMap["cx"], 0.5f),
                cy = numF(trMap["cy"], 0.5f),
                cz = numF(trMap["cz"], 0.5f),
                axisDirX = numF(trMap["axisDirX"], 1.0f),
                axisDirY = numF(trMap["axisDirY"], 0.0f),
                axisAngleRad = numF(trMap["axisAngleRad"], 0.0f),
                tiltU = numF(trMap["tiltU"], 0.0f),
                tiltV = numF(trMap["tiltV"], 0.0f),
                spinSpeed = numF(trMap["spinSpeed"], 0.0f),
                bobAmp = numF(trMap["bobAmp"], 0.0f),
                bobFreq = numF(trMap["bobFreq"], 0.0f),
                bobPhase = numF(trMap["bobPhase"], 0.0f),
                scaleWithAttack = trMap["scaleWithAttack"]?.toString() ?: "uniform"
            )

            val uniformList = ArrayList<Pair<String, NativeItem3DEngine.UniformBinding>>()
            val uMap = map["uniforms"] as? Map<*, *>
            if (uMap != null) {
                for ((uk, uv) in uMap) {
                    val uName = uk?.toString() ?: continue
                    val parsed = parseUniformBinding(uv) ?: continue
                    uniformList.add(uName to parsed)
                }
            }

            val overrideFactory = renderTypeFactoryOverrideForTest
            val rt = if (overrideFactory != null) {
                overrideFactory(shaderId, texStr, blendMode, blur, cull, depthWrite, depthTest)
            } else {
                NativeItem3DEngine.getOrCreateRenderType(shaderId, texStr, blendMode, blur, cull, depthWrite, depthTest)
            }
            bakedPasses.add(
                NativeItem3DEngine.BakedPass(
                    id = passId,
                    isOverlay = isOverlay,
                    visibleIn = visibleIn,
                    renderType = rt,
                    shaderId = shaderId,
                    depthTest = depthTest,
                    flushAfter = flushAfter,
                    uniforms = uniformList,
                    transform = trSpec,
                    vertexXyzUv = xyzUv,
                    vertexRgba = rgba
                )
            )
            totalVerts += rgba.size
            if (isOverlay) overlayCount++ else geomCount++
        }

        return NativeItem3DEngine.CompiledItemModel(
            itemId = cleanId,
            renderBase = renderBase,
            flushBase = flushBase,
            speedMul = speedMul.toFloat().let { if (it.isFinite()) it else 1.0f },
            attackExpand = attackExpand.toFloat().let { if (it.isFinite()) it else 0.0f },
            guiScale = guiScale.toFloat().let { if (it.isFinite()) it else 0.86f },
            passes = bakedPasses,
            overlayCount = overlayCount,
            geometryCount = geomCount,
            totalVertices = totalVerts
        )
    }

    private fun bakeProceduralMeshFromMap(
        procType: String,
        map: Map<*, *>,
        bakeAroundOrigin: Boolean = false
    ): ProceduralItemMeshBuilder.BakedMeshArrays? {
        val color = (map["color"] as? Number)?.toLong()?.toInt() ?: 0xFFFFFFFF.toInt()
        val colorEnd = (map["colorEnd"] as? Number)?.toLong()?.toInt() ?: color
        val cx = if (bakeAroundOrigin) 0.0f else numF(map["cx"], 0.5f)
        val cy = if (bakeAroundOrigin) 0.0f else numF(map["cy"], 0.5f)
        val cz = if (bakeAroundOrigin) 0.0f else numF(map["cz"], 0.5f)
        return when (procType) {
            "surface_overlay" -> ProceduralItemMeshBuilder.buildSurfaceOverlay(
                minX = numF(map["minX"], 0.0f),
                minY = numF(map["minY"], 0.0f),
                maxX = numF(map["maxX"], 1.0f),
                maxY = numF(map["maxY"], 1.0f),
                centerZ = numF(map["cz"], 0.5f),
                thicknessOffset = numF(map["thicknessOffset"], 0.0318f),
                argbColor = color,
                front = (map["front"] as? Boolean) ?: true,
                back = (map["back"] as? Boolean) ?: true
            )
            "ribbon_ring" -> ProceduralItemMeshBuilder.buildRibbonRing(
                cx = cx, cy = cy, cz = cz,
                radius = numF(map["radius"], 0.16f),
                width = numF(map["width"], 0.01f),
                segments = (map["segments"] as? Number)?.toInt() ?: 32,
                argbColor = color,
                argbColorEnd = colorEnd,
                ellipticZ = numF(map["ellipticZ"], 1.0f),
                arcStartRad = numF(map["arcStart"], 0.0f),
                arcSpanRad = numF(map["arcSpan"], (Math.PI * 2.0).toFloat()),
                waveAmp = numF(map["waveAmp"], 0.0f),
                waveFreq = numF(map["waveFreq"], 3.0f),
                crossPlane = (map["crossPlane"] as? Boolean) ?: true,
                ticks = (map["ticks"] as? Number)?.toInt() ?: 0
            )
            "ribbon_helix" -> ProceduralItemMeshBuilder.buildRibbonHelix(
                cx = cx, cy = cy, cz = cz,
                radius = numF(map["radius"], 0.14f),
                length = numF(map["length"], 0.70f),
                width = numF(map["width"], 0.008f),
                turns = numF(map["turns"], 1.8f),
                strands = (map["strands"] as? Number)?.toInt() ?: 2,
                segments = (map["segments"] as? Number)?.toInt() ?: 36,
                argbColor = color,
                argbColorEnd = colorEnd,
                minRadius = numF(map["minRadius"], -1f),
                ellipticZ = numF(map["ellipticZ"], 1.0f),
                taperPower = numF(map["taperPower"], 0.78f),
                startOffset = numF(map["startOffset"], Float.NaN)
            )
            "sprite_cluster" -> {
                val palList = (map["palette"] as? List<*>)?.mapNotNull { (it as? Number)?.toLong()?.toInt() }
                ProceduralItemMeshBuilder.buildSpriteCluster(
                    cx = cx, cy = cy, cz = cz,
                    spreadRadius = numF(map["spreadRadius"], 0.18f),
                    spriteSize = numF(map["spriteSize"], 0.038f),
                    count = (map["count"] as? Number)?.toInt() ?: 6,
                    seed = (map["seed"] as? Number)?.toInt() ?: 1337,
                    argbColor = color,
                    orbitMin = numF(map["orbitMin"], -1f),
                    spriteMin = numF(map["spriteMin"], -1f),
                    spanStart = numF(map["spanStart"], -0.25f),
                    spanLength = numF(map["spanLength"], 0.50f),
                    ellipticZ = numF(map["ellipticZ"], 1.0f),
                    palette = if (!palList.isNullOrEmpty()) palList.toIntArray() else null
                )
            }
            else -> null
        }
    }

    private fun numF(raw: Any?, def: Float): Float {
        val f = (raw as? Number)?.toFloat() ?: return def
        return if (f.isFinite()) f else def
    }

    internal fun parseUniformBinding(raw: Any?): NativeItem3DEngine.UniformBinding? = when (raw) {
        is String -> when (raw) {
            "time" -> NativeItem3DEngine.UniformBinding.Time
            "viewYaw" -> NativeItem3DEngine.UniformBinding.ViewYaw
            "viewPitch" -> NativeItem3DEngine.UniformBinding.ViewPitch
            "viewYawPitch" -> NativeItem3DEngine.UniformBinding.ViewYawPitch
            "isGui" -> NativeItem3DEngine.UniformBinding.IsGui
            "attackProgress" -> NativeItem3DEngine.UniformBinding.AttackProgress
            else -> null
        }
        is Number -> {
            val f = raw.toFloat()
            if (f.isFinite()) NativeItem3DEngine.UniformBinding.Const1f(f) else null
        }
        is List<*> -> when (raw.size) {
            2 -> NativeItem3DEngine.UniformBinding.Const2f(numF(raw[0], 0f), numF(raw[1], 0f))
            3 -> NativeItem3DEngine.UniformBinding.Const3f(numF(raw[0], 0f), numF(raw[1], 0f), numF(raw[2], 0f))
            4 -> NativeItem3DEngine.UniformBinding.Const4f(numF(raw[0], 0f), numF(raw[1], 0f), numF(raw[2], 0f), numF(raw[3], 0f))
            else -> null
        }
        else -> null
    }
}
