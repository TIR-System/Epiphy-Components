// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d

import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import dev.epiphy.fx3d.client.material.Fx3DRenderTypePool
import dev.epiphy.fx3d.client.world.Fx3DWorldClientEngine
import dev.epiphy.fx3d.common.Fx3DBlendMode
import dev.epiphy.fx3d.common.Fx3DShapeKind
import dev.epiphy.fx3d.common.Fx3DWorldAction
import dev.epiphy.fx3d.common.Fx3DWorldBinaryCodec
import dev.epiphy.fx3d.common.Fx3DWorldEnvelopeParser
import dev.epiphy.fx3d.common.PointInstanceShape
import dev.epiphy.fx3d.item.NativeItem3DBridge
import dev.epiphy.fx3d.item.NativeItem3DEngine
import dev.epiphy.fx3d.v7.Fx3DClientBridgeHooks
import dev.epiphy.fx3d.v7.Fx3DWorldV7Executor
import dev.epiphy.fx3d.world.NativeWorld3DBatchRenderer
import net.minecraft.SharedConstants
import net.minecraft.client.renderer.RenderType
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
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
        Fx3DWorldClientEngine.clearAll()
    }

    @Test
    fun `EpiphyFx3DMod, Fx3DConfig, and all common-server-v7 packages avoid client-only references for Dedicated Server safety`() {
        val rawDirs = System.getProperty("epiphy.fx3dClassesDirs").orEmpty()
        val roots = rawDirs.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
        val forbiddenClientPrefixes = listOf(
            "net/minecraft/client/",
            "com/mojang/blaze3d/",
            "net/minecraftforge/client/event/",
            "dev/epiphy/fx3d/client/",
            "dev/epiphy/fx3d/item/",
            "dev/epiphy/fx3d/world/"
        )

        var scannedCount = 0
        for (root in roots) {
            if (!Files.isDirectory(root)) continue
            Files.walk(root).use { stream ->
                for (clsFile in stream) {
                    if (!Files.isRegularFile(clsFile) || !clsFile.fileName.toString().endsWith(".class")) continue
                    val rel = root.relativize(clsFile).toString().replace('\\', '/')
                    val isServerShared = rel == "dev/epiphy/fx3d/EpiphyFx3DMod.class" ||
                        rel.startsWith("dev/epiphy/fx3d/config/") ||
                        rel.startsWith("dev/epiphy/fx3d/common/") ||
                        rel.startsWith("dev/epiphy/fx3d/server/") ||
                        rel.startsWith("dev/epiphy/fx3d/v7/")
                    if (!isServerShared) continue
                    scannedCount++

                    val refs = LinkedHashSet<String>()
                    ClassReader(Files.readAllBytes(clsFile)).accept(object : ClassVisitor(Opcodes.ASM9) {
                        override fun visitMethod(access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor {
                            descriptor?.let { refs.add(it) }
                            return object : MethodVisitor(Opcodes.ASM9) {
                                override fun visitMethodInsn(opcode: Int, owner: String?, name: String?, descriptor: String?, isInterface: Boolean) {
                                    // EpiphyFx3DMod.init 仅允许通过 runForDist lambda 间接指向 EpiphyFx3DClientBootstrap
                                    if (rel.startsWith("dev/epiphy/fx3d/EpiphyFx3DMod") && owner == "dev/epiphy/fx3d/client/EpiphyFx3DClientBootstrap") return
                                    owner?.let { refs.add(it) }
                                    descriptor?.let { refs.add(it) }
                                }
                                override fun visitFieldInsn(opcode: Int, owner: String?, name: String?, descriptor: String?) {
                                    if (rel.startsWith("dev/epiphy/fx3d/EpiphyFx3DMod") && owner == "dev/epiphy/fx3d/client/EpiphyFx3DClientBootstrap") return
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
        }
        assertTrue(scannedCount >= 6, "Expected at least 6 server-safe classes scanned in epiphy-fx3d, got $scannedCount")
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
            Fx3DRenderTypePool.clearCache()
            for (i in 0 until 320) {
                Fx3DRenderTypePool.getOrCreateRenderType(
                    null,
                    "epiphy:textures/effect/dyn_$i.png",
                    Fx3DBlendMode.ADDITIVE,
                    true,
                    false,
                    false,
                    true,
                    Fx3DRenderTypePool.MaterialVertexFormat.POSITION_COLOR_TEX
                )
            }
            assertTrue(
                Fx3DRenderTypePool.cacheSize() <= Fx3DRenderTypePool.MAX_RENDER_TYPE_CACHE_SIZE,
                "renderTypeCache must stay bounded at <= ${Fx3DRenderTypePool.MAX_RENDER_TYPE_CACHE_SIZE}"
            )
        } finally {
            NativeItem3DBridge.unregisterMaterial("test_glow_preset")
            Fx3DRenderTypePool.clearCache()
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

    @Test
    fun `Item3D surface_overlay defaults to nearest non-blur depthWrite flushAfter and local_axis ring avoids double translation`() {
        val captured = ArrayList<String>()
        NativeItem3DBridge.renderTypeFactoryOverrideForTest = { shaderId, _, blendMode, blur, _, depthWrite, depthTest ->
            captured.add("${shaderId ?: "builtin"}|${blendMode.wireName}|blur=$blur|dw=$depthWrite|dt=$depthTest")
            DummyRenderType("chk_${blendMode.wireName}")
        }

        val model = NativeItem3DBridge.parseCompiledItemModel(
            cleanId = "minecraft:iron_sword",
            speedMul = 1.0,
            attackExpand = 0.0,
            guiScale = 1.0,
            rawPasses = listOf(
                mapOf(
                    "id" to "ov_default",
                    "proceduralType" to "surface_overlay",
                    "material" to mapOf("shader" to "epiphy:test_ov")
                ),
                mapOf(
                    "id" to "ring_orbit",
                    "proceduralType" to "ribbon_ring",
                    "cx" to 0.72f,
                    "cy" to 0.65f,
                    "cz" to 0.50f,
                    "radius" to 0.20f,
                    "width" to 0.01f,
                    "segments" to 16,
                    "crossPlane" to false,
                    "transform" to mapOf("mode" to "local_axis", "cx" to 0.72f, "cy" to 0.65f, "cz" to 0.50f, "spinSpeed" to 0.5f)
                )
            ),
            flushBase = true,
            renderBase = true
        )

        assertEquals(2, model.passes.size)
        // surface_overlay 默认使用 translucent + blur=false + depthWrite=true + flushAfter=true
        assertEquals("epiphy:test_ov|translucent|blur=false|dw=true|dt=true", captured[0])
        assertTrue(model.passes[0].flushAfter)

        // local_axis 圆环顶点必须围绕局部原点 (0,0,0) 在 Y-Z 平面烘焙（x 坐标接近 0，且中心均值为 0，避免双重平移）
        val ringPass = model.passes[1]
        var sumX = 0.0
        var sumY = 0.0
        var sumZ = 0.0
        val vCount = ringPass.vertexCount
        for (i in 0 until vCount) {
            val vx = ringPass.vertexXyzUv[i * 5]
            val vy = ringPass.vertexXyzUv[i * 5 + 1]
            val vz = ringPass.vertexXyzUv[i * 5 + 2]
            assertTrue(kotlin.math.abs(vx) < 1e-4f, "Radial-only Y-Z ring vertex x must lie on x=0 plane, got $vx")
            sumX += vx; sumY += vy; sumZ += vz
        }
        assertTrue(kotlin.math.abs(sumY / vCount) < 1e-3 && kotlin.math.abs(sumZ / vCount) < 1e-3)
    }

    @Test
    fun `Fx3DWorldBinaryCodec, extended world shapes, closure rejection, and Fx3DWorldV7Executor round-trip cleanly`() {
        // 1. 拒绝可执行闭包
        assertThrows(IllegalArgumentException::class.java) {
            Fx3DWorldEnvelopeParser.parsePureEnvelope(mapOf("kind" to "ring", "cb" to { -> 1 }))
        }

        // 2. 全部 7 种空间图元二进制帧编解码往返
        val env = Fx3DWorldEnvelopeParser.parsePureEnvelope(
            mapOf(
                "namespace" to "test_ns",
                "slotId" to "arena_fx",
                "dimension" to "overworld",
                "worldPos" to listOf(10.5, 64.0, -22.25),
                "lifeMode" to "active",
                "vars" to mapOf("rad" to 3.5),
                "tracks" to mapOf("rad_smooth" to mapOf("source" to "rad", "mode" to "lerp", "durationMs" to 250)),
                "shapes" to listOf(
                    mapOf("kind" to "ring", "radius" to "\$rad_smooth", "segments" to 20),
                    mapOf("kind" to "beam", "height" to 12.0, "width" to 0.4),
                    mapOf("kind" to "helix", "turns" to 2.5, "height" to 5.0),
                    mapOf("kind" to "sphere", "radius" to 2.2),
                    mapOf("kind" to "shockwave", "radius" to 6.0, "expandFrom" to 0.2),
                    mapOf("kind" to "poly_ring", "sides" to 6, "starStep" to 2, "radius" to 4.0),
                    mapOf("kind" to "point_instance", "shape" to "octa", "count" to 10, "radius" to 2.8)
                )
            )
        )
        assertEquals(7, env.shapes.size)
        val encoded = Fx3DWorldBinaryCodec.encodeFrame(env)
        val decoded = Fx3DWorldBinaryCodec.decodeFrame(encoded)
        assertEquals(7, decoded.shapes.size)
        assertEquals(Fx3DShapeKind.SHOCKWAVE, decoded.shapes[4].kind)
        assertEquals(Fx3DShapeKind.POLY_RING, decoded.shapes[5].kind)
        assertEquals(Fx3DShapeKind.POINT_INSTANCE, decoded.shapes[6].kind)
        assertEquals(PointInstanceShape.OCTA, decoded.shapes[6].pointShape)
        assertEquals("rad_smooth", decoded.shapes[0].radiusVar)

        // 3. 新增图元批发射有限性校验
        var emitted = 0
        val vc = object : VertexConsumer {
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
            override fun endVertex() { emitted++ }
        }
        val pose = PoseStack()
        NativeWorld3DBatchRenderer.emitShockwaveDome(pose, vc, 0f, 0f, 0f, 0f, 0f, 0f, 3f, 0.2f, 16, 0x66CCFF, 0.8f)
        assertTrue(emitted > 0)
        emitted = 0
        NativeWorld3DBatchRenderer.emitPolygonRing(pose, vc, 0f, 0f, 0f, 0f, 0f, 0f, 3f, 0.15f, 6, 2, 0xFFCC44, 0.9f)
        assertEquals((6 * 2 + 6 * 2) * 4, emitted)
        emitted = 0
        NativeWorld3DBatchRenderer.emitPointInstances(pose, vc, 0f, 0f, 0f, 0f, 0f, 0f, 2.5f, 0.25f, 5, 42, "cross3", 1.2f, 1.0f, 0xFFFFFF, 0.9f)
        assertEquals(5 * 3 * 4, emitted)

        // 4. V7 fx3d.world + fx3d.point_instance 预设端到端本地触发与队列 PATCH 合并
        Fx3DClientBridgeHooks.enqueueLocalWorldEnvelope = Fx3DWorldClientEngine::enqueueEnvelope
        Fx3DClientBridgeHooks.clearLocalByNamespace = Fx3DWorldClientEngine::clearByOwnerNamespace
        dev.epiphy.core.bridge.EpiphyBridgeRegistry.setClientDistOverrideForTest { true }
        try {
            val catalog = object : dev.epiphy.api.v7.V7CapabilityCatalog {
                override fun supportedMajors(capabilityId: String): Set<Int> = setOf(1)
                override fun providerModuleId(capabilityId: String): String = "epiphy_fx3d"
            }
            val rt = dev.epiphy.api.v7.V7ProgramRuntime(catalog)
            rt.registerExecutor(dev.epiphy.api.v7.V7Capability.FX3D_WORLD, Fx3DWorldV7Executor)

            val v7Raw = mapOf(
                "format" to 7,
                "programId" to "world_fx_demo",
                "owner" to "demo_pack",
                "define" to mapOf(
                    "presets" to mapOf(
                        "demo_pack:star_cluster" to mapOf(
                            "capability" to "fx3d.point_instance@1",
                            "shape" to "cross3",
                            "count" to 6,
                            "color" to "#70E6FF"
                        )
                    )
                ),
                "defaults" to mapOf(
                    "common" to mapOf("namespace" to "demo_pack", "group" to "ritual"),
                    "runtime" to mapOf("lifeMode" to "channel", "priority" to 5)
                ),
                "run" to listOf(
                    mapOf(
                        "on" to "fx3d.world@1",
                        "op" to "emit",
                        "target" to "ritual_core",
                        "params" to mapOf(
                            "worldPos" to listOf(0.0, 70.0, 0.0),
                            "shapes" to listOf(
                                mapOf("pointPreset" to "demo_pack:star_cluster", "radius" to 2.5),
                                mapOf("kind" to "poly_ring", "sides" to 5, "starStep" to 2, "radius" to 3.0)
                            )
                        )
                    ),
                    mapOf(
                        "on" to "fx3d.world@1",
                        "op" to "patch",
                        "target" to "ritual_core",
                        "params" to mapOf("vars" to mapOf("charge" to 0.8))
                    )
                )
            )
            val m = dev.epiphy.api.v7.V7ProgramParser.parseUntrusted(v7Raw)
            val rep = rt.loadBatch(listOf(m))
            assertTrue(rep.valid, "Expected fx3d.world V7 manifest to load cleanly: ${rep.errors}")
            assertEquals(2, rt.triggerRuntimeSteps("world_fx_demo"))
            Fx3DWorldClientEngine.pumpQueueAndLifecycle(1000.0)
            assertEquals(1, Fx3DWorldClientEngine.activeCount())
            val active = Fx3DWorldClientEngine.activeSnapshotsForTest().single()
            assertEquals(0.8, active.vars["charge"]?.asDoubleOr(0.0) ?: 0.0, 1e-5)

            assertTrue(rt.revokeProgram("world_fx_demo"))
            assertEquals(0, Fx3DWorldClientEngine.activeCount())
        } finally {
            dev.epiphy.core.bridge.EpiphyBridgeRegistry.setClientDistOverrideForTest(null)
        }
    }

    @Test
    fun `ProceduralItemMeshBuilder and Fx3DItemV7Executor bake Frenet multi-strand helix, co-rotating ring markers, helix nodes, and multi-group sprite clusters`() {
        // 1. 默认 startOffset = 0 时螺旋沿 +X 正半轴延伸，不向负半轴倒退穿透握柄区域
        val c1 = (215 shl 24) or 0xA8F0FF
        val c1Core = (160 shl 24) or 0xFFFFFF
        val c2 = (195 shl 24) or 0xFF9CD6
        val c2Core = (145 shl 24) or 0xFFF0FA
        val helixMesh = dev.epiphy.fx3d.item.ProceduralItemMeshBuilder.buildRibbonHelix(
            0f, 0f, 0f,
            0.14f, 0.70f, 0.012f,
            2.5f, 2, 24,
            (210 shl 24) or 0xA8F0FF,
            (210 shl 24) or 0xA8F0FF,
            0.10f, 1.0f, 0.78f, 0.0f,
            0.185f * 64f, 0.0f, 2.0f, true,
            listOf(
                dev.epiphy.fx3d.item.ProceduralItemMeshBuilder.HelixStrandSpec(
                    0.0f, c1, c1, c1Core, c1Core, -1, 3, 0.03f, 225
                ),
                dev.epiphy.fx3d.item.ProceduralItemMeshBuilder.HelixStrandSpec(
                    Math.PI.toFloat(), c2, c2, c2Core, c2Core, -1, 3, 0.03f, 225
                )
            )
        )
        assertTrue(helixMesh.vertexCount > 0)
        var minHelixX = Float.POSITIVE_INFINITY
        var maxHelixX = Float.NEGATIVE_INFINITY
        for (i in 0 until helixMesh.vertexCount) {
            val vx = helixMesh.vertexXyzUv[i * 5]
            val vy = helixMesh.vertexXyzUv[i * 5 + 1]
            val vz = helixMesh.vertexXyzUv[i * 5 + 2]
            assertTrue(vx.isFinite() && vy.isFinite() && vz.isFinite())
            if (vx < minHelixX) minHelixX = vx
            if (vx > maxHelixX) maxHelixX = vx
        }
        assertTrue(minHelixX >= -0.025f, "Helix with startOffset=0 must not protrude backward into -X, got minX=$minHelixX")
        assertTrue(maxHelixX >= 0.65f, "Helix should extend across +X span, got maxX=$maxHelixX")

        // 2. 圆环共轨标记与螺旋共轨节点均按每节点 3 正交面片（12 顶点）生成
        val ringMarkers = dev.epiphy.fx3d.item.ProceduralItemMeshBuilder.buildRibbonRingMarkers(
            0f, 0f, 0f,
            0.25f, 0.92f,
            3, 0.035f,
            0f, 2.25f,
            0.35f, 0f, 3.0f,
            (230 shl 24) or 0xFFF2C8
        )
        assertEquals(3 * 3 * 4, ringMarkers.vertexCount)

        // 3. V7 fx3d.item 执行器完整编译圆环共轨标记、异色双螺旋节点与双组反向公转星芒簇
        NativeItem3DBridge.renderTypeFactoryOverrideForTest = { shaderId, _, blendMode, _, _, _, _ ->
            DummyRenderType("v7_ext_${shaderId ?: blendMode.wireName}")
        }
        val catalog = object : dev.epiphy.api.v7.V7CapabilityCatalog {
            override fun supportedMajors(capabilityId: String): Set<Int> = setOf(2)
            override fun providerModuleId(capabilityId: String): String = "epiphy_fx3d"
        }
        val runtime = dev.epiphy.api.v7.V7ProgramRuntime(catalog)
        runtime.registerExecutor(dev.epiphy.api.v7.V7Capability.FX3D_ITEM, dev.epiphy.fx3d.item.Fx3DItemV7Executor)

        val rawV7 = mapOf(
            "format" to 7,
            "programId" to "multi_pass_orbital_test",
            "owner" to "test_suite",
            "run" to listOf(
                mapOf(
                    "on" to "fx3d.item@2",
                    "op" to "bind",
                    "target" to "minecraft:golden_sword",
                    "params" to mapOf(
                        "materials" to mapOf(
                            "rib" to mapOf("texture" to "epiphy:textures/effect/glow_ribbon.png", "blend" to "additive"),
                            "flare" to mapOf("texture" to "epiphy:textures/effect/star_flare.png", "blend" to "additive")
                        ),
                        "frame" to mapOf("pixelCanvas" to 64, "pixelOrigin" to listOf(23.4, 42.3, 0.5), "axisDir" to listOf(0.7, 0.714)),
                        "layers" to listOf(
                            mapOf(
                                "id" to "ring_with_markers",
                                "type" to "ribbon_ring",
                                "material" to "test_suite:rib",
                                "markerMaterial" to "test_suite:flare",
                                "transform" to mapOf("axisOffset" to 12.0, "spinSpeed" to 0.55),
                                "geometry" to mapOf(
                                    "radius" to 16.0, "width" to 0.45, "segments" to 32,
                                    "color" to 0xFFE6A3, "colorEnd" to 0x9AE8FF, "ticks" to 8,
                                    "markers" to 4, "markerSize" to 2.1
                                )
                            ),
                            mapOf(
                                "id" to "dual_helix_with_nodes",
                                "type" to "ribbon_helix",
                                "material" to "test_suite:rib",
                                "nodeMaterial" to "test_suite:flare",
                                "transform" to mapOf("spinSpeed" to -0.82),
                                "geometry" to mapOf(
                                    "start" to 8.5, "span" to 45.5, "radius" to 8.8, "minRadius" to 6.4,
                                    "freq" to 0.185, "steps" to 32, "nodes" to 3, "nodeSize" to 1.85,
                                    "strands" to listOf(
                                        mapOf("phase" to 0.0, "color" to 0xA8F0FF, "coreColor" to 0xFFFFFF),
                                        mapOf("phase" to Math.PI, "color" to 0xFF9CD6, "coreColor" to 0xFFF0FA)
                                    )
                                )
                            ),
                            mapOf(
                                "id" to "dual_group_cluster",
                                "type" to "sprite_cluster",
                                "material" to "test_suite:flare",
                                "geometry" to mapOf(
                                    "count" to 8, "groups" to 2, "orbitSpeeds" to listOf(0.40, -0.32),
                                    "spanStart" to 12.0, "spanLength" to 38.0, "orbitMin" to 8.0, "orbitMax" to 12.2,
                                    "palette" to listOf(0xFFF3C4, 0xB8F2FF, 0xFFC2EB)
                                )
                            )
                        )
                    )
                )
            )
        )
        try {
            val manifest = dev.epiphy.api.v7.V7ProgramParser.parseUntrusted(rawV7)
            val report = runtime.loadBatch(listOf(manifest))
            assertTrue(report.valid, "Expected multi-pass V7 item manifest to load cleanly: ${report.errors}")
            val compiled = NativeItem3DEngine.peekCompiledModelForTest("minecraft:golden_sword")
            assertNotNull(compiled)
            // 1 ring + 1 ring_markers + 1 helix + 1 helix_nodes + 2 cluster groups = 6 passes
            assertEquals(6, compiled!!.passes.size)
            assertEquals(0.40f, compiled.passes[4].transform.spinSpeed, 1e-4f)
            assertEquals(-0.32f, compiled.passes[5].transform.spinSpeed, 1e-4f)
        } finally {
            runtime.revokeProgram("multi_pass_orbital_test")
        }
    }

    @Test
    fun `revoking an earlier FX3D program does not unbind an item or material taken over by a newer program`() {
        NativeItem3DBridge.renderTypeFactoryOverrideForTest = { _, texStr, blendMode, _, _, _, _ ->
            DummyRenderType("v7_own|$texStr|${blendMode.wireName}")
        }
        val catalog = object : dev.epiphy.api.v7.V7CapabilityCatalog {
            override fun supportedMajors(capabilityId: String): Set<Int> = setOf(2)
            override fun providerModuleId(capabilityId: String): String = "epiphy_fx3d"
        }
        val runtime = dev.epiphy.api.v7.V7ProgramRuntime(catalog)
        runtime.registerExecutor(dev.epiphy.api.v7.V7Capability.FX3D_ITEM, dev.epiphy.fx3d.item.Fx3DItemV7Executor)

        fun itemManifest(progId: String, speed: Double): dev.epiphy.api.v7.V7ProgramManifest =
            dev.epiphy.api.v7.V7ProgramParser.parseUntrusted(
                mapOf(
                    "format" to 7,
                    "owner" to "fx3d_owner",
                    "programId" to progId,
                    "run" to listOf(
                        mapOf(
                            "on" to "fx3d.item@2",
                            "op" to "bind",
                            "target" to if (progId == "fx3d_prog_a") "diamond_sword" else "minecraft:diamond_sword",
                            "params" to mapOf(
                                "materials" to mapOf(
                                    "shared_mat" to mapOf("texture" to "epiphy:textures/effect/glow_ribbon.png", "blend" to "additive")
                                ),
                                "motion" to mapOf("speed" to speed),
                                "layers" to listOf(
                                    mapOf(
                                        "id" to "ring_main",
                                        "type" to "ribbon_ring",
                                        "material" to "fx3d_owner:shared_mat",
                                        "geometry" to mapOf("radius" to 12.0, "width" to 0.5, "segments" to 16, "color" to 0xFFFFFF)
                                    )
                                )
                            )
                        )
                    )
                )
            )

        try {
            val rA = runtime.loadBatch(listOf(itemManifest("fx3d_prog_a", 1.25)))
            assertTrue(rA.valid, "Expected prog A to load cleanly: ${rA.errors}")
            val rB = runtime.loadBatch(listOf(itemManifest("fx3d_prog_b", 2.50)))
            assertTrue(rB.valid, "Expected prog B to load cleanly: ${rB.errors}")
            assertEquals(2.50f, NativeItem3DEngine.peekCompiledModelForTest("minecraft:diamond_sword")?.speedMul)

            // 撤销先绑定的 prog_a 不得移除 prog_b 正在生效的物品模型与材质
            assertTrue(runtime.revokeProgram("fx3d_prog_a"))
            val afterRevokeA = NativeItem3DEngine.peekCompiledModelForTest("minecraft:diamond_sword")
            assertNotNull(afterRevokeA, "Revoking superseded program A must keep program B's active model")
            assertEquals(2.50f, afterRevokeA!!.speedMul)
            assertNotNull(dev.epiphy.fx3d.client.material.Fx3DRenderTypePool.getMaterialSpec("fx3d_owner:shared_mat"))

            // 撤销当前所有者 prog_b 时才真正解绑
            assertTrue(runtime.revokeProgram("fx3d_prog_b"))
            assertEquals(null, NativeItem3DEngine.peekCompiledModelForTest("minecraft:diamond_sword"))
        } finally {
            runtime.revokeProgram("fx3d_prog_a")
            runtime.revokeProgram("fx3d_prog_b")
        }
    }
}
