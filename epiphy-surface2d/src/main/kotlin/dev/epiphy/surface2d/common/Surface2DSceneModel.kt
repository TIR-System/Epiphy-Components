// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.common

import dev.epiphy.api.io.BinaryWire
import dev.epiphy.api.math.PlaneRayProjector
import dev.epiphy.api.spec.EpiphyProtocolSpec
import dev.epiphy.api.track.SceneTrackSpec
import dev.epiphy.api.track.SceneVarValue
import dev.epiphy.api.v7.PureDataGuard
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.api.v7.V7UnitContext
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.world.LevelLookup
import java.util.Locale
import java.util.concurrent.ThreadLocalRandom
import kotlin.math.PI
import kotlin.math.roundToInt

/**
 * `epiphy-surface2d` 双端共享的纯数据强类型场景模型与单点归一化解析器（零客户端类依赖、零脚本引擎依赖）。
 *
 * 原生化收敛设计：
 * 1. 变量与插值通道直接复用 `:epiphy-api` 的 [SceneVarValue] 与 [SceneTrackSpec]，预设查找与纯数据树守卫复用 [EpiphyRuntime.resolvePresetMap] 与 [PureDataGuard]；
 * 2. 裁剪方向/模式、渐变方向、描边模式、世界平面朝向（[PlaneRayProjector.BillboardMode]）以及裁剪比例（[ScalarOrVar]）全部收敛为编译期强类型，消除渲染热路径字符串匹配；
 * 3. 视差填充层拆解为密封代数数据类型 [ParallaxLayer]，按图层类别仅持有自身所需字段，替代宽表平铺结构。
 *
 * 已知边界：
 * - 图元节点树最大嵌套深度钳制为 [Surface2DConstants.MAX_NODE_TREE_DEPTH] 层，单帧最大节点数钳制为 [Surface2DConstants.MAX_TOTAL_NODES_PER_FRAME]，超出上限的节点在入口直接截断；
 * - 预设合并仅读取已注册为纯数据 `Map` 的静态预设定义，拒绝任何外部可执行回调对象。
 */
object Surface2DConstants {
    const val SUBCHANNEL_S2C_FRAME: String = "surface2d:frame"
    const val SUBCHANNEL_C2S_INTERACT: String = "surface2d:interact"

    const val MAX_NODE_TREE_DEPTH: Int = 8
    const val MAX_TOTAL_NODES_PER_FRAME: Int = 512
    const val MAX_VARS_PER_FRAME: Int = 128
    const val MAX_TRACKS_PER_FRAME: Int = 32
    const val MAX_TEXTURE_REMAPS: Int = 32
    const val MAX_SHADER_UNIFORMS: Int = 16
    const val MAX_TITLE_CHARS: Int = 2048
    const val MAX_SUB_CHARS: Int = 1024
    const val MAX_ID_CHARS: Int = 128
}

enum class SurfaceAction(val wire: String) {
    PUSH("push"),
    PATCH("patch"),
    DEACTIVATE("deactivate"),
    CLEAR("clear");

    companion object {
        fun fromWire(raw: String?): SurfaceAction = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "open", "push", null, "" -> PUSH
            "patch", "update" -> PATCH
            "deactivate", "stop" -> DEACTIVATE
            "clear", "close" -> CLEAR
            else -> PUSH
        }
    }
}

enum class SurfaceCarrier(val wire: String) {
    SCREEN("screen"),
    GUI("gui"),
    SLOT("slot"),
    WORLD_PLANE("world_plane");

    companion object {
        fun fromWire(raw: String?): SurfaceCarrier = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "gui" -> GUI
            "slot" -> SLOT
            "world_plane", "world" -> WORLD_PLANE
            else -> SCREEN
        }
    }
}

enum class SurfaceLifeMode(val wire: String) {
    TIMED("once"),
    ACTIVE("active"),
    PERSISTENT("persistent"),
    SCREEN_SESSION("screen_session");

    companion object {
        fun fromWire(raw: String?): SurfaceLifeMode = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "active", "channel" -> ACTIVE
            "persistent", "manual" -> PERSISTENT
            "screen_session" -> SCREEN_SESSION
            else -> TIMED
        }
    }
}

enum class SurfaceCachePolicy(val wire: String) {
    NONE("none"),
    STATIC("static"),
    SUBTREE_ON_PATCH("subtree_on_patch");

    companion object {
        fun fromWire(raw: String?): SurfaceCachePolicy = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "static" -> STATIC
            "subtree_on_patch", "on_patch" -> SUBTREE_ON_PATCH
            else -> NONE
        }
    }
}

enum class NodeAnchor(val wire: String) {
    CENTER("center"),
    TOP_LEFT("top_left"),
    LEFT("left"),
    TOP_RIGHT("top_right"),
    RIGHT("right");

    companion object {
        fun fromWire(raw: String?, default: NodeAnchor = TOP_LEFT): NodeAnchor =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "center" -> CENTER
                "top_left", "tl" -> TOP_LEFT
                "left" -> LEFT
                "top_right", "tr" -> TOP_RIGHT
                "right" -> RIGHT
                else -> default
            }
    }
}

enum class ClipDir {
    LEFT,
    RIGHT,
    TOP,
    BOTTOM;

    companion object {
        fun fromWire(raw: String?): ClipDir = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "right" -> RIGHT
            "top" -> TOP
            "bottom" -> BOTTOM
            else -> LEFT
        }
    }
}

enum class ClipMode {
    LOCAL,
    SCISSOR;

    companion object {
        fun fromWire(raw: String?): ClipMode =
            if (raw?.trim()?.equals("scissor", ignoreCase = true) == true) SCISSOR else LOCAL
    }
}

enum class GradientDir {
    HORIZONTAL,
    VERTICAL;

    companion object {
        fun fromWire(raw: String?): GradientDir = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "v", "vertical" -> VERTICAL
            else -> HORIZONTAL
        }
    }
}

enum class TextOutlineMode(val wireName: String) {
    NONE("none"),
    STROKE("stroke"),
    GLOW("glow"),
    MUI_STROKE("mui_stroke");

    companion object {
        fun fromWire(raw: String?): TextOutlineMode = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "stroke" -> STROKE
            "glow" -> GLOW
            "mui_stroke" -> MUI_STROKE
            else -> NONE
        }
    }
}

sealed interface ScalarOrVar {
    data class Const(val value: Float) : ScalarOrVar
    data class Var(val varName: String) : ScalarOrVar

    companion object {
        fun parse(raw: Any?, defaultConst: Float = 1.0f): ScalarOrVar {
            if (raw == null) return Const(defaultConst)
            if (raw is Number) {
                val f = raw.toFloat()
                return Const(if (f.isFinite()) f else defaultConst)
            }
            val s = raw.toString().trim()
            if (s.isEmpty()) return Const(defaultConst)
            if (s.startsWith("$")) {
                val key = s.removePrefix("\$vars.").removePrefix("\$").trim()
                return if (key.isNotEmpty()) Var(key) else Const(defaultConst)
            }
            val parsedFloat = s.toFloatOrNull()
            if (parsedFloat != null && parsedFloat.isFinite()) {
                return Const(parsedFloat)
            }
            return Var(s.removePrefix("vars.").trim())
        }
    }
}

data class AffineVarBinding(
    val varName: String,
    val mult: Float = 1.0f,
    val offset: Float = 0.0f,
    val min: Float = 0.0f,
    val max: Float = 1.0f
)

data class NodeBindSpec(
    val x: AffineVarBinding? = null,
    val y: AffineVarBinding? = null,
    val w: AffineVarBinding? = null,
    val h: AffineVarBinding? = null,
    val alpha: AffineVarBinding? = null,
    val angle: AffineVarBinding? = null,
    val rotSpeedDegPerSec: Float = 0.0f,
    val stepHz: Float = 0.0f,
    val seed: Int = 1,
    val jitterX: Float = 0.0f,
    val jitterY: Float = 0.0f,
    val jitterW: Float = 0.0f,
    val jitterH: Float = 0.0f,
    val impulseVar: String = "",
    val shakeX: Float = 0.0f,
    val shakeY: Float = 0.0f,
    val vibHz: Float = 0.0f,
    val vibX: Float = 0.0f,
    val vibY: Float = 0.0f
)

data class ClipSpec(
    val dir: ClipDir = ClipDir.LEFT,
    val ratio: ScalarOrVar = ScalarOrVar.Const(1.0f),
    val mode: ClipMode = ClipMode.LOCAL
)

sealed interface ParallaxLayer {
    val alpha: Float

    data class Texture(
        val texture: String,
        val u: Float = 0f,
        val v: Float = 0f,
        val uw: Float = 64f,
        val vh: Float = 64f,
        val scale: Float = 1.0f,
        val speedX: Float = 0f,
        val speedY: Float = 0f,
        override val alpha: Float = 1.0f,
        val color: Int = 0xFFFFFFFF.toInt()
    ) : ParallaxLayer

    data class Gradient(
        val fromColor: Int = 0xFF174A5A.toInt(),
        val midColor: Int = 0xFF26A69A.toInt(),
        val toColor: Int = 0xFF80DEEA.toInt(),
        val midPos: Float = 0.5f,
        override val alpha: Float = 1.0f
    ) : ParallaxLayer

    data class Stripes(
        val stepPx: Float = 18.0f,
        val stripeWidth: Float = 6.0f,
        val speedX: Float = 0f,
        val color: Int = 0xFFFFFFFF.toInt(),
        override val alpha: Float = 1.0f
    ) : ParallaxLayer

    data class Ripples(
        val rows: Int = 3,
        val rowGap: Float = 4.0f,
        val offsetY: Float = 1.0f,
        val segments: Int = 6,
        val baseLen: Float = 24.0f,
        val ampLen: Float = 12.0f,
        val speedX: Float = 0f,
        val thickness: Float = 1.0f,
        val seed: Int = 7,
        val color: Int = 0xFFFFFFFF.toInt(),
        val altColor: Int = 0x88FFFFFF.toInt(),
        override val alpha: Float = 1.0f
    ) : ParallaxLayer

    data class Particles(
        val count: Int = 16,
        val minW: Float = 1.0f,
        val maxW: Float = 4.0f,
        val speedX: Float = 0f,
        val thickness: Float = 1.0f,
        val seed: Int = 7,
        val color: Int = 0xFFFFFFFF.toInt(),
        val altColor: Int = 0x88FFFFFF.toInt(),
        override val alpha: Float = 1.0f
    ) : ParallaxLayer

    data class Steps(
        val count: Int = 16,
        val stepHz: Float = 0.0f,
        val risers: Boolean = true,
        val thickness: Float = 1.0f,
        val seed: Int = 7,
        val color: Int = 0xFFFFFFFF.toInt(),
        val altColor: Int = 0x88FFFFFF.toInt(),
        override val alpha: Float = 1.0f
    ) : ParallaxLayer
}

sealed interface FillSpec {
    data class Solid(val argb: Int) : FillSpec

    data class Outline(val argb: Int, val thickness: Float = 1.0f) : FillSpec

    data class Gradient(
        val dir: GradientDir = GradientDir.HORIZONTAL,
        val fromArgb: Int,
        val toArgb: Int,
        val hasMid: Boolean = false,
        val midArgb: Int = 0,
        val midPos: Float = 0.5f
    ) : FillSpec

    data class Parallax(
        val bgArgb: Int = 0,
        val bloomWidth: Float = 0f,
        val bloomArgb: Int = 0,
        val layers: List<ParallaxLayer> = emptyList()
    ) : FillSpec

    data class Shader(
        val shaderId: String,
        val fallbackArgb: Int = 0xFF090418.toInt(),
        val texture: String = "",
        val uniforms: Map<String, List<Float>> = emptyMap()
    ) : FillSpec

    data class Mask(
        val baseTexture: String = "",
        val maskTexture: String,
        val tintArgb: Int = 0xFFFFFFFF.toInt(),
        val threshold: Float = 0.5f,
        val feather: Float = 0.025f
    ) : FillSpec
}

sealed interface SurfaceNode {
    val id: String
    val x: Float
    val y: Float
    val anchor: NodeAnchor
    val angleDeg: Float
    val scale: Float
    val alpha: Float
    val bind: NodeBindSpec?
    val clip: ClipSpec?

    data class Rect(
        override val id: String = "",
        override val x: Float = 0f,
        override val y: Float = 0f,
        val w: Float = 16f,
        val h: Float = 16f,
        override val anchor: NodeAnchor = NodeAnchor.TOP_LEFT,
        override val angleDeg: Float = 0f,
        override val scale: Float = 1f,
        override val alpha: Float = 1f,
        val fill: FillSpec = FillSpec.Solid(0xFFFFFFFF.toInt()),
        override val bind: NodeBindSpec? = null,
        override val clip: ClipSpec? = null
    ) : SurfaceNode

    data class Sprite(
        override val id: String = "",
        override val x: Float = 0f,
        override val y: Float = 0f,
        val w: Float = 16f,
        val h: Float = 16f,
        val texture: String,
        val u: Float = 0f,
        val v: Float = 0f,
        val uw: Float = 16f,
        val vh: Float = 16f,
        val texW: Float = 16f,
        val texH: Float = 16f,
        val tintArgb: Int = 0xFFFFFFFF.toInt(),
        override val anchor: NodeAnchor = NodeAnchor.TOP_LEFT,
        override val angleDeg: Float = 0f,
        override val scale: Float = 1f,
        override val alpha: Float = 1f,
        override val bind: NodeBindSpec? = null,
        override val clip: ClipSpec? = null
    ) : SurfaceNode

    data class NineSlice(
        override val id: String = "",
        override val x: Float = 0f,
        override val y: Float = 0f,
        val w: Float = 32f,
        val h: Float = 32f,
        val texture: String,
        val border: Int = 4,
        val texW: Int = 32,
        val texH: Int = 32,
        val tintArgb: Int = 0xFFFFFFFF.toInt(),
        override val anchor: NodeAnchor = NodeAnchor.TOP_LEFT,
        override val angleDeg: Float = 0f,
        override val scale: Float = 1f,
        override val alpha: Float = 1f,
        override val bind: NodeBindSpec? = null,
        override val clip: ClipSpec? = null
    ) : SurfaceNode

    data class ItemIcon(
        override val id: String = "",
        override val x: Float = 0f,
        override val y: Float = 0f,
        val itemId: String,
        override val anchor: NodeAnchor = NodeAnchor.TOP_LEFT,
        override val angleDeg: Float = 0f,
        override val scale: Float = 1f,
        override val alpha: Float = 1f,
        override val bind: NodeBindSpec? = null,
        override val clip: ClipSpec? = null
    ) : SurfaceNode

    data class Text(
        override val id: String = "",
        override val x: Float = 0f,
        override val y: Float = 0f,
        val textTemplate: String,
        val colorArgb: Int = 0xFFFFFFFF.toInt(),
        val shadow: Boolean = true,
        val outlineMode: TextOutlineMode = TextOutlineMode.NONE,
        val outlineColor: Int = -1,
        val outlineWidth: Float = 0.75f,
        override val anchor: NodeAnchor = NodeAnchor.TOP_LEFT,
        override val angleDeg: Float = 0f,
        override val scale: Float = 1f,
        override val alpha: Float = 1f,
        override val bind: NodeBindSpec? = null,
        override val clip: ClipSpec? = null
    ) : SurfaceNode

    data class Group(
        override val id: String = "",
        override val x: Float = 0f,
        override val y: Float = 0f,
        val children: List<SurfaceNode> = emptyList(),
        override val anchor: NodeAnchor = NodeAnchor.TOP_LEFT,
        override val angleDeg: Float = 0f,
        override val scale: Float = 1f,
        override val alpha: Float = 1f,
        override val bind: NodeBindSpec? = null,
        override val clip: ClipSpec? = null
    ) : SurfaceNode
}

data class Surface2DFrameEnvelope(
    val action: SurfaceAction = SurfaceAction.PUSH,
    val surface: SurfaceCarrier = SurfaceCarrier.SCREEN,
    val tier: String = "system",
    val namespace: String = "default",
    val group: String = "default",
    val slotId: String = "",
    val key: String = "",
    val lifeMode: SurfaceLifeMode = SurfaceLifeMode.TIMED,
    val priority: Int = 2,
    val renderPriority: Int = 0,
    val cachePolicy: SurfaceCachePolicy = SurfaceCachePolicy.NONE,
    val posPreset: String = "center",
    val hasExplicitPos: Boolean = false,
    val rx: Float = 0.50f,
    val ry: Float = 0.32f,
    val ox: Float = 0f,
    val oy: Float = 0f,
    val scale: Float = 1.0f,
    val angleDeg: Float = 0.0f,
    val title: String = "",
    val sub: String = "",
    val colorRgb: Int = 0xFF5555,
    val subColorRgb: Int = 0xFFCC44,
    val typewriter: Boolean = false,
    val charMs: Int = 30,
    val cursor: String = "▌",
    val stayMs: Int = 3250,
    val activeHoldMs: Int = 1400,
    val fadeMs: Int = 500,
    val fadeStyle: String = "shrink",
    val shakeMode: String = "none",
    val shakeAmp: Float = 2.5f,
    val charShakeStyle: String = "omni",
    val charShakePeriodMs: Float = 800f,
    val charShakeShiftX: Float = 0.32f,
    val charShakeShiftY: Float = 0.24f,
    val charShakeSwayX: Float = 0.88f,
    val charShakeSwayY: Float = 0.0f,
    val charShakeRotDeg: Float = 0.0f,
    val charShakeWin: Float = 0.38f,
    val charShakeSnap: Boolean = false,
    val charShakeTransWin: Float = 0.16f,
    val outlineMode: TextOutlineMode = TextOutlineMode.NONE,
    val outlineColor: Int = -1,
    val outlineWidth: Float = 0.75f,
    val shadow: Boolean = true,
    val letterSpacing: Float = 0.0f,
    val relativeLetterSpacing: Boolean = true,
    val maxWidth: Int = 0,
    val wrap: Boolean = true,
    val clampToScreen: Boolean = true,
    val showInGui: Boolean = false,
    val avoidHud: Boolean = true,
    val avoidOverlap: Boolean = true,
    val minSepX: Float = 0.26f,
    val minSepY: Float = 0.18f,
    val maxGroup: Int = 0,
    val movable: Boolean = false,
    val restart: Boolean = false,
    val normalizeKey: Boolean = true,
    val targetScreenMatch: String = "",
    val slotIndex: Int = -1,
    val targetItemId: String = "",
    val worldDimension: String = "",
    val worldX: Double = 0.0,
    val worldY: Double = 0.0,
    val worldZ: Double = 0.0,
    val billboard: PlaneRayProjector.BillboardMode = PlaneRayProjector.BillboardMode.FIXED,
    val yawDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val rollDeg: Float = 0f,
    val blocksPerPixel: Float = 0.015625f,
    val maxDistance: Float = 64f,
    val seeThrough: Boolean = false,
    val doubleSided: Boolean = true,
    val interactive: Boolean = false,
    val estimatedCost: Int = 1,
    val vars: Map<String, SceneVarValue> = emptyMap(),
    val tracks: List<SceneTrackSpec> = emptyList(),
    val nodes: List<SurfaceNode> = emptyList(),
    val bgNodes: List<SurfaceNode> = emptyList(),
    val fgNodes: List<SurfaceNode> = emptyList(),
    val replaceTextures: Map<String, String> = emptyMap()
)

data class WorldPlaneClickPayload(
    val namespace: String,
    val slotId: String,
    val localX: Float,
    val localY: Float,
    val button: Int
)

/**
 * 纯数据入口解析器：将 V7 `params` 或外部纯数据 `Map` 归一化为强类型 [Surface2DFrameEnvelope]。
 */
object Surface2DEnvelopeParser {

    private val SHAKE_RANDOM_POOL = arrayOf("none", "constant", "decay", "fade_in", "pulse")
    private val FADE_RANDOM_POOL = arrayOf("shrink", "char_first", "char_last", "blink", "shatter", "blur", "split")
    private val TICK_DURATION_CONTEXT = V7UnitContext(durationUnit = V7UnitContext.DurationUnit.TICK)
    private val DEG_ANGLE_CONTEXT = V7UnitContext(angleUnit = V7UnitContext.AngleUnit.DEG)

    @JvmStatic
    fun parsePureEnvelope(rawInput: Map<*, *>, forcedAction: SurfaceAction? = null): Surface2DFrameEnvelope {
        PureDataGuard.assertPureDataTree(rawInput, "surface2d.envelope")

        val stringKeyed = LinkedHashMap<String, Any?>(rawInput.size)
        val warnDeprecated = dev.epiphy.core.config.EpiphyConfig.deprecationWarnings
        for ((k, v) in rawInput) {
            if (k != null) {
                val keyStr = k.toString()
                if (warnDeprecated) {
                    val canonical = EpiphyProtocolSpec.OFFICIAL_ENVELOPE_ALIASES[keyStr]
                    if (canonical != null && canonical != keyStr) {
                        EpiphyRuntime.warnDeprecatedOnce(
                            "Surface2D",
                            "alias:$keyStr",
                            "Field alias '$keyStr' is deprecated; prefer canonical key '$canonical'."
                        )
                    }
                }
                stringKeyed[keyStr] = unwrapV7TypedForEnvelope(v)
            }
        }

        val presetName = stringKeyed["preset"]?.toString()?.trim().orEmpty()
        val mergedRaw: Map<String, Any?> = if (presetName.isNotEmpty()) {
            val presetMap = EpiphyRuntime.resolvePresetMap("surface", V7Capability.SURFACE2D_HUD, presetName)
            if (presetMap != null) {
                val unwrappedPreset = LinkedHashMap<String, Any?>(presetMap.size)
                for ((pk, pv) in presetMap) {
                    unwrappedPreset[pk] = unwrapV7TypedForEnvelope(pv)
                }
                val combined = LinkedHashMap<String, Any?>(unwrappedPreset.size + stringKeyed.size)
                combined.putAll(EpiphyProtocolSpec.normalizeEnvelopeMap(unwrappedPreset))
                combined.putAll(EpiphyProtocolSpec.normalizeEnvelopeMap(stringKeyed))
                combined
            } else {
                EpiphyProtocolSpec.normalizeEnvelopeMap(stringKeyed)
            }
        } else {
            EpiphyProtocolSpec.normalizeEnvelopeMap(stringKeyed)
        }

        val layoutMap = mergedRaw["layout"] as? Map<*, *>
        val lifeMap = mergedRaw["life"] as? Map<*, *>
        val motionMap = mergedRaw["motion"] as? Map<*, *>

        val action = forcedAction ?: SurfaceAction.fromWire(mergedRaw["action"]?.toString())
        val surface = SurfaceCarrier.fromWire(mergedRaw["surface"]?.toString())
        val tier = when (mergedRaw["tier"]?.toString()?.trim()?.lowercase(Locale.ROOT)) {
            "player", "low" -> "player"
            else -> "system"
        }

        val namespace = clipId(mergedRaw["namespace"]?.toString(), "default")
        val group = clipId(mergedRaw["group"]?.toString(), "default")
        val slotId = clipId(mergedRaw["slotId"]?.toString(), "")
        val key = clipId(mergedRaw["key"]?.toString(), slotId)

        val lifeRaw = (mergedRaw["lifeMode"] ?: lifeMap?.get("mode"))?.toString()
        val lifeMode = SurfaceLifeMode.fromWire(lifeRaw)
        val defaultPrio = if (lifeMode == SurfaceLifeMode.ACTIVE || lifeMode == SurfaceLifeMode.PERSISTENT) 5 else 2
        val priority = parsePriority(mergedRaw["priority"] ?: lifeMap?.get("priority"), defaultPrio)
        val hasNodes = (mergedRaw["nodes"] as? List<*>)?.isNotEmpty() == true
        val defaultRenderPrio = when (surface) {
            SurfaceCarrier.GUI -> 100
            SurfaceCarrier.SLOT -> 200
            SurfaceCarrier.SCREEN -> if (hasNodes) 50 else 0
            SurfaceCarrier.WORLD_PLANE -> 0
        }
        val renderPriority = numInt(mergedRaw["renderPriority"], defaultRenderPrio).coerceIn(-1000, 2000)
        val cachePolicy = SurfaceCachePolicy.fromWire(mergedRaw["cachePolicy"]?.toString())

        val rawPos = mergedRaw["pos"] ?: layoutMap?.get("pos")
        var posPreset = "center"
        var hasExplicitPos = false
        var rx = numFloat(mergedRaw["rx"] ?: layoutMap?.get("rx"), Float.NaN)
        var ry = numFloat(mergedRaw["ry"] ?: layoutMap?.get("ry"), Float.NaN)
        if (rx.isFinite() && ry.isFinite()) {
            hasExplicitPos = true
        } else if (rawPos is List<*> && rawPos.size >= 2) {
            rx = numFloat(rawPos[0], 0.50f)
            ry = numFloat(rawPos[1], 0.32f)
            hasExplicitPos = true
        } else if (rawPos is String && rawPos.isNotBlank()) {
            posPreset = rawPos.trim().lowercase(Locale.ROOT)
        }
        if (!rx.isFinite()) rx = 0.50f
        if (!ry.isFinite()) ry = 0.32f
        rx = rx.coerceIn(-0.5f, 1.5f)
        ry = ry.coerceIn(-0.5f, 1.5f)

        val ox = numFloat(mergedRaw["ox"] ?: layoutMap?.get("ox"), 0f).coerceIn(-4096f, 4096f)
        val oy = numFloat(mergedRaw["oy"] ?: layoutMap?.get("oy"), 0f).coerceIn(-4096f, 4096f)

        val scale = sampleRangeOrFloat(mergedRaw["scale"] ?: layoutMap?.get("scale") ?: layoutMap?.get("size"), 1.0f)
            .coerceIn(0.15f, 8.0f)
        val angleDeg = parseAngleDegRangeOrFloat(mergedRaw["angle"] ?: layoutMap?.get("tilt") ?: layoutMap?.get("angle"), 0.0f)
            .coerceIn(-360f, 360f)

        val title = BinaryWire.truncateAtCodePointBoundary(mergedRaw["title"]?.toString().orEmpty(), Surface2DConstants.MAX_TITLE_CHARS)
        val sub = BinaryWire.truncateAtCodePointBoundary(mergedRaw["sub"]?.toString().orEmpty(), Surface2DConstants.MAX_SUB_CHARS)
        val colorRgb = parseRgbColor(mergedRaw["color"], 0xFF5555)
        val subColorRgb = parseRgbColor(mergedRaw["subColor"], 0xFFCC44)

        val modeStr = mergedRaw["mode"]?.toString()?.trim()?.lowercase(Locale.ROOT)
        val typewriter = when {
            mergedRaw["typewriter"] is Boolean -> mergedRaw["typewriter"] as Boolean
            modeStr == "char" || modeStr == "typewriter" -> true
            modeStr == "all" -> false
            else -> false
        }
        val charMs = numInt(mergedRaw["charMs"], 30).coerceIn(8, 2000)
        val cursor = BinaryWire.truncateAtCodePointBoundary(mergedRaw["cursor"]?.toString() ?: "▌", 16)

        val rawStay = rawInput["stay"] ?: rawInput["duration"] ?: lifeMap?.get("stay") ?: mergedRaw["stay"]
        val rawHold = rawInput["activeHold"] ?: rawInput["hold"] ?: lifeMap?.get("hold") ?: mergedRaw["activeHold"]
        val rawFadeOut = rawInput["fadeOut"] ?: rawInput["fadeTicks"] ?: lifeMap?.get("fadeOut") ?: mergedRaw["fadeOut"]
        val stayMs = parseDurationToMs(rawStay, defaultTicks = 65).coerceIn(100, 600_000)
        val activeHoldMs = parseDurationToMs(rawHold, defaultTicks = 28).coerceIn(100, 600_000)
        val fadeMs = parseDurationToMs(rawFadeOut, defaultTicks = 10).coerceIn(0, 60_000)

        val rawFade = (mergedRaw["fadeStyle"] ?: lifeMap?.get("fade"))?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val fadeStyle = when {
            rawFade == "random" -> FADE_RANDOM_POOL[ThreadLocalRandom.current().nextInt(FADE_RANDOM_POOL.size)]
            rawFade in FADE_RANDOM_POOL -> rawFade
            else -> "shrink"
        }

        val rawShake = (mergedRaw["shakeMode"] ?: motionMap?.get("shake"))?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val perCharFlag = (mergedRaw["perCharShake"] as? Boolean) == true
        val shakeMode = when {
            perCharFlag || rawShake == "per_char" -> "per_char"
            rawShake == "random" -> SHAKE_RANDOM_POOL[ThreadLocalRandom.current().nextInt(SHAKE_RANDOM_POOL.size)]
            rawShake in SHAKE_RANDOM_POOL -> rawShake
            else -> "none"
        }
        val defaultAmp = if (shakeMode == "per_char") 0.65f else 2.5f
        val shakeAmp = numFloat(mergedRaw["shakeAmp"] ?: motionMap?.get("amp") ?: mergedRaw["charShakeAmp"], defaultAmp)
            .coerceIn(0f, 16f)

        val charShakeStyle = when ((mergedRaw["charShakeStyle"] ?: mergedRaw["shakeStyle"])?.toString()?.trim()?.lowercase(Locale.ROOT)) {
            "horizontal_step" -> "horizontal_step"
            "smooth" -> "smooth"
            else -> "omni"
        }
        val charShakePeriodMs = sampleRangeOrFloat(mergedRaw["charShakeFreq"] ?: mergedRaw["shakeFreq"], 800f).coerceIn(60f, 10_000f)
        val baseShift = numFloat(mergedRaw["charShakeShift"], 0.32f)
        val charShakeShiftX = numFloat(mergedRaw["charShakeShiftX"], baseShift).coerceIn(0f, 4f)
        val charShakeShiftY = numFloat(mergedRaw["charShakeShiftY"], baseShift * 0.75f).coerceIn(0f, 4f)
        val charShakeSwayX = numFloat(mergedRaw["charShakeSwayX"], 0.88f).coerceIn(0f, 4f)
        val charShakeSwayY = numFloat(mergedRaw["charShakeSwayY"], 0.0f).coerceIn(0f, 4f)
        val charShakeRotDeg = numFloat(mergedRaw["charShakeRotDeg"], 0.0f).coerceIn(0f, 45f)
        val charShakeWin = numFloat(mergedRaw["charShakeWin"], 0.38f).coerceIn(0.05f, 1.0f)
        val transStr = mergedRaw["charShakeTransition"]?.toString()?.trim()?.lowercase(Locale.ROOT)
        val charShakeSnap = (mergedRaw["charShakeSnap"] as? Boolean) == true || transStr == "snap" || transStr == "instant"
        val charShakeTransWin = transStr?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0.05f, 1.0f) ?: 0.16f

        val outlineMode = TextOutlineMode.fromWire(mergedRaw["outlineMode"]?.toString())
        val outlineColor = if (mergedRaw["outlineColor"] != null) parseRgbColor(mergedRaw["outlineColor"], 0x050A10) else -1
        val outlineWidth = numFloat(mergedRaw["outlineWidth"], 0.75f).coerceIn(0f, 6f)
        val shadow = (mergedRaw["shadow"] as? Boolean) ?: (outlineMode == TextOutlineMode.NONE)
        val letterSpacing = numFloat(mergedRaw["letterSpacing"], 0.0f).coerceIn(-2f, 24f)
        val rawSpacingMode = mergedRaw["letterSpacingMode"]?.toString()?.trim()?.lowercase(Locale.ROOT)
        val relativeLetterSpacing = rawSpacingMode != "fixed" && rawSpacingMode != "px" && rawSpacingMode != "absolute"

        val maxWidth = numInt(mergedRaw["maxWidth"], 0).coerceIn(0, 4096)
        val wrap = (mergedRaw["wrap"] as? Boolean) ?: true
        val clampToScreen = (mergedRaw["clamp"] as? Boolean) ?: true
        val showInGui = (mergedRaw["showInGui"] as? Boolean) ?: false
        val avoidHud = (mergedRaw["avoidHud"] as? Boolean) ?: true
        val avoidOverlap = (mergedRaw["avoidOverlap"] as? Boolean) ?: true
        val minSepX = numFloat(mergedRaw["minSepX"], 0.26f).coerceIn(0f, 0.9f)
        val minSepY = numFloat(mergedRaw["minSepY"], 0.18f).coerceIn(0f, 0.9f)
        val maxGroup = numInt(mergedRaw["maxGroup"], 0).coerceIn(0, 120)
        val movable = (mergedRaw["movable"] as? Boolean) ?: false
        val restart = (mergedRaw["restart"] as? Boolean) ?: false
        val normalizeKey = (mergedRaw["normalizeKey"] as? Boolean) ?: true

        val targetScreenMatch = clipId(mergedRaw["screenMatch"]?.toString() ?: mergedRaw["screen"]?.toString(), "")
        val slotIndex = numInt(mergedRaw["slotIndex"], -1).coerceIn(-1, 512)
        val targetItemId = clipId(mergedRaw["targetItem"]?.toString(), "")

        val worldPosList = mergedRaw["worldPos"] as? List<*>
        val worldX = if (worldPosList != null && worldPosList.size >= 3) numDouble(worldPosList[0], 0.0) else numDouble(mergedRaw["worldX"], 0.0)
        val worldY = if (worldPosList != null && worldPosList.size >= 3) numDouble(worldPosList[1], 0.0) else numDouble(mergedRaw["worldY"], 0.0)
        val worldZ = if (worldPosList != null && worldPosList.size >= 3) numDouble(worldPosList[2], 0.0) else numDouble(mergedRaw["worldZ"], 0.0)
        val rawDim = mergedRaw["dimension"]?.toString()?.trim().orEmpty()
        val worldDimension = if (rawDim.isEmpty()) "" else (LevelLookup.normalizeDimensionId(rawDim) ?: clipId(rawDim, ""))
        val billboard = if (mergedRaw["billboard"] == null) {
            PlaneRayProjector.BillboardMode.FIXED
        } else {
            PlaneRayProjector.BillboardMode.fromWire(mergedRaw["billboard"]?.toString())
        }
        val yawDeg = numFloat(mergedRaw["yaw"], 0f).coerceIn(-360f, 360f)
        val pitchDeg = numFloat(mergedRaw["pitch"], 0f).coerceIn(-180f, 180f)
        val rollDeg = numFloat(mergedRaw["roll"], 0f).coerceIn(-360f, 360f)
        val blocksPerPixel = numFloat(mergedRaw["blocksPerPixel"], 0.015625f).coerceIn(0.001f, 1.0f)
        val maxDistance = numFloat(mergedRaw["maxDistance"], 64f).coerceIn(1f, 256f)
        val seeThrough = (mergedRaw["seeThrough"] as? Boolean) ?: false
        val doubleSided = (mergedRaw["doubleSided"] as? Boolean) ?: true
        val interactive = (mergedRaw["interactive"] as? Boolean) ?: false

        val varsSource = (rawInput["vars"] as? Map<*, *>)
            ?: (mergedRaw["vars"] as? Map<*, *>)
            ?: (mergedRaw["data"] as? Map<*, *>)
        val vars = SceneVarValue.parseVarsMap(varsSource, Surface2DConstants.MAX_VARS_PER_FRAME)
        val tracks = SceneTrackSpec.parseTracksList(mergedRaw["tracks"], Surface2DConstants.MAX_TRACKS_PER_FRAME)

        val budget = intArrayOf(Surface2DConstants.MAX_TOTAL_NODES_PER_FRAME)
        val nodes = parseNodeList(mergedRaw["nodes"] as? List<*>, 0, budget)
        val bgNodes = parseNodeList(mergedRaw["bgNodes"] as? List<*>, 0, budget)
        val fgNodes = parseNodeList(mergedRaw["fgNodes"] as? List<*>, 0, budget)

        val replaceTextures = LinkedHashMap<String, String>()
        (mergedRaw["replaceTextures"] as? Map<*, *>)?.entries?.take(Surface2DConstants.MAX_TEXTURE_REMAPS)?.forEach { (k, v) ->
            val orig = k?.toString()?.trim().orEmpty()
            val rep = v?.toString()?.trim().orEmpty()
            if (orig.isNotEmpty() && rep.isNotEmpty()) {
                replaceTextures[orig] = rep
            }
        }

        val totalNodes = Surface2DConstants.MAX_TOTAL_NODES_PER_FRAME - budget[0]
        val rawCost = 1 + totalNodes / 6 + (if (shakeMode == "per_char") 2 else 0) + (if (outlineMode != TextOutlineMode.NONE) 1 else 0)
        val capCost = if (tier == "player") EpiphyProtocolSpec.PLAYER_SINGLE_OVERLAY_MAX_COST else EpiphyProtocolSpec.SYSTEM_SINGLE_OVERLAY_MAX_COST
        val estimatedCost = rawCost.coerceIn(1, capCost)

        return Surface2DFrameEnvelope(
            action = action,
            surface = surface,
            tier = tier,
            namespace = namespace,
            group = group,
            slotId = slotId,
            key = key,
            lifeMode = lifeMode,
            priority = priority,
            renderPriority = renderPriority,
            cachePolicy = cachePolicy,
            posPreset = posPreset,
            hasExplicitPos = hasExplicitPos,
            rx = rx,
            ry = ry,
            ox = ox,
            oy = oy,
            scale = scale,
            angleDeg = angleDeg,
            title = title,
            sub = sub,
            colorRgb = colorRgb,
            subColorRgb = subColorRgb,
            typewriter = typewriter,
            charMs = charMs,
            cursor = cursor,
            stayMs = stayMs,
            activeHoldMs = activeHoldMs,
            fadeMs = fadeMs,
            fadeStyle = fadeStyle,
            shakeMode = shakeMode,
            shakeAmp = shakeAmp,
            charShakeStyle = charShakeStyle,
            charShakePeriodMs = charShakePeriodMs,
            charShakeShiftX = charShakeShiftX,
            charShakeShiftY = charShakeShiftY,
            charShakeSwayX = charShakeSwayX,
            charShakeSwayY = charShakeSwayY,
            charShakeRotDeg = charShakeRotDeg,
            charShakeWin = charShakeWin,
            charShakeSnap = charShakeSnap,
            charShakeTransWin = charShakeTransWin,
            outlineMode = outlineMode,
            outlineColor = outlineColor,
            outlineWidth = outlineWidth,
            shadow = shadow,
            letterSpacing = letterSpacing,
            relativeLetterSpacing = relativeLetterSpacing,
            maxWidth = maxWidth,
            wrap = wrap,
            clampToScreen = clampToScreen,
            showInGui = showInGui,
            avoidHud = avoidHud,
            avoidOverlap = avoidOverlap,
            minSepX = minSepX,
            minSepY = minSepY,
            maxGroup = maxGroup,
            movable = movable,
            restart = restart,
            normalizeKey = normalizeKey,
            targetScreenMatch = targetScreenMatch,
            slotIndex = slotIndex,
            targetItemId = targetItemId,
            worldDimension = worldDimension,
            worldX = worldX,
            worldY = worldY,
            worldZ = worldZ,
            billboard = billboard,
            yawDeg = yawDeg,
            pitchDeg = pitchDeg,
            rollDeg = rollDeg,
            blocksPerPixel = blocksPerPixel,
            maxDistance = maxDistance,
            seeThrough = seeThrough,
            doubleSided = doubleSided,
            interactive = interactive,
            estimatedCost = estimatedCost,
            vars = vars,
            tracks = tracks,
            nodes = nodes,
            bgNodes = bgNodes,
            fgNodes = fgNodes,
            replaceTextures = replaceTextures
        )
    }

    private fun parseNodeList(rawList: List<*>?, depth: Int, budget: IntArray): List<SurfaceNode> {
        if (rawList == null || rawList.isEmpty() || depth >= Surface2DConstants.MAX_NODE_TREE_DEPTH || budget[0] <= 0) {
            return emptyList()
        }
        val out = ArrayList<SurfaceNode>(rawList.size.coerceAtMost(budget[0]))
        for (elem in rawList) {
            if (budget[0] <= 0) break
            val rawMap = elem as? Map<*, *> ?: continue
            val strMap = LinkedHashMap<String, Any?>(rawMap.size)
            for ((k, v) in rawMap) {
                if (k != null) strMap[k.toString()] = unwrapV7TypedForEnvelope(v)
            }
            val norm = EpiphyProtocolSpec.normalizeNodeMap(strMap, 0)
            val parsed = parseSingleNode(norm, depth, budget)
            if (parsed != null) {
                out.add(parsed)
            }
        }
        return out
    }

    private fun parseSingleNode(m: Map<String, Any?>, depth: Int, budget: IntArray): SurfaceNode? {
        if (budget[0] <= 0) return null
        budget[0]--

        val type = m["type"]?.toString()?.trim()?.lowercase(Locale.ROOT) ?: "rect"
        val id = clipId(m["id"]?.toString(), "")
        val x = numFloat(m["x"], 0f).coerceIn(-8192f, 8192f)
        val y = numFloat(m["y"], 0f).coerceIn(-8192f, 8192f)
        val anchor = NodeAnchor.fromWire(m["anchor"]?.toString(), NodeAnchor.TOP_LEFT)
        val angleDeg = parseAngleDegRangeOrFloat(m["angle"], 0f).coerceIn(-360f, 360f)
        val scale = numFloat(m["scale"], 1f).coerceIn(0.05f, 16f)
        val alpha = numFloat(m["alpha"], 1f).coerceIn(0f, 1f)
        val bind = parseNodeBind(m["bind"] as? Map<*, *>)
        val clip = parseClipSpec(m["clip"] as? Map<*, *>)

        return when (type) {
            "group" -> {
                val children = parseNodeList(m["children"] as? List<*>, depth + 1, budget)
                SurfaceNode.Group(id, x, y, children, anchor, angleDeg, scale, alpha, bind, clip)
            }
            "text" -> {
                val txt = BinaryWire.truncateAtCodePointBoundary(m["text"]?.toString().orEmpty(), Surface2DConstants.MAX_TITLE_CHARS)
                val col = parseArgbColor(m["color"], 0xFFFFFFFF.toInt())
                val shd = (m["shadow"] as? Boolean) ?: true
                val outMode = TextOutlineMode.fromWire(m["outline"]?.toString())
                val outCol = if (m["outlineColor"] != null) parseRgbColor(m["outlineColor"], 0x050A10) else -1
                val outW = numFloat(m["outlineWidth"], 0.75f).coerceIn(0f, 6f)
                SurfaceNode.Text(id, x, y, txt, col, shd, outMode, outCol, outW, anchor, angleDeg, scale, alpha, bind, clip)
            }
            "sprite" -> {
                val tex = m["texture"]?.toString()?.trim().orEmpty()
                if (tex.isEmpty()) return null
                val w = numFloat(m["w"], 16f).coerceIn(0f, 4096f)
                val h = numFloat(m["h"], 16f).coerceIn(0f, 4096f)
                val u = numFloat(m["u"], 0f)
                val v = numFloat(m["v"], 0f)
                val uw = numFloat(m["uw"], w)
                val vh = numFloat(m["vh"], h)
                val texW = numFloat(m["texW"], uw.coerceAtLeast(1f)).coerceAtLeast(1f)
                val texH = numFloat(m["texH"], vh.coerceAtLeast(1f)).coerceAtLeast(1f)
                val tint = parseArgbColor(m["color"], 0xFFFFFFFF.toInt())
                SurfaceNode.Sprite(id, x, y, w, h, tex, u, v, uw, vh, texW, texH, tint, anchor, angleDeg, scale, alpha, bind, clip)
            }
            "nine_slice" -> {
                val tex = m["texture"]?.toString()?.trim().orEmpty()
                if (tex.isEmpty()) return null
                val w = numFloat(m["w"], 32f).coerceIn(1f, 4096f)
                val h = numFloat(m["h"], 32f).coerceIn(1f, 4096f)
                val border = numInt(m["border"], 4).coerceIn(1, 256)
                val texW = numInt(m["texW"], 32).coerceAtLeast(border * 2 + 1)
                val texH = numInt(m["texH"], 32).coerceAtLeast(border * 2 + 1)
                val tint = parseArgbColor(m["color"], 0xFFFFFFFF.toInt())
                SurfaceNode.NineSlice(id, x, y, w, h, tex, border, texW, texH, tint, anchor, angleDeg, scale, alpha, bind, clip)
            }
            "item" -> {
                val itemId = m["item"]?.toString()?.trim().orEmpty()
                if (itemId.isEmpty()) return null
                SurfaceNode.ItemIcon(id, x, y, itemId, anchor, angleDeg, scale, alpha, bind, clip)
            }
            else -> {
                val w = numFloat(m["w"], 16f).coerceIn(0f, 4096f)
                val h = numFloat(m["h"], 16f).coerceIn(0f, 4096f)
                val fill = parseFillSpec(m["fill"] as? Map<*, *>, m["color"])
                SurfaceNode.Rect(id, x, y, w, h, anchor, angleDeg, scale, alpha, fill, bind, clip)
            }
        }
    }

    private fun parseFillSpec(fillMap: Map<*, *>?, fallbackColorObj: Any?): FillSpec {
        if (fillMap == null) {
            return FillSpec.Solid(parseArgbColor(fallbackColorObj, 0xFFFFFFFF.toInt()))
        }
        val mode = fillMap["mode"]?.toString()?.trim()?.lowercase(Locale.ROOT) ?: "solid"
        return when (mode) {
            "outline" -> FillSpec.Outline(
                argb = parseArgbColor(fillMap["color"] ?: fallbackColorObj, 0xFFFFFFFF.toInt()),
                thickness = numFloat(fillMap["thickness"], 1.0f).coerceIn(0.5f, 32f)
            )
            "gradient" -> {
                val fromCol = parseArgbColor(fillMap["from"], 0xFF174A5A.toInt())
                val toCol = parseArgbColor(fillMap["to"], 0xFF80DEEA.toInt())
                val hasMid = fillMap["mid"] != null
                val midCol = if (hasMid) parseArgbColor(fillMap["mid"], fromCol) else 0
                val midPos = numFloat(fillMap["midPos"], 0.5f).coerceIn(0.05f, 0.95f)
                val dir = GradientDir.fromWire(fillMap["dir"]?.toString())
                FillSpec.Gradient(dir, fromCol, toCol, hasMid, midCol, midPos)
            }
            "parallax" -> {
                val bgCol = if (fillMap["bgColor"] != null) parseArgbColor(fillMap["bgColor"], 0) else 0
                val bloomW = numFloat(fillMap["bloomWidth"], 0f).coerceIn(0f, 256f)
                val bloomCol = if (fillMap["bloomColor"] != null) parseArgbColor(fillMap["bloomColor"], 0xE0FFFFFF.toInt()) else 0
                val sharedTex = fillMap["texture"]?.toString()?.trim().orEmpty()
                val rawLayers = (fillMap["layers"] as? List<*>)?.take(16).orEmpty()
                val layers = rawLayers.mapNotNull { lObj ->
                    parseParallaxLayer(lObj as? Map<*, *>, sharedTex)
                }
                FillSpec.Parallax(bgCol, bloomW, bloomCol, layers)
            }
            "shader" -> {
                val shaderId = fillMap["shaderId"]?.toString()?.trim().orEmpty().ifEmpty { "epiphy:ui_masked_fill" }
                val fallbackArgb = parseArgbColor(fillMap["fallbackColor"], 0xFF090418.toInt())
                val tex = fillMap["texture"]?.toString()?.trim().orEmpty()
                val uniforms = parseShaderUniforms(fillMap["uniforms"] as? Map<*, *>)
                FillSpec.Shader(shaderId, fallbackArgb, tex, uniforms)
            }
            "mask" -> FillSpec.Mask(
                baseTexture = (fillMap["baseTexture"] ?: fillMap["texture"])?.toString()?.trim().orEmpty(),
                maskTexture = fillMap["maskTexture"]?.toString()?.trim().orEmpty(),
                tintArgb = parseArgbColor(fillMap["color"] ?: fallbackColorObj, 0xFFFFFFFF.toInt()),
                threshold = numFloat(fillMap["threshold"], 0.5f).coerceIn(0f, 1f),
                feather = numFloat(fillMap["feather"], 0.025f).coerceIn(0.0005f, 0.5f)
            )
            else -> FillSpec.Solid(parseArgbColor(fillMap["color"] ?: fallbackColorObj, 0xFFFFFFFF.toInt()))
        }
    }

    private fun parseParallaxLayer(lm: Map<*, *>?, sharedTex: String): ParallaxLayer? {
        if (lm == null) return null
        val texCandidate = (lm["texture"] ?: lm["tex"])?.toString()?.trim()?.ifEmpty { sharedTex } ?: sharedTex
        val kind = lm["kind"]?.toString()?.trim()?.lowercase(Locale.ROOT)
            ?: (if (texCandidate.isNotEmpty()) "texture" else "ripples")
        val alpha = numFloat(lm["alpha"], 1f).coerceIn(0f, 1f)

        return when (kind) {
            "gradient" -> ParallaxLayer.Gradient(
                fromColor = parseArgbColor(lm["from"], 0xFF174A5A.toInt()),
                midColor = parseArgbColor(lm["mid"], 0xFF26A69A.toInt()),
                toColor = parseArgbColor(lm["to"], 0xFF80DEEA.toInt()),
                midPos = numFloat(lm["midPos"], 0.5f).coerceIn(0.05f, 0.95f),
                alpha = alpha
            )
            "stripes" -> ParallaxLayer.Stripes(
                stepPx = numFloat(lm["step"], 18f).coerceIn(2f, 256f),
                stripeWidth = numFloat(lm["width"], 6f).coerceIn(0.5f, 128f),
                speedX = numFloat(lm["speedX"] ?: lm["scrollU"], 0f).coerceIn(-1000f, 1000f),
                color = parseArgbColor(lm["color"], 0xFFFFFFFF.toInt()),
                alpha = alpha
            )
            "particles" -> ParallaxLayer.Particles(
                count = numInt(lm["count"], 16).coerceIn(1, 64),
                minW = numFloat(lm["minW"], 1f).coerceIn(0.5f, 64f),
                maxW = numFloat(lm["maxW"], 4f).coerceIn(0.5f, 128f),
                speedX = numFloat(lm["speedX"] ?: lm["scrollU"], 0f).coerceIn(-1000f, 1000f),
                thickness = numFloat(lm["thickness"], 1f).coerceIn(0.5f, 16f),
                seed = numInt(lm["seed"], 7),
                color = parseArgbColor(lm["color"], 0xFFFFFFFF.toInt()),
                altColor = parseArgbColor(lm["altColor"], 0x88FFFFFF.toInt()),
                alpha = alpha
            )
            "steps" -> ParallaxLayer.Steps(
                count = numInt(lm["count"], 16).coerceIn(1, 64),
                stepHz = numFloat(lm["stepHz"], 0f).coerceIn(0f, 60f),
                risers = (lm["risers"] as? Boolean) ?: true,
                thickness = numFloat(lm["thickness"], 1f).coerceIn(0.5f, 16f),
                seed = numInt(lm["seed"], 7),
                color = parseArgbColor(lm["color"], 0xFFFFFFFF.toInt()),
                altColor = parseArgbColor(lm["altColor"], 0x88FFFFFF.toInt()),
                alpha = alpha
            )
            "texture" -> ParallaxLayer.Texture(
                texture = texCandidate,
                u = numFloat(lm["u"], 0f),
                v = numFloat(lm["v"], 0f),
                uw = numFloat(lm["uw"], 64f),
                vh = numFloat(lm["vh"], 64f),
                scale = numFloat(lm["scale"], 1f).coerceIn(0.1f, 16f),
                speedX = numFloat(lm["speedX"] ?: lm["scrollU"], 0f).coerceIn(-1000f, 1000f),
                speedY = numFloat(lm["speedY"] ?: lm["scrollV"], 0f).coerceIn(-1000f, 1000f),
                alpha = alpha,
                color = parseArgbColor(lm["color"], 0xFFFFFFFF.toInt())
            )
            else -> ParallaxLayer.Ripples(
                rows = numInt(lm["rows"], 3).coerceIn(1, 16),
                rowGap = numFloat(lm["rowGap"], 4f).coerceIn(0.5f, 64f),
                offsetY = numFloat(lm["offsetY"], 1f).coerceIn(-64f, 64f),
                segments = numInt(lm["segments"], 6).coerceIn(1, 32),
                baseLen = numFloat(lm["baseLen"], 24f).coerceIn(1f, 512f),
                ampLen = numFloat(lm["ampLen"], 12f).coerceIn(0f, 256f),
                speedX = numFloat(lm["speedX"] ?: lm["scrollU"], 0f).coerceIn(-1000f, 1000f),
                thickness = numFloat(lm["thickness"], 1f).coerceIn(0.5f, 16f),
                seed = numInt(lm["seed"], 7),
                color = parseArgbColor(lm["color"], 0xFFFFFFFF.toInt()),
                altColor = parseArgbColor(lm["altColor"], 0x88FFFFFF.toInt()),
                alpha = alpha
            )
        }
    }

    private fun parseShaderUniforms(raw: Map<*, *>?): Map<String, List<Float>> {
        if (raw == null || raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, List<Float>>()
        for ((k, v) in raw) {
            if (out.size >= Surface2DConstants.MAX_SHADER_UNIFORMS) break
            val uName = k?.toString()?.trim().orEmpty()
            if (uName.isEmpty() || uName.length > 64) continue
            val vec = when (v) {
                is Number -> listOf(numFloat(v, 0f))
                is Iterable<*> -> v.take(4).map { numFloat(it, 0f) }
                else -> emptyList()
            }
            if (vec.isNotEmpty()) {
                out[uName] = vec
            }
        }
        return out
    }

    private fun parseNodeBind(raw: Map<*, *>?): NodeBindSpec? {
        if (raw == null || raw.isEmpty()) return null
        fun parseAff(obj: Any?): AffineVarBinding? {
            val m = obj as? Map<*, *> ?: return null
            val vName = m["var"]?.toString()?.trim().orEmpty().removePrefix("$").removePrefix("vars.")
            if (vName.isEmpty()) return null
            return AffineVarBinding(
                varName = vName,
                mult = numFloat(m["mult"], 1f),
                offset = numFloat(m["offset"], 0f),
                min = numFloat(m["min"], 0f),
                max = numFloat(m["max"], 1f)
            )
        }
        return NodeBindSpec(
            x = parseAff(raw["x"]),
            y = parseAff(raw["y"]),
            w = parseAff(raw["w"]),
            h = parseAff(raw["h"]),
            alpha = parseAff(raw["alpha"]),
            angle = parseAff(raw["angle"]),
            rotSpeedDegPerSec = numFloat(raw["rotSpeed"], 0f).coerceIn(-1440f, 1440f),
            stepHz = numFloat(raw["stepHz"], 0f).coerceIn(0f, 60f),
            seed = numInt(raw["seed"], 1),
            jitterX = numFloat(raw["jitterX"], 0f).coerceIn(0f, 64f),
            jitterY = numFloat(raw["jitterY"], 0f).coerceIn(0f, 64f),
            jitterW = numFloat(raw["jitterW"], 0f).coerceIn(0f, 64f),
            jitterH = numFloat(raw["jitterH"], 0f).coerceIn(0f, 64f),
            impulseVar = raw["impulseVar"]?.toString()?.trim().orEmpty().removePrefix("$").removePrefix("vars."),
            shakeX = numFloat(raw["shakeX"], 0f).coerceIn(0f, 64f),
            shakeY = numFloat(raw["shakeY"], 0f).coerceIn(0f, 64f),
            vibHz = numFloat(raw["vibHz"], 0f).coerceIn(0f, 120f),
            vibX = numFloat(raw["vibX"], 0f).coerceIn(0f, 16f),
            vibY = numFloat(raw["vibY"], 0f).coerceIn(0f, 16f)
        )
    }

    private fun parseClipSpec(raw: Map<*, *>?): ClipSpec? {
        if (raw == null || raw.isEmpty()) return null
        val dir = ClipDir.fromWire(raw["dir"]?.toString())
        val ratio = ScalarOrVar.parse(raw["ratio"], 1.0f)
        val mode = ClipMode.fromWire(raw["mode"]?.toString())
        return ClipSpec(dir, ratio, mode)
    }

    private fun unwrapV7TypedForEnvelope(v: Any?): Any? = when (v) {
        is V7TypedValue.Text -> v.value
        is V7TypedValue.Flag -> v.value
        is V7TypedValue.Scalar -> v.value
        is V7TypedValue.Color -> v.argb
        is V7TypedValue.Duration -> v
        is V7TypedValue.Angle -> v.radians * (180.0 / PI)
        is V7TypedValue.AngularRate -> v.radPerSec * (180.0 / PI)
        is V7TypedValue.WorldLength -> v.blocks
        is V7TypedValue.ItemLength -> v.toPixels(64.0)
        else -> v
    }

    private fun parsePriority(raw: Any?, fallback: Int): Int {
        if (raw is Number) return raw.toDouble().roundToInt().coerceIn(0, 10)
        return EpiphyProtocolSpec.resolvePriorityLevel(raw, fallback.coerceIn(0, 10)).coerceIn(0, 10)
    }

    private fun parseDurationToMs(raw: Any?, defaultTicks: Int): Int =
        PureDataGuard.readDurationMillis(raw, TICK_DURATION_CONTEXT, defaultTicks * 50.0).roundToInt()

    private fun parseAngleDegRangeOrFloat(raw: Any?, fallback: Float): Float {
        if (raw is List<*> && raw.size >= 2) {
            val a = PureDataGuard.readAngleDegrees(raw[0], DEG_ANGLE_CONTEXT, fallback)
            val b = PureDataGuard.readAngleDegrees(raw[1], DEG_ANGLE_CONTEXT, fallback)
            val lo = minOf(a, b)
            val hi = maxOf(a, b)
            return if (hi - lo <= 1e-5f) lo else lo + ThreadLocalRandom.current().nextFloat() * (hi - lo)
        }
        return PureDataGuard.readAngleDegrees(raw, DEG_ANGLE_CONTEXT, fallback)
    }

    private fun sampleRangeOrFloat(raw: Any?, fallback: Float): Float {
        if (raw is Number) {
            val f = raw.toFloat()
            return if (f.isFinite()) f else fallback
        }
        if (raw is List<*> && raw.size >= 2) {
            val a = numFloat(raw[0], fallback)
            val b = numFloat(raw[1], fallback)
            val lo = minOf(a, b)
            val hi = maxOf(a, b)
            return if (hi - lo <= 1e-5f) lo else lo + ThreadLocalRandom.current().nextFloat() * (hi - lo)
        }
        if (raw is String) {
            raw.trim().toFloatOrNull()?.takeIf { it.isFinite() }?.let { return it }
        }
        return fallback
    }

    fun parseRgbColor(raw: Any?, fallbackRgb: Int): Int {
        if (raw == null) return fallbackRgb and 0xFFFFFF
        if (raw is String && raw.trim().equals("random", ignoreCase = true)) {
            return ThreadLocalRandom.current().nextInt(0x1000000)
        }
        return PureDataGuard.readColorRgb(raw, fallbackRgb)
    }

    fun parseArgbColor(raw: Any?, fallbackArgb: Int): Int {
        if (raw == null) return fallbackArgb
        if (raw is Number) {
            val l = raw.toLong()
            val v = l.toInt()
            return if ((v ushr 24) == 0 && l in 0..0xFFFFFF) (0xFF000000.toInt() or v) else v
        }
        return PureDataGuard.readColorArgb(raw, fallbackArgb)
    }

    private fun numFloat(raw: Any?, fallback: Float): Float {
        if (raw is Number) {
            val f = raw.toFloat()
            return if (f.isFinite()) f else fallback
        }
        if (raw is String) {
            raw.trim().toFloatOrNull()?.takeIf { it.isFinite() }?.let { return it }
        }
        return fallback
    }

    private fun numDouble(raw: Any?, fallback: Double): Double {
        if (raw is Number) {
            val d = raw.toDouble()
            return if (d.isFinite()) d else fallback
        }
        if (raw is String) {
            raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return it }
        }
        return fallback
    }

    private fun numInt(raw: Any?, fallback: Int): Int {
        if (raw is Number) {
            val d = raw.toDouble()
            return if (d.isFinite()) d.roundToInt() else fallback
        }
        if (raw is String) {
            raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return it.roundToInt() }
        }
        return fallback
    }

    private fun clipId(raw: String?, fallback: String): String {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return fallback
        return BinaryWire.truncateAtCodePointBoundary(t, Surface2DConstants.MAX_ID_CHARS)
    }
}
