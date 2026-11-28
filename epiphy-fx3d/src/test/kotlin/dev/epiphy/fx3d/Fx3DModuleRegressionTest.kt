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
    fun `Item3D spec produces identical vertex counts, material keys, and transform fingerprints across JS and Native paths`() {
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
            "kubejs/startup_scripts/通用组件/Epiphy的-物品三维渲染器.js"
        )) {
            val p = root.resolve(rel)
            cx.evaluateString(scope, Files.readString(p, StandardCharsets.UTF_8), rel, 1, null)
        }

        val capturedMaterials = ArrayList<String>()
        NativeItem3DBridge.renderTypeFactoryOverrideForTest = { shaderId, texStr, blendMode, blur, cull, depthWrite, depthTest ->
            val sig = "${shaderId ?: "builtin"}|$texStr|${blendMode.wireName}|blur=$blur|cull=$cull|dw=$depthWrite|dt=$depthTest"
            capturedMaterials.add(sig)
            DummyRenderType("eq_$sig")
        }

        val harnessJs = """
            var I3D = global.EpiphyItem3DRenderer;
            var rawSpec = {
                model: { renderBase: true, flushBase: true },
                frame: { origin: [0.5, 0.45, 0.5], axisAngleDeg: 35.0 },
                motion: { speed: 1.35, attackExpand: 0.25 },
                lod: { guiScale: 0.82 },
                layers: [
                    {
                        id: 'ov_base',
                        type: 'surface_overlay',
                        visibleIn: 'all',
                        shader: 'epiphy:demo_cosmos',
                        texture: 'epiphy:textures/effect/white_pixel.png',
                        blend: 'screen',
                        depthWrite: false,
                        flushAfter: true,
                        uniforms: { Time: 'time', Gain: 1.25 }
                    },
                    {
                        id: 'ring_main',
                        type: 'ribbon_ring',
                        visibleIn: 'hand',
                        radius: 0.65,
                        width: 0.08,
                        segments: 16,
                        blend: 'additive',
                        spinSpeed: 1.2,
                        tiltU: 0.4,
                        tiltV: -0.25
                    },
                    {
                        id: 'helix_sub',
                        type: 'ribbon_helix',
                        visibleIn: 'gui',
                        radius: 0.35,
                        length: 0.9,
                        turns: 2.0,
                        strands: 2,
                        segments: 12,
                        blend: 'translucent'
                    },
                    {
                        id: 'stars',
                        type: 'sprite_cluster',
                        count: 4,
                        blend: 'multiply',
                        bobAmp: 0.06,
                        bobFreq: 2.1
                    }
                ]
            };
            var norm = I3D._pure.normalizeItemSpec('minecraft:diamond_sword', rawSpec);
            var jsPasses = [];
            var nativePayloadPasses = [];
            for (var li = 0; li < norm.layers.length; li++) {
                var descs = I3D._pure.compileLayerToDescriptors(norm.layers[li], norm);
                for (var di = 0; di < descs.length; di++) {
                    var d = descs[di];
                    var vq = I3D._pure.validateQuadsFinite(d.quads).valid;
                    if (vq.length === 0) continue;
                    var xyzUv = [];
                    var rgba = [];
                    for (var qi = 0; qi < vq.length; qi++) {
                        var q = vq[qi];
                        xyzUv.push(q.p0[0], q.p0[1], q.p0[2], q.u0, q.v0);
                        rgba.push(q.rgba0 !== undefined ? q.rgba0 : q.rgba);
                        xyzUv.push(q.p1[0], q.p1[1], q.p1[2], q.u1, q.v1);
                        rgba.push(q.rgba1 !== undefined ? q.rgba1 : q.rgba);
                        xyzUv.push(q.p2[0], q.p2[1], q.p2[2], q.u2, q.v2);
                        rgba.push(q.rgba2 !== undefined ? q.rgba2 : q.rgba);
                        xyzUv.push(q.p3[0], q.p3[1], q.p3[2], q.u3, q.v3);
                        rgba.push(q.rgba3 !== undefined ? q.rgba3 : q.rgba);
                    }
                    jsPasses.push({
                        id: d.id,
                        isOverlay: d.category === 'overlay',
                        visibleIn: d.visibleIn || 'all',
                        vertCount: vq.length * 4,
                        matSig: (d.material.shader || 'builtin') + '|' + d.material.texture + '|' + d.material.blend +
                            '|blur=' + Boolean(d.material.blur) + '|cull=' + Boolean(d.material.cull) +
                            '|dw=' + Boolean(d.material.depthWrite) + '|dt=' + Boolean(d.material.depthTest),
                        flushAfter: Boolean(d.material.flushAfter),
                        trMode: d.transform.mode,
                        cx: Number(d.transform.cx != null ? d.transform.cx : 0.5),
                        cy: Number(d.transform.cy != null ? d.transform.cy : 0.5),
                        cz: Number(d.transform.cz != null ? d.transform.cz : 0.5),
                        spinSpeed: Number(d.transform.spinSpeed || 0.0),
                        bobAmp: Number(d.transform.bobAmp || 0.0)
                    });
                    nativePayloadPasses.push({
                        id: d.id,
                        category: d.category || 'geometry',
                        visibleIn: d.visibleIn || 'all',
                        material: d.material,
                        uniforms: d.uniforms,
                        transform: d.transform || { mode: 'identity' },
                        xyzUv: xyzUv,
                        rgba: rgba
                    });
                }
            }
            ({
                speed: norm.motion.speed,
                attackExpand: norm.motion.attackExpand,
                guiScale: norm.lod.guiScale,
                flushBase: norm.model.flushBase,
                renderBase: norm.model.renderBase,
                jsPasses: jsPasses,
                nativePayloadPasses: nativePayloadPasses
            });
        """.trimIndent()

        @Suppress("UNCHECKED_CAST")
        val bundle = cx.evaluateString(scope, harnessJs, "item3d_eq_harness.js", 1, null) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val jsPasses = bundle["jsPasses"] as List<Map<String, Any?>>
        val nativePayloadPasses = bundle["nativePayloadPasses"] as List<*>

        val nativeModel = NativeItem3DBridge.parseCompiledItemModel(
            cleanId = "minecraft:diamond_sword",
            speedMul = (bundle["speed"] as Number).toDouble(),
            attackExpand = (bundle["attackExpand"] as Number).toDouble(),
            guiScale = (bundle["guiScale"] as Number).toDouble(),
            rawPasses = nativePayloadPasses,
            flushBase = bundle["flushBase"] as Boolean,
            renderBase = bundle["renderBase"] as Boolean
        )

        assertNotNull(nativeModel)
        assertEquals(jsPasses.size, nativeModel.passes.size)
        for (i in jsPasses.indices) {
            val jp = jsPasses[i]
            val np = nativeModel.passes[i]
            assertEquals(jp["id"]?.toString(), np.id)
            assertEquals(jp["isOverlay"], np.isOverlay)
            assertEquals(jp["visibleIn"]?.toString(), np.visibleIn)
            assertEquals((jp["vertCount"] as Number).toInt(), np.vertexCount)
            assertEquals(jp["flushAfter"], np.flushAfter)
            assertEquals(jp["matSig"]?.toString(), capturedMaterials[i])
            assertEquals(jp["trMode"]?.toString(), np.transform.mode)
        }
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
