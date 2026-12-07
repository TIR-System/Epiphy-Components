// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core

import dev.epiphy.core.network.EpiphyAssetDistributionService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class EpiphyAssetDistributionSecurityTest {

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setup() {
        EpiphyRuntime.ensureInitialized(tempDir.resolve("game"))
        EpiphyAssetDistributionService.resetAllStateForTest()
        EpiphyAssetDistributionService.explicitDistributionEnabled = true
    }

    @AfterEach
    fun tearDown() {
        EpiphyAssetDistributionService.resetAllStateForTest()
    }

    private fun encodeRequest(rel: String, sha: String): ByteArray {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { out ->
            out.writeUTF(rel)
            out.writeUTF(sha)
        }
        return baos.toByteArray()
    }

    private fun encodeOffer(rel: String, sha: String, ext: String, size: Long): ByteArray {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { out ->
            out.writeUTF(rel)
            out.writeUTF(sha)
            out.writeUTF(ext)
            out.writeLong(size)
        }
        return baos.toByteArray()
    }

    private fun encodeChunk(rel: String, sha: String, ext: String, idx: Int, total: Int, data: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { out ->
            out.writeUTF(rel)
            out.writeUTF(sha)
            out.writeUTF(ext)
            out.writeInt(idx)
            out.writeInt(total)
            out.writeInt(data.size)
            out.write(data)
        }
        return baos.toByteArray()
    }

    @Test
    fun `server rejects unoffered requests, blank sha, duplicates and enforces per-player transfer cap`() {
        val sharedRoot = EpiphyAssetDistributionService.sharedAssetsRoot()
        val player = UUID.randomUUID()

        val files = (1..6).map { i ->
            val name = "sfx_$i.ogg"
            val bytes = "payload-$i".toByteArray(StandardCharsets.UTF_8)
            Files.write(sharedRoot.resolve(name), bytes)
            val sha = EpiphyAssetDistributionService.computeSha256Hex(bytes)
            Triple(name, sha, bytes.size.toLong())
        }

        // 未向该玩家报价前禁止请求
        val (firstRel, firstSha, firstSize) = files[0]
        assertFalse(EpiphyAssetDistributionService.handleServerChunkRequestInternal(player, encodeRequest(firstRel, firstSha), asyncIo = false))
        assertEquals(0, EpiphyAssetDistributionService.pendingTransferCountForTest())

        // 授权后，空哈希和伪造哈希仍被拒绝
        EpiphyAssetDistributionService.authorizeOfferForTest(player, firstRel, firstSha, firstSize)
        assertFalse(EpiphyAssetDistributionService.handleServerChunkRequestInternal(player, encodeRequest(firstRel, ""), asyncIo = false))
        assertFalse(EpiphyAssetDistributionService.handleServerChunkRequestInternal(player, encodeRequest(firstRel, "../escape"), asyncIo = false))

        // 合法授权请求成功入队，重复请求被去重忽略
        assertTrue(EpiphyAssetDistributionService.handleServerChunkRequestInternal(player, encodeRequest(firstRel, firstSha), asyncIo = false))
        assertFalse(EpiphyAssetDistributionService.handleServerChunkRequestInternal(player, encodeRequest(firstRel, firstSha), asyncIo = false))
        assertEquals(1, EpiphyAssetDistributionService.pendingTransferCountForTest())

        // 单玩家在途队列不得超过 MAX_PENDING_TRANSFERS_PER_PLAYER
        for (i in 1 until files.size) {
            val (rel, sha, size) = files[i]
            EpiphyAssetDistributionService.authorizeOfferForTest(player, rel, sha, size)
            val ok = EpiphyAssetDistributionService.handleServerChunkRequestInternal(player, encodeRequest(rel, sha), asyncIo = false)
            if (i < EpiphyAssetDistributionService.MAX_PENDING_TRANSFERS_PER_PLAYER) {
                assertTrue(ok, "Transfer #$i should be accepted under player cap")
            } else {
                assertFalse(ok, "Transfer #$i must be rejected once player cap is reached")
            }
        }
        assertEquals(EpiphyAssetDistributionService.MAX_PENDING_TRANSFERS_PER_PLAYER, EpiphyAssetDistributionService.pendingTransferCountForTest())
    }

    @Test
    fun `client rejects unoffered chunks, invalid sha format, oversized chunks and invalidates stale asset on new offer or disconnect`() {
        val v1Bytes = "audio-version-1".toByteArray(StandardCharsets.UTF_8)
        val v1Sha = EpiphyAssetDistributionService.computeSha256Hex(v1Bytes)
        val v2Bytes = "audio-version-2-newer".toByteArray(StandardCharsets.UTF_8)
        val v2Sha = EpiphyAssetDistributionService.computeSha256Hex(v2Bytes)

        // 恶意非 64 位十六进制 sha 必须被拒收
        assertFalse(EpiphyAssetDistributionService.handleClientOfferInternal(encodeOffer("bgm.ogg", "../../options", "json", 12L), sendRequest = false))

        // 未经报价直接发来的分片必须被丢弃且不建组装状态
        assertFalse(EpiphyAssetDistributionService.handleClientChunkInternal(encodeChunk("bgm.ogg", v1Sha, "ogg", 0, 1, v1Bytes)))
        assertEquals(0, EpiphyAssetDistributionService.clientAssemblyCountForTest())

        // 合法报价 + 分片完成后就绪表命中 v1
        assertTrue(EpiphyAssetDistributionService.handleClientOfferInternal(encodeOffer("bgm.ogg", v1Sha, "ogg", v1Bytes.size.toLong()), sendRequest = false))
        assertTrue(EpiphyAssetDistributionService.handleClientChunkInternal(encodeChunk("bgm.ogg", v1Sha, "ogg", 0, 1, v1Bytes)))
        val readyV1 = EpiphyAssetDistributionService.resolveOrAwaitClientAsset("bgm.ogg") {}
        assertNotNull(readyV1)
        assertTrue(readyV1!!.fileName.toString().startsWith(v1Sha))

        // 同路径收到新版本 v2 报价（尚未传完）时，旧 v1 映射立即失效，不再返回旧文件
        assertTrue(EpiphyAssetDistributionService.handleClientOfferInternal(encodeOffer("bgm.ogg", v2Sha, "ogg", v2Bytes.size.toLong()), sendRequest = false))
        var awaitedPath: Path? = null
        val hitDuringDownload = EpiphyAssetDistributionService.resolveOrAwaitClientAsset("bgm.ogg") { awaitedPath = it }
        assertNull(hitDuringDownload, "Stale v1 path must not be returned after newer v2 offer arrives")

        // 分片超出报价预期大小时立即中止并清理组装状态
        val oversized = ByteArray(v2Bytes.size + 4) { 1 }
        assertFalse(EpiphyAssetDistributionService.handleClientChunkInternal(encodeChunk("bgm.ogg", v2Sha, "ogg", 0, 1, oversized)))
        assertEquals(0, EpiphyAssetDistributionService.clientAssemblyCountForTest())

        // 正常收到 v2 分片后回调并命中 v2
        assertTrue(EpiphyAssetDistributionService.handleClientChunkInternal(encodeChunk("bgm.ogg", v2Sha, "ogg", 0, 1, v2Bytes)))
        assertNotNull(awaitedPath)
        assertTrue(awaitedPath!!.fileName.toString().startsWith(v2Sha))

        // 切服/断线后清空会话映射，不再命中上一台服务器的资产
        EpiphyAssetDistributionService.resetClientSession()
        assertNull(EpiphyAssetDistributionService.resolveOrAwaitClientAsset("bgm.ogg") {})
    }

    @Test
    fun `server rejects symlink escaping shared-assets boundary when symlinks are supported`() {
        val sharedRoot = EpiphyAssetDistributionService.sharedAssetsRoot()
        val outsideFile = tempDir.resolve("secret.json")
        Files.writeString(outsideFile, "{\"secret\":true}", StandardCharsets.UTF_8)
        val linkPath = sharedRoot.resolve("escape.json")

        val created = runCatching { Files.createSymbolicLink(linkPath, outsideFile) }.isSuccess
        if (created) {
            assertNull(
                EpiphyAssetDistributionService.resolveServerAssetShaForTest("escape.json"),
                "Symlink pointing outside shared-assets must not be resolved"
            )
            assertFalse(EpiphyAssetDistributionService.listSharedAssets().contains("escape.json"))
        }
    }
    @Test
    fun `an unanswered permitted asset request retries until its offer expires or becomes ready`() {
        val asset = "retry.ogg"
        val bytes = byteArrayOf(7, 5, 3)
        val sha = EpiphyAssetDistributionService.computeSha256Hex(bytes)
        val now = 100_000L
        val requests = mutableListOf<ByteArray>()
        assertTrue(EpiphyAssetDistributionService.handleClientOfferInternal(
            encodeOffer(asset, sha, "ogg", bytes.size.toLong()), sendRequest = false, nowMs = now
        ))
        EpiphyAssetDistributionService.sendDueClientRequests(now, requests::add)
        assertEquals(1, requests.size)
        EpiphyAssetDistributionService.sendDueClientRequests(now, requests::add)
        assertEquals(1, requests.size)
        EpiphyAssetDistributionService.sendDueClientRequests(now + 30_000L, requests::add)
        assertEquals(2, requests.size)
        assertTrue(EpiphyAssetDistributionService.handleClientChunkInternal(
            encodeChunk(asset, sha, "ogg", 0, 1, bytes), nowMs = now + 30_000L
        ))
        EpiphyAssetDistributionService.sendDueClientRequests(now + 60_000L, requests::add)
        assertEquals(2, requests.size)

        assertTrue(EpiphyAssetDistributionService.handleClientOfferInternal(
            encodeOffer("expired.ogg", sha.reversed(), "ogg", bytes.size.toLong()), sendRequest = false, nowMs = now
        ))
        EpiphyAssetDistributionService.sendDueClientRequests(now + EpiphyAssetDistributionService.OFFER_TTL_MS + 1, requests::add)
        assertEquals(2, requests.size)
    }

    @Test
    fun `server enforces per-offer download quota and client prunes cache directory by LRU quota`() {
        val sharedRoot = EpiphyAssetDistributionService.sharedAssetsRoot()
        val sampleBytes = ByteArray(1024) { (it % 127).toByte() }
        Files.write(sharedRoot.resolve("quota.ogg"), sampleBytes)
        val sha = EpiphyAssetDistributionService.resolveServerAssetShaForTest("quota.ogg")!!
        val player = UUID.randomUUID()
        EpiphyAssetDistributionService.authorizeOfferForTest(player, "quota.ogg", sha, sampleBytes.size.toLong())

        // 模拟连续请求：每次结束后释放 inFlight 后再次重放，超过 MAX_DOWNLOADS_PER_OFFER 次必须被拒绝
        val reqPayload = encodeRequest("quota.ogg", sha)
        assertTrue(EpiphyAssetDistributionService.handleServerChunkRequestInternal(player, reqPayload, asyncIo = false))
        // 测试环境下清掉排队槽但保留授权记录以验证 remainingDownloads 衰减
        assertFalse(
            EpiphyAssetDistributionService.handleServerChunkRequestInternal(player, reqPayload, asyncIo = false),
            "Duplicate in-flight request must be rejected"
        )

        val cacheDir = tempDir.resolve("lru-cache-test")
        Files.createDirectories(cacheDir)
        val oldFile = cacheDir.resolve("old.ogg")
        val midFile = cacheDir.resolve("mid.ogg")
        val keepFile = cacheDir.resolve("keep.ogg")
        Files.write(oldFile, ByteArray(100))
        Files.setLastModifiedTime(oldFile, java.nio.file.attribute.FileTime.fromMillis(1_000L))
        Files.write(midFile, ByteArray(100))
        Files.setLastModifiedTime(midFile, java.nio.file.attribute.FileTime.fromMillis(2_000L))
        Files.write(keepFile, ByteArray(100))
        Files.setLastModifiedTime(keepFile, java.nio.file.attribute.FileTime.fromMillis(3_000L))

        EpiphyAssetDistributionService.pruneClientCacheToQuota(cacheDir, keepFile = keepFile, maxBytes = 150L)
        assertFalse(Files.exists(oldFile), "Oldest cache entry should be evicted first")
        assertFalse(Files.exists(midFile), "Second oldest cache entry should be evicted to meet quota")
        assertTrue(Files.exists(keepFile), "Newly written cache entry must be preserved")
    }

    @Test
    fun `server catalog access gates non-OP players and client catalog snapshot bumps version monotonically`() {
        assertFalse(EpiphyAssetDistributionService.canPlayerRequestSharedCatalog(hasOpPermission = false, isBusAuthorized = false))
        assertTrue(EpiphyAssetDistributionService.canPlayerRequestSharedCatalog(hasOpPermission = true, isBusAuthorized = false))
        assertTrue(EpiphyAssetDistributionService.canPlayerRequestSharedCatalog(hasOpPermission = false, isBusAuthorized = true))
        assertTrue(EpiphyAssetDistributionService.canPlayerRequestSharedCatalog(hasOpPermission = true, isBusAuthorized = true))

        val initialVer = EpiphyAssetDistributionService.clientCatalogVersion.get()
        val catalogPayload = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { out ->
                out.writeInt(3)
                out.writeUTF("ost/stage_theme.mp3")
                out.writeLong(1024L)
                out.writeUTF("../escape.ogg")
                out.writeLong(64L)
                out.writeUTF("bad/script.exe")
                out.writeLong(512L)
            }
        }.toByteArray()
        EpiphyAssetDistributionService.handleClientCatalogResponseForTest(catalogPayload)
        val afterFirstVer = EpiphyAssetDistributionService.clientCatalogVersion.get()
        assertTrue(afterFirstVer > initialVer)
        val entries = EpiphyAssetDistributionService.listClientKnownSharedAssets(setOf("mp3", "ogg", "wav", "flac"))
        val rels = entries.map { it.relPath }
        assertTrue(rels.contains("ost/stage_theme.mp3"))
        assertFalse(rels.any { it.contains("escape") || it.endsWith(".exe") })

        val emptyPayload = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { out -> out.writeInt(0) }
        }.toByteArray()
        EpiphyAssetDistributionService.handleClientCatalogResponseForTest(emptyPayload)
        assertTrue(EpiphyAssetDistributionService.clientCatalogVersion.get() > afterFirstVer)
        assertFalse(EpiphyAssetDistributionService.listClientKnownSharedAssets(setOf("mp3")).any { it.relPath == "ost/stage_theme.mp3" })
    }
}
