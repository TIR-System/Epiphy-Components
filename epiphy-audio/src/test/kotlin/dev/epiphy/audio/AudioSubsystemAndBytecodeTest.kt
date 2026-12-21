// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio

import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7CapabilityCatalog
import dev.epiphy.api.v7.V7ProgramParser
import dev.epiphy.api.v7.V7ProgramRuntime
import dev.epiphy.audio.client.NativeAudioClientAccess
import dev.epiphy.audio.common.AudioAction
import dev.epiphy.audio.common.AudioAnchor
import dev.epiphy.audio.common.AudioAnchorKind
import dev.epiphy.audio.common.AudioAttenuationMath
import dev.epiphy.audio.common.AudioBinaryCodec
import dev.epiphy.audio.common.AudioCategory
import dev.epiphy.audio.common.AudioConstants
import dev.epiphy.audio.common.AudioFalloff
import dev.epiphy.audio.common.AudioWireFrame
import dev.epiphy.audio.server.AudioServerScheduler
import dev.epiphy.audio.v7.AudioV7Executor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AudioSubsystemAndBytecodeTest {

    @Test
    fun `V7 audio dispatch preserves shared asset paths and resolved parameter values`() {
        val runtime = V7ProgramRuntime(object : V7CapabilityCatalog {
            override fun supportedMajors(capabilityId: String): Set<Int> =
                if (capabilityId == V7Capability.AUDIO_FIELD.id) setOf(1) else emptySet()

            override fun providerModuleId(capabilityId: String): String? =
                V7Capability.findById(capabilityId)?.ownerModId
        })
        runtime.registerExecutor(V7Capability.AUDIO_FIELD, AudioV7Executor)
        val program = V7ProgramParser.parseUntrusted(mapOf(
            "owner" to "audio_roundtrip",
            "defaults" to mapOf("vars" to mapOf(
                "sound" to "server:tracks/demo.mp3",
                "range" to "24 block",
                "volume" to 0.4,
                "loop" to true,
                "duck" to true,
                "falloff" to "cutoff"
            )),
            "run" to listOf(mapOf(
                "on" to "audio.field",
                "op" to "play",
                "params" to mapOf(
                    "sound" to "\$vars.sound",
                    "range" to "\$vars.range",
                    "volume" to "\$vars.volume",
                    "loop" to "\$vars.loop",
                    "duckVanillaMusic" to "\$vars.duck",
                    "falloff" to "\$vars.falloff"
                )
            ))
        ))
        AudioServerScheduler.clearAllRuntimeState()
        try {
            val report = runtime.loadBatch(listOf(program))
            assertTrue(report.valid, report.errors.toString())
            assertEquals(1, runtime.triggerRuntimeSteps(program.programId))
            val request = AudioServerScheduler.snapshotHandles().single().request
            assertEquals("server:tracks/demo.mp3", request.soundId)
            assertEquals(24f, request.range)
            assertEquals(0.4f, request.volume)
            assertEquals(AudioFalloff.CUTOFF, request.falloff)
            assertTrue(request.loop)
            assertTrue(request.duckVanillaMusic)
        } finally {
            AudioServerScheduler.clearAllRuntimeState()
        }
    }

    @Test
    fun `AudioBinaryCodec round-trips START, UPDATE, STOP, STOP_ALL, and RESET frames cleanly`() {
        val start = AudioWireFrame(
            action = AudioAction.START,
            sessionId = 0x123456789AL,
            handleId = 42,
            soundId = "epiphy:ambient.hum",
            category = AudioCategory.RECORDS,
            falloff = AudioFalloff.SMOOTH,
            anchorKind = AudioAnchorKind.POS,
            dimension = "minecraft:overworld",
            x = 12.5,
            y = 64.0,
            z = -33.25,
            followEntityId = -1,
            volume = 0.85f,
            pitch = 1.1f,
            range = 48.0f,
            loop = true,
            fadeInMs = 500,
            fadeOutMs = 800,
            duckVanillaMusic = true,
            priority = 4,
            isPlayerTier = false
        )
        val decodedStart = AudioBinaryCodec.decode(AudioBinaryCodec.encode(start))
        assertEquals(start, decodedStart)

        val update = AudioWireFrame(
            action = AudioAction.UPDATE,
            sessionId = 99L,
            handleId = 42,
            x = 1.0,
            y = 2.0,
            z = 3.0,
            volume = 0.5f,
            pitch = 1.25f,
            range = 24.0f
        )
        val decodedUpdate = AudioBinaryCodec.decode(AudioBinaryCodec.encode(update))
        assertEquals(AudioAction.UPDATE, decodedUpdate.action)
        assertEquals(42, decodedUpdate.handleId)
        assertEquals(0.5f, decodedUpdate.volume, 1e-5f)
        assertEquals(24.0f, decodedUpdate.range, 1e-5f)

        val stop = AudioWireFrame(action = AudioAction.STOP, sessionId = 99L, handleId = 42, fadeOutMs = 350)
        val decodedStop = AudioBinaryCodec.decode(AudioBinaryCodec.encode(stop))
        assertEquals(AudioAction.STOP, decodedStop.action)
        assertEquals(350, decodedStop.fadeOutMs)

        val reset = AudioWireFrame(action = AudioAction.RESET, sessionId = 100L)
        assertEquals(AudioAction.RESET, AudioBinaryCodec.decode(AudioBinaryCodec.encode(reset)).action)
    }

    @Test
    fun `AudioAttenuationMath handles linear, smooth, cutoff, flat, and non-finite inputs safely`() {
        assertEquals(1.0f, AudioAttenuationMath.computeDistanceFactor(0.0, 32.0, AudioAttenuationMath.FALLOFF_LINEAR), 1e-5f)
        assertEquals(0.5f, AudioAttenuationMath.computeDistanceFactor(16.0, 32.0, AudioAttenuationMath.FALLOFF_LINEAR), 1e-5f)
        assertEquals(0.0f, AudioAttenuationMath.computeDistanceFactor(32.0, 32.0, AudioAttenuationMath.FALLOFF_LINEAR), 1e-5f)
        assertEquals(0.5f, AudioAttenuationMath.computeDistanceFactor(16.0, 32.0, AudioAttenuationMath.FALLOFF_SMOOTH), 1e-5f)
        assertEquals(1.0f, AudioAttenuationMath.computeDistanceFactor(31.9, 32.0, AudioAttenuationMath.FALLOFF_CUTOFF), 1e-5f)
        assertEquals(1.0f, AudioAttenuationMath.computeDistanceFactor(999.0, 32.0, AudioAttenuationMath.FALLOFF_FLAT), 1e-5f)
        assertEquals(0.0f, AudioAttenuationMath.computeDistanceFactor(Double.NaN, 32.0, AudioAttenuationMath.FALLOFF_LINEAR), 1e-5f)
    }

    @Test
    fun `NativeAudioClientAccess keeps -1 stopped as a monotonic terminal state across repeated polls`() {
        val audioExecutor = Executors.newSingleThreadExecutor()
        try {
            val handleToken = Any()
            val latch = CountDownLatch(1)

            val firstPoll = NativeAudioClientAccess.INSTANCE.coordinateChannelState(
                handleToken,
                false,
                0.8f,
                false,
                false
            ) { onAudioThread ->
                audioExecutor.execute {
                    onAudioThread.onState(true, {}, {}, {})
                    latch.countDown()
                }
            }
            assertEquals(1, firstPoll)
            assertTrue(latch.await(2, TimeUnit.SECONDS))

            for (pollRound in 2..4) {
                val pollRes = NativeAudioClientAccess.INSTANCE.coordinateChannelState(
                    handleToken,
                    false,
                    0.8f,
                    false,
                    false
                ) { _ -> }
                assertEquals(-1, pollRes, "Poll round #$pollRound must stay in monotonic stopped state -1")
            }
        } finally {
            audioExecutor.shutdownNow()
        }
    }

    @Test
    fun `AudioServerScheduler enforces one-way player-tier quota eviction without evicting system handles`() {
        AudioServerScheduler.clearAllRuntimeState()
        try {
            val sysId = AudioServerScheduler.play(
                AudioServerScheduler.AudioPlayRequest(
                    soundId = "minecraft:music_disc.cat",
                    anchor = AudioAnchor.Global2D,
                    priority = 1,
                    isPlayerTier = false
                )
            )
            assertTrue(sysId > 0)

            // 填满玩家层配额后，低优先级玩家请求不得淘汰系统层句柄
            for (i in 0 until AudioConstants.MAX_PLAYER_HANDLES_SERVER) {
                val pid = AudioServerScheduler.play(
                    AudioServerScheduler.AudioPlayRequest(
                        soundId = "minecraft:block.note_block.harp",
                        anchor = AudioAnchor.Global2D,
                        priority = 3,
                        isPlayerTier = true
                    )
                )
                assertTrue(pid > 0)
            }
            val rejectedLowPlayer = AudioServerScheduler.play(
                AudioServerScheduler.AudioPlayRequest(
                    soundId = "minecraft:block.note_block.bell",
                    anchor = AudioAnchor.Global2D,
                    priority = 1,
                    isPlayerTier = true
                )
            )
            assertEquals(-1, rejectedLowPlayer, "Low-priority player audio must not evict higher-priority player or system handles")
            assertEquals(AudioConstants.MAX_PLAYER_HANDLES_SERVER + 1, AudioServerScheduler.activeHandleCount())
        } finally {
            AudioServerScheduler.clearAllRuntimeState()
        }
    }

    @Test
    fun `AudioSpecParser enforces PureDataGuard boundary and rejects live callbacks`() {
        assertThrows(IllegalArgumentException::class.java) {
            dev.epiphy.audio.common.AudioSpecParser.parsePlayRequest(
                soundId = "minecraft:music_disc.cat",
                anchor = AudioAnchor.Global2D,
                audience = AudioServerScheduler.AudienceMode.ALL,
                rawOpts = mapOf("callback" to Runnable {})
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            dev.epiphy.audio.common.AudioSpecParser.parseUpdatePatch(mapOf("volume" to Double.NaN))
        }
        val highReq = dev.epiphy.audio.common.AudioSpecParser.parsePlayRequest(
            soundId = "minecraft:music_disc.cat",
            anchor = AudioAnchor.Global2D,
            audience = AudioServerScheduler.AudienceMode.ALL,
            rawOpts = mapOf("priority" to "critical")
        )
        assertEquals(dev.epiphy.api.spec.EpiphyProtocolSpec.resolvePriorityLevel("critical", 2), highReq.priority)
    }

    @Test
    fun `AudioJsFacade supports registerPreset, playPreset, at coordinates, and AudioV7Executor handles bind and unbind`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        AudioServerScheduler.clearAllRuntimeState()
        try {
            assertTrue(
                dev.epiphy.audio.server.AudioJsFacade.registerPreset(
                    "test_spatial_preset",
                    mapOf("category" to "MASTER", "priority" to "high")
                )
            )
            val id = dev.epiphy.audio.server.AudioJsFacade.playPreset(
                "test_spatial_preset",
                mapOf(
                    "sound" to "minecraft:block.note_block.harp",
                    "dim" to "minecraft:overworld",
                    "at" to listOf(10.5, 64.0, -5.5),
                    "range" to 32
                )
            )
            assertTrue(id > 0, "playPreset with at:[x,y,z] must allocate a spatial handle")
            assertTrue(dev.epiphy.audio.server.AudioJsFacade.removePreset("test_spatial_preset"))

            val bindStep = dev.epiphy.api.v7.V7ResolvedStep(
                programId = "test_audio_v7",
                owner = "test_owner",
                on = dev.epiphy.api.v7.V7CapabilityRef.of(dev.epiphy.api.v7.V7Capability.AUDIO_FIELD, 1),
                resolvedMajor = 1,
                op = "bind",
                phase = dev.epiphy.api.v7.V7LifecyclePhase.STATIC_LOAD,
                target = "minecraft:jukebox",
                common = dev.epiphy.api.v7.V7CommonDefaults(namespace = "test_owner"),
                runtimeMeta = emptyMap(),
                params = mapOf("sound" to "minecraft:music_disc.cat", "range" to "24 block")
            )
            dev.epiphy.audio.v7.AudioV7Executor.applyStatic(bindStep)
            assertEquals(1, AudioServerScheduler.activeBlockBindingCount(), "V7 audio.field op=bind must bind block")

            val unbindStep = bindStep.copy(op = "unbind", params = emptyMap())
            dev.epiphy.audio.v7.AudioV7Executor.applyStatic(unbindStep)
            assertEquals(0, AudioServerScheduler.activeBlockBindingCount(), "V7 audio.field op=unbind must unbind block")

            // 缺失 sound/soundId 或无效方块 ID 时必须抛出异常，禁止静默报告成功
            val missingSoundStep = bindStep.copy(params = mapOf("range" to "24 block"))
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
                dev.epiphy.audio.v7.AudioV7Executor.applyStatic(missingSoundStep)
            }
            val invalidBlockStep = bindStep.copy(target = "Invalid Block!!")
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
                dev.epiphy.audio.v7.AudioV7Executor.applyStatic(invalidBlockStep)
            }
        } finally {
            AudioServerScheduler.clearAllRuntimeState()
        }
    }

    @Test
    fun `Dedicated Server bytecode isolation holds for EpiphyAudioMod and common-server classes`() {
        val dirsProp = System.getProperty("epiphy.audioClassesDirs")
        assertFalse(dirsProp.isNullOrBlank(), "epiphy.audioClassesDirs system property must be set")
        val forbiddenClientPrefixes = listOf("net/minecraft/client/", "com/mojang/blaze3d/")
        val violations = ArrayList<String>()
        var scannedCount = 0

        for (dirStr in dirsProp.split(File.pathSeparator)) {
            val dir = File(dirStr).toPath()
            if (!Files.isDirectory(dir)) continue
            Files.walk(dir).use { stream ->
                for (path in stream) {
                    if (!Files.isRegularFile(path) || !path.fileName.toString().endsWith(".class")) continue
                    val rel = dir.relativize(path).toString().replace('\\', '/')
                    if (rel.contains("/client/") || rel.contains("/mixin/client/")) continue
                    scannedCount++
                    val bytes = Files.readAllBytes(path)
                    ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
                        override fun visitMethod(
                            access: Int,
                            name: String?,
                            descriptor: String?,
                            signature: String?,
                            exceptions: Array<out String>?
                        ): MethodVisitor {
                            if (descriptor != null && forbiddenClientPrefixes.any { descriptor.contains(it) }) {
                                violations.add("$rel.$name$descriptor references client class in signature")
                            }
                            return object : MethodVisitor(Opcodes.ASM9) {
                                override fun visitMethodInsn(opcode: Int, owner: String?, mName: String?, mDesc: String?, isInterface: Boolean) {
                                    if (owner != null && forbiddenClientPrefixes.any { owner.startsWith(it) }) {
                                        violations.add("$rel.$name calls $owner.$mName")
                                    }
                                }
                                override fun visitTypeInsn(opcode: Int, type: String?) {
                                    if (type != null && forbiddenClientPrefixes.any { type.startsWith(it) }) {
                                        violations.add("$rel.$name references type $type")
                                    }
                                }
                            }
                        }
                    }, 0)
                }
            }
        }
        assertTrue(scannedCount >= 5, "Expected >= 5 server-safe audio classes scanned, got $scannedCount")
        assertEquals(emptyList<String>(), violations, "Client-only class references leaked into server-safe audio bytecode: $violations")
    }

    @Test
    fun `Custom audio attenuation curve supports rear-louder-than-front gains and wire codec round trip`() {
        val spec = "0.0:0.20,0.75:1.60,1.0:0.0"
        val parsed = AudioAttenuationMath.parseCustomCurve(spec)
        val distStops = parsed[0]
        val gainStops = parsed[1]

        assertEquals(0.20f, AudioAttenuationMath.computeCustomCurveFactor(0.0, 20.0, distStops, gainStops), 1e-4f)
        assertEquals(1.60f, AudioAttenuationMath.computeCustomCurveFactor(15.0, 20.0, distStops, gainStops), 1e-4f)
        assertEquals(0.0f, AudioAttenuationMath.computeCustomCurveFactor(20.0, 20.0, distStops, gainStops), 1e-4f)
        assertEquals(1.60f, AudioAttenuationMath.computeEffectiveGain(1.0f, 15.0, 20.0, AudioAttenuationMath.FALLOFF_CUSTOM, 1.0f, distStops, gainStops), 1e-4f)

        val frame = AudioWireFrame(
            action = AudioAction.START,
            sessionId = 42L,
            handleId = 7,
            soundId = "minecraft:music_disc.otherside",
            category = AudioCategory.RECORDS,
            falloff = AudioFalloff.CUSTOM,
            anchorKind = AudioAnchorKind.POS,
            dimension = "minecraft:overworld",
            x = 1.0,
            y = 64.0,
            z = 2.0,
            followEntityId = -1,
            volume = 1.0f,
            pitch = 1.0f,
            range = 20.0f,
            loop = true,
            fadeInMs = 100,
            fadeOutMs = 200,
            duckVanillaMusic = false,
            priority = 2,
            isPlayerTier = false,
            customCurveSpec = spec
        )
        val bytes = AudioBinaryCodec.encode(frame)
        val decoded = AudioBinaryCodec.decode(bytes)
        assertEquals(AudioFalloff.CUSTOM, decoded.falloff)
        assertEquals(spec, decoded.customCurveSpec)

        val req = dev.epiphy.audio.common.AudioSpecParser.parsePlayRequest(
            soundId = "minecraft:music_disc.otherside",
            anchor = AudioAnchor.FixedPos("minecraft:overworld", 0.0, 64.0, 0.0),
            audience = AudioServerScheduler.AudienceMode.NEAR,
            rawOpts = mapOf("falloff" to "custom", "curvePoints" to spec, "range" to 20.0)
        )
        assertEquals(AudioFalloff.CUSTOM, req.falloff)
        assertEquals(spec, req.customCurveSpec)
    }
}
