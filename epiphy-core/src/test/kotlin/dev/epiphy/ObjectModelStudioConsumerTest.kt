// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy

import com.google.gson.Gson
import com.google.gson.JsonParser
import dev.epiphy.api.v7.V7OperationMatrix
import dev.epiphy.api.v7.V7ProgramParser
import dev.epiphy.client.config.ObjectModelStudioTarget
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.network.EpiphyAssetDistributionService
import dev.epiphy.objectmodel.EomV7Codec
import dev.epiphy.objectmodel.api.EomIntrusiveness
import dev.epiphy.objectmodel.api.EomScope
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.util.UUID

class ObjectModelStudioConsumerTest {

    @Test
    fun `object model target validates against EomV7Codec, V7ProgramParser and resists injection`() {
        val target = ObjectModelStudioTarget
        val regBundle = target.exportAll(
            mapOf(
                "op" to "register",
                "target" to "studio:custom_guard",
                "targetPoint" to "minecraft.level_chunk.set_block_state",
                "scope" to "COMPOSABLE",
                "intrusiveness" to "WRAP",
                "arbitrationPriority" to 250.0,
                "presetRedirects" to "surface:old_hud->new_hud, fx3d:a->b"
            )
        )
        assertEquals("", regBundle.flatCommand)
        assertEquals("", regBundle.definePresetJson)
        assertTrue(regBundle.kubeJsSnippet.contains("EpiphyNative.upsertV7Program"))

        val regObj = JsonParser.parseString(regBundle.v7StepJson).asJsonObject
        val regRule = V7OperationMatrix.resolve(regObj.get("on").asString, regObj.get("op").asString)
        assertNotNull(regRule)
        assertTrue(regRule!!.requiresTarget)

        val stepAsMap = Gson().fromJson(regBundle.v7StepJson, Map::class.java) as Map<*, *>
        val parsedProgram = V7ProgramParser.parseUntrusted(
            mapOf(
                "format" to 7,
                "owner" to "studio",
                "programId" to "studio:eom_test",
                "run" to listOf(stepAsMap)
            )
        )
        assertEquals(1, parsedProgram.run.size)
        assertEquals("object_model", parsedProgram.run.single().on.capabilityId)

        val unitId = regObj.get("target").asString
        val rawMap = Gson().fromJson(regObj.getAsJsonObject("params"), Map::class.java) as Map<*, *>
        val parsedUnit = EomV7Codec.parseUnitFromMap("studio", unitId, rawMap)
        assertEquals("studio:custom_guard", parsedUnit.unitId())
        assertEquals("minecraft.level_chunk.set_block_state", parsedUnit.targetPoint())
        assertEquals(EomScope.COMPOSABLE, parsedUnit.scope())
        assertEquals(EomIntrusiveness.WRAP, parsedUnit.intrusiveness())
        assertEquals(250, parsedUnit.arbitrationPriority())
        assertEquals(2, parsedUnit.presetRedirects().size)

        val back = target.importFromText(regBundle.v7StepJson)
        assertNotNull(back)
        assertEquals("register", back!!["op"])
        assertEquals("studio:custom_guard", back["target"])
        assertEquals("COMPOSABLE", back["scope"])
        assertEquals("WRAP", back["intrusiveness"])
        assertEquals(250.0, (back["arbitrationPriority"] as Double), 1e-6)

        val revokeBundle = target.exportAll(mapOf("op" to "revoke", "target" to "studio:custom_guard"))
        assertEquals("", revokeBundle.flatCommand)
        assertEquals("", revokeBundle.definePresetJson)
        val revObj = JsonParser.parseString(revokeBundle.v7StepJson).asJsonObject
        assertTrue(V7OperationMatrix.resolve(revObj.get("on").asString, revObj.get("op").asString)!!.requiresTarget)
        val revStepMap = Gson().fromJson(revokeBundle.v7StepJson, Map::class.java) as Map<*, *>
        val revProgram = V7ProgramParser.parseUntrusted(
            mapOf("format" to 7, "owner" to "studio", "programId" to "studio:eom_revoke", "run" to listOf(revStepMap))
        )
        assertEquals("revoke", revProgram.run.single().op)

        // KubeJS upsertV7Program 导出回读与非法操作拒绝验证
        val backFromKjs = target.importFromText(regBundle.kubeJsSnippet)
        assertNotNull(backFromKjs)
        assertEquals("register", backFromKjs!!["op"])
        assertEquals("studio:custom_guard", backFromKjs["target"])
        assertEquals("COMPOSABLE", backFromKjs["scope"])
        assertEquals("WRAP", backFromKjs["intrusiveness"])
        val revFromKjs = target.importFromText(revokeBundle.kubeJsSnippet)
        assertNotNull(revFromKjs)
        assertEquals("revoke", revFromKjs!!["op"])
        assertEquals("studio:custom_guard", revFromKjs["target"])
        assertTrue(
            target.parseImport("""{"on":"object_model","op":"bogus_op","target":"studio:x"}""") is dev.epiphy.api.panel.StudioImportOutcome.Rejected
        )

        val dirtyBundle = target.exportAll(
            mapOf(
                "op" to "register",
                "target" to "Evil\"Unit\nbreak;",
                "targetPoint" to "minecraft.level_chunk\";\n//inject",
                "scope" to "INVALID_SCOPE",
                "intrusiveness" to "BOGUS",
                "arbitrationPriority" to 99999.0,
                "presetRedirects" to "surface:a->b\"evil"
            )
        )
        val dirtyJson = JsonParser.parseString(dirtyBundle.v7StepJson).asJsonObject
        val dirtyParams = dirtyJson.getAsJsonObject("params")
        assertEquals("studio:evilunitbreak", dirtyJson.get("target").asString)
        assertEquals("minecraft.level_chunk//inject", dirtyParams.get("targetPoint").asString)
        assertEquals("SCOPED", dirtyParams.get("scope").asString)
        assertEquals("APPEND", dirtyParams.get("intrusiveness").asString)
        assertEquals(1000, dirtyParams.get("arbitrationPriority").asInt)
        assertEquals("surface:a->b\"evil", dirtyParams.getAsJsonArray("presetRedirects").get(0).asString)
        assertTrue(dirtyBundle.kubeJsSnippet.startsWith("""EpiphyNative.upsertV7Program({ owner: "studio", programId: "studio:eom/studio/evilunitbreak", run: ["""))
        assertFalse(dirtyBundle.kubeJsSnippet.contains("break;"))
        assertTrue(dirtyBundle.v7StepJson.contains("\\\"evil"))
    }

    @Test
    fun `server to client mp3 asset distribution transfers and caches verified payload`() {
        val fallbackDir = Files.createTempDirectory("epiphy_core_mp3_dist_")
        EpiphyRuntime.ensureInitialized(fallbackDir)
        EpiphyAssetDistributionService.resetAllStateForTest()
        val relPath = "test_e2e_stage.mp3"
        val sharedRoot = EpiphyAssetDistributionService.sharedAssetsRoot()
        val sharedFile = sharedRoot.resolve(relPath)
        val mp3Payload = ByteArray(417 * 3).apply {
            for (i in 0 until 3) {
                val off = i * 417
                this[off] = 0xFF.toByte()
                this[off + 1] = 0xFB.toByte()
                this[off + 2] = 0x90.toByte()
                this[off + 3] = 0x00.toByte()
            }
        }
        val sha = EpiphyAssetDistributionService.computeSha256Hex(mp3Payload)
        val cacheFile = EpiphyAssetDistributionService.clientCacheRoot().resolve("$sha.mp3")
        val playerUuid = UUID.randomUUID()

        try {
            Files.createDirectories(sharedRoot)
            Files.write(sharedFile, mp3Payload)
            assertTrue(EpiphyAssetDistributionService.listSharedAssets(setOf("mp3")).contains(relPath))
            assertEquals(sha, EpiphyAssetDistributionService.resolveServerAssetShaForTest(relPath))

            EpiphyAssetDistributionService.authorizeOfferForTest(playerUuid, relPath, sha, mp3Payload.size.toLong())

            val offerBytes = ByteArrayOutputStream().apply {
                DataOutputStream(this).use { out ->
                    out.writeUTF(relPath)
                    out.writeUTF(sha)
                    out.writeUTF("mp3")
                    out.writeLong(mp3Payload.size.toLong())
                }
            }.toByteArray()
            assertTrue(EpiphyAssetDistributionService.handleClientOfferInternal(offerBytes, sendRequest = false))

            val sentReqPayloads = ArrayList<ByteArray>()
            EpiphyAssetDistributionService.sendDueClientRequests(System.currentTimeMillis() + 5_000L) { req ->
                sentReqPayloads.add(req)
            }
            assertEquals(1, sentReqPayloads.size)

            assertTrue(
                EpiphyAssetDistributionService.handleServerChunkRequestInternal(
                    playerUuid = playerUuid,
                    payload = sentReqPayloads.first(),
                    asyncIo = false
                )
            )
            val outboundChunks = EpiphyAssetDistributionService.drainPendingChunkPayloadsForTest()
            assertTrue(outboundChunks.isNotEmpty())

            for (chunk in outboundChunks) {
                assertTrue(EpiphyAssetDistributionService.handleClientChunkInternal(chunk, asyncDiskWrite = false))
            }

            var callbackFile: java.nio.file.Path? = null
            val resolved = EpiphyAssetDistributionService.resolveOrAwaitClientAsset(relPath) { callbackFile = it }
            val actualFile = resolved ?: callbackFile
            assertNotNull(actualFile)
            assertArrayEquals(mp3Payload, Files.readAllBytes(actualFile!!))
        } finally {
            EpiphyAssetDistributionService.resetAllStateForTest()
            Files.deleteIfExists(sharedFile)
            Files.deleteIfExists(cacheFile)
        }
    }
}
