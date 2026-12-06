// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.item

import dev.epiphy.api.v7.PureDataGuard
import dev.epiphy.api.v7.V7CapabilityExecutor
import dev.epiphy.api.v7.V7ResolvedStep
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.api.v7.V7UnitContext
import dev.epiphy.core.world.LevelLookup
import dev.epiphy.fx3d.client.material.Fx3DRenderTypePool
import dev.epiphy.fx3d.common.Fx3DBlendMode
import net.minecraft.client.renderer.RenderType
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * 原生 V7 `fx3d.item` 静态绑定能力执行器。
 *
 * 原生化机制：
 * 1. 直接从 `V7ResolvedStep` 解算强类型 [NativeItem3DEngine.BakedPass] 与 [NativeItem3DEngine.CompiledItemModel] 并调用 [ProceduralItemMeshBuilder] 烘焙；
 * 2. 严格按 [V7ResolvedStep.common] 的 `units` 或 `frame.pixelCanvas` 执行像素比例换算与 [PureDataGuard.readItemLengthNormalized] 量纲提取；
 * 3. 支持圆环共轨标记（`markers` / `markerMaterial`）、多股异色异相螺旋与共轨节点（`strands` / `nodes` / `nodeMaterial`）及精灵簇多公转分组（`groups` / `orbitSpeeds`）。
 *
 * 已知边界：
 * - 本执行器仅在客户端环境注册并生效；当双端共用清单在专用服务端提交时，由控制总线按 `CLIENT_ONLY_ON_SERVER -> SKIP_SIDE` 策略跳过。
 */
object Fx3DItemV7Executor : V7CapabilityExecutor {
    private const val DEFAULT_RIBBON_TEXTURE = "epiphy:textures/effect/glow_ribbon.png"
    private const val DEFAULT_FLARE_TEXTURE = "epiphy:textures/effect/star_flare.png"

    private val boundItemsByProgram = ConcurrentHashMap<String, MutableSet<String>>()
    private val itemOwnerByItemId = ConcurrentHashMap<String, String>()
    private val boundMaterialsByProgram = ConcurrentHashMap<String, MutableSet<String>>()
    private val materialOwnerByMaterialId = ConcurrentHashMap<String, String>()

    private data class ResolvedPassMaterial(
        val renderType: RenderType,
        val shaderId: String?,
        val depthTest: Boolean,
        val flushAfter: Boolean,
        val vertexFormat: Fx3DRenderTypePool.MaterialVertexFormat = Fx3DRenderTypePool.MaterialVertexFormat.POSITION_COLOR_TEX
    )

    override fun additionalStaticResources(step: V7ResolvedStep): Set<String> {
        if (step.op != "bind") return emptySet()
        val materials = step.params["materials"] as? Map<*, *> ?: return emptySet()
        return materials.entries.mapNotNullTo(HashSet()) { (key, value) ->
            val name = key?.toString()?.trim().orEmpty()
            if (name.isEmpty() || value !is Map<*, *>) null
            else if (':' in name) name else "${step.owner}:$name"
        }
    }

    override fun applyStatic(step: V7ResolvedStep) {
        val rawTarget = step.target?.trim().orEmpty()
        val targetItemId = LevelLookup.parseResourceLocationCached(rawTarget)?.toString()
            ?: throw IllegalArgumentException("Program '${step.programId}': invalid item ResourceLocation '$rawTarget'")

        when (step.op) {
            "unbind" -> {
                val prevOwner = itemOwnerByItemId.remove(targetItemId)
                if (prevOwner != null) {
                    boundItemsByProgram[prevOwner]?.remove(targetItemId)
                }
                boundItemsByProgram[step.programId]?.remove(targetItemId)
                NativeItem3DBridge.unbindItem(targetItemId)
            }
            "bind" -> applyItemBind(step.programId, step.owner, targetItemId, step.common.units, step.params)
        }
    }

    override fun onProgramRevoked(programId: String) {
        boundItemsByProgram.remove(programId)?.forEach { itemId ->
            if (itemOwnerByItemId.remove(itemId, programId)) {
                NativeItem3DBridge.unbindItem(itemId)
            }
        }
        boundMaterialsByProgram.remove(programId)?.forEach { matId ->
            if (materialOwnerByMaterialId.remove(matId, programId)) {
                NativeItem3DBridge.unregisterMaterial(matId)
            }
        }
    }

    private fun resolveLayerMaterial(
        cleanItemId: String,
        passId: String,
        owner: String,
        matRaw: Any?,
        layerMap: Map<*, *>?,
        isOverlay: Boolean,
        defaultTexture: String
    ): ResolvedPassMaterial {
        val matMap = matRaw as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val presetRef = when (matRaw) {
            is String -> matRaw.trim().takeIf { it.isNotEmpty() }?.let { if (':' in it) it else "$owner:$it" }
            else -> matMap["preset"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { if (':' in it) it else "$owner:$it" }
        }
        val preset = Fx3DRenderTypePool.getMaterialSpec(presetRef)
        val v7MatBody = if (preset == null && presetRef != null) {
            runCatching {
                dev.epiphy.core.EpiphyRuntime.v7Runtime.getDefined(dev.epiphy.api.v7.V7DefineKind.MATERIAL, presetRef)?.body
            }.getOrNull()
        } else {
            null
        }

        val shaderId = (matMap["shader"] ?: layerMap?.get("shader"))?.toString()?.takeIf { it.isNotBlank() }
            ?: preset?.shaderId()
            ?: v7MatBody?.get("shader")?.toString()?.takeIf { it.isNotBlank() }
        if (shaderId != null) {
            val qualifiedShaderId = if (':' in shaderId) shaderId else "$owner:$shaderId"
            val v7ShaderDef = runCatching {
                dev.epiphy.core.EpiphyRuntime.v7Runtime.getDefined(dev.epiphy.api.v7.V7DefineKind.SHADER, qualifiedShaderId)?.body
                    ?: dev.epiphy.core.EpiphyRuntime.v7Runtime.getDefined(dev.epiphy.api.v7.V7DefineKind.SHADER, shaderId)?.body
            }.getOrNull()
            if (v7ShaderDef != null) {
                val fmt = v7ShaderDef["vertexFormat"]?.toString() ?: "POSITION_COLOR_TEX"
                val uniforms = (v7ShaderDef["uniforms"] as? List<*>) ?: emptyList<Any?>()
                NativeItem3DBridge.registerShader(shaderId, fmt, uniforms)
            }
        }
        val texStr = (matMap["texture"] ?: layerMap?.get("texture"))?.toString()?.takeIf { it.isNotBlank() }
            ?: preset?.texture()
            ?: v7MatBody?.get("texture")?.toString()?.takeIf { it.isNotBlank() }
            ?: defaultTexture
        val defaultBlend = if (isOverlay) Fx3DBlendMode.TRANSLUCENT else Fx3DBlendMode.ADDITIVE
        val explicitBlendRaw = (matMap["blend"] ?: layerMap?.get("blend") ?: v7MatBody?.get("blend"))?.toString()
        val blendMode = if (!explicitBlendRaw.isNullOrBlank()) {
            Fx3DBlendMode.parseOrWarn(explicitBlendRaw, "$cleanItemId/$passId", defaultBlend)
        } else {
            preset?.blendMode() ?: defaultBlend
        }
        val blur = ((matMap["blur"] ?: layerMap?.get("blur") ?: v7MatBody?.get("blur")) as? Boolean) ?: preset?.blur() ?: !isOverlay
        val cull = ((matMap["cull"] ?: layerMap?.get("cull") ?: v7MatBody?.get("cull")) as? Boolean) ?: preset?.cull() ?: false
        val depthTest = ((matMap["depthTest"] ?: layerMap?.get("depthTest") ?: v7MatBody?.get("depthTest")) as? Boolean) ?: preset?.depthTest() ?: true
        val depthWrite = ((matMap["depthWrite"] ?: layerMap?.get("depthWrite") ?: v7MatBody?.get("depthWrite")) as? Boolean) ?: preset?.depthWrite() ?: isOverlay
        val flushAfter = ((matMap["flushAfter"] ?: layerMap?.get("flushAfter") ?: v7MatBody?.get("flushAfter")) as? Boolean) ?: (isOverlay && (shaderId != null || depthWrite))

        val vertexFmtRaw = (matMap["vertexFormat"] ?: layerMap?.get("vertexFormat") ?: v7MatBody?.get("vertexFormat"))?.toString()?.trim()
        val vertexFormat = when {
            vertexFmtRaw.equals("NEW_ENTITY", ignoreCase = true) || vertexFmtRaw.equals("ENTITY", ignoreCase = true) ->
                Fx3DRenderTypePool.MaterialVertexFormat.NEW_ENTITY
            !vertexFmtRaw.isNullOrBlank() ->
                Fx3DRenderTypePool.MaterialVertexFormat.POSITION_COLOR_TEX
            else ->
                preset?.vertexFormat() ?: Fx3DRenderTypePool.MaterialVertexFormat.POSITION_COLOR_TEX
        }

        val rt = NativeItem3DBridge.resolvePassRenderType(shaderId, texStr, blendMode, blur, cull, depthWrite, depthTest, vertexFormat)
        return ResolvedPassMaterial(rt, shaderId, depthTest, flushAfter, vertexFormat)
    }

    private fun applyItemBind(
        programId: String,
        owner: String,
        itemId: String,
        stepUnits: V7UnitContext,
        params: Map<String, Any?>
    ) {
        val cleanItemId = itemId

        // 1. 可选动态核心着色器声明
        (params["shaders"] as? Iterable<*>)?.forEach { item ->
            val sm = item as? Map<*, *> ?: return@forEach
            val sid = sm["id"]?.toString()?.trim().orEmpty()
            if (sid.isNotEmpty()) {
                val fmt = sm["vertexFormat"]?.toString() ?: "POSITION_COLOR_TEX"
                val uniforms = (sm["uniforms"] as? List<*>) ?: emptyList<Any?>()
                NativeItem3DBridge.registerShader(sid, fmt, uniforms)
            }
        }

        // 2. 可选材质预设注册
        (params["materials"] as? Map<*, *>)?.forEach { (mk, mv) ->
            val matName = mk?.toString()?.trim().orEmpty()
            val matSpec = mv as? Map<*, *> ?: return@forEach
            if (matName.isNotEmpty()) {
                val fullMatId = if (':' in matName) matName else "$owner:$matName"
                if (NativeItem3DBridge.registerMaterial(fullMatId, matSpec)) {
                    val prevOwner = materialOwnerByMaterialId.put(fullMatId, programId)
                    if (prevOwner != null && prevOwner != programId) {
                        boundMaterialsByProgram[prevOwner]?.remove(fullMatId)
                    }
                    boundMaterialsByProgram.computeIfAbsent(programId) { ConcurrentHashMap.newKeySet() }.add(fullMatId)
                }
            }
        }

        val modelMap = params["model"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val motionMap = params["motion"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val lodMap = params["lod"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val frameMap = params["frame"] as? Map<*, *> ?: emptyMap<Any?, Any?>()

        val renderBase = (modelMap["renderBase"] as? Boolean) ?: true
        val flushBase = (modelMap["flushBase"] as? Boolean) ?: true
        val speedMul = numF(motionMap["speed"], 1.0f)
        val attackExpand = numF(motionMap["attackExpand"], 0.0f)
        val guiScale = numF(lodMap["guiScale"], 0.86f)

        val explicitCanvas = (frameMap["pixelCanvas"] as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 1.0 }
        val canvas = explicitCanvas ?: stepUnits.itemLengthUnit.pixelsPerUnit
        val effectiveUnits = when (explicitCanvas?.toInt()) {
            16 -> stepUnits.copy(itemLengthUnit = V7UnitContext.ItemLengthUnit.PX_16)
            32 -> stepUnits.copy(itemLengthUnit = V7UnitContext.ItemLengthUnit.PX_32)
            64 -> stepUnits.copy(itemLengthUnit = V7UnitContext.ItemLengthUnit.PX_64)
            1 -> stepUnits.copy(itemLengthUnit = V7UnitContext.ItemLengthUnit.UNIT)
            else -> stepUnits
        }

        fun readLen(raw: Any?, defaultNormalized: Float, hint: String): Float {
            if (raw == null) return defaultNormalized
            if (raw is V7TypedValue.ItemLength) return raw.normalizedUnits.toFloat()
            if (explicitCanvas != null && explicitCanvas !in setOf(1.0, 16.0, 32.0, 64.0) && raw is Number) {
                val d = raw.toDouble()
                return if (d.isFinite()) (d / canvas).toFloat() else defaultNormalized
            }
            return PureDataGuard.readItemLengthNormalized(raw, effectiveUnits, defaultNormalized, hint)
        }

        val rawOrigin = frameMap["pixelOrigin"] as? List<*>
        val rawNormOrigin = frameMap["origin"] as? List<*>
        val baseCx = when {
            rawNormOrigin != null && rawNormOrigin.size >= 2 -> numD(rawNormOrigin[0], 0.5).toFloat()
            rawOrigin != null && rawOrigin.size >= 2 -> (numD(rawOrigin[0], canvas * 0.5) / canvas).toFloat()
            else -> 0.5f
        }
        val baseCy = when {
            rawNormOrigin != null && rawNormOrigin.size >= 2 -> numD(rawNormOrigin[1], 0.5).toFloat()
            rawOrigin != null && rawOrigin.size >= 2 -> (1.0 - numD(rawOrigin[1], canvas * 0.5) / canvas).toFloat()
            else -> 0.5f
        }
        val baseCz = when {
            rawNormOrigin != null && rawNormOrigin.size >= 3 -> numD(rawNormOrigin[2], 0.5).toFloat()
            rawOrigin != null && rawOrigin.size >= 3 -> numD(rawOrigin[2], 0.5).toFloat()
            else -> 0.5f
        }

        val rawAxis = frameMap["axisDir"] as? List<*>
        var axX = if (rawAxis != null && rawAxis.size >= 2) numD(rawAxis[0], 1.0).toFloat() else 1.0f
        var axY = if (rawAxis != null && rawAxis.size >= 2) numD(rawAxis[1], 0.0).toFloat() else 0.0f
        val axLen = hypot(axX.toDouble(), axY.toDouble()).toFloat()
        if (axLen > 1e-4f) {
            axX /= axLen
            axY /= axLen
        } else {
            axX = 1.0f
            axY = 0.0f
        }
        val axisAngleRad = atan2(axY.toDouble(), axX.toDouble()).toFloat()

        val rawLayers = params["layers"] as? List<*> ?: return
        val bakedPasses = ArrayList<NativeItem3DEngine.BakedPass>(rawLayers.size * 2)
        var overlayCount = 0
        var geomCount = 0
        var totalVerts = 0

        fun appendPass(
            id: String,
            isOverlay: Boolean,
            visibleScope: NativeItem3DEngine.VisibleScope,
            mat: ResolvedPassMaterial,
            uniforms: List<Pair<String, NativeItem3DEngine.UniformBinding>>,
            trSpec: NativeItem3DEngine.TransformSpec,
            mesh: ProceduralItemMeshBuilder.BakedMeshArrays
        ) {
            if (mesh.vertexCount <= 0) return
            bakedPasses.add(
                NativeItem3DEngine.BakedPass(
                    id = id,
                    isOverlay = isOverlay,
                    visibleScope = visibleScope,
                    renderType = mat.renderType,
                    shaderId = mat.shaderId,
                    depthTest = mat.depthTest,
                    flushAfter = mat.flushAfter,
                    uniforms = uniforms,
                    transform = trSpec,
                    vertexXyzUv = mesh.vertexXyzUv,
                    vertexRgba = mesh.vertexRgba,
                    vertexFormat = mat.vertexFormat
                )
            )
            totalVerts += mesh.vertexCount
            if (isOverlay) overlayCount++ else geomCount++
        }

        for (rawLayer in rawLayers) {
            val lm = rawLayer as? Map<*, *> ?: continue
            if ((lm["enabled"] as? Boolean) == false) continue
            val procType = (lm["proceduralType"] ?: lm["type"])?.toString()?.trim()?.lowercase(Locale.ROOT) ?: continue
            val isOverlay = (procType == "surface_overlay" || lm["category"]?.toString() == "overlay")
            val passId = lm["id"]?.toString() ?: procType
            val visibleScope = NativeItem3DEngine.VisibleScope.fromWire(lm["visibleIn"]?.toString())
            val geom = lm["geometry"] as? Map<*, *> ?: lm
            val trIn = lm["transform"] as? Map<*, *> ?: emptyMap<Any?, Any?>()

            val normOffset = readLen(trIn["axisOffset"], 0.0f, "$passId.axisOffset")
            val normZOff = readLen(trIn["zOffset"], 0.0f, "$passId.zOffset")
            val cx = if (lm["cx"] != null) numF(lm["cx"], 0.5f) else (baseCx + axX * normOffset)
            val cy = if (lm["cy"] != null) numF(lm["cy"], 0.5f) else (baseCy + axY * normOffset)
            val cz = if (lm["cz"] != null) numF(lm["cz"], 0.5f) else (baseCz + normZOff)

            val bobAmp = readLen(trIn["bobAmp"] ?: lm["bobAmp"], 0.0f, "$passId.bobAmp")
            val defaultTrMode = when {
                isOverlay -> NativeItem3DEngine.ItemTransformMode.IDENTITY
                bobAmp != 0.0f -> NativeItem3DEngine.ItemTransformMode.LOCAL_AXIS_BOB
                else -> NativeItem3DEngine.ItemTransformMode.LOCAL_AXIS
            }
            val rawTrMode = trIn["mode"]?.toString()
            val trMode = if (rawTrMode == null || rawTrMode.equals("axis_orbit", ignoreCase = true)) {
                defaultTrMode
            } else {
                NativeItem3DEngine.ItemTransformMode.fromWire(rawTrMode, defaultTrMode)
            }
            val bakeAroundOrigin = (trMode != NativeItem3DEngine.ItemTransformMode.IDENTITY)
            val meshCx = if (bakeAroundOrigin) 0.0f else cx
            val meshCy = if (bakeAroundOrigin) 0.0f else cy
            val meshCz = if (bakeAroundOrigin) 0.0f else cz

            val defaultAlpha = (geom["alpha"] as? Number)?.toInt()
            val colorArgb = parseArgbInt(geom["color"] ?: lm["color"], defaultAlpha ?: if (isOverlay) 255 else 164)
            val colorEndArgb = (geom["colorEnd"] ?: lm["colorEnd"])?.let { parseArgbInt(it, defaultAlpha ?: 164) } ?: colorArgb
            val coreColorArgb = (geom["coreColor"] ?: lm["coreColor"])?.let { parseArgbInt(it, defaultAlpha ?: 164) } ?: colorArgb
            val coreColorEndArgb = (geom["coreColorEnd"] ?: lm["coreColorEnd"])?.let { parseArgbInt(it, defaultAlpha ?: 164) }
                ?: if (geom["colorEnd"] != null) colorEndArgb else coreColorArgb
            val crossAlpha = (geom["crossAlpha"] as? Number)?.toInt() ?: -1

            val defaultLayerTex = when (procType) {
                "surface_overlay" -> Fx3DRenderTypePool.DEFAULT_WHITE_TEXTURE
                "sprite_cluster" -> DEFAULT_FLARE_TEXTURE
                else -> DEFAULT_RIBBON_TEXTURE
            }
            val mainMat = resolveLayerMaterial(
                cleanItemId = cleanItemId,
                passId = passId,
                owner = owner,
                matRaw = lm["material"] ?: lm["mat"],
                layerMap = lm,
                isOverlay = isOverlay,
                defaultTexture = defaultLayerTex
            )
            val uniforms = NativeItem3DBridge.parseUniformMap(lm["uniforms"] as? Map<*, *>)

            val baseTrSpec = NativeItem3DEngine.TransformSpec(
                mode = trMode,
                cx = cx,
                cy = cy,
                cz = cz,
                axisDirX = axX,
                axisDirY = axY,
                axisAngleRad = axisAngleRad,
                tiltU = numF(trIn["tiltU"] ?: lm["tiltU"], 0.0f),
                tiltV = numF(trIn["tiltV"] ?: lm["tiltV"], 0.0f),
                spinSpeed = numF(
                    trIn["spinSpeed"] ?: lm["spinSpeed"],
                    when (procType) {
                        "ribbon_ring" -> 0.65f
                        "ribbon_helix" -> 1.15f
                        else -> 0.0f
                    }
                ),
                bobAmp = bobAmp,
                bobFreq = numF(trIn["bobFreq"] ?: lm["bobFreq"], if (bobAmp != 0f) 1.1f else 0.0f),
                bobPhase = numF(trIn["bobPhase"] ?: lm["bobPhase"], 0.0f),
                scaleWithAttack = NativeItem3DEngine.AttackScaleMode.fromWire(
                    trIn["scaleWithAttack"]?.toString()
                        ?: if (procType == "ribbon_helix" || procType == "sprite_cluster") "radial" else "uniform"
                )
            )

            when (procType) {
                "surface_overlay" -> {
                    val zFront = numD(geom["zFront"], Double.NaN)
                    val zBack = numD(geom["zBack"], Double.NaN)
                    var effCz = cz
                    val thickness = if (zFront.isFinite() && zBack.isFinite()) {
                        effCz = ((zFront + zBack) * 0.5).toFloat()
                        (abs(zFront - zBack) * 0.5).toFloat()
                    } else {
                        numF(geom["thicknessOffset"], 0.0318f)
                    }
                    val mesh = ProceduralItemMeshBuilder.buildSurfaceOverlay(
                        numF(geom["minX"] ?: geom["x0"], 0.0f),
                        numF(geom["minY"] ?: geom["y0"], 0.0f),
                        numF(geom["maxX"] ?: geom["x1"], 1.0f),
                        numF(geom["maxY"] ?: geom["y1"], 1.0f),
                        effCz,
                        thickness,
                        colorArgb,
                        (geom["front"] as? Boolean) ?: true,
                        (geom["back"] as? Boolean) ?: true
                    )
                    appendPass(passId, true, visibleScope, mainMat, uniforms, baseTrSpec.copy(cz = effCz), mesh)
                }

                "ribbon_ring" -> {
                    val radiusNorm = readLen(geom["radius"], 0.125f, "$passId.radius")
                    val widthNorm = readLen(geom["width"], 0.009f, "$passId.width")
                    val ellZ = numF(geom["ellipticZ"], 1.0f)
                    val arcStart = numF(geom["arcStart"], 0.0f)
                    val arcSpan = numF(geom["arcSpan"], (PI * 2.0).toFloat())
                    val waveAmpNorm = readLen(geom["waveAmp"], 0.0f, "$passId.waveAmp")
                    val waveFreq = numF(geom["waveFreq"], 3.0f)
                    val gradCycles = geom["gradientCycles"]?.let { numF(it, Float.NaN) } ?: Float.NaN
                    val pulseAmp = numF(geom["pulseAmp"], 0.0f)
                    val pulseFreq = numF(geom["pulseFreq"], 2.0f)
                    val ticks = (geom["ticks"] as? Number)?.toInt() ?: 0
                    val tickRatio = numF(geom["tickWidthRatio"], 0.44f)
                    val tickMajOut = geom["tickMajorOut"]?.let { readLen(it, -1f, "$passId.tickMajorOut") }
                        ?: (1.15 / canvas).toFloat()
                    val tickMinOut = geom["tickMinorOut"]?.let { readLen(it, -1f, "$passId.tickMinorOut") }
                        ?: (0.68 / canvas).toFloat()
                    val tickMajIn = geom["tickMajorIn"]?.let { readLen(it, -1f, "$passId.tickMajorIn") }
                        ?: (0.52 / canvas).toFloat()
                    val tickMinIn = geom["tickMinorIn"]?.let { readLen(it, -1f, "$passId.tickMinorIn") }
                        ?: (0.25 / canvas).toFloat()

                    val ringMesh = ProceduralItemMeshBuilder.buildRibbonRing(
                        meshCx,
                        meshCy,
                        meshCz,
                        radiusNorm,
                        widthNorm,
                        (geom["segments"] as? Number)?.toInt() ?: 36,
                        colorArgb,
                        colorEndArgb,
                        ellZ,
                        arcStart,
                        arcSpan,
                        waveAmpNorm,
                        waveFreq,
                        (geom["crossPlane"] as? Boolean) ?: true,
                        ticks,
                        coreColorArgb,
                        coreColorEndArgb,
                        crossAlpha,
                        gradCycles,
                        pulseAmp,
                        pulseFreq,
                        tickRatio,
                        tickMajOut,
                        tickMinOut,
                        tickMajIn,
                        tickMinIn
                    )
                    appendPass(passId, false, visibleScope, mainMat, uniforms, baseTrSpec, ringMesh)

                    val markerCount = (geom["markers"] as? Number)?.toInt() ?: 0
                    if (markerCount > 0) {
                        val markerAlpha = (geom["markerAlpha"] as? Number)?.toInt() ?: 162
                        val markerCol = parseArgbInt(geom["markerColor"] ?: geom["coreColor"] ?: geom["color"], markerAlpha)
                        val markerMesh = ProceduralItemMeshBuilder.buildRibbonRingMarkers(
                            meshCx,
                            meshCy,
                            meshCz,
                            radiusNorm,
                            ellZ,
                            markerCount,
                            readLen(geom["markerRadius"], (2.20 / canvas).toFloat(), "$passId.markerRadius"),
                            arcStart,
                            arcSpan,
                            numF(geom["markerPhase"], 0.35f),
                            waveAmpNorm,
                            waveFreq,
                            markerCol
                        )
                        val markerMat = resolveLayerMaterial(
                            cleanItemId = cleanItemId,
                            passId = "$passId:markers",
                            owner = owner,
                            matRaw = lm["markerMaterial"],
                            layerMap = null,
                            isOverlay = false,
                            defaultTexture = DEFAULT_FLARE_TEXTURE
                        )
                        appendPass("$passId:markers", false, visibleScope, markerMat, emptyList(), baseTrSpec, markerMesh)
                    }
                }

                "ribbon_helix" -> {
                    val radiusNorm = readLen(geom["radius"], 0.07f, "$passId.radius")
                    val lengthNorm = readLen(geom["length"] ?: geom["span"], 0.625f, "$passId.length")
                    val widthNorm = readLen(geom["width"], 0.0078f, "$passId.width")
                    val startNorm = readLen(geom["start"], 0.0f, "$passId.start")
                    val minR = geom["minRadius"]?.let { readLen(it, -1f, "$passId.minRadius") } ?: -1f
                    val ellZ = numF(geom["ellipticZ"], 1.0f)
                    val taper = numF(geom["taperPower"], 0.78f)
                    val turns = numF(geom["turns"], 1.8f)
                    val freqPerUnit = geom["freq"]?.let { (numD(it, Double.NaN) * canvas).toFloat() } ?: Float.NaN
                    val pulseAmp = numF(geom["pulseAmp"], 0.0f)
                    val pulseFreq = numF(geom["pulseFreq"], 2.0f)
                    val defaultNodes = (geom["nodes"] as? Number)?.toInt() ?: 0
                    val defaultNodeRad = readLen(geom["nodeRadius"], (1.65 / canvas).toFloat(), "$passId.nodeRadius")
                    val defaultNodeAlpha = (geom["nodeAlpha"] as? Number)?.toInt() ?: 168

                    val strandsRaw = geom["strands"]
                    val strandSpecs: List<ProceduralItemMeshBuilder.HelixStrandSpec> = when (strandsRaw) {
                        is List<*> -> strandsRaw.mapIndexedNotNull { idx, elem ->
                            val sm = elem as? Map<*, *> ?: return@mapIndexedNotNull null
                            val stAlpha = (sm["alpha"] as? Number)?.toInt() ?: defaultAlpha ?: 162
                            val stCol = parseArgbInt(sm["color"] ?: geom["color"] ?: lm["color"], stAlpha)
                            val stColEnd = sm["colorEnd"]?.let { parseArgbInt(it, stAlpha) }
                                ?: geom["colorEnd"]?.let { parseArgbInt(it, stAlpha) }
                                ?: stCol
                            val stCore = sm["coreColor"]?.let { parseArgbInt(it, stAlpha) } ?: stCol
                            val stCoreEnd = sm["coreColorEnd"]?.let { parseArgbInt(it, stAlpha) }
                                ?: if (sm["colorEnd"] != null || geom["colorEnd"] != null) stColEnd else stCore
                            ProceduralItemMeshBuilder.HelixStrandSpec(
                                numF(sm["phase"], ((idx * PI * 2.0) / strandsRaw.size.coerceAtLeast(1)).toFloat()),
                                stCol,
                                stColEnd,
                                stCore,
                                stCoreEnd,
                                (sm["crossAlpha"] as? Number)?.toInt() ?: crossAlpha,
                                (sm["nodes"] as? Number)?.toInt() ?: defaultNodes,
                                sm["nodeRadius"]?.let { readLen(it, defaultNodeRad, "$passId.strandNodeRadius") } ?: defaultNodeRad,
                                (sm["nodeAlpha"] as? Number)?.toInt() ?: defaultNodeAlpha
                            )
                        }
                        is Number -> {
                            val n = strandsRaw.toInt().coerceIn(1, 6)
                            List(n) { idx ->
                                ProceduralItemMeshBuilder.HelixStrandSpec(
                                    ((idx * PI * 2.0) / n).toFloat(),
                                    colorArgb,
                                    colorEndArgb,
                                    coreColorArgb,
                                    coreColorEndArgb,
                                    crossAlpha,
                                    defaultNodes,
                                    defaultNodeRad,
                                    defaultNodeAlpha
                                )
                            }
                        }
                        else -> List(2) { idx ->
                            ProceduralItemMeshBuilder.HelixStrandSpec(
                                (idx * PI).toFloat(),
                                colorArgb,
                                colorEndArgb,
                                coreColorArgb,
                                coreColorEndArgb,
                                crossAlpha,
                                defaultNodes,
                                defaultNodeRad,
                                defaultNodeAlpha
                            )
                        }
                    }

                    val helixMesh = ProceduralItemMeshBuilder.buildRibbonHelix(
                        meshCx,
                        meshCy,
                        meshCz,
                        radiusNorm,
                        lengthNorm,
                        widthNorm,
                        turns,
                        strandSpecs.size,
                        ((geom["segments"] ?: geom["steps"]) as? Number)?.toInt() ?: 36,
                        colorArgb,
                        colorEndArgb,
                        minR,
                        ellZ,
                        taper,
                        startNorm,
                        freqPerUnit,
                        pulseAmp,
                        pulseFreq,
                        (geom["crossPlane"] as? Boolean) ?: true,
                        strandSpecs
                    )
                    appendPass(passId, false, visibleScope, mainMat, uniforms, baseTrSpec, helixMesh)

                    if (strandSpecs.any { it.nodes > 0 }) {
                        val nodeMesh = ProceduralItemMeshBuilder.buildRibbonHelixNodes(
                            meshCx,
                            meshCy,
                            meshCz,
                            radiusNorm,
                            lengthNorm,
                            turns,
                            minR,
                            ellZ,
                            taper,
                            startNorm,
                            freqPerUnit,
                            strandSpecs
                        )
                        val nodeMat = resolveLayerMaterial(
                            cleanItemId = cleanItemId,
                            passId = "$passId:nodes",
                            owner = owner,
                            matRaw = lm["nodeMaterial"] ?: lm["markerMaterial"],
                            layerMap = null,
                            isOverlay = false,
                            defaultTexture = DEFAULT_FLARE_TEXTURE
                        )
                        appendPass("$passId:nodes", false, visibleScope, nodeMat, emptyList(), baseTrSpec, nodeMesh)
                    }
                }

                "sprite_cluster" -> {
                    val palArray = (geom["palette"] as? List<*>)
                        ?.mapNotNull { elem -> elem?.let { parseArgbInt(it, null) } }
                        ?.takeIf { it.isNotEmpty() }
                        ?.toIntArray()
                    val orbMax = readLen(geom["spreadRadius"] ?: geom["orbitMax"], 0.14f, "$passId.spreadRadius")
                    val orbMin = geom["orbitMin"]?.let { readLen(it, -1f, "$passId.orbitMin") } ?: -1f
                    val sprMax = readLen(geom["spriteSize"] ?: geom["spriteMax"], 0.0375f, "$passId.spriteSize")
                    val sprMin = geom["spriteMin"]?.let { readLen(it, -1f, "$passId.spriteMin") } ?: -1f
                    val spanStart = readLen(geom["spanStart"], 0.0f, "$passId.spanStart")
                    val spanLen = readLen(geom["spanLength"], 0.50f, "$passId.spanLength")
                    val ellZ = numF(geom["ellipticZ"], 1.0f)
                    val count = (geom["count"] as? Number)?.toInt() ?: 6
                    val seed = (geom["seed"] as? Number)?.toInt() ?: 0

                    val rawSpeeds = ((trIn["orbitSpeeds"] ?: geom["orbitSpeeds"]) as? List<*>)?.mapNotNull { elem ->
                        elem?.let { numD(it, Double.NaN).takeIf(Double::isFinite)?.toFloat() }
                    }
                    val groups = (((geom["groups"] ?: trIn["groups"]) as? Number)?.toInt()
                        ?: rawSpeeds?.size
                        ?: 1).coerceIn(1, 8)
                    val orbitSpeeds = if (!rawSpeeds.isNullOrEmpty()) {
                        rawSpeeds
                    } else if (groups > 1) {
                        listOf(0.42f, -0.34f)
                    } else {
                        listOf(baseTrSpec.spinSpeed)
                    }

                    for (gi in 0 until groups) {
                        val clusterMesh = ProceduralItemMeshBuilder.buildSpriteCluster(
                            meshCx,
                            meshCy,
                            meshCz,
                            orbMax,
                            sprMax,
                            count,
                            seed,
                            colorArgb,
                            orbMin,
                            sprMin,
                            spanStart,
                            spanLen,
                            ellZ,
                            palArray,
                            gi,
                            groups
                        )
                        val groupPassId = if (groups > 1) "$passId:g$gi" else passId
                        val groupTr = baseTrSpec.copy(
                            spinSpeed = orbitSpeeds[gi % orbitSpeeds.size],
                            bobPhase = if (groups > 1) (gi * PI).toFloat() else baseTrSpec.bobPhase
                        )
                        appendPass(groupPassId, false, visibleScope, mainMat, uniforms, groupTr, clusterMesh)
                    }
                }
            }
        }

        val compiledModel = NativeItem3DEngine.CompiledItemModel(
            itemId = cleanItemId,
            renderBase = renderBase,
            flushBase = flushBase,
            speedMul = speedMul,
            attackExpand = attackExpand,
            guiScale = guiScale,
            passes = bakedPasses,
            overlayCount = overlayCount,
            geometryCount = geomCount,
            totalVertices = totalVerts
        )
        val status = NativeItem3DEngine.registerCompiledItemWithStatus(compiledModel)
        if (status == NativeItem3DEngine.BindStatus.BOUND || status == NativeItem3DEngine.BindStatus.PENDING_REGISTRY) {
            val prevOwner = itemOwnerByItemId.put(cleanItemId, programId)
            if (prevOwner != null && prevOwner != programId) {
                boundItemsByProgram[prevOwner]?.remove(cleanItemId)
            }
            boundItemsByProgram.computeIfAbsent(programId) { ConcurrentHashMap.newKeySet() }.add(cleanItemId)
        } else {
            throw IllegalArgumentException("Program '$programId': failed to bind fx3d.item target '$cleanItemId' (status=$status)")
        }
    }

    private fun numD(raw: Any?, def: Double): Double {
        val d = when (raw) {
            is V7TypedValue.Scalar -> raw.value
            is V7TypedValue.Angle -> raw.radians
            is V7TypedValue.AngularRate -> raw.radPerSec
            is Number -> raw.toDouble()
            is String -> raw.trim().split(' ').firstOrNull()?.toDoubleOrNull()
            else -> null
        } ?: return def
        return if (d.isFinite()) d else def
    }

    private fun numF(raw: Any?, def: Float): Float = numD(raw, def.toDouble()).toFloat()

    private fun parseArgbInt(rawColor: Any?, rawAlpha: Any?): Int {
        val baseArgb = PureDataGuard.readColorArgb(rawColor, 0xFFFFFFFF.toInt())
        val explicitA = (rawAlpha as? Number)?.toInt()?.coerceIn(0, 255)
        if (explicitA != null) {
            return (explicitA shl 24) or (baseArgb and 0x00FFFFFF)
        }
        val topA = (baseArgb ushr 24) and 0xFF
        return if (topA == 0) (0xFF shl 24) or (baseArgb and 0x00FFFFFF) else baseArgb
    }
}
