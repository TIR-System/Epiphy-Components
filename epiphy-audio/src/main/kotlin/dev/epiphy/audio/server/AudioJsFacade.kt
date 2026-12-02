// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.server

import dev.epiphy.api.v7.PureDataGuard
import dev.epiphy.api.v7.V7UnitContext
import dev.epiphy.audio.common.AudioAnchor
import dev.epiphy.audio.common.AudioCategory
import dev.epiphy.audio.common.AudioConstants
import dev.epiphy.audio.common.AudioFalloff
import dev.epiphy.core.world.LevelLookup
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import java.util.UUID
import kotlin.math.roundToInt

/**
 * 暴露给 KubeJS 及跨模块脚本的原生 `EpiphyAudio` 顶层网关（替代旧 `Epiphy的-音频组件.js` 的 `global.EpiphyAudio`）。
 *
 * 工作机制：
 * - 通过 `EpiphyBridgeRegistry.registerGlobalComponent("EpiphyAudio", AudioJsFacade)` 自动注入 KubeJS 全局作用域；
 * - 内部直接调用 [AudioServerScheduler] 强类型 API，不在内部管线二次拆装字符串字典。
 *
 * 已知边界：
 * - 仅面向服务端调度逻辑；客户端音效播放完全由 `epiphy-audio` 原生网络通道与 [dev.epiphy.audio.client.AudioClientPlayerEngine] 自动驱动。
 */
object AudioJsFacade {
    private val TICK_CTX = V7UnitContext(durationUnit = V7UnitContext.DurationUnit.TICK)

    @JvmOverloads
    fun at(x: Double, y: Double, z: Double, levelOrDim: Any?, soundId: String, opts: Map<*, *>? = null): Int {
        val dim = resolveDimString(levelOrDim)
        return AudioServerScheduler.play(
            buildRequest(
                soundId = soundId,
                anchor = AudioAnchor.FixedPos(dim, x, y, z),
                audience = AudioServerScheduler.AudienceMode.NEAR,
                opts = opts
            )
        )
    }

    @JvmOverloads
    fun onEntity(entity: Any?, soundId: String, opts: Map<*, *>? = null): Int {
        val mcEnt = entity as? Entity ?: return -1
        val dim = mcEnt.level().dimension().location().toString()
        return AudioServerScheduler.play(
            buildRequest(
                soundId = soundId,
                anchor = AudioAnchor.EntityFollow(dim, mcEnt.stringUUID, mcEnt.id),
                audience = AudioServerScheduler.AudienceMode.NEAR,
                opts = opts
            )
        )
    }

    @JvmOverloads
    fun toPlayer(playerOrPlayers: Any?, soundId: String, opts: Map<*, *>? = null): Int {
        val uuids = extractPlayerUuids(playerOrPlayers)
        if (uuids.isEmpty()) return -1
        return AudioServerScheduler.play(
            buildRequest(
                soundId = soundId,
                anchor = AudioAnchor.Global2D,
                audience = AudioServerScheduler.AudienceMode.PLAYERS,
                targetPlayers = uuids,
                opts = opts
            )
        )
    }

    @JvmOverloads
    fun inDimension(levelOrDim: Any?, soundId: String, opts: Map<*, *>? = null): Int {
        val dim = resolveDimString(levelOrDim)
        val x = (opts?.get("x") as? Number)?.toDouble()
        val y = (opts?.get("y") as? Number)?.toDouble()
        val z = (opts?.get("z") as? Number)?.toDouble()
        val anchor = if (x != null && y != null && z != null) {
            AudioAnchor.FixedPos(dim, x, y, z)
        } else {
            AudioAnchor.FixedPos(dim, 0.0, 0.0, 0.0)
        }
        val audience = if (x != null && y != null && z != null) {
            AudioServerScheduler.AudienceMode.NEAR
        } else {
            AudioServerScheduler.AudienceMode.DIMENSION
        }
        return AudioServerScheduler.play(buildRequest(soundId, anchor, audience, opts = opts))
    }

    @JvmOverloads
    fun toAll(soundId: String, opts: Map<*, *>? = null): Int =
        AudioServerScheduler.play(buildRequest(soundId, AudioAnchor.Global2D, AudioServerScheduler.AudienceMode.ALL, opts = opts))

    fun play(spec: Map<*, *>): Int {
        val soundId = spec["sound"]?.toString()?.trim()
            ?: spec["soundId"]?.toString()?.trim().orEmpty()
        if (soundId.isEmpty()) return -1
        val dim = resolveDimString(spec["level"] ?: spec["dim"] ?: spec["dimension"])
        val x = (spec["x"] as? Number)?.toDouble()
        val y = (spec["y"] as? Number)?.toDouble()
        val z = (spec["z"] as? Number)?.toDouble()
        val anchor = if (x != null && y != null && z != null) {
            AudioAnchor.FixedPos(dim, x, y, z)
        } else {
            AudioAnchor.Global2D
        }
        val audience = if (anchor is AudioAnchor.Global2D) {
            AudioServerScheduler.AudienceMode.ALL
        } else {
            AudioServerScheduler.AudienceMode.NEAR
        }
        return AudioServerScheduler.play(buildRequest(soundId, anchor, audience, opts = spec))
    }

    fun bindBlock(blockId: String, spec: Map<*, *>): Boolean {
        val soundId = spec["sound"]?.toString()?.trim()
            ?: spec["soundId"]?.toString()?.trim().orEmpty()
        if (soundId.isEmpty()) return false
        val cleanMap = LinkedHashMap<String, Any?>()
        for ((k, v) in spec) {
            if (k != null) cleanMap[k.toString()] = v
        }
        return AudioServerScheduler.bindBlock(blockId, soundId, ownerProgramId = "kjs:bindBlock", params = cleanMap)
    }

    fun unbindBlock(blockId: String): Boolean = AudioServerScheduler.unbindBlock(blockId)

    @JvmOverloads
    fun stop(ref: Any?, fadeOutTicks: Int = 12): Boolean {
        val fadeMs = fadeOutTicks.coerceIn(0, 1200) * 50
        return when (ref) {
            is Number -> AudioServerScheduler.stopById(ref.toInt(), fadeMs)
            is String -> AudioServerScheduler.stopByKey(ref, fadeMs)
            else -> false
        }
    }

    @JvmOverloads
    fun stopKey(key: String, fadeOutTicks: Int = 12): Boolean =
        AudioServerScheduler.stopByKey(key, fadeOutTicks.coerceIn(0, 1200) * 50)

    @JvmOverloads
    fun stopTag(tag: String, fadeOutTicks: Int = 12): Int =
        AudioServerScheduler.stopByTag(tag, fadeOutTicks.coerceIn(0, 1200) * 50)

    @JvmOverloads
    fun stopGroup(group: String, fadeOutTicks: Int = 12): Int =
        AudioServerScheduler.stopByGroup(group, fadeOutTicks.coerceIn(0, 1200) * 50)

    @JvmOverloads
    fun stopAll(fadeOutTicks: Int = 12, maxPriority: Int = 10): Int =
        AudioServerScheduler.stopAll(fadeOutTicks.coerceIn(0, 1200) * 50, maxPriority)

    fun update(handleId: Int, patch: Map<*, *>): Boolean = AudioServerScheduler.update(
        handleId = handleId,
        volume = (patch["volume"] as? Number)?.toFloat(),
        pitch = (patch["pitch"] as? Number)?.toFloat(),
        range = (patch["range"] as? Number)?.toFloat(),
        x = (patch["x"] as? Number)?.toDouble(),
        y = (patch["y"] as? Number)?.toDouble(),
        z = (patch["z"] as? Number)?.toDouble()
    )

    fun getStats(): Map<String, Any> = AudioServerScheduler.collectStats()

    private fun buildRequest(
        soundId: String,
        anchor: AudioAnchor,
        audience: AudioServerScheduler.AudienceMode,
        targetPlayers: Set<UUID> = emptySet(),
        opts: Map<*, *>? = null
    ): AudioServerScheduler.AudioPlayRequest {
        val m = opts ?: emptyMap<Any?, Any?>()
        val range = PureDataGuard.readWorldBlocks(m["range"] ?: m["radius"], AudioConstants.DEFAULT_RANGE)
        val fadeInMs = PureDataGuard.readDurationMillis(m["fadeIn"], TICK_CTX, 0.0).roundToInt().coerceIn(0, 60_000)
        val fadeOutMs = PureDataGuard.readDurationMillis(m["fadeOut"], TICK_CTX, 600.0).roundToInt().coerceIn(0, 60_000)
        val durationMs = PureDataGuard.readDurationMillis(m["duration"], TICK_CTX, 0.0)
        return AudioServerScheduler.AudioPlayRequest(
            soundId = soundId.trim(),
            key = m["key"]?.toString()?.trim().orEmpty(),
            tag = m["tag"]?.toString()?.trim().orEmpty(),
            group = m["group"]?.toString()?.trim().orEmpty(),
            category = AudioCategory.parse(m["category"]?.toString()),
            falloff = AudioFalloff.parse(m["falloff"]?.toString()),
            anchor = anchor,
            audience = audience,
            targetPlayerUuids = targetPlayers,
            volume = ((m["volume"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0f, 2f),
            pitch = ((m["pitch"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0.5f, 2f),
            range = range,
            loop = (m["loop"] as? Boolean) ?: false,
            durationTicks = (durationMs / 50.0).roundToInt().toLong().coerceAtLeast(0L),
            fadeInMs = fadeInMs,
            fadeOutMs = fadeOutMs,
            duckVanillaMusic = (m["duckMusic"] as? Boolean) ?: (m["duckVanillaMusic"] as? Boolean) ?: false,
            priority = ((m["priority"] as? Number)?.toInt() ?: 2).coerceIn(0, 10)
        )
    }

    private fun resolveDimString(levelOrDim: Any?): String {
        if (levelOrDim == null) return ""
        return LevelLookup.normalizeDimensionId(levelOrDim).orEmpty()
    }

    private fun extractPlayerUuids(raw: Any?): Set<UUID> {
        val out = LinkedHashSet<UUID>()
        fun addOne(item: Any?) {
            when (item) {
                is ServerPlayer -> out.add(item.uuid)
                is Entity -> out.add(item.uuid)
                is UUID -> out.add(item)
                is String -> runCatching { UUID.fromString(item.trim()) }.getOrNull()?.let { out.add(it) }
            }
        }
        when (raw) {
            is Iterable<*> -> raw.forEach { addOne(it) }
            is Array<*> -> raw.forEach { addOne(it) }
            else -> addOne(raw)
        }
        return out
    }
}
