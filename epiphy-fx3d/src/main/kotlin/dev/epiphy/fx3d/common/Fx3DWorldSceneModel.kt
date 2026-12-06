// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.common

import dev.epiphy.api.io.BinaryWire
import dev.epiphy.api.spec.EpiphyProtocolSpec
import dev.epiphy.api.track.SceneTrackSpec
import dev.epiphy.api.track.SceneVarValue
import dev.epiphy.api.v7.PureDataGuard
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7DefineKind
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.world.LevelLookup
import java.util.Locale
import kotlin.math.roundToInt

/**
 * `epiphy-fx3d` 世界空间 3D 特效（`fx3d.world` 与 `fx3d.point_instance`）双端共享强类型场景模型与解析器。
 *
 * 原生化收敛设计：
 * 1. 变量与平滑插值通道直接复用 `:epiphy-api` 的 [SceneVarValue] 与 [SceneTrackSpec]（持有强类型枚举），消除与 `surface2d` 的重复定义；
 * 2. 混合模式与点实例化几何形态均收敛为强类型枚举（[Fx3DBlendMode]、[PointInstanceShape]），热路径零字符串匹配；
 * 3. 在入口统一通过 [PureDataGuard.assertPureDataTree] 阻断闭包与活体对象引用。
 *
 * 已知边界：
 * - 单帧信封最多包含 [Fx3DWorldConstants.MAX_SHAPES_PER_ENVELOPE] 个空间图元与 [Fx3DWorldConstants.MAX_VARS_PER_ENVELOPE] 个状态变量；
 * - 本包位于双端安全的 `common` 路径，零客户端渲染类依赖。
 */
object Fx3DWorldConstants {
    const val SUBCHANNEL_S2C_WORLD: String = "fx3d/s2c_world"
    const val BINARY_MAGIC: Int = 0x45504633 // "EPF3"
    const val BINARY_VERSION: Int = 2

    const val MAX_SHAPES_PER_ENVELOPE: Int = 16
    const val MAX_VARS_PER_ENVELOPE: Int = 32
    const val MAX_TRACKS_PER_ENVELOPE: Int = 16
    const val PLAYER_SINGLE_MAX_COST: Int = EpiphyProtocolSpec.FX3D_PLAYER_SINGLE_MAX_COST
    const val SYSTEM_SINGLE_MAX_COST: Int = EpiphyProtocolSpec.FX3D_SYSTEM_SINGLE_MAX_COST
    const val PLAYER_NAMESPACE_MAX_ACTIVE: Int = EpiphyProtocolSpec.FX3D_PLAYER_MAX_PER_NAMESPACE
    const val SYSTEM_TOTAL_MAX_ACTIVE: Int = EpiphyProtocolSpec.FX3D_SYSTEM_MAX_TOTAL
}

enum class Fx3DWorldAction(val code: Byte) {
    PUSH(1),
    PATCH(2),
    DEACTIVATE(3),
    CLEAR(4);

    companion object {
        fun fromCode(code: Byte): Fx3DWorldAction = entries.firstOrNull { it.code == code } ?: PUSH

        fun fromWire(raw: String?): Fx3DWorldAction = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "patch" -> PATCH
            "deactivate", "stop" -> DEACTIVATE
            "clear" -> CLEAR
            else -> PUSH
        }
    }
}

enum class Fx3DWorldLifeMode(val code: Byte) {
    TIMED(1),
    ACTIVE(2),
    PERSISTENT(3);

    companion object {
        fun fromCode(code: Byte): Fx3DWorldLifeMode = entries.firstOrNull { it.code == code } ?: TIMED

        fun fromWire(raw: String?): Fx3DWorldLifeMode = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "active", "channel" -> ACTIVE
            "persistent", "manual" -> PERSISTENT
            else -> TIMED
        }
    }
}

enum class Fx3DShapeKind(val code: Byte, val wireName: String, val baseCost: Int) {
    RING(1, "ring", 2),
    BEAM(2, "beam", 2),
    HELIX(3, "helix", 4),
    SPHERE(4, "sphere", 5),
    SHOCKWAVE(5, "shockwave", 4),
    POLY_RING(6, "poly_ring", 3),
    POINT_INSTANCE(7, "point_instance", 3);

    companion object {
        fun fromCode(code: Byte): Fx3DShapeKind = entries.firstOrNull { it.code == code } ?: RING

        fun fromWire(raw: String?): Fx3DShapeKind? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            null, "", "ring", "orbit" -> RING
            "beam", "pillar" -> BEAM
            "helix", "spiral" -> HELIX
            "sphere", "orb" -> SPHERE
            "shockwave", "dome" -> SHOCKWAVE
            "poly_ring", "polygon" -> POLY_RING
            "point_instance", "point_cloud" -> POINT_INSTANCE
            else -> null
        }
    }
}

data class Fx3DWorldShapeSpec(
    val id: String = "",
    val kind: Fx3DShapeKind = Fx3DShapeKind.RING,
    val radius: Float = 1.5f,
    val height: Float = 0.25f,
    val width: Float = 0.14f,
    val colorRgb: Int = 0x70E6FF,
    val alpha: Float = 0.85f,
    val speed: Float = 1.0f,
    val tiltXDeg: Float = 0.0f,
    val tiltYDeg: Float = 0.0f,
    val tiltZDeg: Float = 0.0f,
    val segments: Int = 24,
    val turns: Float = 2.0f,
    val offsetX: Float = 0.0f,
    val offsetY: Float = 0.0f,
    val offsetZ: Float = 0.0f,
    val texture: String = "",
    val blendMode: Fx3DBlendMode = Fx3DBlendMode.ADDITIVE,
    val seeThrough: Boolean = false,
    val expandFromRatio: Float = 0.15f,
    val polySides: Int = 6,
    val starStep: Int = 2,
    val pointShape: PointInstanceShape = PointInstanceShape.CROSS3,
    val pointCount: Int = 8,
    val seed: Int = 1337,
    val radiusVar: String = "",
    val alphaVar: String = "",
    val shaderId: String = "",
    val blur: Boolean = true,
    val cull: Boolean = false,
    val depthWrite: Boolean = false
)

data class Fx3DWorldEnvelope(
    val action: Fx3DWorldAction = Fx3DWorldAction.PUSH,
    val tier: String = "system",
    val namespace: String = "default",
    val group: String = "default",
    val slotId: String = "",
    val key: String = "",
    val dimension: String = "",
    val hasWorldPos: Boolean = false,
    val worldX: Double = 0.0,
    val worldY: Double = 0.0,
    val worldZ: Double = 0.0,
    val followEntityUuid: String = "",
    val offsetX: Float = 0.0f,
    val offsetY: Float = 0.0f,
    val offsetZ: Float = 0.0f,
    val lifeMode: Fx3DWorldLifeMode = Fx3DWorldLifeMode.TIMED,
    val stayMs: Int = 3000,
    val activeHoldMs: Int = 2000,
    val fadeInMs: Int = 200,
    val fadeOutMs: Int = 400,
    val priority: Int = 2,
    val maxDistance: Float = 96.0f,
    val restart: Boolean = false,
    val includeOnce: Boolean = true,
    val estimatedCost: Int = 2,
    val vars: Map<String, SceneVarValue> = emptyMap(),
    val tracks: List<SceneTrackSpec> = emptyList(),
    val shapes: List<Fx3DWorldShapeSpec> = emptyList()
)

object Fx3DWorldEnvelopeParser {

    @JvmStatic
    fun parsePureEnvelope(rawInput: Map<*, *>, forcedAction: Fx3DWorldAction? = null): Fx3DWorldEnvelope {
        PureDataGuard.assertPureDataTree(rawInput, "fx3d.world.envelope")

        val stringKeyed = LinkedHashMap<String, Any?>(rawInput.size)
        for ((k, v) in rawInput) {
            if (k != null) stringKeyed[k.toString()] = v
        }

        val presetName = stringKeyed["preset"]?.toString()?.trim().orEmpty()
        val mergedRaw: Map<String, Any?> = if (presetName.isNotEmpty()) {
            val presetMap = resolvePurePresetMap(presetName, V7Capability.FX3D_WORLD)
            if (presetMap != null) {
                val combined = LinkedHashMap<String, Any?>(presetMap.size + stringKeyed.size)
                combined.putAll(presetMap)
                combined.putAll(stringKeyed)
                combined
            } else {
                stringKeyed
            }
        } else {
            stringKeyed
        }

        val action = forcedAction ?: Fx3DWorldAction.fromWire(
            (mergedRaw["action"] ?: mergedRaw["act"])?.toString()
        )
        val tier = when (mergedRaw["tier"]?.toString()?.trim()?.lowercase(Locale.ROOT)) {
            "player" -> "player"
            else -> "system"
        }
        val namespace = clipId((mergedRaw["namespace"] ?: mergedRaw["ns"])?.toString(), "default")
        val group = clipId(mergedRaw["group"]?.toString(), "default")
        val slotId = clipId((mergedRaw["slotId"] ?: mergedRaw["id"])?.toString(), "")
        val key = clipId(mergedRaw["key"]?.toString(), slotId)

        val rawDim = mergedRaw["dimension"] ?: mergedRaw["dim"]
        val dimension = if (rawDim == null || rawDim.toString().isBlank()) {
            ""
        } else {
            LevelLookup.normalizeDimensionId(rawDim).orEmpty()
        }

        var hasWorldPos = false
        var wx = 0.0
        var wy = 0.0
        var wz = 0.0
        val rawPos = mergedRaw["worldPos"] ?: mergedRaw["at"]
        if (rawPos is List<*> && rawPos.size >= 3) {
            val px = numDouble(rawPos[0], Double.NaN)
            val py = numDouble(rawPos[1], Double.NaN)
            val pz = numDouble(rawPos[2], Double.NaN)
            if (px.isFinite() && py.isFinite() && pz.isFinite()) {
                wx = px; wy = py; wz = pz
                hasWorldPos = true
            }
        } else if (mergedRaw["x"] != null && mergedRaw["y"] != null && mergedRaw["z"] != null) {
            val px = numDouble(mergedRaw["x"], Double.NaN)
            val py = numDouble(mergedRaw["y"], Double.NaN)
            val pz = numDouble(mergedRaw["z"], Double.NaN)
            if (px.isFinite() && py.isFinite() && pz.isFinite()) {
                wx = px; wy = py; wz = pz
                hasWorldPos = true
            }
        }

        val followEntityUuid = clipId(mergedRaw["followEntityUuid"]?.toString(), "", maxLen = 64)
        var offX = 0f
        var offY = 0f
        var offZ = 0f
        val rawOff = mergedRaw["offset"]
        if (rawOff is List<*> && rawOff.size >= 3) {
            offX = BinaryWire.clampFiniteFloat(numFloat(rawOff[0], 0f), -128f, 128f, 0f)
            offY = BinaryWire.clampFiniteFloat(numFloat(rawOff[1], 0f), -128f, 128f, 0f)
            offZ = BinaryWire.clampFiniteFloat(numFloat(rawOff[2], 0f), -128f, 128f, 0f)
        }

        val lifeMode = Fx3DWorldLifeMode.fromWire(mergedRaw["lifeMode"]?.toString())
        val stayMs = parseDurationMs(mergedRaw["stay"] ?: mergedRaw["duration"], defaultTicks = 60).coerceIn(100, 3_600_000)
        val activeHoldMs = parseDurationMs(mergedRaw["activeHold"] ?: mergedRaw["hold"], defaultTicks = 40).coerceIn(100, 3_600_000)
        val fadeInMs = parseDurationMs(mergedRaw["fadeIn"], defaultTicks = 4).coerceIn(0, 30_000)
        val fadeOutMs = parseDurationMs(mergedRaw["fadeOut"], defaultTicks = 8).coerceIn(0, 30_000)

        val defaultPrio = if (lifeMode == Fx3DWorldLifeMode.ACTIVE || lifeMode == Fx3DWorldLifeMode.PERSISTENT) 5 else 2
        val maxAllowedPrio = if (tier == "player") 3 else 10
        val priority = EpiphyProtocolSpec.resolvePriorityLevel(
            mergedRaw["priority"] ?: mergedRaw["maxPriority"],
            defaultPrio
        ).coerceIn(0, maxAllowedPrio)
        val maxDistCap = if (tier == "player") 48f else 256f
        val maxDistance = BinaryWire.clampFiniteFloat(numFloat(mergedRaw["maxDistance"], 96f), 4f, maxDistCap, 96f)
        val restart = (mergedRaw["restart"] as? Boolean) == true
        val includeOnce = (mergedRaw["includeOnce"] as? Boolean) ?: true

        val vars = SceneVarValue.parseVarsMap(mergedRaw["vars"], Fx3DWorldConstants.MAX_VARS_PER_ENVELOPE)
        val tracks = SceneTrackSpec.parseTracksList(mergedRaw["tracks"], Fx3DWorldConstants.MAX_TRACKS_PER_ENVELOPE)

        val shapes = ArrayList<Fx3DWorldShapeSpec>()
        val rawShapes = mergedRaw["shapes"] as? List<*>
        if (rawShapes != null) {
            for (item in rawShapes) {
                if (shapes.size >= Fx3DWorldConstants.MAX_SHAPES_PER_ENVELOPE) break
                val sm = item as? Map<*, *> ?: continue
                parseSingleShape(sm, tier)?.let { shapes.add(it) }
            }
        } else if (action == Fx3DWorldAction.PUSH && (mergedRaw["kind"] != null || mergedRaw["shape"] != null || mergedRaw["pointPreset"] != null)) {
            parseSingleShape(mergedRaw, tier)?.let { shapes.add(it) }
        }

        val rawCost = if (shapes.isEmpty()) 1 else shapes.sumOf { s ->
            s.kind.baseCost + (if (s.segments > 32) 1 else 0) + (if (s.kind == Fx3DShapeKind.POINT_INSTANCE && s.pointCount > 12) 2 else 0)
        }
        val maxCost = if (tier == "player") Fx3DWorldConstants.PLAYER_SINGLE_MAX_COST else Fx3DWorldConstants.SYSTEM_SINGLE_MAX_COST
        require(action != Fx3DWorldAction.PUSH || rawCost <= maxCost) {
            "Fx3DWorldEnvelope cost ($rawCost) exceeds $tier cap ($maxCost)"
        }

        return Fx3DWorldEnvelope(
            action = action,
            tier = tier,
            namespace = namespace,
            group = group,
            slotId = slotId,
            key = key,
            dimension = dimension,
            hasWorldPos = hasWorldPos,
            worldX = wx,
            worldY = wy,
            worldZ = wz,
            followEntityUuid = followEntityUuid,
            offsetX = offX,
            offsetY = offY,
            offsetZ = offZ,
            lifeMode = lifeMode,
            stayMs = stayMs,
            activeHoldMs = activeHoldMs,
            fadeInMs = fadeInMs,
            fadeOutMs = fadeOutMs,
            priority = priority,
            maxDistance = maxDistance,
            restart = restart,
            includeOnce = includeOnce,
            estimatedCost = rawCost,
            vars = vars,
            tracks = tracks,
            shapes = shapes
        )
    }

    private fun parseSingleShape(raw: Map<*, *>, tier: String): Fx3DWorldShapeSpec? {
        val merged = LinkedHashMap<String, Any?>(raw.size + 4)
        val pointPresetId = (raw["pointPreset"] ?: raw["preset"])?.toString()?.trim().orEmpty()
        if (pointPresetId.isNotEmpty()) {
            resolvePurePresetMap(pointPresetId, V7Capability.FX3D_POINT_INSTANCE)?.let { pm ->
                merged.putAll(pm)
                if (!raw.containsKey("kind") && !raw.containsKey("type")) {
                    merged["kind"] = "point_instance"
                }
            }
        }
        for ((k, v) in raw) {
            if (k != null) merged[k.toString()] = v
        }

        val matId = (merged["mat"] ?: merged["material"])?.toString()?.trim().orEmpty()
        if (matId.isNotEmpty()) {
            val matBody = runCatching { EpiphyRuntime.v7Runtime.getDefined(V7DefineKind.MATERIAL, matId)?.body }.getOrNull()
            if (matBody != null) {
                matBody["texture"]?.let { merged.putIfAbsent("texture", it) }
                matBody["blend"]?.let { merged.putIfAbsent("blend", it) }
                matBody["shader"]?.let { merged.putIfAbsent("shader", it) }
                matBody["blur"]?.let { merged.putIfAbsent("blur", it) }
                matBody["cull"]?.let { merged.putIfAbsent("cull", it) }
                matBody["depthWrite"]?.let { merged.putIfAbsent("depthWrite", it) }
                (matBody["depthTest"] as? Boolean)?.let { dt ->
                    if (!dt) merged.putIfAbsent("seeThrough", true)
                }
            }
        }
        val shaderRef = merged["shader"]?.toString()?.trim().orEmpty()
        if (shaderRef.isNotEmpty()) {
            val shaderDef = runCatching { EpiphyRuntime.v7Runtime.getDefined(V7DefineKind.SHADER, shaderRef)?.body }.getOrNull()
            if (shaderDef != null) {
                (shaderDef["id"]?.toString()?.trim()?.takeIf { it.isNotEmpty() })?.let { merged["shader"] = it }
            }
        }

        val kindRaw = (merged["kind"] ?: merged["type"])?.toString()
        val kind = Fx3DShapeKind.fromWire(kindRaw) ?: return null

        val maxRad = if (tier == "player") 8.0f else 128.0f
        val radiusRaw = merged["radius"]
        var radiusVar = ""
        val radius = if (radiusRaw is String && radiusRaw.trim().startsWith("$")) {
            radiusVar = radiusRaw.trim().removePrefix("\$vars.").removePrefix("$")
            1.5f
        } else {
            BinaryWire.clampFiniteFloat(PureDataGuard.readWorldBlocks(radiusRaw, 1.5f), 0.05f, maxRad, 1.5f)
        }

        val alphaRaw = merged["alpha"]
        var alphaVar = ""
        val alpha = if (alphaRaw is String && alphaRaw.trim().startsWith("$")) {
            alphaVar = alphaRaw.trim().removePrefix("\$vars.").removePrefix("$")
            0.85f
        } else {
            val a = numFloat(alphaRaw, 0.85f)
            BinaryWire.clampFiniteFloat(if (a > 1.0f) a / 255.0f else a, 0.0f, 1.0f, 0.85f)
        }

        val defaultHeight = if (kind == Fx3DShapeKind.BEAM) 8.0f else if (kind == Fx3DShapeKind.HELIX) 3.2f else 0.25f
        val height = BinaryWire.clampFiniteFloat(PureDataGuard.readWorldBlocks(merged["height"], defaultHeight), 0.0f, 256.0f, defaultHeight)
        val width = BinaryWire.clampFiniteFloat(PureDataGuard.readWorldBlocks(merged["width"], 0.14f), 0.02f, 32.0f, 0.14f)
        val colorRgb = PureDataGuard.readColorRgb(merged["color"], 0x70E6FF)
        val speed = BinaryWire.clampFiniteFloat(numFloat(merged["speed"], 1.0f), -32.0f, 32.0f, 1.0f)
        val tiltX = BinaryWire.clampFiniteFloat(numFloat(merged["tiltX"], 0.0f), -180.0f, 180.0f, 0.0f)
        val tiltY = BinaryWire.clampFiniteFloat(numFloat(merged["tiltY"], 0.0f), -180.0f, 180.0f, 0.0f)
        val tiltZ = BinaryWire.clampFiniteFloat(numFloat(merged["tiltZ"], 0.0f), -180.0f, 180.0f, 0.0f)
        val segments = numInt(merged["segments"], 24).coerceIn(4, 64)
        val turns = BinaryWire.clampFiniteFloat(numFloat(merged["turns"], 2.0f), 0.25f, 16.0f, 2.0f)

        var sx = 0f; var sy = 0f; var sz = 0f
        val off = merged["offset"]
        if (off is List<*> && off.size >= 3) {
            sx = BinaryWire.clampFiniteFloat(numFloat(off[0], 0f), -64f, 64f, 0f)
            sy = BinaryWire.clampFiniteFloat(numFloat(off[1], 0f), -64f, 64f, 0f)
            sz = BinaryWire.clampFiniteFloat(numFloat(off[2], 0f), -64f, 64f, 0f)
        }

        val texture = BinaryWire.truncateAtCodePointBoundary(merged["texture"]?.toString()?.trim().orEmpty(), 128)
        val blendMode = Fx3DBlendMode.parseOrWarn(
            merged["blend"]?.toString(),
            "fx3d.world.shape",
            Fx3DBlendMode.ADDITIVE
        )
        val seeThrough = (merged["seeThrough"] as? Boolean) == true
        val shaderId = BinaryWire.truncateAtCodePointBoundary(merged["shader"]?.toString()?.trim().orEmpty(), 128)
        val blur = (merged["blur"] as? Boolean) ?: true
        val cull = (merged["cull"] as? Boolean) ?: false
        val depthWrite = (merged["depthWrite"] as? Boolean) ?: false
        val expandFrom = BinaryWire.clampFiniteFloat(numFloat(merged["expandFrom"], 0.15f), 0.0f, 1.0f, 0.15f)
        val polySides = numInt(merged["sides"] ?: merged["polySides"], 6).coerceIn(3, 24)
        val starStep = numInt(merged["starStep"], 2).coerceIn(0, 11)
        val pointShape = PointInstanceShape.fromWire(merged["shape"]?.toString())
        val pointCount = numInt(merged["count"] ?: merged["pointCount"], 8).coerceIn(1, 64)
        val seed = numInt(merged["seed"], 1337)

        return Fx3DWorldShapeSpec(
            id = clipId(merged["id"]?.toString(), "", maxLen = 64),
            kind = kind,
            radius = radius,
            height = height,
            width = width,
            colorRgb = colorRgb,
            alpha = alpha,
            speed = speed,
            tiltXDeg = tiltX,
            tiltYDeg = tiltY,
            tiltZDeg = tiltZ,
            segments = segments,
            turns = turns,
            offsetX = sx,
            offsetY = sy,
            offsetZ = sz,
            texture = texture,
            blendMode = blendMode,
            seeThrough = seeThrough,
            expandFromRatio = expandFrom,
            polySides = polySides,
            starStep = starStep,
            pointShape = pointShape,
            pointCount = pointCount,
            seed = seed,
            radiusVar = clipId(radiusVar, "", maxLen = 64),
            alphaVar = clipId(alphaVar, "", maxLen = 64),
            shaderId = shaderId,
            blur = blur,
            cull = cull,
            depthWrite = depthWrite
        )
    }

    private fun resolvePurePresetMap(presetId: String, capability: V7Capability): Map<String, Any?>? {
        val rawMap = EpiphyRuntime.resolvePresetMap("fx3d", capability, presetId)
            ?: runCatching { EpiphyRuntime.v7Runtime.getDefined(V7DefineKind.PRESET, presetId)?.body }.getOrNull()
            ?: return null
        val out = LinkedHashMap<String, Any?>(rawMap.size)
        for ((k, v) in rawMap) {
            if (k != "capability") {
                out[k] = v
            }
        }
        return out
    }

    private val TICK_DURATION_CONTEXT = dev.epiphy.api.v7.V7UnitContext(
        durationUnit = dev.epiphy.api.v7.V7UnitContext.DurationUnit.TICK
    )

    private fun parseDurationMs(raw: Any?, defaultTicks: Int): Int =
        PureDataGuard.readDurationMillis(raw, TICK_DURATION_CONTEXT, defaultTicks * 50.0).roundToInt()

    private fun clipId(raw: String?, def: String, maxLen: Int = 96): String {
        val t = raw?.trim().orEmpty()
        return if (t.isEmpty()) def else BinaryWire.truncateAtCodePointBoundary(t, maxLen)
    }

    private fun numDouble(raw: Any?, def: Double): Double {
        val d = when (raw) {
            is V7TypedValue.Scalar -> raw.value
            is V7TypedValue.WorldLength -> raw.blocks
            is V7TypedValue.Angle -> raw.toDegrees()
            is V7TypedValue.AngularRate -> raw.toDegPerSec()
            is Number -> raw.toDouble()
            is String -> raw.trim().split(' ').firstOrNull()?.toDoubleOrNull()
            else -> null
        } ?: return def
        return if (d.isFinite()) d else def
    }

    private fun numFloat(raw: Any?, def: Float): Float = numDouble(raw, def.toDouble()).toFloat()

    private fun numInt(raw: Any?, def: Int): Int = numDouble(raw, def.toDouble()).roundToInt()
}
