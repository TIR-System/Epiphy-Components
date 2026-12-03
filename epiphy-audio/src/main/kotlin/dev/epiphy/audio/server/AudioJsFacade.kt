// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.server

import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.v7.PureDataGuard
import dev.epiphy.audio.common.AudioAnchor
import dev.epiphy.audio.common.AudioSpecParser
import dev.epiphy.core.world.LevelLookup
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import java.util.UUID

/**
 * 暴露给 KubeJS 及跨模块脚本的原生 `EpiphyAudio` 顶层网关（替代旧 `Epiphy的-音频组件.js` 的 `global.EpiphyAudio`）。
 *
 * 工作机制：
 * - 通过 `EpiphyBridgeRegistry.registerGlobalComponent("EpiphyAudio", AudioJsFacade)` 自动注入 KubeJS 全局作用域；
 * - 所有外部 `Map` 参数均在入口经 [AudioSpecParser] 完成 `PureDataGuard.assertPureDataTree` 校验并转为强类型对象，
 *   核心 [AudioServerScheduler] 不接收弱类型字符串字典。
 *
 * 已知边界：
 * - 仅面向服务端调度逻辑；客户端音效播放完全由 `epiphy-audio` 原生网络通道与 [dev.epiphy.audio.client.AudioClientPlayerEngine] 自动驱动。
 */
object AudioJsFacade {

    @JvmOverloads
    fun at(x: Double, y: Double, z: Double, levelOrDim: Any?, soundId: String, opts: Map<*, *>? = null): Int {
        val dim = resolveDimString(levelOrDim)
        return AudioServerScheduler.play(
            AudioSpecParser.parsePlayRequest(
                soundId = soundId,
                anchor = AudioAnchor.FixedPos(dim, x, y, z),
                audience = AudioServerScheduler.AudienceMode.NEAR,
                rawOpts = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(opts)
            )
        )
    }

    @JvmOverloads
    fun onEntity(entity: Any?, soundId: String, opts: Map<*, *>? = null): Int {
        val mcEnt = entity as? Entity ?: return -1
        val dim = mcEnt.level().dimension().location().toString()
        return AudioServerScheduler.play(
            AudioSpecParser.parsePlayRequest(
                soundId = soundId,
                anchor = AudioAnchor.EntityFollow(dim, mcEnt.stringUUID, mcEnt.id),
                audience = AudioServerScheduler.AudienceMode.NEAR,
                rawOpts = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(opts)
            )
        )
    }

    @JvmOverloads
    fun toPlayer(playerOrPlayers: Any?, soundId: String, opts: Map<*, *>? = null): Int {
        val uuids = extractPlayerUuids(playerOrPlayers)
        if (uuids.isEmpty()) return -1
        return AudioServerScheduler.play(
            AudioSpecParser.parsePlayRequest(
                soundId = soundId,
                anchor = AudioAnchor.Global2D,
                audience = AudioServerScheduler.AudienceMode.PLAYERS,
                targetPlayers = uuids,
                rawOpts = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(opts)
            )
        )
    }

    @JvmOverloads
    fun inDimension(levelOrDim: Any?, soundId: String, opts: Map<*, *>? = null): Int {
        val matOpts = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(opts)
        val dim = resolveDimString(levelOrDim)
        val x = (matOpts?.get("x") as? Number)?.toDouble()
        val y = (matOpts?.get("y") as? Number)?.toDouble()
        val z = (matOpts?.get("z") as? Number)?.toDouble()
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
        return AudioServerScheduler.play(
            AudioSpecParser.parsePlayRequest(soundId = soundId, anchor = anchor, audience = audience, rawOpts = matOpts)
        )
    }

    @JvmOverloads
    fun toAll(soundId: String, opts: Map<*, *>? = null): Int =
        AudioServerScheduler.play(
            AudioSpecParser.parsePlayRequest(
                soundId = soundId,
                anchor = AudioAnchor.Global2D,
                audience = AudioServerScheduler.AudienceMode.ALL,
                rawOpts = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(opts)
            )
        )

    fun play(spec: Map<*, *>): Int {
        val dim = resolveDimString(spec["level"] ?: spec["dim"] ?: spec["dimension"])
        val pureSpec = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(stripLiveLevelKey(spec)) ?: emptyMap<Any?, Any?>()
        PureDataGuard.assertPureDataTree(pureSpec, "audio.play.spec")
        val soundId = pureSpec["sound"]?.toString()?.trim()
            ?: pureSpec["soundId"]?.toString()?.trim().orEmpty()
        if (soundId.isEmpty()) return -1
        val coords = extractCoordinates(pureSpec)
        val anchor = if (coords != null) {
            AudioAnchor.FixedPos(dim, coords[0], coords[1], coords[2])
        } else {
            AudioAnchor.Global2D
        }
        val audience = if (anchor is AudioAnchor.Global2D) {
            AudioServerScheduler.AudienceMode.ALL
        } else {
            AudioServerScheduler.AudienceMode.NEAR
        }
        return AudioServerScheduler.play(
            AudioSpecParser.parsePlayRequest(soundId = soundId, anchor = anchor, audience = audience, rawOpts = pureSpec)
        )
    }

    private fun audioPresets(): PresetRegistry<Map<String, Any?>> = PresetRegistry.domain("audio")

    fun registerPreset(name: String, spec: Map<*, *>): Boolean {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return false
        val matSpec = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(spec) ?: emptyMap<Any?, Any?>()
        PureDataGuard.assertPureDataTree(matSpec, "audio.registerPreset")
        val cleanMap = LinkedHashMap<String, Any?>()
        for ((k, v) in matSpec) {
            if (k != null) cleanMap[k.toString()] = v
        }
        audioPresets().register(cleanName, cleanMap)
        return true
    }

    @JvmOverloads
    fun playPreset(name: String, overrides: Map<*, *>? = null): Int {
        val base = audioPresets().resolve(name)
        val merged = LinkedHashMap<Any?, Any?>()
        if (base != null) {
            for ((k, v) in base) merged[k] = v
        }
        if (overrides != null) {
            for ((k, v) in overrides) merged[k] = v
        }
        return play(merged)
    }

    @JvmOverloads
    fun preset(name: String, overrides: Map<*, *>? = null): Map<String, Any?>? {
        val base = audioPresets().resolve(name) ?: return null
        if (overrides == null || overrides.isEmpty()) return base
        val merged = LinkedHashMap<String, Any?>(base)
        for ((k, v) in overrides) {
            if (k != null) merged[k.toString()] = v
        }
        return merged
    }

    fun listPresets(): List<String> = audioPresets().listIds()

    fun removePreset(name: String): Boolean = audioPresets().unregister(name)

    fun bindBlock(blockId: String, spec: Map<*, *>): Boolean {
        val matSpec = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(spec) ?: emptyMap<Any?, Any?>()
        val soundId = matSpec["sound"]?.toString()?.trim()
            ?: matSpec["soundId"]?.toString()?.trim().orEmpty()
        if (soundId.isEmpty()) return false
        val normBlockId = LevelLookup.parseResourceLocationCached(blockId)?.toString() ?: return false
        val binding = AudioSpecParser.parseBlockBinding(normBlockId, soundId, "kjs:bindBlock", matSpec)
        return AudioServerScheduler.bindBlock(binding)
    }

    fun unbindBlock(blockId: String): Boolean = AudioServerScheduler.unbindBlock(blockId)

    @JvmOverloads
    fun stop(ref: Any?, fadeOutTicks: Int = 12): Boolean {
        val fadeMs = fadeOutTicks.coerceIn(0, 1200) * 50
        return when (val mat = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeValue(ref)) {
            is Number -> AudioServerScheduler.stopById(mat.toInt(), fadeMs)
            is String -> AudioServerScheduler.stopByKey(mat, fadeMs)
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

    fun update(handleId: Int, patch: Map<*, *>): Boolean {
        val parsed = AudioSpecParser.parseUpdatePatch(patch)
        return AudioServerScheduler.update(
            handleId = handleId,
            volume = parsed.volume,
            pitch = parsed.pitch,
            range = parsed.range,
            x = parsed.x,
            y = parsed.y,
            z = parsed.z
        )
    }

    fun getStats(): Map<String, Any> = AudioServerScheduler.collectStats()

    private fun stripLiveLevelKey(spec: Map<*, *>): Map<*, *> {
        if (!spec.containsKey("level")) return spec
        val out = LinkedHashMap<Any?, Any?>(spec.size)
        for ((k, v) in spec) {
            if (k != "level") out[k] = v
        }
        return out
    }

    private fun extractCoordinates(spec: Map<*, *>): DoubleArray? {
        val x = (spec["x"] as? Number)?.toDouble()
        val y = (spec["y"] as? Number)?.toDouble()
        val z = (spec["z"] as? Number)?.toDouble()
        if (x != null && y != null && z != null) {
            return doubleArrayOf(x, y, z)
        }
        val at = spec["at"] ?: spec["pos"]
        val nums: List<Double> = when (at) {
            is List<*> -> at.mapNotNull { (it as? Number)?.toDouble() }
            is Array<*> -> at.mapNotNull { (it as? Number)?.toDouble() }
            is DoubleArray -> at.toList()
            is FloatArray -> at.map { it.toDouble() }
            is IntArray -> at.map { it.toDouble() }
            else -> emptyList()
        }
        return if (nums.size >= 3) doubleArrayOf(nums[0], nums[1], nums[2]) else null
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
