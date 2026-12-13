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
                assertTrue(bundle.flatCommand.startsWith("/epiphy audio pos minecraft:overworld "))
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

                for (exported in listOf(bundle.v7StepJson, bundle.flatCommand, bundle.kubeJsSnippet)) {
                    val round = target.importFromText(exported)
                    assertNotNull(round, "Round-trip failed for $exported")
                    assertEquals("play", round!!["op"])
                    assertEquals("pos", round["anchorMode"])
                    assertEquals("absolute", round["coordMode"])
                    assertEquals("minecraft:overworld", round["dimension"])
                    assertEquals("linear", round["falloff"])
                }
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

            // F02: 非默认维度 + 精确绝对坐标在 V7 / Flat / KubeJS 间无损往返
            val netherPosBundle = target.exportAll(
                mapOf(
                    "op" to "play",
                    "anchorMode" to "pos",
                    "coordMode" to "absolute",
                    "dimension" to "minecraft:the_nether",
                    "x" to "52882.5",
                    "y" to "70",
                    "z" to "-28180",
                    "sound" to "server:shared/boss_bgm.mp3",
                    "falloff" to "custom",
                    "curvePoints" to "0.0:0.4,0.65:1.5,1.0:0.0",
                    "range" to 64.0,
                    "volume" to 1.4,
                    "pitch" to 0.95,
                    "loop" to true,
                    "duck" to false
                )
            )
            assertTrue(netherPosBundle.flatCommand.startsWith("/epiphy audio pos minecraft:the_nether 52882.5 70 -28180 "))
            assertTrue(netherPosBundle.kubeJsSnippet.startsWith("""EpiphyAudio.at(52882.5, 70, -28180, "minecraft:the_nether","""))
            for (exported in listOf(netherPosBundle.v7StepJson, netherPosBundle.flatCommand, netherPosBundle.kubeJsSnippet)) {
                val outcome = target.parseImport(exported)
                assertTrue(outcome is dev.epiphy.api.panel.StudioImportOutcome.Accepted, "Expected Accepted for: $exported, got $outcome")
                val back = (outcome as dev.epiphy.api.panel.StudioImportOutcome.Accepted).values
                assertEquals("play", back["op"])
                assertEquals("pos", back["anchorMode"])
                assertEquals("absolute", back["coordMode"])
                assertEquals("minecraft:the_nether", back["dimension"])
                assertEquals("52882.5", back["x"])
                assertEquals("70", back["y"])
                assertEquals("-28180", back["z"])
                assertEquals("custom", back["falloff"])
                assertEquals("0.0:0.4,0.65:1.5,1.0:0.0", back["curvePoints"])
                assertEquals(64.0, (back["range"] as Number).toDouble(), 1e-6)
                assertEquals(1.4, (back["volume"] as Number).toDouble(), 1e-6)
                assertEquals(0.95, (back["pitch"] as Number).toDouble(), 1e-6)
                assertEquals(true, back["loop"])
                assertEquals(false, back["duck"])
            }

            // F02: 相对坐标 (~ ~ ~) 在 Flat 与 KubeJS 间无损往返；静态 V7 JSON 无法表达时置空并显式给出原因
            val relValues = mapOf(
                "op" to "play",
                "anchorMode" to "pos",
                "coordMode" to "relative",
                "sound" to "minecraft:music_disc.otherside",
                "falloff" to "smooth",
                "range" to 32.0,
                "volume" to 1.0,
                "pitch" to 1.0,
                "loop" to false,
                "duck" to true
            )
            val relBundle = target.exportAll(relValues)
            assertEquals("", relBundle.v7StepJson)
            assertEquals("epiphy_audio.studio.export.noV7ForRelativeReason", target.unsupportedExportReason("v7", relValues)?.first)
            assertTrue(relBundle.flatCommand.startsWith("/epiphy audio at ~ ~ ~ "))
            assertTrue(relBundle.kubeJsSnippet.startsWith("EpiphyAudio.at(pos.x, pos.y, pos.z, level, "))
            for (relExp in listOf(relBundle.flatCommand, relBundle.kubeJsSnippet)) {
                val backRel = (target.parseImport(relExp) as dev.epiphy.api.panel.StudioImportOutcome.Accepted).values
                assertEquals("pos", backRel["anchorMode"])
                assertEquals("relative", backRel["coordMode"])
            }

            // bind / unbind KubeJS upsertV7Program 片段导回验证
            val backBindKjs = (target.parseImport(bindBundle.kubeJsSnippet) as dev.epiphy.api.panel.StudioImportOutcome.Accepted).values
            assertEquals("bind", backBindKjs["op"])
            assertEquals("minecraft:jukebox", backBindKjs["bindBlock"])
            val backUnbindKjs = (target.parseImport(unbindBundle.kubeJsSnippet) as dev.epiphy.api.panel.StudioImportOutcome.Accepted).values
            assertEquals("unbind", backUnbindKjs["op"])
            assertEquals("minecraft:jukebox", backUnbindKjs["bindBlock"])

            // 不能无损表达的偏移相对坐标、隐式维度与只读查询指令必须显式返回 Rejected
            for (badAudio in listOf(
                "/epiphy audio at ~5 ~1 ~-2 \"minecraft:music_disc.otherside\" smooth",
                "/epiphy audio at 10 64 10 \"minecraft:music_disc.otherside\" smooth",
                "/epiphy audio status",
                "/epiphy audio list",
                "/epiphy audio info #1",
                "/epiphy audio follow @s \"minecraft:music_disc.otherside\""
            )) {
                val badOutcome = target.parseImport(badAudio)
                assertTrue(badOutcome is dev.epiphy.api.panel.StudioImportOutcome.Rejected, "Expected Rejected for '$badAudio', got $badOutcome")
            }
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

    @Test
    fun `AudioDurationProbe parses WAV FLAC OGG and Xing MP3 headers accurately and rejects malformed bytes`() {
        // 1. WAV: 48000 Hz stereo 16-bit => byteRate = 192000, dataSize = 576000 => 3.0s ("00:03")
        val wavBuf = java.nio.ByteBuffer.allocate(44 + 64).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        wavBuf.put("RIFF".toByteArray(Charsets.US_ASCII))
        wavBuf.putInt(36 + 576_000)
        wavBuf.put("WAVE".toByteArray(Charsets.US_ASCII))
        wavBuf.put("fmt ".toByteArray(Charsets.US_ASCII))
        wavBuf.putInt(16)
        wavBuf.putShort(1) // PCM
        wavBuf.putShort(2) // stereo
        wavBuf.putInt(48_000)
        wavBuf.putInt(192_000) // byteRate
        wavBuf.putShort(4)
        wavBuf.putShort(16)
        wavBuf.put("data".toByteArray(Charsets.US_ASCII))
        wavBuf.putInt(576_000)
        val wavFile = Files.createTempFile("epiphy_probe_test_", ".wav")
        try {
            // 写入完整文件大小使安全夹紧后的 dataSize == 576_000
            val fullWav = ByteArray(44 + 576_000)
            System.arraycopy(wavBuf.array(), 0, fullWav, 0, 44)
            Files.write(wavFile, fullWav)
            assertEquals(3.0, dev.epiphy.audio.client.AudioDurationProbe.probeDurationSeconds(wavFile), 0.02)
            assertEquals("00:03", dev.epiphy.audio.client.AudioDurationProbe.formatDuration(wavFile))
        } finally {
            Files.deleteIfExists(wavFile)
        }

        // 2. FLAC STREAMINFO: sampleRate = 44100 Hz, totalSamples = 44100 * 134 = 5_909_400 => 134.0s ("02:14")
        val flac = ByteArray(42)
        System.arraycopy("fLaC".toByteArray(Charsets.US_ASCII), 0, flac, 0, 4)
        flac[4] = 0x80.toByte() // last block, type 0 (STREAMINFO)
        flac[5] = 0
        flac[6] = 0
        flac[7] = 34 // length = 34
        val sr = 44_100
        val totalSamples = 5_909_400L
        // STREAMINFO starts at index 8; bytes 10..17 inside STREAMINFO are indices 18..25
        flac[18] = ((sr ushr 12) and 0xFF).toByte()
        flac[19] = ((sr ushr 4) and 0xFF).toByte()
        flac[20] = ((sr and 0x0F) shl 4).toByte()
        flac[21] = ((totalSamples ushr 32) and 0x0F).toByte()
        flac[22] = ((totalSamples ushr 24) and 0xFF).toByte()
        flac[23] = ((totalSamples ushr 16) and 0xFF).toByte()
        flac[24] = ((totalSamples ushr 8) and 0xFF).toByte()
        flac[25] = (totalSamples and 0xFF).toByte()
        val flacSec = dev.epiphy.audio.client.AudioDurationProbe.probeDurationSeconds(flac, "flac")
        assertEquals(134.0, flacSec, 0.02)
        assertEquals("02:14", dev.epiphy.audio.client.AudioDurationProbe.formatMmSs(flacSec))

        // 3. OGG Vorbis: 48000 Hz, final granule = 3_600_000 => 75.0s ("01:15")
        val ogg = java.nio.ByteBuffer.allocate(128).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        ogg.put("OggS".toByteArray(Charsets.US_ASCII))
        ogg.put(0) // version
        ogg.put(0x02) // BOS
        ogg.putLong(0L) // granule 0
        ogg.putInt(1)
        ogg.putInt(0)
        ogg.putInt(0)
        ogg.put(1) // 1 segment
        ogg.put(30)
        ogg.put(0x01)
        ogg.put("vorbis".toByteArray(Charsets.US_ASCII))
        ogg.putInt(0) // vorbis version 0
        ogg.put(2) // channels
        ogg.putInt(48_000) // sampleRate
        ogg.position(64)
        ogg.put("OggS".toByteArray(Charsets.US_ASCII))
        ogg.put(0) // version
        ogg.put(0x04) // EOS
        ogg.putLong(3_600_000L) // 75.0s * 48000
        ogg.putInt(1)
        ogg.putInt(1)
        ogg.putInt(0)
        ogg.put(0)
        val oggSec = dev.epiphy.audio.client.AudioDurationProbe.probeDurationSeconds(ogg.array(), "ogg")
        assertEquals(75.0, oggSec, 0.02)
        assertEquals("01:15", dev.epiphy.audio.client.AudioDurationProbe.formatMmSs(oggSec))

        // 4. Xing MP3: MPEG1 Layer III 44100 Hz stereo, 7082 frames => 7082 * 1152 / 44100 ≈ 184.999s ("03:05")
        val mp3 = java.nio.ByteBuffer.allocate(96).order(java.nio.ByteOrder.BIG_ENDIAN)
        // 0xFFFB9000 => sync=FFE, ver=11 (MPEG1), layer=01 (L3), no CRC, bitrateIdx=9 (128kbps), srIdx=0 (44100), stereo(00)
        mp3.put(0xFF.toByte())
        mp3.put(0xFB.toByte())
        mp3.put(0x90.toByte())
        mp3.put(0x00.toByte())
        mp3.position(4 + 32) // MPEG1 stereo side info = 32 bytes
        mp3.put("Xing".toByteArray(Charsets.US_ASCII))
        mp3.putInt(0x01) // frames flag
        mp3.putInt(7082)
        val mp3Sec = dev.epiphy.audio.client.AudioDurationProbe.probeDurationSeconds(mp3.array(), "mp3")
        assertEquals(185.0, mp3Sec, 0.05)
        assertEquals("03:05", dev.epiphy.audio.client.AudioDurationProbe.formatMmSs(mp3Sec))

        // 5. 损坏输入安全回退
        assertTrue(dev.epiphy.audio.client.AudioDurationProbe.probeDurationSeconds(byteArrayOf(1, 2, 3), "ogg") < 0.0)
        assertEquals("", dev.epiphy.audio.client.AudioDurationProbe.formatMmSs(-1.0))
    }
}
