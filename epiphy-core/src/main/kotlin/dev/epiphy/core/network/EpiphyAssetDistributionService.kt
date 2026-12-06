// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.network

import com.mojang.logging.LogUtils
import dev.epiphy.core.EpiphyRuntime
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.event.server.ServerStartedEvent
import net.minecraftforge.event.server.ServerStoppedEvent
import net.minecraftforge.eventbus.api.IEventBus
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 通用内容寻址分片资产显式下放底座（归属 `epiphy-core`，跨模块共享，禁止功能模块私建独立分片传输）。
 *
 * 工作机制：
 * 1. 服务端仅在目标文件真实路径位于显式共享目录 `<gameDir>/epiphy-data/shared-assets/` 且业务方显式调用 [offerAssetToPlayer] 时登记授权并下放；
 * 2. 服务端先经 `core/asset_offer` 发送元数据（`assetId`、`sha256`、`size`、`ext`），客户端按当前会话匹配期望哈希：
 *    命中同哈希本地缓存 `<gameDir>/epiphy-data/client-asset-cache/<sha256>.<ext>` 则立刻回调，否则失效旧映射并回发 `core/asset_request`；
 * 3. 服务端校验玩家授权记录与非空 64 位 SHA-256 后，在独立有界后台 IO 线程读盘并写入有界出站队列，由每 tick 每玩家配额（单片 64 KB、每 tick 最多 4 片）
 *    渐进推送；客户端仅接收匹配有效报价的分片，并在收片阶段实时校验总大小与并发上限。
 *
 * 已知边界：
 * - 单文件体积上限 [MAX_SHARED_ASSET_BYTES]（默认 16 MB），超出上限、扩展名不在白名单或真实路径越界（含符号链接）时拒绝下放；
 * - 严格位于双端安全包路径，零客户端渲染/音频类引用；客户端断线需调用 [resetClientSession] 清理运行期映射与未完成组装。
 */
object EpiphyAssetDistributionService {

    const val SUBCHANNEL_OFFER = "core/asset_offer"
    const val SUBCHANNEL_REQUEST = "core/asset_request"
    const val SUBCHANNEL_CHUNK = "core/asset_chunk"

    const val CHUNK_SIZE_BYTES = 65_536
    const val MAX_CHUNKS_PER_TICK_PER_PLAYER = 4
    const val MAX_TOTAL_CHUNKS_PER_TICK = 48
    const val MAX_SHARED_ASSET_BYTES: Long = 16L * 1024L * 1024L

    const val MAX_PENDING_TRANSFERS_PER_PLAYER = 4
    const val MAX_TOTAL_PENDING_TRANSFERS = 64
    const val MAX_AUTHORIZED_OFFERS_PER_PLAYER = 128
    const val MAX_DOWNLOADS_PER_OFFER = 2
    const val OFFER_TTL_MS: Long = 120_000L

    const val MAX_CLIENT_CONCURRENT_ASSEMBLIES = 16
    const val CLIENT_ASSEMBLY_TTL_MS: Long = 45_000L
    const val MAX_CLIENT_EXPECTED_OFFERS = 128
    const val MAX_CLIENT_READY_LISTENER_KEYS = 256
    const val MAX_CLIENT_READY_LISTENERS_PER_KEY = 32
    const val MAX_CLIENT_CACHE_BYTES: Long = 256L * 1024L * 1024L
    private const val CLIENT_REQUEST_RETRY_MS = 2_000L
    private const val MAX_CLIENT_REQUESTS_PER_TICK = 4

    val ALLOWED_EXTENSIONS: Set<String> = setOf("wav", "ogg", "mp3", "flac", "png", "json")

    private val LOGGER = LogUtils.getLogger()

    @Volatile
    var explicitDistributionEnabled: Boolean = true

    @Volatile
    private var serverRef: MinecraftServer? = null

    private data class CachedServerAsset(
        val relPath: String,
        val fullPath: Path,
        val ext: String,
        val sha256: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long
    )

    private data class AuthorizedOffer(
        val relPath: String,
        val sha256: String,
        val sizeBytes: Long,
        val offeredAtMs: Long,
        var remainingDownloads: Int = MAX_DOWNLOADS_PER_OFFER
    )

    private data class ExpectedClientOffer(
        val relPath: String,
        val sha256: String,
        val ext: String,
        val expectedSizeBytes: Long,
        val offeredAtMs: Long,
        var requestDueMs: Long = offeredAtMs
    )

    private class PendingTransfer(
        val playerUuid: UUID,
        val assetId: String,
        val sha256: String,
        val ext: String,
        val bytes: ByteArray,
        val totalChunks: Int,
        val dedupKey: String,
        val reservation: Any,
        var nextChunkIndex: Int = 0
    )

    private class ClientAssembly(
        val assetId: String,
        val sha256: String,
        val ext: String,
        val totalChunks: Int,
        val expectedSizeBytes: Long,
        var lastProgressMs: Long,
        val chunks: Array<ByteArray?> = arrayOfNulls(totalChunks),
        var receivedCount: Int = 0,
        var receivedBytes: Long = 0L
    )

    private val serverAssetIndex = ConcurrentHashMap<String, CachedServerAsset>()
    private val authorizedOffers = ConcurrentHashMap<UUID, ConcurrentHashMap<String, AuthorizedOffer>>()
    private val pendingTransfers = ConcurrentLinkedQueue<PendingTransfer>()
    private val transferLock = Any()
    private val inFlightTransfers = HashMap<String, Any>()
    private val inFlightCountByPlayer = HashMap<UUID, Int>()

    private val expectedClientOffers = ConcurrentHashMap<String, ExpectedClientOffer>()
    private val clientAssemblies = ConcurrentHashMap<String, ClientAssembly>()
    private val clientReadyListeners = ConcurrentHashMap<String, CopyOnWriteArrayList<(Path) -> Unit>>()
    private val clientAssetPathCache = ConcurrentHashMap<String, Path>()
    private val clientAssetShaCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var ioExecutor: ExecutorService = createBoundedIoExecutor("Epiphy-AssetReadIO")

    @Volatile
    private var clientIoExecutor: ExecutorService = createBoundedIoExecutor("Epiphy-ClientAssetIO")

    @Volatile
    private var eventsRegistered = false

    private fun createBoundedIoExecutor(threadName: String): ExecutorService = ThreadPoolExecutor(
        1,
        1,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(MAX_TOTAL_PENDING_TRANSFERS),
        { r ->
            Thread(r, threadName).apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    fun sharedAssetsRoot(): Path {
        val dir = EpiphyRuntime.dataManager.dataRoot.resolve("shared-assets")
        runCatching { Files.createDirectories(dir) }
        return dir
    }

    fun clientCacheRoot(): Path {
        val dir = EpiphyRuntime.dataManager.dataRoot.resolve("client-asset-cache")
        runCatching { Files.createDirectories(dir) }
        return dir
    }

    fun registerEvents(forgeBus: IEventBus) {
        if (eventsRegistered) return
        eventsRegistered = true

        EpiphyNetwork.registerC2SHandler(SUBCHANNEL_REQUEST) { sender, _, payload ->
            handleServerChunkRequest(sender, payload)
        }
        EpiphyNetwork.registerS2CHandler(SUBCHANNEL_OFFER) { _, payload ->
            handleClientOffer(payload)
        }
        EpiphyNetwork.registerS2CHandler(SUBCHANNEL_CHUNK) { _, payload ->
            handleClientChunk(payload)
        }

        forgeBus.addListener(::onServerStarted)
        forgeBus.addListener(::onServerStopped)
        forgeBus.addListener(::onServerTick)
        forgeBus.addListener(::onClientTick)
        forgeBus.addListener(::onPlayerLoggedOut)
    }

    fun normalizeSafeRelPath(raw: String): String? {
        val clean = raw.trim().replace('\\', '/').trimStart('/')
        if (clean.isEmpty() || clean.length > 180) return null
        if (clean.contains("..") || clean.contains('\u0000') || clean.contains(':')) return null
        return clean
    }

    fun isValidSha256Hex(raw: String): Boolean {
        if (raw.length != 64) return false
        for (ch in raw) {
            val ok = (ch in '0'..'9') || (ch in 'a'..'f')
            if (!ok) return false
        }
        return true
    }

    /**
     * 解析并校验目标文件的真实物理路径是否严格位于 [rootDir] 的真实路径之内，防止符号链接跳出受控根目录。
     */
    fun resolveRealFileUnder(rootDir: Path, relPath: String): Path? {
        val cleanRel = normalizeSafeRelPath(relPath) ?: return null
        val realRoot = runCatching { rootDir.toRealPath() }.getOrNull() ?: return null
        val candidate = realRoot.resolve(cleanRel).normalize()
        if (!candidate.startsWith(realRoot)) return null
        val realTarget = runCatching { candidate.toRealPath() }.getOrNull() ?: return null
        if (!realTarget.startsWith(realRoot) || !Files.isRegularFile(realTarget)) return null
        return realTarget
    }

    fun listSharedAssets(extensions: Set<String> = ALLOWED_EXTENSIONS): List<String> {
        val root = sharedAssetsRoot()
        if (!Files.isDirectory(root)) return emptyList()
        val realRoot = runCatching { root.toRealPath() }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>()
        runCatching {
            Files.walk(realRoot, 4).use { stream ->
                stream.filter { Files.isRegularFile(it) }.forEach { f ->
                    val realFile = runCatching { f.toRealPath() }.getOrNull() ?: return@forEach
                    if (!realFile.startsWith(realRoot)) return@forEach
                    val ext = f.fileName.toString().substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (ext in extensions) {
                        out.add(realRoot.relativize(f).toString().replace('\\', '/'))
                    }
                }
            }
        }
        return out.sorted()
    }

    /**
     * 服务端显式向指定玩家发起共享资产同步报价（若客户端已有相同 SHA-256 缓存则零分片传输）。
     */
    fun offerAssetToPlayer(player: ServerPlayer, rawRelPath: String): Boolean {
        if (!explicitDistributionEnabled) return false
        val rel = normalizeSafeRelPath(rawRelPath) ?: return false
        val meta = resolveServerAsset(rel) ?: return false
        recordAuthorizedOffer(player.uuid, meta.relPath, meta.sha256, meta.sizeBytes)
        val baos = ByteArrayOutputStream(160)
        DataOutputStream(baos).use { out ->
            out.writeUTF(meta.relPath)
            out.writeUTF(meta.sha256)
            out.writeUTF(meta.ext)
            out.writeLong(meta.sizeBytes)
        }
        return EpiphyNetwork.sendToPlayer(player, SUBCHANNEL_OFFER, baos.toByteArray())
    }

    /**
     * 客户端查询或等待某服务端显式下放资产就绪：若当前会话已存在匹配的就绪路径立即返回，否则登记异步就绪回调。
     */
    fun resolveOrAwaitClientAsset(rawRelPath: String, onReady: (Path) -> Unit): Path? {
        val rel = normalizeSafeRelPath(rawRelPath) ?: return null
        val pendingOffer = expectedClientOffers[rel]
        val cached = clientAssetPathCache[rel]
        val cachedSha = clientAssetShaCache[rel]
        if (cached != null && Files.isRegularFile(cached)) {
            if (pendingOffer == null || pendingOffer.sha256 == cachedSha) {
                return cached
            }
        }
        if (clientReadyListeners.size >= MAX_CLIENT_READY_LISTENER_KEYS && !clientReadyListeners.containsKey(rel)) {
            return null
        }
        val list = clientReadyListeners.computeIfAbsent(rel) { CopyOnWriteArrayList() }
        if (list.size < MAX_CLIENT_READY_LISTENERS_PER_KEY) {
            list.add(onReady)
        }
        return null
    }

    /**
     * 清理客户端会话态资产映射、期望报价、未完成分片组装与挂起回调（客户端断线或切服时调用）。
     */
    fun resetClientSession() {
        expectedClientOffers.clear()
        clientAssemblies.clear()
        clientReadyListeners.clear()
        clientAssetPathCache.clear()
        clientAssetShaCache.clear()
    }

    private fun recordAuthorizedOffer(
        playerUuid: UUID,
        relPath: String,
        sha256: String,
        sizeBytes: Long,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val offers = authorizedOffers.computeIfAbsent(playerUuid) { ConcurrentHashMap() }
        pruneExpiredAuthorizedOffers(offers, nowMs)
        if (offers.size >= MAX_AUTHORIZED_OFFERS_PER_PLAYER && !offers.containsKey(relPath)) {
            val oldestKey = offers.entries.minByOrNull { it.value.offeredAtMs }?.key
            if (oldestKey != null) {
                offers.remove(oldestKey)
            }
        }
        offers[relPath] = AuthorizedOffer(relPath, sha256, sizeBytes, nowMs)
    }

    private fun pruneExpiredAuthorizedOffers(offers: ConcurrentHashMap<String, AuthorizedOffer>, nowMs: Long) {
        offers.entries.removeIf { nowMs - it.value.offeredAtMs > OFFER_TTL_MS }
    }

    private fun resolveServerAsset(relPath: String): CachedServerAsset? {
        val realTarget = resolveRealFileUnder(sharedAssetsRoot(), relPath) ?: return null
        val ext = realTarget.fileName.toString().substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext !in ALLOWED_EXTENSIONS) return null
        val size = runCatching { Files.size(realTarget) }.getOrDefault(-1L)
        if (size <= 0L || size > MAX_SHARED_ASSET_BYTES) return null
        val mtime = runCatching { Files.getLastModifiedTime(realTarget).toMillis() }.getOrDefault(0L)
        val prev = serverAssetIndex[relPath]
        if (prev != null && prev.fullPath == realTarget && prev.sizeBytes == size && prev.lastModifiedMs == mtime) {
            return prev
        }
        val sha = runCatching { computeSha256HexStream(realTarget, MAX_SHARED_ASSET_BYTES) }.getOrNull() ?: return null
        val fresh = CachedServerAsset(relPath, realTarget, ext, sha, size, mtime)
        serverAssetIndex[relPath] = fresh
        return fresh
    }

    private fun handleServerChunkRequest(sender: ServerPlayer, payload: ByteArray) {
        handleServerChunkRequestInternal(sender.uuid, payload, asyncIo = true)
    }

    internal fun handleServerChunkRequestInternal(
        playerUuid: UUID,
        payload: ByteArray,
        asyncIo: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!explicitDistributionEnabled) return false
        val rel: String
        val reqSha: String
        try {
            DataInputStream(ByteArrayInputStream(payload)).use { inp ->
                rel = normalizeSafeRelPath(inp.readUTF()) ?: return false
                reqSha = inp.readUTF().trim().lowercase(Locale.ROOT)
            }
        } catch (_: Throwable) {
            return false
        }
        if (!isValidSha256Hex(reqSha)) return false

        val offers = authorizedOffers[playerUuid] ?: return false
        pruneExpiredAuthorizedOffers(offers, nowMs)
        val auth = offers[rel] ?: return false
        if (!auth.sha256.equals(reqSha, ignoreCase = true)) return false

        val dedupKey = "$playerUuid#$rel#$reqSha"
        val reservation = Any()
        synchronized(transferLock) {
            val currentAuth = offers[rel] ?: return false
            if (!currentAuth.sha256.equals(reqSha, ignoreCase = true) || currentAuth.remainingDownloads <= 0) {
                return false
            }
            val playerCount = inFlightCountByPlayer.getOrDefault(playerUuid, 0)
            if (inFlightTransfers.size >= MAX_TOTAL_PENDING_TRANSFERS || playerCount >= MAX_PENDING_TRANSFERS_PER_PLAYER ||
                inFlightTransfers.containsKey(dedupKey)
            ) return false
            currentAuth.remainingDownloads--
            inFlightTransfers[dedupKey] = reservation
            inFlightCountByPlayer[playerUuid] = playerCount + 1
        }

        val readTask = Runnable {
            var enqueued = false
            try {
                val meta = resolveServerAsset(rel) ?: return@Runnable
                if (!meta.sha256.equals(reqSha, ignoreCase = true)) return@Runnable
                val bytes = runCatching {
                    Files.newInputStream(meta.fullPath).use { it.readNBytes(auth.sizeBytes.toInt() + 1) }
                }.getOrNull() ?: return@Runnable
                if (bytes.size.toLong() != auth.sizeBytes) return@Runnable
                if (!computeSha256Hex(bytes).equals(reqSha, ignoreCase = true)) return@Runnable
                val totalChunks = (bytes.size + CHUNK_SIZE_BYTES - 1) / CHUNK_SIZE_BYTES
                synchronized(transferLock) {
                    if (inFlightTransfers[dedupKey] !== reservation || authorizedOffers[playerUuid] !== offers ||
                        offers[rel]?.sha256 != reqSha
                    ) return@Runnable
                    pendingTransfers.add(
                        PendingTransfer(playerUuid, meta.relPath, meta.sha256, meta.ext, bytes, totalChunks, dedupKey, reservation)
                    )
                    enqueued = true
                }
            } finally {
                if (!enqueued) {
                    releaseInFlightSlot(playerUuid, dedupKey, reservation)
                }
            }
        }

        if (!asyncIo) {
            readTask.run()
            return true
        }
        return try {
            ioExecutor.execute(readTask)
            true
        } catch (_: RejectedExecutionException) {
            releaseInFlightSlot(playerUuid, dedupKey, reservation)
            false
        }
    }

    private fun releaseInFlightSlot(playerUuid: UUID, dedupKey: String, reservation: Any) {
        synchronized(transferLock) {
            if (inFlightTransfers[dedupKey] !== reservation) return
            inFlightTransfers.remove(dedupKey)
            val remaining = inFlightCountByPlayer.getOrDefault(playerUuid, 1) - 1
            if (remaining == 0) inFlightCountByPlayer.remove(playerUuid)
            else inFlightCountByPlayer[playerUuid] = remaining
        }
    }

    private fun handleClientOffer(payload: ByteArray) {
        val submitted = runCatching {
            clientIoExecutor.execute {
                handleClientOfferInternal(payload, sendRequest = true)
            }
            true
        }.getOrDefault(false)
        if (!submitted) {
            LOGGER.warn("[EpiphyAssetDist] Client IO queue saturated; dropped asset offer.")
        }
    }

    internal fun handleClientOfferInternal(
        payload: ByteArray,
        sendRequest: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val rel: String
        val sha: String
        val ext: String
        val size: Long
        try {
            DataInputStream(ByteArrayInputStream(payload)).use { inp ->
                rel = normalizeSafeRelPath(inp.readUTF()) ?: return false
                sha = inp.readUTF().trim().lowercase(Locale.ROOT)
                ext = inp.readUTF().trim().lowercase(Locale.ROOT)
                size = inp.readLong()
            }
        } catch (_: Throwable) {
            return false
        }
        if (!isValidSha256Hex(sha) || ext !in ALLOWED_EXTENSIONS || size <= 0L || size > MAX_SHARED_ASSET_BYTES) {
            return false
        }

        // 若该相对路径先前缓存的是旧版本或另一台服务器的资产，收到新哈希报价时立即失效旧映射与旧组装状态
        val prevSha = clientAssetShaCache[rel]
        if (prevSha != null && prevSha != sha) {
            clientAssetPathCache.remove(rel)
            clientAssetShaCache.remove(rel)
        }
        clientAssemblies.entries.removeIf { (_, asm) -> asm.assetId == rel && asm.sha256 != sha }

        val cacheFile = clientCacheRoot().resolve("$sha.$ext")
        if (Files.isRegularFile(cacheFile) && runCatching { Files.size(cacheFile) }.getOrDefault(-1L) == size) {
            val verifiedSha = runCatching { computeSha256HexStream(cacheFile, MAX_SHARED_ASSET_BYTES) }.getOrNull()
            if (verifiedSha != null && verifiedSha.equals(sha, ignoreCase = true)) {
                expectedClientOffers.remove(rel)
                notifyClientAssetReady(rel, sha, cacheFile)
                return true
            }
        }

        pruneExpiredExpectedOffers(nowMs)
        if (expectedClientOffers.size >= MAX_CLIENT_EXPECTED_OFFERS && !expectedClientOffers.containsKey(rel)) {
            val oldestKey = expectedClientOffers.entries.minByOrNull { it.value.offeredAtMs }?.key
            if (oldestKey != null) {
                expectedClientOffers.remove(oldestKey)
            }
        }
        expectedClientOffers[rel] = ExpectedClientOffer(rel, sha, ext, size, nowMs)
        if (sendRequest) sendDueClientRequests(nowMs, ::sendClientRequest)
        return true
    }

    private fun onClientTick(event: TickEvent.ClientTickEvent) {
        if (event.phase == TickEvent.Phase.END && expectedClientOffers.isNotEmpty()) {
            sendDueClientRequests(System.currentTimeMillis(), ::sendClientRequest)
        }
    }

    private fun sendClientRequest(payload: ByteArray) {
        EpiphyNetwork.sendToServer(SUBCHANNEL_REQUEST, payload)
    }

    internal fun sendDueClientRequests(nowMs: Long, send: (ByteArray) -> Unit) {
        pruneExpiredExpectedOffers(nowMs)
        pruneExpiredAssemblies(nowMs)
        var remaining = MAX_CLIENT_REQUESTS_PER_TICK
        for (offer in expectedClientOffers.values) {
            if (nowMs < offer.requestDueMs) continue
            val payload = ByteArrayOutputStream(128)
            DataOutputStream(payload).use { out ->
                out.writeUTF(offer.relPath)
                out.writeUTF(offer.sha256)
            }
            offer.requestDueMs = nowMs + CLIENT_REQUEST_RETRY_MS
            send(payload.toByteArray())
            if (--remaining == 0) break
        }
    }

    private fun pruneExpiredExpectedOffers(nowMs: Long) {
        expectedClientOffers.entries.removeIf { (rel, offer) ->
            val expired = nowMs - offer.offeredAtMs > OFFER_TTL_MS
            if (expired) clientReadyListeners.remove(rel)
            expired
        }
    }

    private fun pruneExpiredAssemblies(nowMs: Long) {
        clientAssemblies.entries.removeIf { nowMs - it.value.lastProgressMs > CLIENT_ASSEMBLY_TTL_MS }
    }

    private fun handleClientChunk(payload: ByteArray) {
        handleClientChunkInternal(payload, asyncDiskWrite = true)
    }

    internal fun handleClientChunkInternal(
        payload: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
        asyncDiskWrite: Boolean = false
    ): Boolean {
        val rel: String
        val sha: String
        val ext: String
        val idx: Int
        val total: Int
        val chunkBytes: ByteArray
        try {
            DataInputStream(ByteArrayInputStream(payload)).use { inp ->
                rel = normalizeSafeRelPath(inp.readUTF()) ?: return false
                sha = inp.readUTF().trim().lowercase(Locale.ROOT)
                ext = inp.readUTF().trim().lowercase(Locale.ROOT)
                idx = inp.readInt()
                total = inp.readInt()
                val len = inp.readInt()
                if (!isValidSha256Hex(sha) || ext !in ALLOWED_EXTENSIONS) return false
                if (total <= 0 || total > 512 || idx < 0 || idx >= total || len <= 0 || len > CHUNK_SIZE_BYTES) return false
                chunkBytes = ByteArray(len)
                inp.readFully(chunkBytes)
            }
        } catch (_: Throwable) {
            return false
        }

        pruneExpiredExpectedOffers(nowMs)
        pruneExpiredAssemblies(nowMs)

        val expected = expectedClientOffers[rel] ?: return false
        if (!expected.sha256.equals(sha, ignoreCase = true) || expected.ext != ext) return false
        val expectedMaxChunks = ((expected.expectedSizeBytes + CHUNK_SIZE_BYTES - 1) / CHUNK_SIZE_BYTES).toInt().coerceAtLeast(1)
        if (total != expectedMaxChunks) return false

        val key = "$rel#$sha"
        var asm = clientAssemblies[key]
        if (asm == null) {
            if (clientAssemblies.size >= MAX_CLIENT_CONCURRENT_ASSEMBLIES) {
                return false
            }
            val created = ClientAssembly(rel, sha, ext, total, expected.expectedSizeBytes, nowMs)
            asm = clientAssemblies.putIfAbsent(key, created) ?: created
        }

        if (asm.totalChunks != total || asm.expectedSizeBytes != expected.expectedSizeBytes) {
            clientAssemblies.remove(key, asm)
            return false
        }

        val maxAllowedBytes = minOf(MAX_SHARED_ASSET_BYTES, expected.expectedSizeBytes)
        if (asm.chunks[idx] == null) {
            val nextBytes = asm.receivedBytes + chunkBytes.size.toLong()
            if (nextBytes > maxAllowedBytes) {
                clientAssemblies.remove(key, asm)
                return false
            }
            asm.chunks[idx] = chunkBytes
            asm.receivedBytes = nextBytes
            asm.receivedCount++
            asm.lastProgressMs = nowMs
            expected.requestDueMs = nowMs + CLIENT_REQUEST_RETRY_MS
        }

        if (asm.receivedCount >= asm.totalChunks) {
            clientAssemblies.remove(key, asm)
            val totalLen = asm.receivedBytes
            if (totalLen <= 0L || totalLen > MAX_SHARED_ASSET_BYTES || totalLen != expected.expectedSizeBytes) return false
            val merged = ByteArray(totalLen.toInt())
            var off = 0
            for (c in asm.chunks) {
                val part = c ?: return false
                System.arraycopy(part, 0, merged, off, part.size)
                off += part.size
            }
            val finishAssembly = Runnable {
                val actualSha = computeSha256Hex(merged)
                if (!actualSha.equals(sha, ignoreCase = true)) {
                    LOGGER.warn("[EpiphyAssetDist] SHA-256 mismatch for '{}' (expected {}, got {}), discarded.", rel, sha, actualSha)
                    return@Runnable
                }
                val cacheDir = clientCacheRoot()
                val dest = cacheDir.resolve("$sha.$ext")
                val tmp = cacheDir.resolve("$sha.$ext.${System.nanoTime()}.tmp")
                val written = runCatching {
                    Files.write(tmp, merged)
                    runCatching {
                        Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    }.getOrElse {
                        Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING)
                    }
                    true
                }.getOrElse {
                    runCatching { Files.deleteIfExists(tmp) }
                    false
                }
                if (written && Files.isRegularFile(dest)) {
                    pruneClientCacheToQuota(cacheDir, keepFile = dest)
                    if (expectedClientOffers.remove(rel, expected)) {
                        notifyClientAssetReady(rel, sha, dest)
                    }
                }
            }
            if (asyncDiskWrite) {
                runCatching { clientIoExecutor.execute(finishAssembly) }
                return true
            } else {
                finishAssembly.run()
                return clientAssetPathCache[rel] != null
            }
        }
        return true
    }

    internal fun pruneClientCacheToQuota(cacheDir: Path, keepFile: Path? = null, maxBytes: Long = MAX_CLIENT_CACHE_BYTES) {
        runCatching {
            if (!Files.isDirectory(cacheDir)) return
            val entries = ArrayList<Triple<Path, Long, Long>>()
            var total = 0L
            Files.list(cacheDir).use { stream ->
                stream.forEach { p ->
                    if (!Files.isRegularFile(p)) return@forEach
                    val size = runCatching { Files.size(p) }.getOrDefault(0L)
                    val mtime = runCatching { Files.getLastModifiedTime(p).toMillis() }.getOrDefault(0L)
                    total += size
                    entries.add(Triple(p, size, mtime))
                }
            }
            if (total <= maxBytes) return
            entries.sortBy { it.third }
            for ((path, size, _) in entries) {
                if (total <= maxBytes) break
                if (keepFile != null && path == keepFile) continue
                if (runCatching { Files.deleteIfExists(path) }.getOrDefault(false)) {
                    total -= size
                }
            }
        }
    }

    private fun notifyClientAssetReady(relPath: String, sha256: String, file: Path) {
        clientAssetPathCache[relPath] = file
        clientAssetShaCache[relPath] = sha256
        val listeners = clientReadyListeners.remove(relPath) ?: return
        for (cb in listeners) {
            runCatching { cb(file) }
        }
    }

    private fun onServerTick(event: TickEvent.ServerTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        if (pendingTransfers.isEmpty()) return
        val srv = serverRef ?: return

        val sentPerPlayer = HashMap<UUID, Int>()
        var sentGlobal = 0
        val requeue = ArrayList<PendingTransfer>()
        while (true) {
            val t = pendingTransfers.poll() ?: break
            val player = srv.playerList.getPlayer(t.playerUuid)
            if (player == null) {
                releaseInFlightSlot(t.playerUuid, t.dedupKey, t.reservation)
                continue
            }
            var sent = sentPerPlayer.getOrDefault(t.playerUuid, 0)
            while (sent < MAX_CHUNKS_PER_TICK_PER_PLAYER &&
                sentGlobal < MAX_TOTAL_CHUNKS_PER_TICK &&
                t.nextChunkIndex < t.totalChunks
            ) {
                val idx = t.nextChunkIndex
                val start = idx * CHUNK_SIZE_BYTES
                val len = minOf(CHUNK_SIZE_BYTES, t.bytes.size - start)
                val baos = ByteArrayOutputStream(len + 128)
                DataOutputStream(baos).use { out ->
                    out.writeUTF(t.assetId)
                    out.writeUTF(t.sha256)
                    out.writeUTF(t.ext)
                    out.writeInt(idx)
                    out.writeInt(t.totalChunks)
                    out.writeInt(len)
                    out.write(t.bytes, start, len)
                }
                EpiphyNetwork.sendToPlayer(player, SUBCHANNEL_CHUNK, baos.toByteArray())
                t.nextChunkIndex++
                sent++
                sentGlobal++
            }
            sentPerPlayer[t.playerUuid] = sent
            if (t.nextChunkIndex < t.totalChunks) {
                requeue.add(t)
            } else {
                releaseInFlightSlot(t.playerUuid, t.dedupKey, t.reservation)
            }
        }
        for (r in requeue) {
            pendingTransfers.add(r)
        }
    }

    private fun onServerStarted(event: ServerStartedEvent) {
        serverRef = event.server
    }

    private fun onServerStopped(@Suppress("UNUSED_PARAMETER") event: ServerStoppedEvent) {
        serverRef = null
        clearServerState()
    }

    private fun onPlayerLoggedOut(event: PlayerEvent.PlayerLoggedOutEvent) {
        val sp = event.entity as? ServerPlayer ?: return
        authorizedOffers.remove(sp.uuid)
        val it = pendingTransfers.iterator()
        while (it.hasNext()) {
            val t = it.next()
            if (t.playerUuid == sp.uuid) {
                it.remove()
                releaseInFlightSlot(t.playerUuid, t.dedupKey, t.reservation)
            }
        }
    }

    private fun clearServerState() {
        synchronized(transferLock) {
            pendingTransfers.clear()
            serverAssetIndex.clear()
            authorizedOffers.clear()
            inFlightTransfers.clear()
            inFlightCountByPlayer.clear()
        }
    }

    private fun computeSha256HexStream(file: Path, maxBytes: Long): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65_536)
        var totalRead = 0L
        Files.newInputStream(file).use { inp ->
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                totalRead += n.toLong()
                if (totalRead > maxBytes) return null
                digest.update(buf, 0, n)
            }
        }
        return formatHex(digest.digest())
    }

    internal fun computeSha256Hex(bytes: ByteArray): String =
        formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun formatHex(digest: ByteArray): String {
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.ROOT, "%02x", b))
        }
        return sb.toString()
    }

    // ==================== Test Inspection Helpers ====================

    internal fun authorizeOfferForTest(playerUuid: UUID, relPath: String, sha256: String, sizeBytes: Long, nowMs: Long = System.currentTimeMillis()) {
        recordAuthorizedOffer(playerUuid, relPath, sha256.lowercase(Locale.ROOT), sizeBytes, nowMs)
    }

    internal fun resolveServerAssetShaForTest(relPath: String): String? =
        resolveServerAsset(relPath)?.sha256

    internal fun pendingTransferCountForTest(): Int = pendingTransfers.size

    internal fun clientAssemblyCountForTest(): Int = clientAssemblies.size

    internal fun resetAllStateForTest() {
        clearServerState()
        resetClientSession()
    }
}
