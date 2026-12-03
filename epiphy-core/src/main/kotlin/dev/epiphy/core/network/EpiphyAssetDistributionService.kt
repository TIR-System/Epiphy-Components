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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 通用内容寻址分片资产显式下放底座（归属 `epiphy-core`，跨模块共享，禁止功能模块私建独立分片传输）。
 *
 * 工作机制：
 * 1. 服务端仅在目标文件位于显式共享目录 `<gameDir>/epiphy-data/shared-assets/` 且业务方显式调用 [offerAssetToPlayer] 时触发下放；
 * 2. 服务端先经 `core/asset_offer` 发送元数据（`assetId`、`sha256`、`size`、`ext`），客户端优先查询本地缓存
 *    `<gameDir>/epiphy-data/client-asset-cache/<sha256>.<ext>`：命中则立刻回调业务监听器，未命中则回发 `core/asset_request`；
 * 3. 服务端按每 tick 每玩家受控分片配额（单片 64 KB、每 tick 最多 4 片）经 `core/asset_chunk` 渐进推送，客户端拼装并校验 SHA-256
 *    后原子落盘并通知所有等待该资产的监听器。
 *
 * 已知边界：
 * - 单文件体积上限 [MAX_SHARED_ASSET_BYTES]（默认 16 MB），超出上限或扩展名不在白名单内时拒绝下放；
 * - 严格位于双端安全包路径，零客户端渲染/音频类引用；客户端接收与缓存目录在双端通用逻辑内按目录自动隔离。
 */
object EpiphyAssetDistributionService {

    const val SUBCHANNEL_OFFER = "core/asset_offer"
    const val SUBCHANNEL_REQUEST = "core/asset_request"
    const val SUBCHANNEL_CHUNK = "core/asset_chunk"

    const val CHUNK_SIZE_BYTES = 65_536
    const val MAX_CHUNKS_PER_TICK_PER_PLAYER = 4
    const val MAX_SHARED_ASSET_BYTES: Long = 16L * 1024L * 1024L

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

    private class PendingTransfer(
        val playerUuid: UUID,
        val assetId: String,
        val sha256: String,
        val ext: String,
        val bytes: ByteArray,
        val totalChunks: Int,
        var nextChunkIndex: Int = 0
    )

    private class ClientAssembly(
        val assetId: String,
        val sha256: String,
        val ext: String,
        val totalChunks: Int,
        val chunks: Array<ByteArray?> = arrayOfNulls(totalChunks),
        var receivedCount: Int = 0
    )

    private val serverAssetIndex = ConcurrentHashMap<String, CachedServerAsset>()
    private val pendingTransfers = ConcurrentLinkedQueue<PendingTransfer>()
    private val clientAssemblies = ConcurrentHashMap<String, ClientAssembly>()
    private val clientReadyListeners = ConcurrentHashMap<String, CopyOnWriteArrayList<(Path) -> Unit>>()
    private val clientAssetPathCache = ConcurrentHashMap<String, Path>()

    @Volatile
    private var eventsRegistered = false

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
        forgeBus.addListener(::onPlayerLoggedOut)
    }

    fun normalizeSafeRelPath(raw: String): String? {
        val clean = raw.trim().replace('\\', '/').trimStart('/')
        if (clean.isEmpty() || clean.length > 180) return null
        if (clean.contains("..") || clean.contains('\u0000') || clean.contains(':')) return null
        return clean
    }

    fun listSharedAssets(extensions: Set<String> = ALLOWED_EXTENSIONS): List<String> {
        val root = sharedAssetsRoot()
        if (!Files.isDirectory(root)) return emptyList()
        val out = ArrayList<String>()
        runCatching {
            Files.walk(root, 4).use { stream ->
                stream.filter { Files.isRegularFile(it) }.forEach { f ->
                    val ext = f.fileName.toString().substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (ext in extensions) {
                        out.add(root.relativize(f).toString().replace('\\', '/'))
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
     * 客户端查询或等待某服务端显式下放资产就绪：若本地已有缓存立即返回路径，否则登记异步就绪回调。
     */
    fun resolveOrAwaitClientAsset(rawRelPath: String, onReady: (Path) -> Unit): Path? {
        val rel = normalizeSafeRelPath(rawRelPath) ?: return null
        val cached = clientAssetPathCache[rel]
        if (cached != null && Files.isRegularFile(cached)) {
            return cached
        }
        clientReadyListeners.computeIfAbsent(rel) { CopyOnWriteArrayList() }.add(onReady)
        return null
    }

    private fun resolveServerAsset(relPath: String): CachedServerAsset? {
        val root = sharedAssetsRoot().toAbsolutePath().normalize()
        val target = root.resolve(relPath).toAbsolutePath().normalize()
        if (!target.startsWith(root) || !Files.isRegularFile(target)) return null
        val ext = target.fileName.toString().substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext !in ALLOWED_EXTENSIONS) return null
        val size = runCatching { Files.size(target) }.getOrDefault(-1L)
        if (size <= 0L || size > MAX_SHARED_ASSET_BYTES) return null
        val mtime = runCatching { Files.getLastModifiedTime(target).toMillis() }.getOrDefault(0L)
        val prev = serverAssetIndex[relPath]
        if (prev != null && prev.sizeBytes == size && prev.lastModifiedMs == mtime) {
            return prev
        }
        val sha = computeSha256Hex(Files.readAllBytes(target))
        val fresh = CachedServerAsset(relPath, target, ext, sha, size, mtime)
        serverAssetIndex[relPath] = fresh
        return fresh
    }

    private fun handleServerChunkRequest(sender: ServerPlayer, payload: ByteArray) {
        if (!explicitDistributionEnabled) return
        val rel: String
        val reqSha: String
        try {
            DataInputStream(ByteArrayInputStream(payload)).use { inp ->
                rel = normalizeSafeRelPath(inp.readUTF()) ?: return
                reqSha = inp.readUTF()
            }
        } catch (_: Throwable) {
            return
        }
        val meta = resolveServerAsset(rel) ?: return
        if (reqSha.isNotEmpty() && !reqSha.equals(meta.sha256, ignoreCase = true)) return
        val bytes = runCatching { Files.readAllBytes(meta.fullPath) }.getOrNull() ?: return
        val totalChunks = ((bytes.size + CHUNK_SIZE_BYTES - 1) / CHUNK_SIZE_BYTES).coerceAtLeast(1)
        pendingTransfers.add(PendingTransfer(sender.uuid, meta.relPath, meta.sha256, meta.ext, bytes, totalChunks))
    }

    private fun handleClientOffer(payload: ByteArray) {
        val rel: String
        val sha: String
        val ext: String
        val size: Long
        try {
            DataInputStream(ByteArrayInputStream(payload)).use { inp ->
                rel = normalizeSafeRelPath(inp.readUTF()) ?: return
                sha = inp.readUTF().lowercase(Locale.ROOT)
                ext = inp.readUTF().lowercase(Locale.ROOT)
                size = inp.readLong()
            }
        } catch (_: Throwable) {
            return
        }
        if (ext !in ALLOWED_EXTENSIONS || size <= 0L || size > MAX_SHARED_ASSET_BYTES) return
        val cacheFile = clientCacheRoot().resolve("$sha.$ext")
        if (Files.isRegularFile(cacheFile) && runCatching { Files.size(cacheFile) }.getOrDefault(-1L) == size) {
            notifyClientAssetReady(rel, cacheFile)
            return
        }
        // 未命中缓存：向服务端请求分片拉取
        val baos = ByteArrayOutputStream(128)
        DataOutputStream(baos).use { out ->
            out.writeUTF(rel)
            out.writeUTF(sha)
        }
        EpiphyNetwork.sendToServer(SUBCHANNEL_REQUEST, baos.toByteArray())
    }

    private fun handleClientChunk(payload: ByteArray) {
        val rel: String
        val sha: String
        val ext: String
        val idx: Int
        val total: Int
        val chunkBytes: ByteArray
        try {
            DataInputStream(ByteArrayInputStream(payload)).use { inp ->
                rel = normalizeSafeRelPath(inp.readUTF()) ?: return
                sha = inp.readUTF().lowercase(Locale.ROOT)
                ext = inp.readUTF().lowercase(Locale.ROOT)
                idx = inp.readInt()
                total = inp.readInt()
                val len = inp.readInt()
                if (total <= 0 || total > 512 || idx < 0 || idx >= total || len <= 0 || len > CHUNK_SIZE_BYTES) return
                chunkBytes = ByteArray(len)
                inp.readFully(chunkBytes)
            }
        } catch (_: Throwable) {
            return
        }
        if (ext !in ALLOWED_EXTENSIONS) return
        val key = "$rel#$sha"
        val asm = clientAssemblies.computeIfAbsent(key) { ClientAssembly(rel, sha, ext, total) }
        if (asm.totalChunks != total) {
            clientAssemblies.remove(key)
            return
        }
        if (asm.chunks[idx] == null) {
            asm.chunks[idx] = chunkBytes
            asm.receivedCount++
        }
        if (asm.receivedCount >= asm.totalChunks) {
            clientAssemblies.remove(key)
            val totalLen = asm.chunks.sumOf { it?.size ?: 0 }
            if (totalLen <= 0 || totalLen > MAX_SHARED_ASSET_BYTES) return
            val merged = ByteArray(totalLen)
            var off = 0
            for (c in asm.chunks) {
                val part = c ?: return
                System.arraycopy(part, 0, merged, off, part.size)
                off += part.size
            }
            val actualSha = computeSha256Hex(merged)
            if (!actualSha.equals(sha, ignoreCase = true)) {
                LOGGER.warn("[EpiphyAssetDist] SHA-256 mismatch for '{}' (expected {}, got {}), discarded.", rel, sha, actualSha)
                return
            }
            val dest = clientCacheRoot().resolve("$sha.$ext")
            val tmp = clientCacheRoot().resolve("$sha.$ext.tmp")
            runCatching {
                Files.write(tmp, merged)
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            }.onFailure {
                runCatching { Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING) }
            }
            if (Files.isRegularFile(dest)) {
                notifyClientAssetReady(rel, dest)
            }
        }
    }

    private fun notifyClientAssetReady(relPath: String, file: Path) {
        clientAssetPathCache[relPath] = file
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
        val requeue = ArrayList<PendingTransfer>()
        while (true) {
            val t = pendingTransfers.poll() ?: break
            val player = srv.playerList.getPlayer(t.playerUuid) ?: continue
            var sent = sentPerPlayer.getOrDefault(t.playerUuid, 0)
            while (sent < MAX_CHUNKS_PER_TICK_PER_PLAYER && t.nextChunkIndex < t.totalChunks) {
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
            }
            sentPerPlayer[t.playerUuid] = sent
            if (t.nextChunkIndex < t.totalChunks) {
                requeue.add(t)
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
        pendingTransfers.clear()
        serverAssetIndex.clear()
    }

    private fun onPlayerLoggedOut(event: PlayerEvent.PlayerLoggedOutEvent) {
        val sp = event.entity as? ServerPlayer ?: return
        pendingTransfers.removeIf { it.playerUuid == sp.uuid }
    }

    private fun computeSha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.ROOT, "%02x", b))
        }
        return sb.toString()
    }
}
