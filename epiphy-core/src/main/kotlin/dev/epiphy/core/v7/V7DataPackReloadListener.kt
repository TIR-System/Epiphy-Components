// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.v7
import dev.epiphy.core.util.runCatchingNonFatal

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.v7.V7ProgramManifest
import dev.epiphy.api.v7.V7ProgramParser
import dev.epiphy.core.EpiphyRuntime
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.packs.resources.ResourceManager
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener
import net.minecraft.util.profiling.ProfilerFiller
import net.minecraftforge.event.AddReloadListenerEvent
import java.util.concurrent.ConcurrentHashMap

/**
 * 原版数据包 V7 清单自动加载器（`data/<namespace>/epiphy_v7/<file>.json`）。
 *
 * 工作机制：
 * - 监听 Forge `AddReloadListenerEvent`，在服务端启动及 `/reload` 时自动解析并校验数据包内的纯 JSON V7 清单；
 * - 经由 [ControlBusHolder]（若受控总线在场）或 [EpiphyRuntime.v7Runtime] 执行幂等 `upsertBatch`，并在下次 `/reload` 时自动撤销已从数据包移除的旧程序；
 * - 无需安装 KubeJS 即可通过原版数据包驱动所有双端/服务端 V7 能力。
 *
 * 已知边界：
 * - 仅在服务端数据包重载周期触发；纯客户端视觉能力（如 `fx3d.item`）在专用服务端上按六态策略跳过，需由客户端包或客户端脚本加载；
 * - 单个畸形 JSON 或校验失败的清单会记录告警日志而不阻断其余合法数据包清单加载。
 */
private const val V7_DATAPACK_DIRECTORY: String = "epiphy_v7"

object V7DataPackReloadListener : SimpleJsonResourceReloadListener(
    GsonBuilder().disableHtmlEscaping().create(),
    V7_DATAPACK_DIRECTORY
) {

    const val DIRECTORY: String = V7_DATAPACK_DIRECTORY

    private val loadedProgramIds = ConcurrentHashMap.newKeySet<String>()

    fun onAddReloadListeners(event: AddReloadListenerEvent) {
        event.addListener(this)
    }

    override fun apply(
        objects: Map<ResourceLocation, JsonElement>,
        resourceManager: ResourceManager,
        profiler: ProfilerFiller
    ) {
        EpiphyRuntime.ensureInitialized()
        val parsed = ArrayList<V7ProgramManifest>(objects.size)
        val nextIds = LinkedHashSet<String>()

        for ((rl, elem) in objects) {
            if (!elem.isJsonObject) {
                EpiphyRuntime.logEngine.warn("EpiphyV7", "DataPackInvalid:$rl", "Skipped non-object V7 datapack entry '$rl'")
                continue
            }
            val rawMap = jsonObjectToMap(elem.asJsonObject)
            rawMap.putIfAbsent("owner", rl.namespace)
            rawMap.putIfAbsent("programId", rl.toString())
            val manifest = runCatchingNonFatal { V7ProgramParser.parseUntrusted(rawMap) }.getOrElse { err ->
                EpiphyRuntime.logEngine.warn(
                    "EpiphyV7",
                    "DataPackParseError:$rl",
                    "Failed to parse V7 datapack '$rl': ${err.message ?: err::class.java.simpleName}"
                )
                continue
            }
            parsed.add(manifest)
            nextIds.add(manifest.programId)
        }

        val bus = ControlBusHolder.currentOrNull()
        val removedIds = loadedProgramIds.filter { it !in nextIds }
        for (oldId in removedIds) {
            if (bus != null) bus.revokeV7Program(oldId) else EpiphyRuntime.v7Runtime.revokeProgram(oldId)
            loadedProgramIds.remove(oldId)
        }

        if (parsed.isEmpty()) return
        var loadedCount = 0
        var staticTotal = 0
        var runtimeTotal = 0
        val acceptedIds = LinkedHashSet<String>()
        for (manifest in parsed) {
            val report = bus?.upsertV7Batch(listOf(manifest)) ?: EpiphyRuntime.v7Runtime.upsertBatch(listOf(manifest))
            if (report.valid) {
                loadedCount++
                staticTotal += report.staticStepCount
                runtimeTotal += report.runtimeTemplateCount
                acceptedIds.add(manifest.programId)
            } else {
                EpiphyRuntime.logEngine.warn(
                    "EpiphyV7",
                    "DataPackReject:${manifest.programId}",
                    "Rejected V7 datapack '${manifest.programId}': ${report.errors.take(5).joinToString("; ")}"
                )
            }
        }
        loadedProgramIds.clear()
        loadedProgramIds.addAll(acceptedIds)
        if (loadedCount > 0) {
            EpiphyRuntime.logEngine.info(
                "EpiphyV7",
                "DataPackLoaded",
                "Loaded $loadedCount/${parsed.size} V7 datapack program(s) (staticSteps=$staticTotal, runtimeTemplates=$runtimeTotal)"
            )
        }
    }

    private fun jsonObjectToMap(obj: JsonObject): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>(obj.size())
        for ((k, v) in obj.entrySet()) {
            out[k] = jsonElementToPure(v)
        }
        return out
    }

    private fun jsonElementToPure(elem: JsonElement?): Any? {
        if (elem == null || elem.isJsonNull) return null
        if (elem.isJsonObject) return jsonObjectToMap(elem.asJsonObject)
        if (elem.isJsonArray) return elem.asJsonArray.map { jsonElementToPure(it) }
        val p: JsonPrimitive = elem.asJsonPrimitive
        return when {
            p.isBoolean -> p.asBoolean
            p.isString -> p.asString
            p.isNumber -> {
                val raw = p.asString
                if ('.' in raw || 'e' in raw || 'E' in raw) p.asDouble
                else p.asLong.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else it }
            }
            else -> p.asString
        }
    }
}
