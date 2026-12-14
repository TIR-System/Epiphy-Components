// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d

import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import dev.epiphy.api.module.EpiphyModuleDescriptor
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.track.SceneVarValue
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7Program
import dev.epiphy.api.v7.V7Values
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.surface2d.client.fbo.FboCachePool
import dev.epiphy.surface2d.client.hook.GuiInterceptionHooks
import dev.epiphy.surface2d.client.scene.RichTextLayoutCompiler
import dev.epiphy.surface2d.client.scene.Surface2DClientEngine
import dev.epiphy.surface2d.client.text.GlyphCaptureBackend
import dev.epiphy.surface2d.client.text.NativeTextBatchEngine
import dev.epiphy.surface2d.common.FillSpec
import dev.epiphy.surface2d.common.ParallaxLayer
import dev.epiphy.surface2d.common.Surface2DBinaryCodec
import dev.epiphy.surface2d.common.Surface2DEnvelopeParser
import dev.epiphy.surface2d.common.SurfaceAction
import dev.epiphy.surface2d.common.SurfaceCarrier
import dev.epiphy.surface2d.common.SurfaceLifeMode
import dev.epiphy.surface2d.common.SurfaceNode
import dev.epiphy.surface2d.common.WorldPlaneClickPayload
import java.util.function.Supplier
import dev.epiphy.surface2d.server.Surface2DBlockTracker
import dev.epiphy.surface2d.server.Surface2DServerDispatcher
import dev.epiphy.surface2d.v7.Surface2DBlockV7Executor
import dev.epiphy.surface2d.v7.Surface2DClientBridgeHooks
import dev.epiphy.surface2d.v7.Surface2DHudV7Executor
import net.minecraft.SharedConstants
import net.minecraft.client.gui.Font
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderType
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.Bootstrap
import org.joml.Matrix4f
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * `epiphy-surface2d` 纯原生独立模块回归测试（零脚本引擎依赖）：
 * 1. 全包 Dedicated Server 字节码隔离检查（覆盖 `EpiphySurface2DMod`、`config`、`common`、`server`、`v7` 全部编译类）；
 * 2. 界面隔离纹理重映射、FBO 分桶对齐、字形图集分桶合批、打字机切片、描边档位与淡出几何；
 * 3. 纯数据归一化解析器（拒绝可执行闭包）、紧凑二进制帧往返无损编解码、富文本内联标签排版、客户端队列原地合并与 V7 执行器闭环。
 */
class Surface2DModuleRegressionTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrapMinecraft() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }
    }

    private class DummyRenderType(name: String) : RenderType(
        name,
        DefaultVertexFormat.POSITION_COLOR_TEX,
        VertexFormat.Mode.QUADS,
        256,
        false,
        false,
        Runnable {},
        Runnable {}
    )

    private class RecordingBufferSource : MultiBufferSource {
        var getBufferCallCount: Int = 0
        private val buckets = IdentityHashMap<RenderType, Int>()

        override fun getBuffer(renderType: RenderType): VertexConsumer {
            getBufferCallCount++
            buckets[renderType] = (buckets[renderType] ?: 0) + 1
            return object : VertexConsumer {
                override fun vertex(x: Double, y: Double, z: Double): VertexConsumer = this
                override fun color(r: Int, g: Int, b: Int, a: Int): VertexConsumer = this
                override fun uv(u: Float, v: Float): VertexConsumer = this
                override fun overlayCoords(u: Int, v: Int): VertexConsumer = this
                override fun uv2(u: Int, v: Int): VertexConsumer = this
                override fun normal(x: Float, y: Float, z: Float): VertexConsumer = this
                override fun defaultColor(r: Int, g: Int, b: Int, a: Int) {}
                override fun unsetDefaultColor() {}
                override fun endVertex() {}
            }
        }
    }

    @AfterEach
    fun tearDown() {
        GuiInterceptionHooks.activeScreenSupplierForTest = null
        GuiInterceptionHooks.clearAllTextureRemaps()
        GuiInterceptionHooks.resetCircuitBreaker()
        NativeTextBatchEngine.INSTANCE.optionalBackend = null
        NativeTextBatchEngine.INSTANCE.clearCache()
        Surface2DClientEngine.clearAll()
        Surface2DServerDispatcher.clearAll()
        Surface2DBlockTracker.clearRuntimeWorldState()
        EpiphyBridgeRegistry.setClientDistOverrideForTest(null)
        dev.epiphy.surface2d.config.Surface2DConfig.outlineQualityLevel = 3
    }

    @Test
    fun `all non-client Surface2D packages contain zero client-only class references for Dedicated Server safety`() {
        val rawDirs = System.getProperty("epiphy.surface2dClassesDirs").orEmpty()
        val roots = rawDirs.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
        val forbiddenClientPrefixes = listOf(
            "net/minecraft/client/",
            "com/mojang/blaze3d/",
            "net/minecraftforge/client/event/"
        )

        var scannedServerSafeClasses = 0
        for (root in roots) {
            val s2dRoot = root.resolve("dev/epiphy/surface2d")
            if (!Files.isDirectory(s2dRoot)) continue
            Files.walk(s2dRoot).use { stream ->
                for (clsFile in stream) {
                    if (!Files.isRegularFile(clsFile) || !clsFile.fileName.toString().endsWith(".class")) continue
                    val rel = root.relativize(clsFile).toString().replace('\\', '/')
                    if (rel.startsWith("dev/epiphy/surface2d/client/") || rel.startsWith("dev/epiphy/surface2d/mixin/client/")) {
                        continue
                    }
                    scannedServerSafeClasses++
                    val refs = LinkedHashSet<String>()
                    ClassReader(Files.readAllBytes(clsFile)).accept(object : ClassVisitor(Opcodes.ASM9) {
                        override fun visitMethod(access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor {
                            descriptor?.let { refs.add(it) }
                            return object : MethodVisitor(Opcodes.ASM9) {
                                override fun visitMethodInsn(opcode: Int, owner: String?, name: String?, descriptor: String?, isInterface: Boolean) {
                                    owner?.let { refs.add(it) }
                                    descriptor?.let { refs.add(it) }
                                }
                                override fun visitFieldInsn(opcode: Int, owner: String?, name: String?, descriptor: String?) {
                                    owner?.let { refs.add(it) }
                                    descriptor?.let { refs.add(it) }
                                }
                                override fun visitTypeInsn(opcode: Int, type: String?) {
                                    type?.let { refs.add(it) }
                                }
                            }
                        }
                    }, 0)

                    for (r in refs) {
                        for (prefix in forbiddenClientPrefixes) {
                            assertFalse(r.contains(prefix), "Dedicated Server safety violation in $rel -> $r")
                        }
                    }
                }
            }
        }
        assertTrue(scannedServerSafeClasses >= 12, "Expected at least 12 non-client Surface2D classes, scanned $scannedServerSafeClasses")
    }

    @Test
    fun `GuiInterceptionHooks isolates texture remaps per Screen instance without clobbering nested parent screens`() {
        val origTex = ResourceLocation("minecraft", "textures/gui/container/inventory.png")
        val repA = ResourceLocation("epiphy", "textures/gui/remap_a.png")
        val repB = ResourceLocation("epiphy", "textures/gui/remap_b.png")

        var currentScreen: Any? = null
        GuiInterceptionHooks.activeScreenSupplierForTest = Supplier { currentScreen }

        GuiInterceptionHooks.setTextureRemap(origTex, repA)
        assertFalse(GuiInterceptionHooks.hasTextureRemaps)

        val screenA = Any()
        val screenB = Any()
        val screenUnmapped = Any()

        currentScreen = screenA
        GuiInterceptionHooks.setTextureRemap(origTex, repA)
        assertEquals(repA, GuiInterceptionHooks.remapTexture(origTex))

        currentScreen = screenB
        assertEquals(origTex, GuiInterceptionHooks.remapTexture(origTex))
        GuiInterceptionHooks.setTextureRemap(origTex, repB)
        assertEquals(repB, GuiInterceptionHooks.remapTexture(origTex))

        currentScreen = screenUnmapped
        assertEquals(origTex, GuiInterceptionHooks.remapTexture(origTex))

        GuiInterceptionHooks.onScreenClosing(screenB)
        currentScreen = screenA
        assertEquals(repA, GuiInterceptionHooks.remapTexture(origTex))

        GuiInterceptionHooks.onScreenClosing(screenA)
        assertFalse(GuiInterceptionHooks.hasTextureRemaps)
        assertEquals(origTex, GuiInterceptionHooks.remapTexture(origTex))

        assertEquals(32, FboCachePool.alignBucketDim(1))
        assertEquals(64, FboCachePool.alignBucketDim(45))
        assertEquals(2048, FboCachePool.alignBucketDim(9999))
    }

    @Test
    fun `NativeTextBatchEngine buckets multi-atlas glyphs, enables SDF on tilted items, and refreshes capture per render frame`() {
        val atlases = arrayOf(
            DummyRenderType("epiphy_s2d_atlas_0"),
            DummyRenderType("epiphy_s2d_atlas_1"),
            DummyRenderType("epiphy_s2d_atlas_2")
        )
        val captureCalls = AtomicInteger(0)
        val preferSdfObserved = ArrayList<Boolean>()

        NativeTextBatchEngine.INSTANCE.optionalBackend = object : GlyphCaptureBackend {
            override fun currentEpoch(): Int = 1
            override fun captureGlyphs(
                font: Font?, rawText: String, seeThrough: Boolean, preferSdf: Boolean,
                capturer: MultiBufferSource, sentinelR: Int, sentinelG: Int, sentinelB: Int
            ): Boolean {
                captureCalls.incrementAndGet()
                preferSdfObserved.add(preferSdf)
                val vc = capturer.getBuffer(atlases[rawText.hashCode().ushr(1) % atlases.size])
                vc.vertex(0.0, 0.0, 0.0).color(sentinelR, sentinelG, sentinelB, 255).uv(0f, 0f).endVertex()
                vc.vertex(0.0, 8.0, 0.0).color(sentinelR, sentinelG, sentinelB, 255).uv(0f, 1f).endVertex()
                vc.vertex(6.0, 8.0, 0.0).color(sentinelR, sentinelG, sentinelB, 255).uv(1f, 1f).endVertex()
                vc.vertex(6.0, 0.0, 0.0).color(sentinelR, sentinelG, sentinelB, 255).uv(1f, 0f).endVertex()
                return true
            }
        }

        val units = (0 until 30).map { idx ->
            mapOf(
                "rawText" to (if (idx == 0) "§bA" else "DUP_${idx % 5}"),
                "isMerged" to false,
                "isBlank" to false,
                "visIndex" to idx,
                "visStart" to idx,
                "visEnd" to (idx + 1),
                "baseX" to (idx * 7.0f),
                "baseY" to 10.0f,
                "w" to 6.0f,
                "charScale" to 1.0f,
                "color" to 0xFF8020,
                "shakeFlag" to 1,
                "outlineMode" to "none",
                "outlineColor" to -1,
                "cSeed" to (idx * 13.7 + 1.0),
                "periodMs" to 800.0,
                "phaseOff" to 0.0
            )
        }

        val scene = NativeTextBatchEngine.INSTANCE.compileScene(
            units, true, 800.0, 0, 1.0, 1.0, 0.5, 0.5, 0.0, 0.25, false, 0.12, 0.35, 3.5, 4.0
        )

        NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        val recorder = RecordingBufferSource()
        val cos8 = cos(Math.toRadians(-8.0)).toFloat()
        val sin8 = sin(Math.toRadians(-8.0)).toFloat()
        assertTrue(
            NativeTextBatchEngine.INSTANCE.renderScene(
                scene, Matrix4f(), recorder, null, false,
                0, 30, 120.0, 1.2, true, false, "none", -1, 0.0f, false, "shrink", 0.0f,
                100.0f, 200.0f, cos8, -sin8, sin8, cos8, 1920.0f, 1080.0f, 32.0f
            )
        )
        assertEquals(3, recorder.getBufferCallCount)
        assertEquals(6, captureCalls.get())
        assertTrue(preferSdfObserved.all { it })

        NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        NativeTextBatchEngine.INSTANCE.renderScene(
            scene, Matrix4f(), RecordingBufferSource(), null, false,
            0, 30, 136.0, 1.2, true, false, "none", -1, 0.0f, false, "shrink", 0.0f,
            100.0f, 200.0f, cos8, -sin8, sin8, cos8, 1920.0f, 1080.0f, 32.0f
        )
        assertEquals(12, captureCalls.get())
    }

    @Test
    fun `NativeTextBatchEngine per-char shake kinematics stay deterministic and bounded across omni, horizontal_step, and smooth styles`() {
        val unitAtlas = DummyRenderType("eq_text_atlas")
        installUnitGlyphBackend(unitAtlas)

        for (styleCode in listOf(0, 1, 2)) {
            val units = (0 until 6).map { idx ->
                mapOf(
                    "rawText" to "G$idx",
                    "isMerged" to false,
                    "isBlank" to false,
                    "visIndex" to idx,
                    "visStart" to idx,
                    "visEnd" to (idx + 1),
                    "baseX" to (idx * 10.0f),
                    "baseY" to 20.0f,
                    "w" to 6.0f,
                    "charScale" to 1.0f,
                    "color" to 0xFFFFFF,
                    "shakeFlag" to 1,
                    "outlineMode" to "none",
                    "outlineColor" to -1,
                    "cSeed" to (37.0 + idx * 31.73),
                    "periodMs" to 800.0,
                    "phaseOff" to 0.0
                )
            }

            val scene = NativeTextBatchEngine.INSTANCE.compileScene(
                units, true, 800.0, styleCode,
                0.32, 0.24, 0.88, 0.0, 0.0, 0.38, false, 0.16, 0.26, 4.5, 4.5
            )

            for (ageMs in listOf(0.0, 95.0, 260.0, 800.0, 1135.0)) {
                val runA = ArrayList<EmittedQuadRecord>()
                val runB = ArrayList<EmittedQuadRecord>()
                NativeTextBatchEngine.INSTANCE.beginRenderFrame()
                assertTrue(
                    NativeTextBatchEngine.INSTANCE.renderScene(
                        scene, Matrix4f(), createQuadRecorder(runA), null, false,
                        0, 6, ageMs, 1.15, true, false, "none", -1, 0.0f,
                        false, "shrink", 0.0f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f
                    )
                )
                NativeTextBatchEngine.INSTANCE.beginRenderFrame()
                assertTrue(
                    NativeTextBatchEngine.INSTANCE.renderScene(
                        scene, Matrix4f(), createQuadRecorder(runB), null, false,
                        0, 6, ageMs, 1.15, true, false, "none", -1, 0.0f,
                        false, "shrink", 0.0f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f
                    )
                )
                assertEquals(6, runA.size)
                assertEquals(runA, runB, "Per-char shake kinematics must be pure and repeatable for styleCode=$styleCode, ageMs=$ageMs")
                for (i in 0 until 6) {
                    val dx = runA[i].x0 - (i * 10.0f)
                    val dy = runA[i].y0 - 20.0f
                    assertTrue(abs(dx) <= 4.501f && abs(dy) <= 4.501f, "Offset exceeded configured clamp bounds: dx=$dx, dy=$dy")
                }
            }
        }
    }

    @Test
    fun `Surface2DEnvelopeParser and Surface2DBinaryCodec round-trip full scene trees, tracks, short patches, and reject non-pure closures`() {
        assertThrows(IllegalArgumentException::class.java) {
            Surface2DEnvelopeParser.parsePureEnvelope(
                mapOf("title" to "bad", "callback" to Runnable {})
            )
        }

        val rawPush = mapOf(
            "act" to "push",
            "carrier" to "world_plane",
            "ns" to "epiphy_test",
            "group" to "holo",
            "id" to "panel_alpha",
            "lifeMode" to "persistent",
            "zIndex" to 120,
            "cachePolicy" to "subtree_on_patch",
            "at" to listOf(12.5, 70.0, -34.25),
            "facing" to "vertical",
            "xray" to true,
            "interactive" to true,
            "text" to "§b<b>Core</b> <glow=#FF3366>Alert</glow>",
            "subtitle" to "Sub line",
            "size" to 1.25,
            "tilt" to -12.0,
            "outline" to "glow",
            "outlineColor" to "#D82038",
            "texMap" to mapOf("minecraft:textures/gui/a.png" to "epiphy:textures/gui/b.png"),
            "vars" to mapOf("progress" to 0.75, "label" to "READY", "armed" to true),
            "tracks" to mapOf(
                "progressSmooth" to mapOf("mode" to "lerp", "source" to "progress", "durationMs" to 240, "easing" to "out_cubic"),
                "progressTrail" to mapOf("mode" to "trail", "source" to "progress", "delayMs" to 300, "speed" to 0.9),
                "pulse" to mapOf("mode" to "impulse", "onChange" to "\$label", "initPeak" to 1.0, "decayMs" to 420)
            ),
            "layers" to listOf(
                mapOf(
                    "kind" to "group",
                    "id" to "root_grp",
                    "x" to -40,
                    "y" to -10,
                    "items" to listOf(
                        mapOf(
                            "kind" to "rect",
                            "id" to "bar",
                            "w" to 160,
                            "h" to 14,
                            "clip" to mapOf("dir" to "left", "ratio" to "\$progressSmooth", "mode" to "local"),
                            "bind" to mapOf("x" to mapOf("var" to "progress", "mult" to 20.0), "stepHz" to 9, "jitterX" to 1.5),
                            "fill" to mapOf(
                                "mode" to "parallax",
                                "bloomWidth" to 16,
                                "bloomColor" to 0xE0FFFFFF.toInt(),
                                "layers" to listOf(
                                    mapOf("kind" to "gradient", "from" to 0x174A5A, "mid" to 0x26A69A, "to" to 0x80DEEA, "midPos" to 0.6),
                                    mapOf("kind" to "ripples", "rows" to 3, "segments" to 5, "speedX" to 18)
                                )
                            )
                        ),
                        mapOf(
                            "kind" to "rect",
                            "id" to "shd_box",
                            "w" to 48,
                            "h" to 12,
                            "fill" to mapOf(
                                "mode" to "shader",
                                "shaderId" to "epiphy:ui_masked_fill",
                                "texture" to "epiphy:textures/effect/white_pixel.png",
                                "uniforms" to mapOf("MaskThreshold" to listOf(0.45, 0.55))
                            )
                        ),
                        mapOf("kind" to "text", "id" to "lbl", "x" to 4, "y" to 2, "text" to "\$label", "tint" to "#4DD0E1")
                    )
                )
            )
        )

        val parsed = Surface2DEnvelopeParser.parsePureEnvelope(rawPush)
        assertEquals(SurfaceAction.PUSH, parsed.action)
        assertEquals(SurfaceCarrier.WORLD_PLANE, parsed.surface)
        assertEquals("epiphy_test", parsed.namespace)
        assertEquals("panel_alpha", parsed.slotId)
        assertEquals(SurfaceLifeMode.PERSISTENT, parsed.lifeMode)
        assertEquals(12.5, parsed.worldX, 1e-6)
        assertEquals(1, parsed.nodes.size)
        val grp = parsed.nodes.first() as SurfaceNode.Group
        assertEquals(3, grp.children.size)
        val pFill = (grp.children[0] as SurfaceNode.Rect).fill as FillSpec.Parallax
        assertTrue(pFill.layers[0] is ParallaxLayer.Gradient)
        assertTrue(pFill.layers[1] is ParallaxLayer.Ripples)
        val sFill = (grp.children[1] as SurfaceNode.Rect).fill as FillSpec.Shader
        assertEquals("epiphy:ui_masked_fill", sFill.shaderId)
        assertEquals(listOf(0.45f, 0.55f), sFill.uniforms["MaskThreshold"])

        val encoded = Surface2DBinaryCodec.encodeFrame(parsed)
        val decoded = Surface2DBinaryCodec.decodeFrame(encoded)
        assertEquals(parsed, decoded)

        // 短 PATCH 帧编解码
        val patchEnv = Surface2DEnvelopeParser.parsePureEnvelope(
            mapOf("action" to "patch", "namespace" to "epiphy_test", "slotId" to "panel_alpha", "vars" to mapOf("progress" to 0.42)),
            SurfaceAction.PATCH
        )
        val patchBytes = Surface2DBinaryCodec.encodeFrame(patchEnv)
        assertTrue(patchBytes.size < encoded.size / 3, "Short PATCH frame (${patchBytes.size}B) should be much smaller than full PUSH (${encoded.size}B)")
        assertEquals(patchEnv, Surface2DBinaryCodec.decodeFrame(patchBytes))

        // 点击帧编解码
        val click = WorldPlaneClickPayload("epiphy_test", "panel_alpha", 18.5f, -6.25f, 0)
        assertEquals(click, Surface2DBinaryCodec.decodeClick(Surface2DBinaryCodec.encodeClick(click)))
    }

    @Test
    fun `RichTextLayoutCompiler, Surface2DClientEngine queue coalescing, and V7 surface2d executors operate end to end`() {
        EpiphyBridgeRegistry.setClientDistOverrideForTest { true }
        Surface2DClientBridgeHooks.enqueueLocalEnvelope = Surface2DClientEngine::enqueueEnvelope
        Surface2DClientBridgeHooks.clearLocalByNamespace = Surface2DClientEngine::clearByOwnerNamespace

        EpiphyModuleRegistry.register(
            EpiphyModuleDescriptor(
                moduleId = EpiphySurface2DMod.ID,
                displayName = "Epiphy Surface2D",
                version = "0.1.0",
                capabilities = setOf("surface2d.compositor"),
                capabilityContracts = mapOf(
                    V7Capability.SURFACE2D_HUD.id to setOf(1),
                    V7Capability.SURFACE2D_BLOCK.id to setOf(1)
                )
            )
        )
        EpiphyRuntime.v7Runtime.registerExecutor(V7Capability.SURFACE2D_HUD, Surface2DHudV7Executor)
        EpiphyRuntime.v7Runtime.registerExecutor(V7Capability.SURFACE2D_BLOCK, Surface2DBlockV7Executor)

        try {
            val manifest = V7Program.create(owner = "epiphy", programId = "s2d_v7_e2e") {
                commonDefaults(namespace = "epiphy_e2e", group = "hud_grp")
                runtimeDefaults(tier = "system", lifeMode = "channel", priority = 6, renderPriority = 50, cost = 4)
                step(
                    on = "surface2d.block@1",
                    op = "bind",
                    target = "minecraft:beacon",
                    params = mapOf(
                        "radius" to V7Values.blocks(24.0),
                        "interval" to V7Values.ticks(80.0),
                        "textPool" to listOf("Signal for {random_player}")
                    )
                )
                step(
                    on = "surface2d.hud@1",
                    op = "open",
                    target = "tlm_main",
                    params = mapOf(
                        "text" to "<b>SYSTEM</b> <scale=1.25>ONLINE</scale>",
                        "duration" to V7Values.ticks(60.0),
                        "vars" to mapOf("hp" to 1.0)
                    )
                )
            }

            val loadReport = EpiphyRuntime.v7Runtime.loadBatch(listOf(manifest))
            assertTrue(loadReport.valid, "Expected V7 manifest to load cleanly, errors=${loadReport.errors}")
            assertTrue("minecraft:beacon" in Surface2DBlockTracker.boundBlockIds())

            // 触发运行期 HUD 步骤 -> 进入客户端队列
            assertEquals(1, EpiphyRuntime.v7Runtime.triggerRuntimeSteps("s2d_v7_e2e"))

            // 连续入队两条未消费的同 slotId PATCH -> 自动在队列内原地合并最新键值
            Surface2DClientEngine.enqueueEnvelope(
                Surface2DEnvelopeParser.parsePureEnvelope(
                    mapOf("action" to "patch", "namespace" to "epiphy_e2e", "slotId" to "tlm_main", "vars" to mapOf("hp" to 0.65, "tag" to "S1")),
                    SurfaceAction.PATCH
                )
            )
            Surface2DClientEngine.enqueueEnvelope(
                Surface2DEnvelopeParser.parsePureEnvelope(
                    mapOf("action" to "patch", "namespace" to "epiphy_e2e", "slotId" to "tlm_main", "vars" to mapOf("hp" to 0.30)),
                    SurfaceAction.PATCH
                )
            )

            Surface2DClientEngine.pumpQueueAndLifecycle(nowMs = 1_000.0, screenW = 960, font = null)
            val snaps = Surface2DClientEngine.activeSnapshotsForTest()
            assertEquals(1, snaps.size)
            val inst = snaps.first()
            assertEquals(SceneVarValue.Num(0.30), inst.vars["hp"])
            assertEquals(SceneVarValue.Text("S1"), inst.vars["tag"])
            assertNotNull(inst.textCompiled?.mainScene)
            assertEquals(13, inst.textCompiled?.mainVisCount) // "SYSTEM ONLINE" = 6 + 1 + 6 = 13

            // 撤销 V7 程序 -> 同步摘除方块绑定与活跃 HUD 实例
            assertTrue(EpiphyRuntime.v7Runtime.revokeProgram("s2d_v7_e2e"))
            assertFalse("minecraft:beacon" in Surface2DBlockTracker.boundBlockIds())
            assertEquals(0, Surface2DClientEngine.activeCount())
        } finally {
            EpiphyRuntime.v7Runtime.revokeProgram("s2d_v7_e2e")
            EpiphyRuntime.v7Runtime.unregisterExecutor(V7Capability.SURFACE2D_HUD)
            EpiphyRuntime.v7Runtime.unregisterExecutor(V7Capability.SURFACE2D_BLOCK)
        }
    }

    private data class EmittedQuadRecord(
        val x0: Float,
        val y0: Float,
        val z0: Float,
        val r: Int,
        val g: Int,
        val b: Int,
        val a: Int
    )

    private fun installUnitGlyphBackend(atlas: RenderType, capturedTexts: MutableList<String>? = null) {
        NativeTextBatchEngine.INSTANCE.optionalBackend = object : GlyphCaptureBackend {
            override fun currentEpoch(): Int = 1
            override fun captureGlyphs(
                font: Font?, rawText: String, seeThrough: Boolean, preferSdf: Boolean,
                capturer: MultiBufferSource, sentinelR: Int, sentinelG: Int, sentinelB: Int
            ): Boolean {
                capturedTexts?.add(rawText)
                val vc = capturer.getBuffer(atlas)
                vc.vertex(0.0, 0.0, 0.0).color(sentinelR, sentinelG, sentinelB, 255).uv(0f, 0f).endVertex()
                vc.vertex(0.0, 8.0, 0.0).color(sentinelR, sentinelG, sentinelB, 255).uv(0f, 1f).endVertex()
                vc.vertex(6.0, 8.0, 0.0).color(sentinelR, sentinelG, sentinelB, 255).uv(1f, 1f).endVertex()
                vc.vertex(6.0, 0.0, 0.0).color(sentinelR, sentinelG, sentinelB, 255).uv(1f, 0f).endVertex()
                return true
            }
        }
    }

    private fun createQuadRecorder(out: MutableList<EmittedQuadRecord>): MultiBufferSource {
        var vIdx = 0
        return MultiBufferSource {
            object : VertexConsumer {
                private var lx = 0f; private var ly = 0f; private var lz = 0f
                private var cr = 0; private var cg = 0; private var cb = 0; private var ca = 0
                override fun vertex(x: Double, y: Double, z: Double): VertexConsumer {
                    lx = x.toFloat(); ly = y.toFloat(); lz = z.toFloat(); return this
                }
                override fun color(r: Int, g: Int, b: Int, a: Int): VertexConsumer {
                    cr = r; cg = g; cb = b; ca = a; return this
                }
                override fun uv(u: Float, v: Float): VertexConsumer = this
                override fun overlayCoords(u: Int, v: Int): VertexConsumer = this
                override fun uv2(u: Int, v: Int): VertexConsumer = this
                override fun normal(x: Float, y: Float, z: Float): VertexConsumer = this
                override fun defaultColor(r: Int, g: Int, b: Int, a: Int) {}
                override fun unsetDefaultColor() {}
                override fun endVertex() {
                    if ((vIdx and 3) == 0) {
                        out.add(EmittedQuadRecord(lx, ly, lz, cr, cg, cb, ca))
                    }
                    vIdx++
                }
            }
        }
    }

    @Test
    fun `Surface2D typewriter slicing matches expected visibility window across merged subFrags and single-char nodes`() {
        val atlas = DummyRenderType("eq_typewriter_atlas")
        val captured = ArrayList<String>()
        installUnitGlyphBackend(atlas, captured)

        val subFrags = listOf(
            mapOf("rawText" to "你", "isBlank" to false, "visIndex" to 0, "baseX" to 0.0f, "baseY" to 10.0f, "w" to 8.0f, "charScale" to 1.0f, "color" to 0xFFFFFF, "outlineMode" to "inherit", "outlineColor" to -1),
            mapOf("rawText" to "好", "isBlank" to false, "visIndex" to 1, "baseX" to 8.0f, "baseY" to 10.0f, "w" to 8.0f, "charScale" to 1.0f, "color" to 0xFFFFFF, "outlineMode" to "inherit", "outlineColor" to -1),
            mapOf("rawText" to "!", "isBlank" to false, "visIndex" to 2, "baseX" to 16.0f, "baseY" to 10.0f, "w" to 4.0f, "charScale" to 1.0f, "color" to 0xFFFFFF, "outlineMode" to "inherit", "outlineColor" to -1)
        )
        val units = listOf(
            mapOf(
                "rawText" to "你好!", "isMerged" to true, "isBlank" to false,
                "visIndex" to 0, "visStart" to 0, "visEnd" to 3,
                "baseX" to 0.0f, "baseY" to 10.0f, "w" to 20.0f, "charScale" to 1.0f,
                "color" to 0xFFFFFF, "shakeFlag" to 0, "outlineMode" to "inherit", "outlineColor" to -1,
                "subFrags" to subFrags
            ),
            mapOf(
                "rawText" to " ", "isMerged" to false, "isBlank" to true,
                "visIndex" to 3, "visStart" to 3, "visEnd" to 4,
                "baseX" to 20.0f, "baseY" to 10.0f, "w" to 4.0f, "charScale" to 1.0f,
                "color" to 0xFFFFFF, "shakeFlag" to 0, "outlineMode" to "inherit", "outlineColor" to -1
            ),
            mapOf(
                "rawText" to "A", "isMerged" to false, "isBlank" to false,
                "visIndex" to 4, "visStart" to 4, "visEnd" to 5,
                "baseX" to 24.0f, "baseY" to 10.0f, "w" to 6.0f, "charScale" to 1.0f,
                "color" to 0x44CCFF, "shakeFlag" to 0, "outlineMode" to "inherit", "outlineColor" to -1
            ),
            mapOf(
                "rawText" to "B", "isMerged" to false, "isBlank" to false,
                "visIndex" to 5, "visStart" to 5, "visEnd" to 6,
                "baseX" to 30.0f, "baseY" to 10.0f, "w" to 6.0f, "charScale" to 1.0f,
                "color" to 0x44CCFF, "shakeFlag" to 0, "outlineMode" to "inherit", "outlineColor" to -1
            )
        )
        val scene = NativeTextBatchEngine.INSTANCE.compileScene(
            units, false, 800.0, 0, 1.0, 1.0, 0.5, 0.5, 0.0, 0.25, false, 0.12, 0.35, 0.0, 0.0
        )

        val quadsEmpty = ArrayList<EmittedQuadRecord>()
        NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        assertTrue(
            NativeTextBatchEngine.INSTANCE.renderScene(
                scene, Matrix4f(), createQuadRecorder(quadsEmpty), null, false,
                0, 0, 100.0, 0.0, false, false, "none", -1, 0.0f,
                false, "shrink", 0.0f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f
            )
        )
        assertEquals(0, quadsEmpty.size)

        captured.clear()
        val quadsMid = ArrayList<EmittedQuadRecord>()
        NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        assertTrue(
            NativeTextBatchEngine.INSTANCE.renderScene(
                scene, Matrix4f(), createQuadRecorder(quadsMid), null, false,
                0, 2, 100.0, 0.0, false, false, "none", -1, 0.0f,
                false, "shrink", 0.0f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f
            )
        )
        assertEquals(listOf("你", "好"), captured)
        assertEquals(2, quadsMid.size)
        assertEquals(0.0f, quadsMid[0].x0, 1e-3f)
        assertEquals(8.0f, quadsMid[1].x0, 1e-3f)

        captured.clear()
        val quadsHeadTrim = ArrayList<EmittedQuadRecord>()
        NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        assertTrue(
            NativeTextBatchEngine.INSTANCE.renderScene(
                scene, Matrix4f(), createQuadRecorder(quadsHeadTrim), null, false,
                1, 5, 100.0, 0.0, false, false, "none", -1, 0.0f,
                false, "char_first", 0.0f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f
            )
        )
        assertEquals(listOf("好", "!", "A"), captured)
        assertEquals(3, quadsHeadTrim.size)
        assertEquals(24.0f, quadsHeadTrim[2].x0, 1e-3f)

        captured.clear()
        val quadsFull = ArrayList<EmittedQuadRecord>()
        NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        assertTrue(
            NativeTextBatchEngine.INSTANCE.renderScene(
                scene, Matrix4f(), createQuadRecorder(quadsFull), null, false,
                0, 6, 100.0, 0.0, false, false, "none", -1, 0.0f,
                false, "shrink", 0.0f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f
            )
        )
        assertEquals(listOf("你好!", "A", "B"), captured)
        assertEquals(3, quadsFull.size)
    }

    @Test
    fun `Surface2D outline matrix matches quad counts and color inheritance across quality tiers and modes`() {
        val atlas = DummyRenderType("eq_outline_atlas")
        installUnitGlyphBackend(atlas)

        val units = listOf(
            mapOf(
                "rawText" to "X", "isMerged" to false, "isBlank" to false,
                "visIndex" to 0, "visStart" to 0, "visEnd" to 1,
                "baseX" to 50.0f, "baseY" to 30.0f, "w" to 6.0f, "charScale" to 1.0f,
                "color" to 0x33AAFF, "shakeFlag" to 0, "outlineMode" to "inherit", "outlineColor" to -1
            )
        )
        val scene = NativeTextBatchEngine.INSTANCE.compileScene(
            units, false, 800.0, 0, 1.0, 1.0, 0.5, 0.5, 0.0, 0.25, false, 0.12, 0.35, 0.0, 0.0
        )

        fun runOutlineCase(quality: Int, mode: String, outlineColor: Int, outlineWidth: Float, shadow: Boolean): List<EmittedQuadRecord> {
            dev.epiphy.surface2d.config.Surface2DConfig.outlineQualityLevel = quality
            val out = ArrayList<EmittedQuadRecord>()
            NativeTextBatchEngine.INSTANCE.beginRenderFrame()
            assertTrue(
                NativeTextBatchEngine.INSTANCE.renderScene(
                    scene, Matrix4f(), createQuadRecorder(out), null, false,
                    0, 1, 100.0, 0.0, false, shadow, mode, outlineColor, outlineWidth,
                    false, "shrink", 0.0f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f
                )
            )
            return out
        }

        assertEquals(2, runOutlineCase(0, "stroke", -1, 1.2f, shadow = true).size)

        val glowQuads = runOutlineCase(3, "glow", -1, 1.0f, shadow = true)
        assertEquals(5, glowQuads.size)
        assertEquals(0x33, glowQuads[0].r)
        assertEquals(0xAA, glowQuads[0].g)
        assertEquals(0xFF, glowQuads[0].b)

        val strokeQ1 = runOutlineCase(1, "stroke", -1, 1.2f, shadow = true)
        assertEquals(5, strokeQ1.size)
        assertEquals(0x05, strokeQ1[0].r)
        assertEquals(0x0A, strokeQ1[0].g)
        assertEquals(0x10, strokeQ1[0].b)

        assertEquals(9, runOutlineCase(2, "stroke", 0xFF2200, 1.4f, shadow = true).size)

        val strokeQ3 = runOutlineCase(3, "mui_stroke", 0xFF2200, 1.4f, shadow = true)
        assertEquals(13, strokeQ3.size)
        assertEquals(0xFF, strokeQ3[0].r)
        assertEquals(0x22, strokeQ3[0].g)
        assertEquals(0x00, strokeQ3[0].b)
    }

    @Test
    fun `Surface2D fade modes split and blur match alpha, spread, halo, and shadow cutoffs`() {
        val atlas = DummyRenderType("eq_fade_atlas")
        installUnitGlyphBackend(atlas)

        val units = listOf(
            mapOf(
                "rawText" to "F", "isMerged" to false, "isBlank" to false,
                "visIndex" to 0, "visStart" to 0, "visEnd" to 1,
                "baseX" to 100.0f, "baseY" to 40.0f, "w" to 6.0f, "charScale" to 1.0f,
                "color" to 0xCCEEFF, "shakeFlag" to 0, "outlineMode" to "inherit", "outlineColor" to -1
            )
        )
        val scene = NativeTextBatchEngine.INSTANCE.compileScene(
            units, false, 800.0, 0, 1.0, 1.0, 0.5, 0.5, 0.0, 0.25, false, 0.12, 0.35, 0.0, 0.0
        )

        val splitEarly = ArrayList<EmittedQuadRecord>()
        NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        assertTrue(
            NativeTextBatchEngine.INSTANCE.renderScene(
                scene, Matrix4f(), createQuadRecorder(splitEarly), null, false,
                0, 1, 100.0, 0.0, false, true, "none", -1, 0.0f,
                true, "split", 0.20f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f
            )
        )
        assertEquals(6, splitEarly.size)
        val expectedSpread = 0.65f + 0.20f * 2.85f
        assertEquals(100.0f - expectedSpread, splitEarly[0].x0, 1e-3f)
        assertEquals(100.0f + expectedSpread, splitEarly[1].x0, 1e-3f)

        val splitLate = ArrayList<EmittedQuadRecord>()
        NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        assertTrue(
            NativeTextBatchEngine.INSTANCE.renderScene(
                scene, Matrix4f(), createQuadRecorder(splitLate), null, false,
                0, 1, 100.0, 0.0, false, true, "none", -1, 0.0f,
                true, "split", 0.65f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f
            )
        )
        assertEquals(5, splitLate.size)

        val blurEarly = ArrayList<EmittedQuadRecord>()
        NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        assertTrue(
            NativeTextBatchEngine.INSTANCE.renderScene(
                scene, Matrix4f(), createQuadRecorder(blurEarly), null, false,
                0, 1, 100.0, 0.0, false, true, "glow", -1, 0.9f,
                true, "blur", 0.20f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f
            )
        )
        assertEquals(7, blurEarly.size)

        val blurLate = ArrayList<EmittedQuadRecord>()
        NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        assertTrue(
            NativeTextBatchEngine.INSTANCE.renderScene(
                scene, Matrix4f(), createQuadRecorder(blurLate), null, false,
                0, 1, 100.0, 0.0, false, true, "glow", -1, 0.9f,
                true, "blur", 0.55f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f
            )
        )
        assertEquals(3, blurLate.size)
        val expectedBlurRad = 0.35f + 0.55f * 0.48f
        assertEquals(100.0f - expectedBlurRad, blurLate[0].x0, 1e-3f)
        assertEquals(100.0f + expectedBlurRad, blurLate[1].x0, 1e-3f)

        val fadeDone = ArrayList<EmittedQuadRecord>()
        NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        assertTrue(
            NativeTextBatchEngine.INSTANCE.renderScene(
                scene, Matrix4f(), createQuadRecorder(fadeDone), null, false,
                0, 1, 100.0, 0.0, false, true, "none", -1, 0.0f,
                true, "split", 0.98f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f
            )
        )
        assertEquals(0, fadeDone.size)
    }

    @Test
    fun `Surface2DBlockTracker does not lock unregistered custom blocks to Blocks AIR during early startup binding`() {
        val lateBlockId = "epiphy:late_registered_test_block"
        try {
            assertTrue(
                dev.epiphy.surface2d.server.Surface2DBlockTracker.bindBlock(
                    programId = "late_blk_prog",
                    owner = "epiphy",
                    rawBlockId = lateBlockId,
                    namespace = "epiphy",
                    defaultGroup = "late_grp",
                    params = mapOf("radius" to 24.0, "interval" to 40, "title" to "Hello")
                )
            )
            assertTrue(dev.epiphy.surface2d.server.Surface2DBlockTracker.boundBlockIds().contains(lateBlockId))
            assertTrue(
                dev.epiphy.core.world.NativeBlockTrackerService.isBlockWatched(lateBlockId),
                "Surface2DBlockTracker must delegate block watching to shared NativeBlockTrackerService"
            )
            val field = dev.epiphy.surface2d.server.Surface2DBlockTracker::class.java.getDeclaredField("bindingsByBlockId")
            field.isAccessible = true
            val map = field.get(dev.epiphy.surface2d.server.Surface2DBlockTracker) as Map<*, *>
            val binding = map[lateBlockId] as dev.epiphy.surface2d.server.Surface2DBlockTracker.BlockSurfaceBinding
            assertEquals(lateBlockId, binding.blockId)
        } finally {
            dev.epiphy.surface2d.server.Surface2DBlockTracker.revokeProgram("late_blk_prog")
        }
    }

    @Test
    fun `NativeTextBatchEngine inherits caller RGB when compat backend emits white vertices, preserves color emoji, and batches typewriter cursor at exact glyph edge`() {
        val atlas = DummyRenderType("mui_white_override_atlas")
        // 模拟 ModernUI lookupVanillaLayout(String) 对无 § 码文本忽略外部哨兵色并固定输出纯白 (255, 255, 255) 的真实行为
        NativeTextBatchEngine.INSTANCE.optionalBackend = object : GlyphCaptureBackend {
            override fun currentEpoch(): Int = 1
            override fun hasColorEmoji(rawText: String): Boolean = rawText == "🌟"
            override fun measureAdvance(font: Font?, rawText: String): Float = if (rawText == "🌟") 9.0f else 7.5f
            override fun captureGlyphs(
                font: Font?, rawText: String, seeThrough: Boolean, preferSdf: Boolean,
                capturer: MultiBufferSource, sentinelR: Int, sentinelG: Int, sentinelB: Int
            ): Boolean {
                val vc = capturer.getBuffer(atlas)
                vc.vertex(0.0, 0.0, 0.0).color(255, 255, 255, 255).uv(0f, 0f).endVertex()
                vc.vertex(0.0, 8.0, 0.0).color(255, 255, 255, 255).uv(0f, 1f).endVertex()
                vc.vertex(7.0, 8.0, 0.0).color(255, 255, 255, 255).uv(1f, 1f).endVertex()
                vc.vertex(7.0, 0.0, 0.0).color(255, 255, 255, 255).uv(1f, 0f).endVertex()
                return true
            }
        }

        val units = listOf(
            mapOf(
                "rawText" to "致", "isMerged" to false, "isBlank" to false,
                "visIndex" to 0, "visStart" to 0, "visEnd" to 1,
                "baseX" to 10.0f, "baseY" to 20.0f, "w" to 8.0f, "charScale" to 1.0f,
                "color" to 0x8CE6FF, "shakeFlag" to 0, "outlineMode" to "inherit", "outlineColor" to -1
            ),
            mapOf(
                "rawText" to "🌟", "isMerged" to false, "isBlank" to false,
                "visIndex" to 1, "visStart" to 1, "visEnd" to 2,
                "baseX" to 18.0f, "baseY" to 20.0f, "w" to 9.0f, "charScale" to 1.0f,
                "color" to 0x8CE6FF, "shakeFlag" to 0, "outlineMode" to "inherit", "outlineColor" to -1
            )
        )
        val scene = NativeTextBatchEngine.INSTANCE.compileScene(
            units, false, 800.0, 0, 1.0, 1.0, 0.5, 0.5, 0.0, 0.25, false, 0.12, 0.35, 0.0, 0.0
        )

        // 1. keepEndVis = 0 且带闪烁光标：仅渲染光标，且光标位于首字起点 baseX[0] = 10.0f，前景着色为 0x8CE6FF
        val startCursorQuads = ArrayList<EmittedQuadRecord>()
        NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        assertTrue(
            NativeTextBatchEngine.INSTANCE.renderScene(
                scene, Matrix4f(), createQuadRecorder(startCursorQuads), null, false,
                0, 0, 20.0, 0.0, false, false, "glow", 0xD82038, 1.15f,
                false, "shrink", 0.0f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f, "▊"
            )
        )
        // 4 glow quads (Pass 0) + 1 foreground cursor quad (Pass 2) = 5
        assertEquals(5, startCursorQuads.size)
        val cursorStartFg = startCursorQuads.last()
        assertEquals(10.0f, cursorStartFg.x0, 1e-3f)
        assertEquals(0x8C, cursorStartFg.r)
        assertEquals(0xE6, cursorStartFg.g)
        assertEquals(0xFF, cursorStartFg.b)

        // 2. keepEndVis = 2 且带闪烁光标：渲染 "致" (继承 0x8CE6FF)、"🌟" (保留彩色 Emoji 255,255,255) 以及位于 18.0 + 9.0 + 0.5 = 27.5f 的光标
        val fullQuads = ArrayList<EmittedQuadRecord>()
        NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        assertTrue(
            NativeTextBatchEngine.INSTANCE.renderScene(
                scene, Matrix4f(), createQuadRecorder(fullQuads), null, false,
                0, 2, 120.0, 0.0, false, false, "glow", 0xD82038, 1.15f,
                false, "shrink", 0.0f, 0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f, "▊"
            )
        )
        // Pass 0: 3 * 4 = 12 glow quads; Pass 2: 3 foreground quads ("致", "🌟", "▊") -> total 15
        assertEquals(15, fullQuads.size)
        assertEquals(0xD8, fullQuads[0].r)
        assertEquals(0x20, fullQuads[0].g)
        assertEquals(0x38, fullQuads[0].b)

        val fgZhi = fullQuads[12]
        val fgEmoji = fullQuads[13]
        val fgCursor = fullQuads[14]
        assertEquals(0x8C, fgZhi.r)
        assertEquals(0xE6, fgZhi.g)
        assertEquals(0xFF, fgZhi.b)

        assertEquals(255, fgEmoji.r)
        assertEquals(255, fgEmoji.g)
        assertEquals(255, fgEmoji.b)

        assertEquals(27.5f, fgCursor.x0, 1e-3f)
        assertEquals(0x8C, fgCursor.r)
    }

    @Test
    fun `Surface2DClientEngine spread layout pre-clamps rotated bounds and separates tilted danmaku via 2D OBB clearance`() {
        val angles = listOf(-36f, 34f, -28f, 38f, -18f, 26f)
        for ((idx, ang) in angles.withIndex()) {
            val env = Surface2DEnvelopeParser.parsePureEnvelope(
                mapOf(
                    "namespace" to "test_spread",
                    "group" to "danmaku_grp",
                    "pos" to "spread",
                    "avoidOverlap" to true,
                    "avoidHud" to true,
                    "clampToScreen" to true,
                    "minSepX" to 0.22,
                    "minSepY" to 0.16,
                    "scale" to 1.35,
                    "angleDeg" to ang,
                    "title" to "致 测试对象_$idx：在清晨穿过漫长而安静的几何街道前往远方车站。"
                )
            )
            Surface2DClientEngine.enqueueEnvelope(env)
        }

        val screenW = 1024
        val screenH = 576
        Surface2DClientEngine.pumpQueueAndLifecycle(nowMs = 500.0, screenW = screenW, font = null, screenH = screenH)
        val snaps = Surface2DClientEngine.activeSnapshotsForTest()
        assertEquals(6, snaps.size)

        // 校验每条弹幕采样期已经完成旋转边界预夹紧（渲染期不会再被推挤到同一左边缘 X 线），且两两之间保持有效分离而不塌缩到固定点
        for (i in snaps.indices) {
            val a = snaps[i]
            val ct = a.textCompiled
            assertNotNull(ct)
            val rad = Math.toRadians(a.angleDeg.toDouble())
            val aabbHalfW = (ct!!.blockWidthPx * 0.5f * a.scale + 6f) * abs(cos(rad)).toFloat() +
                (ct.blockHeightPx * 0.5f * a.scale + 6f) * abs(sin(rad)).toFloat()
            val pxA = a.rx * screenW
            val pyA = a.ry * screenH
            if (aabbHalfW * 2f < screenW) {
                assertTrue(pxA >= aabbHalfW - 1.5f && pxA <= screenW - aabbHalfW + 1.5f, "Instance $i X=$pxA violated pre-clamped halfW=$aabbHalfW")
            }
            for (j in i + 1 until snaps.size) {
                val b = snaps[j]
                val dx = (a.rx - b.rx) * screenW
                val dy = (a.ry - b.ry) * screenH
                val distPx = kotlin.math.hypot(dx.toDouble(), dy.toDouble())
                assertTrue(distPx > 35.0, "Concurrent tilted danmaku $i and $j stacked too closely (${distPx}px): (${a.rx},${a.ry}) vs (${b.rx},${b.ry})")
            }
        }
    }

    @Test
    fun `matchesScreenPattern avoids broad substring false positives on unrelated third-party screens`() {
        assertTrue(
            Surface2DClientEngine.matchesScreenPattern(
                "net.minecraft.client.gui.screens.inventory.InventoryScreen",
                "InventoryScreen",
                "Inventory",
                "InventoryScreen"
            )
        )
        assertTrue(
            Surface2DClientEngine.matchesScreenPattern(
                "net.minecraft.client.gui.screens.inventory.InventoryScreen",
                "InventoryScreen",
                "Inventory",
                "class:net.minecraft.client.gui.screens.inventory.InventoryScreen"
            )
        )
        assertTrue(
            Surface2DClientEngine.matchesScreenPattern(
                "net.minecraft.client.gui.screens.inventory.InventoryScreen",
                "InventoryScreen",
                "Inventory",
                "title:Inventory"
            )
        )
        // Unrelated third-party screen whose package/class/title merely contains "inv" or "chest" as substring must NOT match
        assertFalse(
            Surface2DClientEngine.matchesScreenPattern(
                "com.example.mod.CustomInvManagerScreen",
                "CustomInvManagerScreen",
                "My Custom Inventory Settings",
                "inv"
            )
        )
        assertFalse(
            Surface2DClientEngine.matchesScreenPattern(
                "com.example.mod.ChestNutConfigScreen",
                "ChestNutConfigScreen",
                "ChestNut Settings",
                "chest"
            )
        )
    }
}
