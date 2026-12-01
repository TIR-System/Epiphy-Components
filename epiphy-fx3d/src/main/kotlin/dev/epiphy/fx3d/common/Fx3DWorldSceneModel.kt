// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.common

import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.v7.V7DefineKind
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.core.EpiphyRuntime
import java.lang.reflect.Method
import java.util.Locale
import kotlin.math.roundToInt

/**
 * `epiphy-fx3d` 世界空间 3D 特效（`fx3d.world` 与 `fx3d.point_instance`）双端共享纯数据场景模型与解析器。
 *
 * 工作机制：
 * 1. 将声明式配置归一化为不可变的 [Fx3DWorldEnvelope]，涵盖 4 类生命周期动作（`PUSH / PATCH / DEACTIVATE / CLEAR`）、
 *    3 种驻留策略（`TIMED / ACTIVE / PERSISTENT`）、实体 UUID 平滑跟随、变量字典 `vars` 与客户端插值通道 `tracks`；
 * 2. 原生支持 7 类空间三维几何原语：`ring`（圆环）、`beam`（双芯光柱）、`helix`（多圈双螺旋）、`sphere`（经纬球壳）、
 *    `shockwave`（随进度扩张衰减的半球冲击波/穹顶）、`poly_ring`（正多边形与内接星弦几何环）、`point_instance`（对接 V7 `fx3d.point_instance` 的锚点几何簇，支持 `quad / cross2 / cross3 / octa`）；
 * 3. 在入口通过 [assertPureDataTree] 拦截任何外部脚本闭包或可执行函数对象，保持单向纯数据边界。
 *
 * 已知边界：
 * - 单帧信封最多包含 [Fx3DWorldConstants.MAX_SHAPES_PER_ENVELOPE] 个空间图元与 [Fx3DWorldConstants.MAX_VARS_PER_ENVELOPE] 个状态变量；
 * - 本包位于双端安全的 `common` 路径，不引用任何客户端渲染类。
 */
object Fx3DWorldConstants {
    const val SUBCHANNEL_S2C_WORLD: String = "fx3d/s2c_world"
    const val BINARY_MAGIC: Int = 0x45504633 // "EPF3"
    const val BINARY_VERSION: Int = 1

    const val MAX_SHAPES_PER_ENVELOPE: Int = 16
    const val MAX_VARS_PER_ENVELOPE: Int = 32
    const val MAX_TRACKS_PER_ENVELOPE: Int = 16
    const val PLAYER_SINGLE_MAX_COST: Int = 16
    const val SYSTEM_SINGLE_MAX_COST: Int = 64
    const val PLAYER_NAMESPACE_MAX_ACTIVE: Int = 8
    const val SYSTEM_TOTAL_MAX_ACTIVE: Int = 64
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
            "deactivate", "stop", "close" -> DEACTIVATE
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
            "shockwave", "dome", "wave" -> SHOCKWAVE
            "poly_ring", "polygon", "rune_polygon", "star_ring" -> POLY_RING
            "point_instance", "points", "point_cloud", "cluster" -> POINT_INSTANCE
            else -> null
        }
    }
}

sealed interface Fx3DVarValue {
    data class Num(val value: Double) : Fx3DVarValue
    data class Bool(val value: Boolean) : Fx3DVarValue
    data class Str(val value: String) : Fx3DVarValue

    fun asDouble(fallback: Double = 0.0): Double = when (this) {
        is Num -> if (value.isFinite()) value else fallback
        is Bool -> if (value) 1.0 else 0.0
        is Str -> value.toDoubleOrNull()?.takeIf { it.isFinite() } ?: fallback
    }
}

sealed interface Fx3DTrackSpec {
    val sourceVar: String

    data class Lerp(
        override val sourceVar: String,
        val durationMs: Double = 220.0,
        val easing: String = "out_cubic"
    ) : Fx3DTrackSpec

    data class Trail(
        override val sourceVar: String,
        val delayMs: Double = 140.0,
        val speedPerSec: Double = 1.6
    ) : Fx3DTrackSpec

    data class Impulse(
        override val sourceVar: String,
        val decayMs: Double = 260.0
    ) : Fx3DTrackSpec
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
    val blendMode: String = "additive",
    val seeThrough: Boolean = false,
    // Mod 扩展参数：冲击波起始比例、正多边形边数与内接星步长、点实例化形态与数量、动态半径变量绑定
    val expandFromRatio: Float = 0.15f,
    val polySides: Int = 6,
    val starStep: Int = 2,
    val pointShape: String = "cross3", // quad | cross2 | cross3 | octa
    val pointCount: Int = 8,
    val seed: Int = 1337,
    val radiusVar: String = "",
    val alphaVar: String = ""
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
    val vars: Map<String, Fx3DVarValue> = emptyMap(),
    val tracks: Map<String, Fx3DTrackSpec> = emptyMap(),
    val shapes: List<Fx3DWorldShapeSpec> = emptyList()
)

object Fx3DWorldEnvelopeParser {

    @JvmStatic
    fun parsePureEnvelope(rawInput: Map<*, *>, forcedAction: Fx3DWorldAction? = null): Fx3DWorldEnvelope {
        assertPureDataTree(rawInput, 0, "fx3d.world.envelope")

        val stringKeyed = LinkedHashMap<String, Any?>(rawInput.size)
        for ((k, v) in rawInput) {
            if (k != null) stringKeyed[k.toString()] = unwrapV7Typed(v)
        }

        val presetName = stringKeyed["preset"]?.toString()?.trim().orEmpty()
        val mergedRaw: Map<String, Any?> = if (presetName.isNotEmpty()) {
            val presetMap = resolvePurePresetMap(presetName)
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
            "player", "low" -> "player"
            else -> "system"
        }
        val namespace = clipId((mergedRaw["namespace"] ?: mergedRaw["ns"])?.toString(), "default")
        val group = clipId(mergedRaw["group"]?.toString(), "default")
        val slotId = clipId((mergedRaw["slotId"] ?: mergedRaw["id"])?.toString(), "")
        val key = clipId(mergedRaw["key"]?.toString(), slotId)

        val rawDim = (mergedRaw["dimension"] ?: mergedRaw["dim"])?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val dimension = when {
            rawDim.isEmpty() -> ""
            ':' in rawDim -> rawDim
            else -> "minecraft:$rawDim"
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
            offX = numFloat(rawOff[0], 0f).coerceIn(-128f, 128f)
            offY = numFloat(rawOff[1], 0f).coerceIn(-128f, 128f)
            offZ = numFloat(rawOff[2], 0f).coerceIn(-128f, 128f)
        }

        val lifeMode = Fx3DWorldLifeMode.fromWire(mergedRaw["lifeMode"]?.toString())
        val stayMs = parseDurationMs(mergedRaw["stay"] ?: mergedRaw["duration"], defaultTicks = 60).coerceIn(100, 3_600_000)
        val activeHoldMs = parseDurationMs(mergedRaw["activeHold"] ?: mergedRaw["hold"], defaultTicks = 40).coerceIn(100, 3_600_000)
        val fadeInMs = parseDurationMs(mergedRaw["fadeIn"], defaultTicks = 4).coerceIn(0, 30_000)
        val fadeOutMs = parseDurationMs(mergedRaw["fadeOut"], defaultTicks = 8).coerceIn(0, 30_000)

        val defaultPrio = if (lifeMode == Fx3DWorldLifeMode.ACTIVE || lifeMode == Fx3DWorldLifeMode.PERSISTENT) 5 else 2
        val maxAllowedPrio = if (tier == "player") 3 else 10
        val priority = numInt(mergedRaw["priority"] ?: mergedRaw["maxPriority"], defaultPrio).coerceIn(0, maxAllowedPrio)
        val maxDistCap = if (tier == "player") 48f else 256f
        val maxDistance = numFloat(mergedRaw["maxDistance"], 96f).coerceIn(4f, maxDistCap)
        val restart = (mergedRaw["restart"] as? Boolean) == true
        val includeOnce = (mergedRaw["includeOnce"] as? Boolean) ?: true

        val vars = parseVarsMap(mergedRaw["vars"] as? Map<*, *>)
        val tracks = parseTracksMap(mergedRaw["tracks"] as? Map<*, *>)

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
        // 支持引用 V7 fx3d.point_instance@1 预设与 define.materials 材质预设
        val merged = LinkedHashMap<String, Any?>(raw.size + 4)
        val pointPresetId = (raw["pointPreset"] ?: raw["preset"])?.toString()?.trim().orEmpty()
        if (pointPresetId.isNotEmpty()) {
            resolvePurePresetMap(pointPresetId)?.let { pm ->
                merged.putAll(pm)
                if (!raw.containsKey("kind") && !raw.containsKey("type")) {
                    merged["kind"] = "point_instance"
                }
            }
        }
        for ((k, v) in raw) {
            if (k != null) merged[k.toString()] = unwrapV7Typed(v)
        }

        val matId = (merged["mat"] ?: merged["material"])?.toString()?.trim().orEmpty()
        if (matId.isNotEmpty()) {
            val matBody = runCatching { EpiphyRuntime.v7Runtime.getDefined(V7DefineKind.MATERIAL, matId)?.body }.getOrNull()
            if (matBody != null) {
                matBody["texture"]?.let { merged.putIfAbsent("texture", it) }
                matBody["blend"]?.let { merged.putIfAbsent("blend", it) }
            }
        }

        val kindRaw = (merged["kind"] ?: merged["type"])?.toString()
        val kind = Fx3DShapeKind.fromWire(kindRaw) ?: return null

        val maxRad = if (tier == "player") 8.0f else 128.0f
        val radiusRaw = merged["radius"]
        var radiusVar = ""
        val radius = if (radiusRaw is String && radiusRaw.trim().startsWith("$")) {
            radiusVar = radiusRaw.trim().removePrefix("$").removePrefix("vars.")
            1.5f
        } else {
            numFloat(radiusRaw, 1.5f).coerceIn(0.05f, maxRad)
        }

        val alphaRaw = merged["alpha"]
        var alphaVar = ""
        val alpha = if (alphaRaw is String && alphaRaw.trim().startsWith("$")) {
            alphaVar = alphaRaw.trim().removePrefix("$").removePrefix("vars.")
            0.85f
        } else {
            val a = numFloat(alphaRaw, 0.85f)
            (if (a > 1.0f) a / 255.0f else a).coerceIn(0.0f, 1.0f)
        }

        val defaultHeight = if (kind == Fx3DShapeKind.BEAM) 8.0f else if (kind == Fx3DShapeKind.HELIX) 3.2f else 0.25f
        val height = numFloat(merged["height"], defaultHeight).coerceIn(0.0f, 256.0f)
        val width = numFloat(merged["width"], 0.14f).coerceIn(0.02f, 32.0f)
        val colorRgb = parseRgbColor(merged["color"], 0x70E6FF)
        val speed = numFloat(merged["speed"], 1.0f).coerceIn(-32.0f, 32.0f)
        val tiltX = numFloat(merged["tiltX"], 0.0f).coerceIn(-180.0f, 180.0f)
        val tiltY = numFloat(merged["tiltY"], 0.0f).coerceIn(-180.0f, 180.0f)
        val tiltZ = numFloat(merged["tiltZ"], 0.0f).coerceIn(-180.0f, 180.0f)
        val segments = numInt(merged["segments"], 24).coerceIn(4, 64)
        val turns = numFloat(merged["turns"], 2.0f).coerceIn(0.25f, 16.0f)

        var sx = 0f; var sy = 0f; var sz = 0f
        val off = merged["offset"]
        if (off is List<*> && off.size >= 3) {
            sx = numFloat(off[0], 0f).coerceIn(-64f, 64f)
            sy = numFloat(off[1], 0f).coerceIn(-64f, 64f)
            sz = numFloat(off[2], 0f).coerceIn(-64f, 64f)
        }

        val texture = merged["texture"]?.toString()?.trim()?.take(128).orEmpty()
        val blendMode = merged["blend"]?.toString()?.trim()?.lowercase(Locale.ROOT)?.ifEmpty { "additive" } ?: "additive"
        val seeThrough = (merged["seeThrough"] as? Boolean) == true
        val expandFrom = numFloat(merged["expandFrom"], 0.15f).coerceIn(0.0f, 1.0f)
        val polySides = numInt(merged["sides"] ?: merged["polySides"], 6).coerceIn(3, 24)
        val starStep = numInt(merged["starStep"], 2).coerceIn(0, 11)
        val pointShape = when (merged["shape"]?.toString()?.trim()?.lowercase(Locale.ROOT)) {
            "quad" -> "quad"
            "cross2" -> "cross2"
            "octa" -> "octa"
            else -> "cross3"
        }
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
            alphaVar = clipId(alphaVar, "", maxLen = 64)
        )
    }

    private fun resolvePurePresetMap(presetId: String): Map<String, Any?>? {
        val fromDomain = PresetRegistry.domain<Any>("fx3d").resolve(presetId)
        if (fromDomain is Map<*, *>) {
            return copyPureStringMap(fromDomain)
        }
        val fromV7 = runCatching { EpiphyRuntime.v7Runtime.getDefined(V7DefineKind.PRESET, presetId)?.body }.getOrNull()
        if (fromV7 != null) {
            return copyPureStringMap(fromV7)
        }
        return null
    }

    private fun copyPureStringMap(raw: Map<*, *>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(raw.size)
        for ((k, v) in raw) {
            if (k != null && k.toString() != "capability") {
                out[k.toString()] = unwrapV7Typed(v)
            }
        }
        return out
    }

    private fun parseVarsMap(raw: Map<*, *>?): Map<String, Fx3DVarValue> {
        if (raw == null || raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Fx3DVarValue>()
        for ((k, v) in raw) {
            if (out.size >= Fx3DWorldConstants.MAX_VARS_PER_ENVELOPE) break
            val name = k?.toString()?.trim().orEmpty()
            if (name.isEmpty()) continue
            val u = unwrapV7Typed(v)
            val fv = when (u) {
                is Boolean -> Fx3DVarValue.Bool(u)
                is Number -> Fx3DVarValue.Num(if (u.toDouble().isFinite()) u.toDouble() else 0.0)
                null -> continue
                else -> Fx3DVarValue.Str(u.toString().take(256))
            }
            out[name] = fv
        }
        return out
    }

    private fun parseTracksMap(raw: Map<*, *>?): Map<String, Fx3DTrackSpec> {
        if (raw == null || raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Fx3DTrackSpec>()
        for ((k, v) in raw) {
            if (out.size >= Fx3DWorldConstants.MAX_TRACKS_PER_ENVELOPE) break
            val tName = k?.toString()?.trim().orEmpty()
            val m = v as? Map<*, *> ?: continue
            val src = (m["source"] ?: m["var"] ?: tName).toString().trim().removePrefix("$")
            if (tName.isEmpty() || src.isEmpty()) continue
            val mode = (m["mode"] ?: m["type"])?.toString()?.trim()?.lowercase(Locale.ROOT) ?: "lerp"
            out[tName] = when (mode) {
                "trail" -> Fx3DTrackSpec.Trail(
                    sourceVar = src,
                    delayMs = numDouble(m["delayMs"], 140.0).coerceIn(0.0, 10_000.0),
                    speedPerSec = numDouble(m["speed"], 1.6).coerceIn(0.05, 50.0)
                )
                "impulse" -> Fx3DTrackSpec.Impulse(
                    sourceVar = src,
                    decayMs = numDouble(m["decayMs"] ?: m["durationMs"], 260.0).coerceIn(20.0, 10_000.0)
                )
                else -> Fx3DTrackSpec.Lerp(
                    sourceVar = src,
                    durationMs = numDouble(m["durationMs"], 220.0).coerceIn(10.0, 30_000.0),
                    easing = m["easing"]?.toString()?.trim()?.lowercase(Locale.ROOT) ?: "out_cubic"
                )
            }
        }
        return out
    }

    private fun assertPureDataTree(value: Any?, depth: Int, path: String) {
        require(depth <= 12) { "Fx3D data tree exceeds max depth 12 at '$path'" }
        if (value == null || value is Number || value is Boolean || value is String || value is Enum<*> || value is V7TypedValue) {
            return
        }
        val clsName = value.javaClass.name
        require(
            !clsName.startsWith("kotlin.jvm.functions.") &&
                !clsName.contains("Callable") &&
                !clsName.contains("BaseFunction") &&
                !clsName.contains("InterpretedFunction") &&
                value !is Function<*> &&
                value !is Method
        ) {
            "Executable callback/closure '${value.javaClass.simpleName}' at '$path' is forbidden in native Fx3D pure-data contract"
        }
        when (value) {
            is Map<*, *> -> for ((k, v) in value) assertPureDataTree(v, depth + 1, "$path.$k")
            is Iterable<*> -> for ((idx, item) in value.withIndex()) assertPureDataTree(item, depth + 1, "$path[$idx]")
        }
    }

    private fun unwrapV7Typed(v: Any?): Any? = when (v) {
        is V7TypedValue.Text -> v.value
        is V7TypedValue.Flag -> v.value
        is V7TypedValue.Scalar -> v.value
        is V7TypedValue.Color -> v.argb and 0x00FFFFFF
        is V7TypedValue.Duration -> v.millis.toString() + " ms"
        is V7TypedValue.Angle -> v.radians * (180.0 / Math.PI)
        is V7TypedValue.AngularRate -> v.radPerSec * (180.0 / Math.PI)
        is V7TypedValue.WorldLength -> v.blocks
        is V7TypedValue.ItemLength -> v.toPixels(16.0) / 16.0
        else -> v
    }

    private fun parseDurationMs(raw: Any?, defaultTicks: Int): Int {
        if (raw == null) return defaultTicks * 50
        if (raw is V7TypedValue.Duration) return raw.millis.roundToInt()
        if (raw is Number) {
            val d = raw.toDouble()
            return if (d.isFinite()) (d * 50.0).roundToInt() else (defaultTicks * 50)
        }
        val s = raw.toString().trim().lowercase(Locale.ROOT)
        return when {
            s.endsWith("ms") -> s.removeSuffix("ms").trim().toDoubleOrNull()?.roundToInt() ?: (defaultTicks * 50)
            s.endsWith("tick") || s.endsWith("ticks") ->
                s.removeSuffix("ticks").removeSuffix("tick").trim().toDoubleOrNull()?.let { (it * 50.0).roundToInt() } ?: (defaultTicks * 50)
            s.endsWith("s") ->
                s.removeSuffix("s").trim().toDoubleOrNull()?.let { (it * 1000.0).roundToInt() } ?: (defaultTicks * 50)
            else -> s.toDoubleOrNull()?.let { (it * 50.0).roundToInt() } ?: (defaultTicks * 50)
        }
    }

    private fun parseRgbColor(raw: Any?, def: Int): Int = when (raw) {
        is Number -> raw.toLong().toInt() and 0x00FFFFFF
        is String -> {
            val clean = raw.trim().removePrefix("#").removePrefix("0x").removePrefix("0X")
            clean.toLongOrNull(16)?.toInt()?.and(0x00FFFFFF) ?: def
        }
        else -> def
    }

    private fun clipId(raw: String?, def: String, maxLen: Int = 96): String {
        val t = raw?.trim().orEmpty()
        return if (t.isEmpty()) def else t.take(maxLen)
    }

    private fun numDouble(raw: Any?, def: Double): Double {
        val d = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().split(' ').firstOrNull()?.toDoubleOrNull()
            else -> null
        } ?: return def
        return if (d.isFinite()) d else def
    }

    private fun numFloat(raw: Any?, def: Float): Float = numDouble(raw, def.toDouble()).toFloat()

    private fun numInt(raw: Any?, def: Int): Int = numDouble(raw, def.toDouble()).roundToInt()
}
