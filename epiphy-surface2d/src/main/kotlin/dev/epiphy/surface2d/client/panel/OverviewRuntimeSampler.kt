// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import com.mojang.blaze3d.platform.GlUtil
import com.mojang.blaze3d.systems.RenderSystem
import dev.epiphy.surface2d.compat.ShaderPackRuntimeProbe
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraftforge.fml.ModList
import net.minecraftforge.versions.forge.ForgeVersion
import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import java.util.Arrays
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 控制台主页面（概览控制中心）低频运行态采样器。
 *
 * 工作机制与已知边界：
 * 1. 每帧仅向定长 60 槽环形缓冲写入一笔帧间隔耗时（零堆分配），每隔 330ms（约 3 Hz）刷新一次不可变快照 [OverviewRuntimeSnapshot]；
 * 2. 账号认证类型识别仅基于客户端本地会话 `User.Type`、离线 UUID v3 规则及启动 JVM 参数中是否挂载 `authlib-injector` / `yggdrasil`，
 *    绝不读取、保存或传递任何认证 Token，亦不发起任何外网请求；
 * 3. 光影运行态活跃探测仅在已安装 `oculus` 或 `iris` 时惰性缓存一次 `IrisApi.getInstance().isShaderPackInUse()` 方法句柄并随快照周期查询。
 *
 * 已知边界：
 * - 单人内置服 MSPT 与 TPS 仅在本地集成服运行期间可用；联机状态展示客户端网络 Ping 估计值。
 * - 认证类型推导仅用于客户端运行状态展示，不构成任何服务端鉴权依据。
 */
object OverviewRuntimeSampler {

    enum class AccountAuthKind {
        MICROSOFT_MSA,
        THIRD_PARTY_AUTHLIB,
        OFFLINE,
        UNKNOWN
    }

    enum class SessionModeKind {
        SINGLEPLAYER,
        MULTIPLAYER,
        MENU
    }

    enum class ShaderPackState {
        NOT_INSTALLED,
        INSTALLED_INACTIVE,
        ACTIVE
    }

    data class OverviewRuntimeSnapshot(
        val fps: Int = 0,
        val frameTimeHistoryMs: FloatArray = FloatArray(0),
        val frameTimeCount: Int = 0,
        val p50Ms: Float = 0f,
        val p95Ms: Float = 0f,
        val maxMs: Float = 0f,
        val heapUsedMb: Long = 0L,
        val heapMaxMb: Long = 1L,
        val heapRatio: Float = 0f,
        val gcRatePerMin: Float = 0f,
        val loadedChunks: Int = 0,
        val entityCount: Int = 0,
        val serverMspt: Float = -1f,
        val serverTps: Float = -1f,
        val multiplayerPingMs: Int = -1,
        val playerName: String = "Player",
        val playerUuid: String = "",
        val authKind: AccountAuthKind = AccountAuthKind.UNKNOWN,
        val modeKind: SessionModeKind = SessionModeKind.MENU,
        val dimensionId: String = "-",
        val posX: Int = 0,
        val posY: Int = 0,
        val posZ: Int = 0,
        val serverLabel: String = "",
        val mcVersion: String = "1.20.1",
        val forgeVersion: String = "",
        val kffVersion: String = "-",
        val modCount: Int = 0,
        val guiScale: Int = 1,
        val gpuSummary: String = "-",
        val glVersionSummary: String = "-",
        val shaderState: ShaderPackState = ShaderPackState.NOT_INSTALLED,
        val shaderModLabel: String = ""
    )

    private const val HISTORY_CAP = 360
    private const val SNAPSHOT_INTERVAL_MS = 250L

    private val frameRingMs = FloatArray(HISTORY_CAP)
    private val frameRingStampMs = LongArray(HISTORY_CAP)
    private var ringCursor = 0
    private var ringCount = 0
    private var lastFrameNano = 0L
    private val orderedCopy = FloatArray(HISTORY_CAP)
    private val statsScratch = FloatArray(HISTORY_CAP)

    private var lastSnapshotMs = 0L
    private var prevGcTotalCount = -1L
    private var prevGcSampleMs = 0L
    private var smoothedGcPerMin = 0f

    @Volatile
    private var cachedGpuSummary: String? = null

    @Volatile
    private var cachedGlVersion: String? = null

    @Volatile
    private var cachedSnapshot: OverviewRuntimeSnapshot = OverviewRuntimeSnapshot()

    @Volatile
    private var cachedMaskedSnapshot: OverviewRuntimeSnapshot = applyPrivacyMask(OverviewRuntimeSnapshot(), true)

    private val cachedMcVersion: String by lazy {
        runCatching { SharedConstants.getCurrentVersion().name }.getOrDefault("1.20.1")
    }

    private val cachedForgeVersion: String by lazy {
        runCatching { ForgeVersion.getVersion() }.getOrDefault("-")
    }

    private val cachedKffVersion: String by lazy {
        runCatching {
            ModList.get()?.getModContainerById("kotlinforforge")?.orElse(null)?.modInfo?.version?.toString()
        }.getOrNull() ?: "-"
    }

    private val cachedJvmArgs: List<String> by lazy {
        runCatching { ManagementFactory.getRuntimeMXBean().inputArguments }.getOrDefault(emptyList())
    }

    private val cachedHasAuthlibProp: Boolean by lazy {
        System.getProperty("authlibinjector.side") != null ||
            System.getProperty("minecraft.api.auth.host")?.contains("yggdrasil", ignoreCase = true) == true ||
            System.getProperty("yggdrasil.auth.host") != null
    }

    @Volatile
    var privacyMaskEnabled: Boolean = false

    fun togglePrivacyMask(): Boolean {
        privacyMaskEnabled = !privacyMaskEnabled
        return privacyMaskEnabled
    }

    @JvmOverloads
    fun recordFrameSample(nowNanos: Long, nowMs: Long = System.currentTimeMillis()) {
        val prev = lastFrameNano
        lastFrameNano = nowNanos
        if (prev <= 0L || nowNanos <= prev) return
        val dtMs = ((nowNanos - prev) / 1_000_000.0).toFloat().coerceIn(0.1f, 250f)
        frameRingMs[ringCursor] = dtMs
        frameRingStampMs[ringCursor] = nowMs
        ringCursor = (ringCursor + 1) % HISTORY_CAP
        if (ringCount < HISTORY_CAP) {
            ringCount++
        }
    }

    /**
     * 按真实时间窗口提取帧耗时样本与归一化 X 轴位置 [0f, 1f]（从窗口左端到右端 NOW）。
     */
    @JvmOverloads
    fun sampleTimeWindow(
        windowMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        outMs: FloatArray,
        outNormX: FloatArray
    ): Int {
        val count = ringCount
        if (count <= 0) return 0
        val safeWindow = windowMs.coerceAtLeast(1L)
        val oldestIdx = (ringCursor - count + HISTORY_CAP) % HISTORY_CAP
        var outCount = 0
        for (i in 0 until count) {
            if (outCount >= outMs.size || outCount >= outNormX.size) break
            val idx = (oldestIdx + i) % HISTORY_CAP
            val stamp = frameRingStampMs[idx]
            if (stamp <= 0L) continue
            val ageMs = nowMs - stamp
            if (ageMs < 0L || ageMs > safeWindow) continue
            outMs[outCount] = frameRingMs[idx]
            outNormX[outCount] = (1.0f - ageMs.toFloat() / safeWindow.toFloat()).coerceIn(0f, 1f)
            outCount++
        }
        return outCount
    }

    fun latestFrameTimeMs(): Float {
        if (ringCount <= 0) return 0f
        return frameRingMs[(ringCursor - 1 + HISTORY_CAP) % HISTORY_CAP]
    }

    fun snapshot(forceRefresh: Boolean = false): OverviewRuntimeSnapshot {
        val nowMs = System.currentTimeMillis()
        if (!forceRefresh && lastSnapshotMs != 0L && (nowMs - lastSnapshotMs) < SNAPSHOT_INTERVAL_MS) {
            return if (privacyMaskEnabled) cachedMaskedSnapshot else cachedSnapshot
        }
        lastSnapshotMs = nowMs

        val count = ringCount
        for (i in 0 until count) {
            val idx = (ringCursor - count + i + HISTORY_CAP) % HISTORY_CAP
            orderedCopy[i] = frameRingMs[idx]
        }
        val stats = computeFrameStats(orderedCopy, count, statsScratch)

        val rt = Runtime.getRuntime()
        val heapMaxMb = max(1L, rt.maxMemory() / (1024L * 1024L))
        val heapUsedMb = ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).coerceAtLeast(0L)
        val heapRatio = (heapUsedMb.toFloat() / heapMaxMb.toFloat()).coerceIn(0f, 1f)

        var totalGcCount = 0L
        for (bean in ManagementFactory.getGarbageCollectorMXBeans()) {
            val c = bean.collectionCount
            if (c > 0L) totalGcCount += c
        }
        if (prevGcTotalCount >= 0L && prevGcSampleMs > 0L && nowMs > prevGcSampleMs) {
            val dtMin = (nowMs - prevGcSampleMs) / 60_000f
            val deltaCount = (totalGcCount - prevGcTotalCount).coerceAtLeast(0L)
            val instRate = if (dtMin > 0.0001f) deltaCount / dtMin else 0f
            smoothedGcPerMin = if (smoothedGcPerMin <= 0f) instRate else (smoothedGcPerMin * 0.65f + instRate * 0.35f)
        }
        prevGcTotalCount = totalGcCount
        prevGcSampleMs = nowMs

        val mc = runCatching { Minecraft.getInstance() }.getOrNull()
        val fps = mc?.let { runCatching { it.fps }.getOrDefault(0) } ?: 0
        val win = mc?.window
        val guiScale = win?.guiScale?.roundToInt()?.coerceAtLeast(1) ?: 1

        if (cachedGpuSummary == null && RenderSystem.isOnRenderThread()) {
            cachedGpuSummary = runCatching {
                GlUtil.getRenderer().replace("NVIDIA GeForce ", "").replace("/PCIe/SSE2", "").trim()
            }.getOrDefault("-")
            cachedGlVersion = runCatching { GlUtil.getOpenGLVersion().substringBefore(' ') }.getOrDefault("-")
        }

        val level = mc?.level
        val player = mc?.player
        val loadedChunks = level?.let { runCatching { it.chunkSource.loadedChunksCount }.getOrDefault(0) } ?: 0
        val entityCount = level?.let { runCatching { it.entityCount }.getOrDefault(0) } ?: 0

        val integrated = mc?.singleplayerServer
        val isSingle = mc?.hasSingleplayerServer() == true
        val modeKind = when {
            level == null -> SessionModeKind.MENU
            isSingle -> SessionModeKind.SINGLEPLAYER
            else -> SessionModeKind.MULTIPLAYER
        }

        var mspt = -1f
        var tps = -1f
        var pingMs = -1
        if (integrated != null && isSingle) {
            mspt = runCatching { integrated.averageTickTime }.getOrDefault(-1f)
            if (mspt >= 0f) {
                tps = if (mspt <= 50f) 20.0f else (1000f / mspt).coerceIn(0f, 20f)
            }
        } else if (mc?.connection != null && player != null) {
            pingMs = runCatching {
                mc.connection?.getPlayerInfo(player.uuid)?.latency ?: -1
            }.getOrDefault(-1)
        }

        val user = mc?.user
        val playerName = user?.name ?: player?.gameProfile?.name ?: "Player"
        val profileUuidObj = runCatching { user?.gameProfile?.id }.getOrNull() ?: player?.uuid
        val uuidStr = profileUuidObj?.toString() ?: ""
        val authKind = detectLocalAccountAuth(user?.type?.name, playerName, profileUuidObj)

        val dimId = level?.dimension()?.location()?.toString() ?: "-"
        val px = player?.blockX ?: 0
        val py = player?.blockY ?: 0
        val pz = player?.blockZ ?: 0
        val srvLabel = when (modeKind) {
            SessionModeKind.SINGLEPLAYER -> integrated?.worldData?.levelName ?: "local"
            SessionModeKind.MULTIPLAYER -> mc?.currentServer?.ip ?: "-"
            SessionModeKind.MENU -> "-"
        }

        val modList = runCatching { ModList.get() }.getOrNull()
        val (shaderState, shaderModLabel) = ShaderPackRuntimeProbe.probe(modList)
        val mcVer = cachedMcVersion
        val forgeVer = cachedForgeVersion
        val kffVer = cachedKffVersion
        val modCount = modList?.size() ?: 0

        val next = OverviewRuntimeSnapshot(
            fps = fps,
            frameTimeHistoryMs = orderedCopy.copyOf(count),
            frameTimeCount = count,
            p50Ms = stats.first,
            p95Ms = stats.second,
            maxMs = stats.third,
            heapUsedMb = heapUsedMb,
            heapMaxMb = heapMaxMb,
            heapRatio = heapRatio,
            gcRatePerMin = smoothedGcPerMin,
            loadedChunks = loadedChunks,
            entityCount = entityCount,
            serverMspt = mspt,
            serverTps = tps,
            multiplayerPingMs = pingMs,
            playerName = playerName,
            playerUuid = uuidStr,
            authKind = authKind,
            modeKind = modeKind,
            dimensionId = dimId,
            posX = px,
            posY = py,
            posZ = pz,
            serverLabel = srvLabel,
            mcVersion = mcVer,
            forgeVersion = forgeVer,
            kffVersion = kffVer,
            modCount = modCount,
            guiScale = guiScale,
            gpuSummary = cachedGpuSummary ?: "-",
            glVersionSummary = cachedGlVersion ?: "-",
            shaderState = shaderState,
            shaderModLabel = shaderModLabel
        )
        cachedSnapshot = next
        val maskedNext = applyPrivacyMask(next, true)
        cachedMaskedSnapshot = maskedNext
        return if (privacyMaskEnabled) maskedNext else next
    }

    private fun detectLocalAccountAuth(userTypeName: String?, playerName: String, profileUuid: UUID?): AccountAuthKind {
        val offlineUuidMatch = profileUuid != null &&
            UUID.nameUUIDFromBytes("OfflinePlayer:$playerName".toByteArray(StandardCharsets.UTF_8)) == profileUuid
        val uuidVersion = profileUuid?.version() ?: 0
        return classifyAccountAuth(
            userTypeName = userTypeName,
            uuidVersion = uuidVersion,
            offlineUuidMatch = offlineUuidMatch,
            jvmArgs = cachedJvmArgs,
            hasAuthlibProp = cachedHasAuthlibProp
        )
    }

    /**
     * 纯 JVM 账号认证类型推导（仅使用会话类型、UUID 版本/离线规律与启动参数特征，不接触任何 Token 或网络）。
     */
    fun classifyAccountAuth(
        userTypeName: String?,
        uuidVersion: Int,
        offlineUuidMatch: Boolean = false,
        jvmArgs: List<String> = emptyList(),
        hasAuthlibProp: Boolean = false
    ): AccountAuthKind {
        val hasThirdPartyAgent = hasAuthlibProp || jvmArgs.any { arg ->
            arg.contains("authlib-injector", ignoreCase = true) ||
                arg.contains("yggdrasil", ignoreCase = true) ||
                arg.contains("nide8auth", ignoreCase = true) ||
                arg.contains("blessing", ignoreCase = true)
        }
        if (hasThirdPartyAgent) {
            return AccountAuthKind.THIRD_PARTY_AUTHLIB
        }
        val normType = userTypeName?.trim()?.uppercase(Locale.ROOT).orEmpty()
        if (normType == "MSA" && !offlineUuidMatch) {
            return AccountAuthKind.MICROSOFT_MSA
        }
        if (offlineUuidMatch || normType == "LEGACY" || uuidVersion == 3) {
            return AccountAuthKind.OFFLINE
        }
        if (normType == "MOJANG") {
            return AccountAuthKind.MICROSOFT_MSA
        }
        return AccountAuthKind.UNKNOWN
    }

    fun applyPrivacyMask(snapshot: OverviewRuntimeSnapshot, masked: Boolean): OverviewRuntimeSnapshot {
        if (!masked) return snapshot
        return snapshot.copy(
            playerName = maskName(snapshot.playerName),
            playerUuid = if (snapshot.playerUuid.isBlank()) "" else "****-****-****",
            serverLabel = if (snapshot.serverLabel == "-") "-" else "[HIDDEN]",
            posX = 0,
            posY = 0,
            posZ = 0
        )
    }

    private fun maskName(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.length <= 2) return "***"
        return trimmed.substring(0, 2) + "***"
    }

    fun computeFrameStats(samples: FloatArray, count: Int, scratch: FloatArray): Triple<Float, Float, Float> {
        val n = count.coerceIn(0, minOf(samples.size, scratch.size))
        if (n <= 0) return Triple(0f, 0f, 0f)
        System.arraycopy(samples, 0, scratch, 0, n)
        Arrays.sort(scratch, 0, n)
        val p50Idx = ((n - 1) * 0.50f).roundToInt().coerceIn(0, n - 1)
        val p95Idx = ((n - 1) * 0.95f).roundToInt().coerceIn(0, n - 1)
        return Triple(scratch[p50Idx], scratch[p95Idx], scratch[n - 1])
    }
}
