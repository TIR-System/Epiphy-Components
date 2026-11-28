// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d

import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import dev.epiphy.surface2d.client.fbo.FboCachePool
import dev.epiphy.surface2d.client.hook.GuiInterceptionHooks
import dev.epiphy.surface2d.client.text.GlyphCaptureBackend
import dev.epiphy.surface2d.client.text.NativeTextBatchEngine
import dev.latvian.mods.rhino.Context
import dev.latvian.mods.rhino.ScriptableObject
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * `epiphy-surface2d` 独立模块的回归测试、服务端字节码隔离检查与 Rhino 逐字抖动对等性校验。
 */
class Surface2DModuleRegressionTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrapMinecraft() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }

        private fun locateRepoRoot(): Path {
            val candidates = listOf(
                Paths.get("").toAbsolutePath().normalize(),
                Paths.get("..").toAbsolutePath().normalize()
            )
            return candidates.firstOrNull { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
                ?: error("Cannot locate repository root containing settings.gradle.kts")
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
        dev.epiphy.surface2d.config.Surface2DConfig.outlineQualityLevel = 3
    }

    @Test
    fun `EpiphySurface2DMod and Surface2DConfig avoid direct client-only class references for Dedicated Server safety`() {
        val rawDirs = System.getProperty("epiphy.surface2dClassesDirs").orEmpty()
        val roots = rawDirs.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
        val forbiddenClientPrefixes = listOf(
            "net/minecraft/client/",
            "com/mojang/blaze3d/",
            "net/minecraftforge/client/event/"
        )

        for (rel in listOf("dev/epiphy/surface2d/EpiphySurface2DMod.class", "dev/epiphy/surface2d/config/Surface2DConfig.class")) {
            val clsFile = roots.map { it.resolve(rel) }.firstOrNull { Files.isRegularFile(it) }
                ?: error("Missing compiled class $rel in $roots")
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
                    assertFalse(r.contains(prefix), "Server safety violation in $rel -> $r")
                }
            }
        }
    }

    @Test
    fun `GuiInterceptionHooks isolates texture remaps per Screen instance without clobbering nested parent screens`() {
        val origTex = ResourceLocation("minecraft", "textures/gui/container/inventory.png")
        val repA = ResourceLocation("epiphy", "textures/gui/remap_a.png")
        val repB = ResourceLocation("epiphy", "textures/gui/remap_b.png")

        var currentScreen: Any? = null
        GuiInterceptionHooks.activeScreenSupplierForTest = { currentScreen }

        GuiInterceptionHooks.setTextureRemap(origTex, repA)
        assertFalse(GuiInterceptionHooks.hasTextureRemaps)

        val screenA = Any()
        val screenB = Any()
        val screenUnmapped = Any()

        currentScreen = screenA
        GuiInterceptionHooks.setTextureRemap(origTex, repA)
        assertEquals(repA, GuiInterceptionHooks.remapTexture(origTex))

        // 打开嵌套子界面 screenB 并注册独立映射，不会覆盖父界面 screenA 的映射表
        currentScreen = screenB
        assertEquals(origTex, GuiInterceptionHooks.remapTexture(origTex))
        GuiInterceptionHooks.setTextureRemap(origTex, repB)
        assertEquals(repB, GuiInterceptionHooks.remapTexture(origTex))

        // 未注册映射的界面互不影响
        currentScreen = screenUnmapped
        assertEquals(origTex, GuiInterceptionHooks.remapTexture(origTex))

        // 关闭子界面 screenB 回到父界面 screenA，父界面的映射依然保持生效
        GuiInterceptionHooks.onScreenClosing(screenB)
        currentScreen = screenA
        assertEquals(repA, GuiInterceptionHooks.remapTexture(origTex))

        // 关闭父界面 screenA 后，全部活跃重映射清零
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
    fun `Surface2D per-char shake kinematics match within 1e-3f across JS pure sampler and NativeTextBatchEngine`() {
        val root = locateRepoRoot()
        val cx = Context.enter()
        val scope: ScriptableObject = cx.initStandardObjects()
        val prelude = """
            var global = {};
            var console = { info: function() {}, warn: function() {}, error: function() {}, log: function() {} };
            var Platform = { isClientEnvironment: function() { return false; } };
            var ClientEvents = { paintScreen: function() {}, loggedIn: function() {}, loggedOut: function() {}, tick: function() {} };
            var NetworkEvents = { dataReceived: function() {} };
            var StartupEvents = { registry: function() {}, init: function() {} };
            var ForgeEvents = { onEvent: function() {} };
            var ForgeModEvents = { onEvent: function() {} };
            var Java = { loadClass: function() { return null; } };
        """.trimIndent()
        cx.evaluateString(scope, prelude, "prelude.js", 1, null)
        for (rel in listOf(
            "kubejs/startup_scripts/通用组件/Epiphy的-Spec与通用工具.js",
            "kubejs/client_scripts/通用组件/Epiphy的-平面渲染器.js"
        )) {
            val p = root.resolve(rel)
            cx.evaluateString(scope, Files.readString(p, StandardCharsets.UTF_8), rel, 1, null)
        }

        val unitAtlas = DummyRenderType("eq_text_atlas")
        NativeTextBatchEngine.INSTANCE.optionalBackend = object : GlyphCaptureBackend {
            override fun currentEpoch(): Int = 1
            override fun captureGlyphs(
                font: Font?, rawText: String, seeThrough: Boolean, preferSdf: Boolean,
                capturer: MultiBufferSource, sentinelR: Int, sentinelG: Int, sentinelB: Int
            ): Boolean {
                val vc = capturer.getBuffer(unitAtlas)
                vc.vertex(0.0, 0.0, 0.0).color(sentinelR, sentinelG, sentinelB, 255).uv(0f, 0f).endVertex()
                vc.vertex(0.0, 1.0, 0.0).color(sentinelR, sentinelG, sentinelB, 255).uv(0f, 1f).endVertex()
                vc.vertex(1.0, 1.0, 0.0).color(sentinelR, sentinelG, sentinelB, 255).uv(1f, 1f).endVertex()
                vc.vertex(1.0, 0.0, 0.0).color(sentinelR, sentinelG, sentinelB, 255).uv(1f, 0f).endVertex()
                return true
            }
        }

        val styles = listOf("omni" to 0, "horizontal_step" to 1, "smooth" to 2)
        val sampleAges = listOf(0.0, 95.0, 260.0, 800.0, 1135.0)

        for ((styleName, styleCode) in styles) {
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
                    "invPeriod" to (1.0 / 800.0),
                    "phaseOff" to 0.0
                )
            }

            val scene = NativeTextBatchEngine.INSTANCE.compileScene(
                units, true, 800.0, styleCode,
                0.32, 0.24, 0.88, 0.0, 0.0, 0.38, false, 0.16, 0.26, 4.5, 4.5
            )

            for (ageMs in sampleAges) {
                val nativePositions = ArrayList<Pair<Float, Float>>()
                var vertIdx = 0
                val captureOut = MultiBufferSource {
                    object : VertexConsumer {
                        private var lx = 0f
                        private var ly = 0f
                        override fun vertex(x: Double, y: Double, z: Double): VertexConsumer {
                            lx = x.toFloat(); ly = y.toFloat(); return this
                        }
                        override fun color(r: Int, g: Int, b: Int, a: Int): VertexConsumer = this
                        override fun uv(u: Float, v: Float): VertexConsumer = this
                        override fun overlayCoords(u: Int, v: Int): VertexConsumer = this
                        override fun uv2(u: Int, v: Int): VertexConsumer = this
                        override fun normal(x: Float, y: Float, z: Float): VertexConsumer = this
                        override fun defaultColor(r: Int, g: Int, b: Int, a: Int) {}
                        override fun unsetDefaultColor() {}
                        override fun endVertex() {
                            if ((vertIdx and 3) == 0) nativePositions.add(lx to ly)
                            vertIdx++
                        }
                    }
                }

                NativeTextBatchEngine.INSTANCE.beginRenderFrame()
                assertTrue(
                    NativeTextBatchEngine.INSTANCE.renderScene(
                        scene, Matrix4f(), captureOut, null, false,
                        0, 6, ageMs, 1.15, true, false, "none", -1, 0.0f,
                        false, "shrink", 0.0f,
                        0f, 0f, 1f, 0f, 0f, 1f, 1920f, 1080f, 32f
                    )
                )

                val jsCode = """
                    (function() {
                        var P = global.Epiphy2DRenderer._pure;
                        var item = {
                            charShakeStyle: '$styleName',
                            _charShakeUnifiedFreq: true,
                            _charShakeSharedPeriodMs: 800.0,
                            shakeFreqMin: 800.0,
                            shakeFreqMax: 800.0
                        };
                        var frags = [];
                        for (var i = 0; i < 6; i++) {
                            frags.push({
                                baseX: i * 10.0,
                                baseY: 20.0,
                                cSeed: 37.0 + i * 31.73,
                                periodMs: 800.0,
                                invPeriod: 1.0 / 800.0,
                                phaseOff: 0.0
                            });
                        }
                        var shared = P.prepareSharedCharShakeTiming(item, $ageMs, frags);
                        var out = [];
                        for (var j = 0; j < frags.length; j++) {
                            var off = P.sampleCharShakeOffset(frags[j], $ageMs, 1.15, item, { dx: 0, dy: 0, rotDeg: 0 }, shared);
                            out.push([frags[j].baseX + off.dx, frags[j].baseY + off.dy]);
                        }
                        return out;
                    })();
                """.trimIndent()

                @Suppress("UNCHECKED_CAST")
                val jsPositions = cx.evaluateString(scope, jsCode, "shake_eq_$styleName.js", 1, null) as List<List<Number>>
                for (cIdx in 0 until 6) {
                    val jx = jsPositions[cIdx][0].toFloat()
                    val jy = jsPositions[cIdx][1].toFloat()
                    val (nx, ny) = nativePositions[cIdx]
                    assertTrue(
                        abs(jx - nx) <= 1e-3f && abs(jy - ny) <= 1e-3f,
                        "Shake kinematics mismatch for style='$styleName', ageMs=$ageMs, char=$cIdx: JS=($jx, $jy) vs Native=($nx, $ny)"
                    )
                }
            }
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

        // 构造混合场景：[0..3) 合并长句 "你好!"（带 subFrags）、[3..4) 空白字符、[4..6) 两个单字节点 "A","B"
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

        // 窗口 [0, 0)：完全不可见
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

        // 窗口 [0, 2)：命中合并节点内部，拆分为 subFrags ["你", "好"]，共 2 个 Quad（x=0, x=8）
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

        // 窗口 [1, 5)：char_first 裁头 + 跳过空白节点 3 + 保留单字 "A" -> ["好", "!", "A"]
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

        // 窗口 [0, 6)：整段合并节点命中快速路径，发射 ["你好!", "A", "B"]（空白 3 跳过）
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

        // quality=0 (OFF): 描边关闭，shadow=true 时输出 1 阴影 + 1 前景 = 2 Quads
        assertEquals(2, runOutlineCase(0, "stroke", -1, 1.2f, shadow = true).size)

        // glow: 4 向柔光 + 1 前景 = 5 Quads（有描边抑制阴影）；outlineColor=-1 时继承前景色 0x33AAFF
        val glowQuads = runOutlineCase(3, "glow", -1, 1.0f, shadow = true)
        assertEquals(5, glowQuads.size)
        assertEquals(0x33, glowQuads[0].r)
        assertEquals(0xAA, glowQuads[0].g)
        assertEquals(0xFF, glowQuads[0].b)

        // stroke quality=1 (PERFORMANCE): 4 向轮廓 + 1 前景 = 5 Quads；outlineColor=-1 时回退深色 0x050A10
        val strokeQ1 = runOutlineCase(1, "stroke", -1, 1.2f, shadow = true)
        assertEquals(5, strokeQ1.size)
        assertEquals(0x05, strokeQ1[0].r)
        assertEquals(0x0A, strokeQ1[0].g)
        assertEquals(0x10, strokeQ1[0].b)

        // stroke quality=2 (BALANCED): 8 向轮廓 + 1 前景 = 9 Quads
        assertEquals(9, runOutlineCase(2, "stroke", 0xFF2200, 1.4f, shadow = true).size)

        // stroke quality=3 (HIGH) 且 outlineWidth=1.4f > midThresh(1.15f): 8 外圈 + 4 内圈 + 1 前景 = 13 Quads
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

        // 1. split fade @ 0.20 (shadow=true < 0.42): 4 光晕 + 1 核阴影 + 1 核心 = 6 Quads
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

        // 2. split fade @ 0.65 (>= 0.42 无核阴影): 4 光晕 + 1 核心 = 5 Quads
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

        // 3. blur fade @ 0.20 (glow + shadow=true): 4 柔光 + 2 迷雾 + 1 核心 = 7 Quads（有 glow 抑制常规阴影）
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

        // 4. blur fade @ 0.55 (>= 0.42 柔光归零，>= 0.35 阴影关闭): 仅 2 迷雾 + 1 核心 = 3 Quads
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

        // 5. split / blur fade >= 0.97 早退：0 Quads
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
}
