// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio

import com.google.gson.Gson
import com.google.gson.JsonParser
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.api.v7.V7OperationMatrix
import dev.epiphy.api.v7.V7ProgramParser
import dev.epiphy.audio.client.EpiphyAudioClientBootstrap
import dev.epiphy.audio.client.ExternalAudioDecoder
import dev.epiphy.audio.client.LocalAudioAliasStore
import dev.epiphy.audio.server.AudioCommands
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.network.EpiphyAssetDistributionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

class AudioStudioAndMp3PipelineTest {

    private fun buildMinimalSilentMp3(frames: Int = 3): ByteArray {
        val frameSize = 417
        val out = ByteArray(frames * frameSize)
        for (i in 0 until frames) {
            val off = i * frameSize
            out[off] = 0xFF.toByte()
            out[off + 1] = 0xFB.toByte()
            out[off + 2] = 0x90.toByte()
            out[off + 3] = 0x00.toByte()
        }
        return out
    }

    @Test
    fun `local audio alias store crud, sanitization and resolution`() {
        val tempFile = Files.createTempFile("epiphy_audio_aliases_", ".json")
        Files.deleteIfExists(tempFile)
        LocalAudioAliasStore.setStorePathForTest(tempFile)
        try {
            assertFalse(LocalAudioAliasStore.upsertAlias("bad/alias", "file:ost/test.mp3"))
            assertFalse(LocalAudioAliasStore.upsertAlias("ok_alias", "file:../escape.mp3"))
            assertTrue(LocalAudioAliasStore.upsertAlias("boss_bgm", "file:ost/boss_theme.mp3"))
            assertEquals("file:ost/boss_theme.mp3", LocalAudioAliasStore.resolveAudioRef("boss_bgm"))
            assertEquals("file:ost/boss_theme.mp3", LocalAudioAliasStore.resolveAudioRef("alias:boss_bgm"))
            assertEquals("file:ost/boss_theme.mp3", LocalAudioAliasStore.resolveAudioRef("ALIAS:boss_bgm"))
            assertFalse(LocalAudioAliasStore.upsertAlias("bad_ext_txt", "file:ost/notes.txt"))
            assertFalse(LocalAudioAliasStore.upsertAlias("bad_ext_exe", "file:ost/payload.exe"))
            assertEquals("file:ost/boss_theme.mp3", LocalAudioAliasStore.listAliases()["boss_bgm"])
            assertTrue(LocalAudioAliasStore.deleteAlias("boss_bgm"))
            assertTrue(LocalAudioAliasStore.listAliases().isEmpty())
        } finally {
            LocalAudioAliasStore.setStorePathForTest(null)
            Files.deleteIfExists(tempFile)
        }
    }

    @Test
    fun `audio field target satisfies v7 contracts across ops and three asset sources`() {
        val aliasFile = Files.createTempFile("epiphy_audio_target_aliases_", ".json")
        Files.deleteIfExists(aliasFile)
        LocalAudioAliasStore.setStorePathForTest(aliasFile)
        try {
            assertTrue(LocalAudioAliasStore.upsertAlias("stage_ost", "file:ost/stage1.mp3"))
            val target = EpiphyAudioClientBootstrap.AudioFieldStudioTarget

            val playSources = listOf(
                "minecraft:music_disc.otherside",
                "alias:stage_ost",
                "server:shared/boss_bgm.mp3"
            )
            for (src in playSources) {
                val bundle = target.exportAll(
                    mapOf(
                        "op" to "play",
                        "sound" to src,
                        "falloff" to "linear",
                        "range" to 48.0,
                        "volume" to 1.2,
                        "pitch" to 1.15,
                        "loop" to true,
                        "duck" to false
                    )
                )
                assertTrue(bundle.v7StepJson.isNotBlank())
                assertTrue(bundle.flatCommand.startsWith("/epiphy audio at ~ ~ ~"))
                assertEquals("", bundle.definePresetJson)
                assertTrue(bundle.kubeJsSnippet.startsWith("EpiphyAudio.at("))
                val v7 = JsonParser.parseString(bundle.v7StepJson).asJsonObject
                val rule = V7OperationMatrix.resolve(v7.get("on").asString, v7.get("op").asString)
                assertNotNull(rule)
                assertFalse(rule!!.requiresTarget)
                val stepMap = Gson().fromJson(bundle.v7StepJson, Map::class.java) as Map<*, *>
                val parsedProg = V7ProgramParser.parseUntrusted(
                    mapOf("format" to 7, "owner" to "studio", "programId" to "studio:audio_play", "run" to listOf(stepMap))
                )
                assertEquals("audio.field", parsedProg.run.single().on.capabilityId)
                assertTrue(v7.getAsJsonObject("params").has("dimension"))

                val optsPart = bundle.flatCommand.substringAfter("\" ")
                val parsedFlat = V7FlatSpecParser.parse(optsPart, AudioCommands.SPEC_SCHEMA)
                assertEquals("linear", parsedFlat.getString("falloff", ""))
                assertEquals(48.0, parsedFlat.getDouble("range", 0.0), 1e-6)

                val roundV7 = target.importFromText(bundle.v7StepJson)
                assertNotNull(roundV7)
                assertEquals("play", roundV7!!["op"])
                assertEquals("linear", roundV7["falloff"])

                val roundFlat = target.importFromText(bundle.flatCommand)
                assertNotNull(roundFlat)
                assertEquals("play", roundFlat!!["op"])
                assertEquals("linear", roundFlat["falloff"])
            }

            val globalBundle = target.exportAll(
                mapOf(
                    "op" to "play",
                    "anchorMode" to "global_2d",
                    "sound" to "minecraft:music_disc.otherside",
                    "falloff" to "smooth",
                    "range" to 32.0,
                    "volume" to 1.0,
                    "pitch" to 1.0,
                    "loop" to false,
                    "duck" to true
                )
            )
            assertTrue(globalBundle.flatCommand.startsWith("/epiphy audio all "))
            assertTrue(globalBundle.kubeJsSnippet.startsWith("EpiphyAudio.toAll("))
            assertEquals("", globalBundle.definePresetJson)
            val globalV7 = JsonParser.parseString(globalBundle.v7StepJson).asJsonObject
            assertFalse(globalV7.getAsJsonObject("params").has("dimension"))
            val globalProg = V7ProgramParser.parseUntrusted(
                mapOf(
                    "format" to 7,
                    "owner" to "studio",
                    "programId" to "studio:audio_global",
                    "run" to listOf(Gson().fromJson(globalBundle.v7StepJson, Map::class.java) as Map<*, *>)
                )
            )
            assertEquals("play", globalProg.run.single().op)

            val bindBundle = target.exportAll(
                mapOf(
                    "op" to "bind",
                    "sound" to "server:shared/boss_bgm.mp3",
                    "bindBlock" to "minecraft:jukebox",
                    "falloff" to "cutoff",
                    "range" to 24.0,
                    "volume" to 0.9,
                    "pitch" to 1.0,
                    "loop" to true,
                    "duck" to true
                )
            )
            assertEquals("", bindBundle.flatCommand)
            val bindObj = JsonParser.parseString(bindBundle.v7StepJson).asJsonObject
            val bindRule = V7OperationMatrix.resolve(bindObj.get("on").asString, bindObj.get("op").asString)
            assertNotNull(bindRule)
            assertTrue(bindRule!!.requiresTarget)
            assertEquals("minecraft:jukebox", bindObj.get("target").asString)
            assertEquals("server:shared/boss_bgm.mp3", bindObj.getAsJsonObject("params").get("sound").asString)

            val unbindBundle = target.exportAll(mapOf("op" to "unbind", "bindBlock" to "minecraft:jukebox"))
            assertEquals("", unbindBundle.flatCommand)
            val unbindObj = JsonParser.parseString(unbindBundle.v7StepJson).asJsonObject
            assertTrue(V7OperationMatrix.resolve(unbindObj.get("on").asString, unbindObj.get("op").asString)!!.requiresTarget)

            val stopBundle = target.exportAll(mapOf("op" to "stop"))
            assertEquals("/epiphy audio stopall", stopBundle.flatCommand)
            assertEquals("stop", target.importFromText(stopBundle.flatCommand)!!["op"])
            val stopProg = V7ProgramParser.parseUntrusted(
                mapOf(
                    "format" to 7,
                    "owner" to "studio",
                    "programId" to "studio:audio_stop",
                    "run" to listOf(Gson().fromJson(stopBundle.v7StepJson, Map::class.java) as Map<*, *>)
                )
            )
            assertEquals("stop", stopProg.run.single().op)
        } finally {
            LocalAudioAliasStore.setStorePathForTest(null)
            Files.deleteIfExists(aliasFile)
        }
    }

    @Test
    fun `synthetic mp3 decodes via ExternalAudioDecoder and appears in shared audio catalog`() {
        val fallbackDir = Files.createTempDirectory("epiphy_audio_mp3_test_")
        EpiphyRuntime.ensureInitialized(fallbackDir)
        val mp3Bytes = buildMinimalSilentMp3(frames = 4)
        val tempMp3 = Files.createTempFile("epiphy_test_silent_", ".mp3")
        val sharedDir = EpiphyAssetDistributionService.sharedAssetsRoot()
        val sharedSample = sharedDir.resolve("_test_studio_mp3_fixture.mp3")
        try {
            Files.write(tempMp3, mp3Bytes)
            val stereo = ExternalAudioDecoder.decodeFile(tempMp3, false)
            assertEquals(44100, stereo.sampleRate)
            assertTrue(stereo.channels in 1..2)
            assertTrue(stereo.pcmBytes.isNotEmpty())

            val mono = ExternalAudioDecoder.decodeFile(tempMp3, true)
            assertEquals(44100, mono.sampleRate)
            assertEquals(1, mono.channels)
            assertTrue(mono.pcmBytes.isNotEmpty())

            Files.createDirectories(sharedDir)
            Files.write(sharedSample, mp3Bytes)
            val listed = EpiphyAssetDistributionService.listSharedAssets(setOf("mp3"))
            assertTrue(listed.contains("_test_studio_mp3_fixture.mp3"))
        } finally {
            Files.deleteIfExists(tempMp3)
            Files.deleteIfExists(sharedSample)
        }
    }
}
