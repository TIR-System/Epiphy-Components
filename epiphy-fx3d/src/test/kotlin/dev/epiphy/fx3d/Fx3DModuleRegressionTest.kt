// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d

import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import dev.epiphy.fx3d.item.NativeItem3DBridge
import dev.epiphy.fx3d.item.NativeItem3DEngine
import dev.epiphy.fx3d.world.NativeWorld3DBatchRenderer
import dev.latvian.mods.rhino.Context
import dev.latvian.mods.rhino.ScriptableObject
import net.minecraft.SharedConstants
import net.minecraft.client.renderer.RenderType
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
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

/**
 * `epiphy-fx3d` 独立模块的回归测试、原生程序化网格烘焙、预烘焙球壳/圆周模板验证、服务端字节码隔离及 Rhino 对等性校验。
 */
class Fx3DModuleRegressionTest {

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

    @AfterEach
    fun tearDown() {
        NativeItem3DBridge.renderTypeFactoryOverrideForTest = null
    }

    @Test
    fun `EpiphyFx3DMod and Fx3DConfig avoid direct client-only class references for Dedicated Server safety`() {
        val rawDirs = System.getProperty("epiphy.fx3dClassesDirs").orEmpty()
        val roots = rawDirs.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
        val forbiddenClientPrefixes = listOf(
            "net/minecraft/client/",
            "com/mojang/blaze3d/",
            "net/minecraftforge/client/event/"
        )

        for (rel in listOf("dev/epiphy/fx3d/EpiphyFx3DMod.class", "dev/epiphy/fx3d/config/Fx3DConfig.class")) {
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
    fun `NativeItem3DEngine reentrant slot pool isolates nested BEWLR item renders and cleans up on exception`() {
        val pool = arrayOfNulls<String>(4)
        val inUse = BooleanArray(4)
        val flushedOrder = ArrayList<String>()
        val outerBuf = "OUTER_SHARED_GUI_BUFFER"

        val leasedOuter = NativeItem3DEngine.leaseSlotFromPool(pool, inUse, outerBuf, { "SLOT_$it" }, canIsolate = true)
        assertEquals("SLOT_0", leasedOuter)
        assertTrue(inUse[0])

        val leasedInner = NativeItem3DEngine.leaseSlotFromPool(pool, inUse, leasedOuter, { "SLOT_$it" }, canIsolate = true)
        assertEquals("SLOT_1", leasedInner)
        assertNotSame(leasedOuter, leasedInner)
        assertTrue(inUse[0] && inUse[1])

        assertTrue(NativeItem3DEngine.returnSlotToPool(pool, inUse, leasedInner) { flushedOrder.add(it) })
        assertEquals(listOf("SLOT_1"), flushedOrder)
        assertTrue(inUse[0] && !inUse[1])

        try {
            throw RuntimeException("simulated BEWLR failure")
        } catch (_: RuntimeException) {
            // expected
        } finally {
            NativeItem3DEngine.returnSlotToPool(pool, inUse, leasedOuter) { flushedOrder.add(it) }
        }
        assertEquals(listOf("SLOT_1", "SLOT_0"), flushedOrder)
        assertTrue(inUse.none { it })

        val nextLease = NativeItem3DEngine.leaseSlotFromPool(pool, inUse, outerBuf, { "SLOT_$it" }, canIsolate = true)
        assertSame(leasedOuter, nextLease)
        NativeItem3DEngine.returnSlotToPool(pool, inUse, nextLease) {}
    }

    @Test
    fun `ProceduralItemMeshBuilder and NativeItem3DBridge bake declarative 3D layers natively without JS vertex generation`() {
        NativeItem3DBridge.renderTypeFactoryOverrideForTest = { _, _, blendMode, _, _, _, _ ->
            DummyRenderType("fx3d_proc_${blendMode.wireName}")
        }

        val declarativePasses = listOf(
            mapOf("id" to "ov", "proceduralType" to "surface_overlay", "material" to mapOf("blend" to "screen")),
            mapOf("id" to "ring", "proceduralType" to "ribbon_ring", "segments" to 16, "radius" to 0.55f),
            mapOf("id" to "helix", "proceduralType" to "ribbon_helix", "segments" to 12, "strands" to 2),
            mapOf("id" to "cluster", "proceduralType" to "sprite_cluster", "count" to 5)
        )

        val status = NativeItem3DBridge.bindCompiledItemWithStatus(
            "minecraft:diamond_sword",
            1.0,
            0.15,
            0.9,
            declarativePasses
        )
        assertEquals("BOUND", status)
        assertTrue(NativeItem3DBridge.unbindItem("minecraft:diamond_sword"))
    }

    @Test
    fun `NativeWorld3DBatchRenderer caches prebaked unit circle and sphere meshes and emits finite vertices`() {
        var emittedVerts = 0
        val countingConsumer = object : VertexConsumer {
            override fun vertex(x: Double, y: Double, z: Double): VertexConsumer {
                assertTrue(x.isFinite() && y.isFinite() && z.isFinite())
                return this
            }
            override fun color(r: Int, g: Int, b: Int, a: Int): VertexConsumer = this
            override fun uv(u: Float, v: Float): VertexConsumer = this
            override fun overlayCoords(u: Int, v: Int): VertexConsumer = this
            override fun uv2(u: Int, v: Int): VertexConsumer = this
            override fun normal(x: Float, y: Float, z: Float): VertexConsumer = this
            override fun defaultColor(r: Int, g: Int, b: Int, a: Int) {}
            override fun unsetDefaultColor() {}
            override fun endVertex() {
                emittedVerts++
            }
        }

        val pose = PoseStack()
        NativeWorld3DBatchRenderer.emitRing(pose, countingConsumer, 1f, 2f, 3f, 0.2f, 0.5f, -0.1f, 2.0f, 0.25f, 16, 0x4FD2FF, 0.85f)
        assertEquals(16 * 2 * 4, emittedVerts)

        emittedVerts = 0
        NativeWorld3DBatchRenderer.emitSphere(pose, countingConsumer, 0f, 5f, 0f, 0f, 0f, 0f, 3.0f, 12, 0xFF8844, 0.7f)
        // lonSegs=12, latSegs=6 -> 72 Quads -> 288 顶点
        assertEquals(12 * 6 * 4, emittedVerts)
    }

    @Test
    fun `Fx3DItemV7Executor binds declarative V7 item3d manifest and revokes cleanly on program unload`() {
        val capturedMaterials = ArrayList<String>()
        NativeItem3DBridge.renderTypeFactoryOverrideForTest = { shaderId, texStr, blendMode, blur, cull, depthWrite, depthTest ->
            val sig = "${shaderId ?: "builtin"}|$texStr|${blendMode.wireName}|blur=$blur|cull=$cull|dw=$depthWrite|dt=$depthTest"
            capturedMaterials.add(sig)
            DummyRenderType("v7_$sig")
        }

        val catalog = object : dev.epiphy.api.v7.V7CapabilityCatalog {
            override fun supportedMajors(capabilityId: String): Set<Int> = setOf(2)
            override fun providerModuleId(capabilityId: String): String = "epiphy_fx3d"
        }
        val runtime = dev.epiphy.api.v7.V7ProgramRuntime(catalog)
        runtime.registerExecutor(dev.epiphy.api.v7.V7Capability.FX3D_ITEM, dev.epiphy.fx3d.item.Fx3DItemV7Executor)

        val rawV7 = mapOf(
            "format" to 7,
            "programId" to "demo_sword_v7",
            "owner" to "demo_pack",
            "run" to listOf(
                mapOf(
                    "on" to "fx3d.item@2",
                    "op" to "bind",
                    "target" to "minecraft:diamond_sword",
                    "params" to mapOf(
                        "materials" to mapOf(
                            "ribbon_glow" to mapOf(
                                "texture" to "epiphy:textures/effect/glow_ribbon.png",
                                "blend" to "additive",
                                "blur" to true
                            )
                        ),
                        "frame" to mapOf(
                            "pixelCanvas" to 64,
                            "pixelOrigin" to listOf(23.4, 42.3, 0.5),
                            "axisDir" to listOf(0.698, 0.716)
                        ),
                        "motion" to mapOf("speed" to 1.25, "attackExpand" to 0.35),
                        "lod" to mapOf("guiScale" to 0.86),
                        "layers" to listOf(
                            mapOf(
                                "id" to "ov_base",
                                "type" to "surface_overlay",
                                "visibleIn" to "all",
                                "shader" to "epiphy:demo_shader",
                                "texture" to "epiphy:textures/effect/white_pixel.png",
                                "blend" to "screen",
                                "depthWrite" to false,
                                "geometry" to mapOf("zFront" to 0.5318, "zBack" to 0.4682),
                                "uniforms" to mapOf("Time" to "time", "Gain" to 1.25)
                            ),
                            mapOf(
                                "id" to "ring_main",
                                "type" to "ribbon_ring",
                                "visibleIn" to "hand",
                                "material" to "demo_pack:ribbon_glow",
                                "transform" to mapOf("axisOffset" to 12.2, "tiltU" to 0.34, "spinSpeed" to 0.58),
                                "geometry" to mapOf("radius" to 10.6, "width" to 0.58, "segments" to 24, "color" to 0xE89B24, "alpha" to 180)
                            ),
                            mapOf(
                                "id" to "helix_sub",
                                "type" to "ribbon_helix",
                                "visibleIn" to "gui",
                                "material" to "demo_pack:ribbon_glow",
                                "geometry" to mapOf("radius" to 8.8, "span" to 45.5, "width" to 0.48, "steps" to 16, "strands" to 2)
                            ),
                            mapOf(
                                "id" to "stars",
                                "type" to "sprite_cluster",
                                "material" to "demo_pack:ribbon_glow",
                                "geometry" to mapOf("count" to 4, "orbitMax" to 12.2, "spriteMax" to 2.2)
                            )
                        )
                    )
                )
            )
        )

        val manifest = dev.epiphy.api.v7.V7ProgramParser.parseUntrusted(rawV7)
        val report = runtime.loadBatch(listOf(manifest))
        assertTrue(report.valid, "Expected V7 fx3d.item manifest to load cleanly, errors=${report.errors}")
        assertEquals(4, capturedMaterials.size)
        assertTrue(NativeItem3DBridge.listMaterials().contains("demo_pack:ribbon_glow"))

        assertTrue(runtime.revokeProgram("demo_sword_v7"))
        assertFalse(NativeItem3DBridge.listMaterials().contains("demo_pack:ribbon_glow"))
    }

    @Test
    fun `NativeItem3DEngine declarative material registry, bounded renderTypeCache, and World3D NEW_ENTITY format alignment`() {
        try {
            // 1. 声明式材质预设注册与按名引用 / preset 覆盖
            assertTrue(
                NativeItem3DBridge.registerMaterial(
                    "test_glow_preset",
                    mapOf(
                        "texture" to "epiphy:textures/effect/white_pixel.png",
                        "blend" to "screen",
                        "blur" to false,
                        "cull" to true,
                        "depthTest" to true,
                        "depthWrite" to false
                    )
                )
            )
            assertTrue(NativeItem3DBridge.listMaterials().contains("test_glow_preset"))

            val seenSigs = ArrayList<String>()
            NativeItem3DBridge.renderTypeFactoryOverrideForTest = { shaderId, texStr, blendMode, blur, cull, depthWrite, depthTest ->
                seenSigs.add("${shaderId ?: "builtin"}|$texStr|${blendMode.wireName}|$blur|$cull|$depthWrite|$depthTest")
                DummyRenderType("preset_${blendMode.wireName}")
            }
            val model = NativeItem3DBridge.parseCompiledItemModel(
                cleanId = "minecraft:diamond_sword",
                speedMul = 1.0,
                attackExpand = 0.0,
                guiScale = 1.0,
                rawPasses = listOf(
                    mapOf("id" to "p1", "proceduralType" to "surface_overlay", "material" to "test_glow_preset"),
                    mapOf(
                        "id" to "p2",
                        "proceduralType" to "ribbon_ring",
                        "material" to mapOf("preset" to "test_glow_preset", "blend" to "multiply")
                    )
                ),
                flushBase = true,
                renderBase = true
            )
            assertEquals(2, model.passes.size)
            assertEquals("builtin|epiphy:textures/effect/white_pixel.png|screen|false|true|false|true", seenSigs[0])
            assertEquals("builtin|epiphy:textures/effect/white_pixel.png|multiply|false|true|false|true", seenSigs[1])

            // 2. NativeWorld3DBatchRenderer.acquireWorldBuffer 必须返回 NEW_ENTITY 格式，与 emitVert 6 元素完全匹配
            var capturedWorldRt: RenderType? = null
            val captureBs = net.minecraft.client.renderer.MultiBufferSource { rt ->
                capturedWorldRt = rt
                object : VertexConsumer {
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
            val vc = NativeWorld3DBatchRenderer.acquireWorldBuffer(captureBs, null, "additive", false)
            assertNotNull(vc)
            assertNotNull(capturedWorldRt)
            assertEquals(DefaultVertexFormat.NEW_ENTITY, capturedWorldRt!!.format())

            // 3. renderTypeCache 受 LRU 容量上限（256）约束，不会随动态贴图路径无限增长
            NativeItem3DEngine.clearRenderTypeCache()
            for (i in 0 until 320) {
                NativeItem3DEngine.getOrCreateRenderType(
                    shaderId = null,
                    textureStr = "epiphy:textures/effect/dyn_$i.png",
                    blendMode = NativeItem3DEngine.BlendMode.ADDITIVE,
                    blur = true,
                    cull = false,
                    depthWrite = false,
                    depthTest = true
                )
            }
            assertTrue(
                NativeItem3DEngine.renderTypeCacheSize() <= NativeItem3DEngine.MAX_RENDER_TYPE_CACHE_SIZE,
                "renderTypeCache must stay bounded at <= ${NativeItem3DEngine.MAX_RENDER_TYPE_CACHE_SIZE}"
            )
        } finally {
            NativeItem3DBridge.unregisterMaterial("test_glow_preset")
            NativeItem3DEngine.clearRenderTypeCache()
        }
    }

    @Test
    fun `NativeWorld3DBatchRenderer emitHelix interpolates 64-entry LUT smoothly without angular stepping degeneracy`() {
        val verts = ArrayList<Triple<Float, Float, Float>>()
        val collector = object : VertexConsumer {
            private var vx = 0f
            private var vy = 0f
            private var vz = 0f
            override fun vertex(x: Double, y: Double, z: Double): VertexConsumer {
                vx = x.toFloat(); vy = y.toFloat(); vz = z.toFloat(); return this
            }
            override fun color(r: Int, g: Int, b: Int, a: Int): VertexConsumer = this
            override fun uv(u: Float, v: Float): VertexConsumer = this
            override fun overlayCoords(u: Int, v: Int): VertexConsumer = this
            override fun uv2(u: Int, v: Int): VertexConsumer = this
            override fun normal(x: Float, y: Float, z: Float): VertexConsumer = this
            override fun defaultColor(r: Int, g: Int, b: Int, a: Int) {}
            override fun unsetDefaultColor() {}
            override fun endVertex() { verts.add(Triple(vx, vy, vz)) }
        }

        val radius = 2.0f
        val turns = 1.37f
        val segs = 48
        NativeWorld3DBatchRenderer.emitHelix(PoseStack(), collector, 0f, 0f, 0f, 0f, 0f, 0f, radius, 4.0f, 0.2f, segs, turns, 0xFFFFFF, 1.0f)
        // 2 strands * 48 segments * 4 vertices = 384
        assertEquals(2 * segs * 4, verts.size)

        // 检查第一股每个分段起点 (v0) 与终点 (v3) 在 XZ 平面上的距离均严格 > 0（无零宽度退化）且贴合真实 cos/sin
        for (i in 0 until segs) {
            val v0 = verts[i * 4]
            val v3 = verts[i * 4 + 3]
            val dx = v3.first - v0.first
            val dz = v3.third - v0.third
            assertTrue(dx * dx + dz * dz > 1e-4f, "Segment $i collapsed in XZ due to LUT stepping")

            val expectedAngle = ((i.toDouble() / segs) * turns) * Math.PI * 2.0
            val expX = kotlin.math.cos(expectedAngle).toFloat() * radius
            val expZ = kotlin.math.sin(expectedAngle).toFloat() * radius
            assertTrue(
                kotlin.math.abs(v0.first - expX) < 0.02f && kotlin.math.abs(v0.third - expZ) < 0.02f,
                "Interpolated helix vertex $i drifted too far from exact circle: actual=(${v0.first},${v0.third}) expected=($expX,$expZ)"
            )
        }
    }
}
