// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.item

import dev.epiphy.api.v7.V7CapabilityExecutor
import dev.epiphy.api.v7.V7ResolvedStep
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * 原生 V7 `fx3d.item` 静态绑定能力执行器（正式接替已退役删除的 `Epiphy的-物品三维渲染器.js`）。
 *
 * 工作机制：
 * 1. 消费 `on = "fx3d.item"` 的 `op = "bind"` 与 `op = "unbind"` 静态步骤，支持在 `params` 中声明动态核心着色器、预设材质、局部像素坐标系（`frame`）及声明式几何图层（`layers`）；
 * 2. 将 `frame`（如 `pixelCanvas`、`pixelOrigin`、`axisDir`）自动换算至 `[0, 1]^3` 物品模型空间中心与主轴方位，再委托 [NativeItem3DBridge] 与 [ProceduralItemMeshBuilder] 烘焙为紧凑顶点数组；
 * 3. 记录每个 `programId` 绑定的物品与材质标识，在 [onProgramRevoked] 重载或撤销时原子卸载。
 *
 * 已知边界：
 * - 本执行器仅在客户端环境注册并生效；当双端共用清单在专用服务端提交时，由控制总线按 `CLIENT_ONLY_ON_SERVER -> SKIP_SIDE` 策略自动安全跳过。
 */
object Fx3DItemV7Executor : V7CapabilityExecutor {
    private val boundItemsByProgram = ConcurrentHashMap<String, MutableSet<String>>()
    private val boundMaterialsByProgram = ConcurrentHashMap<String, MutableSet<String>>()

    override fun applyStatic(step: V7ResolvedStep) {
        val targetItemId = step.target?.trim().orEmpty()
        if (targetItemId.isEmpty()) return

        when (step.op) {
            "unbind" -> {
                NativeItem3DBridge.unbindItem(targetItemId)
                boundItemsByProgram[step.programId]?.remove(targetItemId)
            }
            "bind" -> applyItemBind(step.programId, step.owner, targetItemId, step.params)
        }
    }

    override fun onProgramRevoked(programId: String) {
        boundItemsByProgram.remove(programId)?.forEach { itemId ->
            NativeItem3DBridge.unbindItem(itemId)
        }
        boundMaterialsByProgram.remove(programId)?.forEach { matId ->
            NativeItem3DBridge.unregisterMaterial(matId)
        }
    }

    private fun applyItemBind(programId: String, owner: String, itemId: String, params: Map<String, Any?>) {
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
        val speedMul = numD(motionMap["speed"], 1.0)
        val attackExpand = numD(motionMap["attackExpand"], 0.0)
        val guiScale = numD(lodMap["guiScale"], 0.86)

        // 解析局部像素画布坐标系（默认 64px 画布，原点居中 (0.5, 0.5, 0.5)，轴向朝右上或正 X）
        val canvas = numD(frameMap["pixelCanvas"], 64.0).coerceAtLeast(1.0)
        val rawOrigin = frameMap["pixelOrigin"] as? List<*>
        val baseCx = if (rawOrigin != null && rawOrigin.size >= 2) (numD(rawOrigin[0], canvas * 0.5) / canvas).toFloat() else 0.5f
        val baseCy = if (rawOrigin != null && rawOrigin.size >= 2) (1.0 - numD(rawOrigin[1], canvas * 0.5) / canvas).toFloat() else 0.5f
        val baseCz = if (rawOrigin != null && rawOrigin.size >= 3) numD(rawOrigin[2], 0.5).toFloat() else 0.5f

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

        val rawLayers = params["layers"] as? List<*> ?: emptyList<Any?>()
        val normalizedPasses = ArrayList<Map<String, Any?>>(rawLayers.size)

        for (rawLayer in rawLayers) {
            val lm = rawLayer as? Map<*, *> ?: continue
            val procType = (lm["proceduralType"] ?: lm["type"])?.toString()?.trim()?.lowercase() ?: continue
            val passId = lm["id"]?.toString() ?: procType
            val visibleIn = lm["visibleIn"]?.toString() ?: "all"
            val geom = lm["geometry"] as? Map<*, *> ?: lm
            val trIn = lm["transform"] as? Map<*, *> ?: emptyMap<Any?, Any?>()

            val axisOffsetPx = numD(trIn["axisOffset"], 0.0)
            val normOffset = (axisOffsetPx / canvas).toFloat()
            val cx = numD(lm["cx"], (baseCx + axX * normOffset).toDouble()).toFloat()
            val cy = numD(lm["cy"], (baseCy + axY * normOffset).toDouble()).toFloat()
            val cz = numD(lm["cz"], baseCz.toDouble()).toFloat()

            val passOut = LinkedHashMap<String, Any?>()
            passOut["id"] = passId
            passOut["proceduralType"] = procType
            passOut["visibleIn"] = visibleIn
            passOut["cx"] = cx
            passOut["cy"] = cy
            passOut["cz"] = cz

            val matRaw = lm["material"] ?: lm["mat"]
            when (matRaw) {
                is Map<*, *> -> passOut["material"] = matRaw
                is String -> passOut["material"] = if (':' in matRaw) matRaw else "$owner:$matRaw"
                else -> {
                    val inlineMat = LinkedHashMap<String, Any?>()
                    lm["shader"]?.let { inlineMat["shader"] = it }
                    lm["texture"]?.let { inlineMat["texture"] = it }
                    lm["blend"]?.let { inlineMat["blend"] = it }
                    lm["depthWrite"]?.let { inlineMat["depthWrite"] = it }
                    lm["flushAfter"]?.let { inlineMat["flushAfter"] = it }
                    if (inlineMat.isNotEmpty()) passOut["material"] = inlineMat
                }
            }

            (lm["uniforms"] as? Map<*, *>)?.let { passOut["uniforms"] = it }

            val rawCol = geom["color"] ?: lm["color"]
            passOut["color"] = parseArgbInt(rawCol, geom["alpha"])

            when (procType) {
                "surface_overlay" -> {
                    val zFront = numD(geom["zFront"], Double.NaN)
                    val zBack = numD(geom["zBack"], Double.NaN)
                    if (zFront.isFinite() && zBack.isFinite()) {
                        passOut["cz"] = ((zFront + zBack) * 0.5).toFloat()
                        passOut["thicknessOffset"] = (kotlin.math.abs(zFront - zBack) * 0.5).toFloat()
                    } else {
                        passOut["thicknessOffset"] = numD(geom["thicknessOffset"], 0.0325).toFloat()
                    }
                }
                "ribbon_ring" -> {
                    val rawR = numD(geom["radius"], 0.55)
                    val rawW = numD(geom["width"], 0.06)
                    passOut["radius"] = (if (rawR > 2.0) rawR / canvas else rawR).toFloat()
                    passOut["width"] = (if (rawW > 0.25) rawW / canvas else rawW).toFloat()
                    passOut["segments"] = (geom["segments"] as? Number)?.toInt() ?: 24
                }
                "ribbon_helix" -> {
                    val rawR = numD(geom["radius"], 0.28)
                    val rawSpan = numD(geom["length"] ?: geom["span"], 0.85)
                    val rawW = numD(geom["width"], 0.045)
                    passOut["radius"] = (if (rawR > 2.0) rawR / canvas else rawR).toFloat()
                    passOut["length"] = (if (rawSpan > 2.0) rawSpan / canvas else rawSpan).toFloat()
                    passOut["width"] = (if (rawW > 0.25) rawW / canvas else rawW).toFloat()
                    passOut["turns"] = numD(geom["turns"], 1.8).toFloat()
                    val strandsVal = geom["strands"]
                    passOut["strands"] = when (strandsVal) {
                        is Number -> strandsVal.toInt()
                        is Collection<*> -> strandsVal.size.coerceAtLeast(1)
                        else -> 2
                    }
                    passOut["segments"] = ((geom["segments"] ?: geom["steps"]) as? Number)?.toInt() ?: 28
                }
                "sprite_cluster" -> {
                    val rawSpread = numD(geom["spreadRadius"] ?: geom["orbitMax"], 0.42)
                    val rawSize = numD(geom["spriteSize"] ?: geom["spriteMax"], 0.07)
                    passOut["spreadRadius"] = (if (rawSpread > 2.0) rawSpread / canvas else rawSpread).toFloat()
                    passOut["spriteSize"] = (if (rawSize > 0.4) rawSize / canvas else rawSize).toFloat()
                    passOut["count"] = (geom["count"] as? Number)?.toInt() ?: 6
                    passOut["seed"] = (geom["seed"] as? Number)?.toInt() ?: 1337
                }
            }

            val spinSpeed = numD(trIn["spinSpeed"] ?: lm["spinSpeed"], 0.0).toFloat()
            val bobAmpRaw = numD(trIn["bobAmp"] ?: lm["bobAmp"], 0.0)
            val bobAmp = (if (bobAmpRaw > 0.35) bobAmpRaw / canvas else bobAmpRaw).toFloat()
            val bobFreq = numD(trIn["bobFreq"] ?: lm["bobFreq"], 0.0).toFloat()
            val tiltU = numD(trIn["tiltU"] ?: lm["tiltU"], 0.0).toFloat()
            val tiltV = numD(trIn["tiltV"] ?: lm["tiltV"], 0.0).toFloat()
            val trMode = trIn["mode"]?.toString()
                ?: if (spinSpeed != 0f || tiltU != 0f || tiltV != 0f || bobAmp != 0f) "axis_orbit" else "identity"

            passOut["transform"] = linkedMapOf(
                "mode" to trMode,
                "cx" to cx,
                "cy" to cy,
                "cz" to cz,
                "axisDirX" to axX,
                "axisDirY" to axY,
                "axisAngleRad" to axisAngleRad,
                "tiltU" to tiltU,
                "tiltV" to tiltV,
                "spinSpeed" to spinSpeed,
                "bobAmp" to bobAmp,
                "bobFreq" to bobFreq,
                "scaleWithAttack" to (trIn["scaleWithAttack"]?.toString() ?: "uniform")
            )
            normalizedPasses.add(passOut)
        }

        val status = NativeItem3DBridge.bindCompiledItemWithStatus(
            itemId = itemId,
            speedMul = speedMul,
            attackExpand = attackExpand,
            guiScale = guiScale,
            rawPasses = normalizedPasses,
            flushBase = flushBase,
            renderBase = renderBase
        )
        if (status == "BOUND" || status == "PENDING_REGISTRY") {
            boundItemsByProgram.computeIfAbsent(programId) { ConcurrentHashMap.newKeySet() }.add(itemId)
        }
    }

    private fun numD(raw: Any?, def: Double): Double {
        val d = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().split(' ').firstOrNull()?.toDoubleOrNull()
            else -> null
        } ?: return def
        return if (d.isFinite()) d else def
    }

    private fun parseArgbInt(rawColor: Any?, rawAlpha: Any?): Int {
        val baseRgb = when (rawColor) {
            is Number -> rawColor.toLong().toInt()
            is String -> {
                val clean = rawColor.trim().removePrefix("#").removePrefix("0x").removePrefix("0X")
                clean.toLongOrNull(16)?.toInt() ?: 0xFFFFFF
            }
            else -> 0xFFFFFFFF.toInt()
        }
        val explicitA = (rawAlpha as? Number)?.toInt()?.coerceIn(0, 255)
        if (explicitA != null) {
            return (explicitA shl 24) or (baseRgb and 0x00FFFFFF)
        }
        val topA = (baseRgb ushr 24) and 0xFF
        return if (topA == 0) (0xFF shl 24) or (baseRgb and 0x00FFFFFF) else baseRgb
    }
}
