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
}
