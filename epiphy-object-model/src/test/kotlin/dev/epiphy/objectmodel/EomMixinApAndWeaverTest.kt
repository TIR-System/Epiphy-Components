// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import dev.epiphy.api.objectmodel.EomMixinSide
import dev.epiphy.api.objectmodel.EomUnitSpec
import dev.epiphy.objectmodel.ap.EomMixinAnnotationProcessor
import dev.epiphy.objectmodel.runtime.EomFastGate
import dev.epiphy.objectmodel.runtime.EomManagedNodeDescriptor
import dev.epiphy.objectmodel.weave.EomMixinBytecodeWeaver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.tree.AnnotationNode
import org.objectweb.asm.tree.ClassNode
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import javax.tools.Diagnostic
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.ToolProvider

class EomMixinApAndWeaverTest {

    @AfterEach
    fun tearDown() {
        EomFastGate.resetForTestOnly()
    }

    private fun compileWithEomAp(tempDir: Path, fileName: String, javaSource: String): Pair<Boolean, List<String>> {
        val srcDir = tempDir.resolve("src")
        val outDir = tempDir.resolve("classes")
        Files.createDirectories(srcDir)
        Files.createDirectories(outDir)
        val srcFile = srcDir.resolve(fileName)
        Files.createDirectories(srcFile.parent)
        Files.writeString(srcFile, javaSource, StandardCharsets.UTF_8)

        val compiler = ToolProvider.getSystemJavaCompiler()
        val diagnostics = DiagnosticCollector<JavaFileObject>()
        compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8).use { fm ->
            val units = fm.getJavaFileObjects(srcFile)
            val cp = System.getProperty("java.class.path")
            val options = listOf("-classpath", cp, "-d", outDir.toAbsolutePath().toString(), "-proc:only")
            val task = compiler.getTask(null, fm, diagnostics, options, null, units)
            task.setProcessors(listOf(EomMixinAnnotationProcessor()))
            val ok = task.call()
            val errors = diagnostics.diagnostics
                .filter { it.kind == Diagnostic.Kind.ERROR }
                .map { it.getMessage(Locale.ROOT) }
            return ok to errors
        }
    }

    @Test
    fun `V7Envelope AP generates per-method descriptors, discovers inner Mixins by side, and rejects illegal patterns`(@TempDir tempDir: Path) {
        val validDir = tempDir.resolve("valid")
        val (okValid, validErrors) = compileWithEomAp(
            validDir,
            "demo/mixin/client/Item3DOverlayV7.java",
            """
            package demo.mixin.client;
            import dev.epiphy.api.objectmodel.EomIntrusiveness;
            import dev.epiphy.api.objectmodel.EomMixinSide;
            import dev.epiphy.api.objectmodel.EomNode;
            import dev.epiphy.api.objectmodel.EomScope;
            import dev.epiphy.api.objectmodel.V7Envelope;
            import org.spongepowered.asm.mixin.Mixin;
            import org.spongepowered.asm.mixin.injection.At;
            import org.spongepowered.asm.mixin.injection.Inject;
            import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

            @V7Envelope(
                format = 7,
                owner = "epiphy_test",
                programId = "item_overlay",
                defaultScope = EomScope.ISOLATED,
                defaultFaultTripThreshold = 2,
                side = EomMixinSide.CLIENT
            )
            public final class Item3DOverlayV7 {
                private Item3DOverlayV7() {}

                @Mixin(String.class)
                public static abstract class BakeryMixin {
                    @EomNode(
                        id = "bake_observe",
                        targetPoint = "mc.model.bake",
                        isolatedSlots = {"model.bake"},
                        intrusiveness = EomIntrusiveness.OBSERVE
                    )
                    @Inject(method = "toString", at = @At("HEAD"))
                    private void onBake(CallbackInfo ci) {}
                }

                @Mixin(Integer.class)
                public static abstract class RenderMixin {
                    @EomNode(
                        id = "slot_head",
                        isolatedSlots = {"render.head"},
                        faultGroup = "pose_pair"
                    )
                    @Inject(method = "toString", at = @At("HEAD"))
                    private void onHead(CallbackInfo ci) {}

                    @EomNode(
                        id = "slot_tail",
                        isolatedSlots = {"render.tail"},
                        faultGroup = "pose_pair"
                    )
                    @Inject(method = "toString", at = @At("RETURN"))
                    private void onTail(CallbackInfo ci) {}
                }
            }
            """.trimIndent()
        )
        assertTrue(okValid, "Expected valid @V7Envelope + @EomNode source to compile, errors=$validErrors")
        val indexFile = validDir.resolve("classes/META-INF/epiphy/eom-nodes.index")
        assertTrue(Files.isRegularFile(indexFile))
        val indexedLines = Files.readAllLines(indexFile, StandardCharsets.UTF_8).filter { it.isNotBlank() }
        assertEquals(3, indexedLines.size)

        URLClassLoader(arrayOf(validDir.resolve("classes").toUri().toURL()), javaClass.classLoader).use { cl ->
            EomFastGate.ensureClasspathDescriptorsLoaded(cl)
            val bakeNodes = EomFastGate.nodesForMixinClass("demo.mixin.client.Item3DOverlayV7\$BakeryMixin")
            val renderNodes = EomFastGate.nodesForMixinClass("demo.mixin.client.Item3DOverlayV7\$RenderMixin")
            assertEquals(1, bakeNodes.size)
            assertEquals(2, renderNodes.size)

            // 独立节点拥有不同 slotId，而显式指定相同 faultGroup = "pose_pair" 的成对方法共享同一 slotId
            assertNotEquals(bakeNodes[0].slotId, renderNodes[0].slotId)
            assertEquals(renderNodes[0].slotId, renderNodes[1].slotId)

            // 自动发现内部类：客户端环境返回两个内部 Mixin，Dedicated Server 环境自动过滤 CLIENT 信封返回空列表
            val clientDiscovered = EomFastGate.discoverRelativeMixinClasses("demo.mixin", isClientEnvironment = true)
            assertEquals(
                listOf("client.Item3DOverlayV7\$BakeryMixin", "client.Item3DOverlayV7\$RenderMixin"),
                clientDiscovered
            )
            val serverDiscovered = EomFastGate.discoverRelativeMixinClasses("demo.mixin", isClientEnvironment = false)
            assertTrue(serverDiscovered.isEmpty(), "Client-only @V7Envelope Mixins must not be discovered on Dedicated Server")
        }

        // Reject 1: Injector method missing @EomNode inside @V7Envelope
        val (okMissingNode, errMissingNode) = compileWithEomAp(
            tempDir.resolve("missing_node"),
            "demo/MissingNodeV7.java",
            """
            package demo;
            import dev.epiphy.api.objectmodel.EomNode;
            import dev.epiphy.api.objectmodel.V7Envelope;
            import org.spongepowered.asm.mixin.Mixin;
            import org.spongepowered.asm.mixin.injection.At;
            import org.spongepowered.asm.mixin.injection.Inject;
            import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

            @V7Envelope(owner = "epiphy_test", programId = "missing_node")
            public final class MissingNodeV7 {
                @Mixin(String.class)
                public static abstract class InnerMixin {
                    @EomNode(id = "ok_node", isolatedSlots = {"slot.ok"})
                    @Inject(method = "toString", at = @At("HEAD"))
                    private void okHook(CallbackInfo ci) {}

                    @Inject(method = "toString", at = @At("RETURN"))
                    private void unmanagedHook(CallbackInfo ci) {}
                }
            }
            """.trimIndent()
        )
        assertFalse(okMissingNode)
        assertTrue(errMissingNode.any { it.contains("must be annotated with @EomNode") })

        // Reject 2: ISOLATED @EomNode without isolatedSlots
        val (okNoSlots, errNoSlots) = compileWithEomAp(
            tempDir.resolve("noslots"),
            "demo/MissingSlotsV7.java",
            """
            package demo;
            import dev.epiphy.api.objectmodel.EomNode;
            import dev.epiphy.api.objectmodel.V7Envelope;
            import org.spongepowered.asm.mixin.Mixin;
            import org.spongepowered.asm.mixin.injection.At;
            import org.spongepowered.asm.mixin.injection.Inject;
            import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

            @V7Envelope(owner = "epiphy_test", programId = "bad_isolated")
            public final class MissingSlotsV7 {
                @Mixin(String.class)
                public static abstract class InnerMixin {
                    @EomNode(id = "node_a")
                    @Inject(method = "toString", at = @At("HEAD"))
                    private void hook(CallbackInfo ci) {}
                }
            }
            """.trimIndent()
        )
        assertFalse(okNoSlots)
        assertTrue(errNoSlots.any { it.contains("isolatedSlots") })

        // Reject 3: @Overwrite inside @V7Envelope
        val (okOverwrite, errOverwrite) = compileWithEomAp(
            tempDir.resolve("overwrite"),
            "demo/OverwriteV7.java",
            """
            package demo;
            import dev.epiphy.api.objectmodel.V7Envelope;
            import org.spongepowered.asm.mixin.Mixin;
            import org.spongepowered.asm.mixin.Overwrite;

            @V7Envelope(owner = "epiphy_test", programId = "bad_overwrite")
            public final class OverwriteV7 {
                @Mixin(String.class)
                public static abstract class InnerMixin {
                    @Overwrite
                    public int length() { return 0; }
                }
            }
            """.trimIndent()
        )
        assertFalse(okOverwrite)
        assertTrue(errOverwrite.any { it.contains("@Overwrite") })
    }

    open class MultiMethodSingleMixinTemplate {
        @JvmField
        var injectCountA: Int = 0

        @JvmField
        var pairHeadCount: Int = 0

        @JvmField
        var pairTailCount: Int = 0

        @JvmField
        var throwOnNodeA: Boolean = false

        @JvmField
        var throwOnPairHead: Boolean = false

        fun handler_zza000_onNodeA() {
            if (throwOnNodeA) throw IllegalStateException("nodeA failure")
            injectCountA++
        }

        fun modify_zzb000_onNodeB(original: String, extraFlag: Int): String {
            return "$original#nodeB($extraFlag)"
        }

        fun wrapMethod_zzc000_onNodeC(base: Int, op: Operation<Int>): Int {
            return op.call(base) * 10
        }

        fun handler_zzd000_onPairHead() {
            if (throwOnPairHead) throw RuntimeException("pair head failure")
            pairHeadCount++
        }

        fun handler_zze000_onPairTail() {
            pairTailCount++
        }
    }

    @Test
    fun `EomMixinBytecodeWeaver isolates per-method slots within the same Mixin class and co-trips shared faultGroups`() {
        val engine = DefaultEomEngine(bindFastGateOnInit = false)
        EomFastGate.bindEngine(engine)

        fun makeDesc(nodeId: String, srcMethod: String, faultGroup: String = ""): EomManagedNodeDescriptor {
            val uid = "test_mod:prog/$nodeId"
            val spec = EomUnitSpec(unitId = uid, owner = "test_mod", targetPoint = "tp.$nodeId", isolatedSlots = setOf("s.$nodeId"))
            val shareKey = if (faultGroup.isNotEmpty()) "test_mod:prog#group:$faultGroup" else uid
            val slot = EomFastGate.allocateOrGetSlot(uid, slotShareKey = shareKey, faultTripThreshold = 2, initialActive = true)
            engine.registerUnit(spec)
            return EomManagedNodeDescriptor(
                spec = spec,
                programId = "prog",
                nodeId = nodeId,
                enclosingClassName = "demo.EnvV7",
                mixinBinaryName = "demo.EnvV7\$SharedHostMixin",
                sourceMethodName = srcMethod,
                faultGroup = faultGroup,
                faultTripThreshold = 2,
                side = EomMixinSide.COMMON,
                slotId = slot
            )
        }

        // 同一个 static @Mixin 类内的 5 个方法：3 个完全独立节点 + 1 对共享 faultGroup 的成对节点
        val descriptors = listOf(
            makeDesc("node_a", "onNodeA"),
            makeDesc("node_b", "onNodeB"),
            makeDesc("node_c", "onNodeC"),
            makeDesc("pair_head", "onPairHead", faultGroup = "stack_pair"),
            makeDesc("pair_tail", "onPairTail", faultGroup = "stack_pair")
        )

        val templateResource = MultiMethodSingleMixinTemplate::class.java.name.replace('.', '/') + ".class"
        val rawBytes = MultiMethodSingleMixinTemplate::class.java.classLoader.getResourceAsStream(templateResource)!!.readBytes()
        val cn = ClassNode()
        ClassReader(rawBytes).accept(cn, 0)
        val oldInternalName = cn.name
        val wovenInternalName = cn.name + "_MethodLevelWoven"
        cn.name = wovenInternalName

        for (m in cn.methods) {
            var insn = m.instructions.first
            while (insn != null) {
                when (insn) {
                    is org.objectweb.asm.tree.FieldInsnNode -> if (insn.owner == oldInternalName) insn.owner = wovenInternalName
                    is org.objectweb.asm.tree.MethodInsnNode -> if (insn.owner == oldInternalName) insn.owner = wovenInternalName
                }
                insn = insn.next
            }
            val nodeIdTag = when (m.name) {
                "handler_zza000_onNodeA" -> "node_a"
                "modify_zzb000_onNodeB" -> "node_b"
                "wrapMethod_zzc000_onNodeC" -> "node_c"
                "handler_zzd000_onPairHead" -> "pair_head"
                "handler_zze000_onPairTail" -> "pair_tail"
                else -> null
            }
            if (nodeIdTag != null) {
                val mergedAnn = AnnotationNode(EomMixinBytecodeWeaver.MIXIN_MERGED_DESC).apply {
                    values = listOf("mixin", "demo.EnvV7\$SharedHostMixin", "priority", 1000)
                }
                val eomNodeAnn = AnnotationNode(EomMixinBytecodeWeaver.EOM_NODE_DESC).apply {
                    values = listOf("id", nodeIdTag)
                }
                m.visibleAnnotations = mutableListOf(mergedAnn, eomNodeAnn)
            }
        }

        val wovenCount = EomMixinBytecodeWeaver.weaveMergedNodeMethods(cn, "demo.EnvV7\$SharedHostMixin", descriptors)
        assertEquals(5, wovenCount)

        // 仅开启 COMPUTE_MAXS（模拟 Sponge MixinTransformer 写出），由 Java 17 Verifier 校验 StackMapTable
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        cn.accept(cw)
        val wovenBytes = cw.toByteArray()

        val wovenClass = object : ClassLoader(javaClass.classLoader) {
            fun loadWoven(name: String, bytes: ByteArray): Class<*> = defineClass(name, bytes, 0, bytes.size)
        }.loadWoven(wovenInternalName.replace('/', '.'), wovenBytes)

        val inst = wovenClass.getDeclaredConstructor().newInstance()
        val mNodeA = wovenClass.getMethod("handler_zza000_onNodeA")
        val mNodeB = wovenClass.getMethod("modify_zzb000_onNodeB", String::class.java, Int::class.javaPrimitiveType)
        val mNodeC = wovenClass.getMethod("wrapMethod_zzc000_onNodeC", Int::class.javaPrimitiveType, Operation::class.java)
        val mPairHead = wovenClass.getMethod("handler_zzd000_onPairHead")
        val mPairTail = wovenClass.getMethod("handler_zze000_onPairTail")

        // 1. 当同类的 node_a 连续抛异常触发熔断时，同类的 node_b 和 node_c 不受连坐，继续正常工作！
        wovenClass.getField("throwOnNodeA").setBoolean(inst, true)
        mNodeA.invoke(inst)
        mNodeA.invoke(inst)
        assertFalse(engine.isUnitActive("tp.node_a", "test_mod:prog/node_a"))
        assertTrue(engine.isUnitActive("tp.node_b", "test_mod:prog/node_b"))
        assertTrue(engine.isUnitActive("tp.node_c", "test_mod:prog/node_c"))
        assertEquals("tex#nodeB(9)", mNodeB.invoke(inst, "tex", 9))
        val opImpl = Operation<Int> { args -> (args[0] as Int) + 4 }
        assertEquals(60, mNodeC.invoke(inst, 2, opImpl))

        // 2. 单独撤销 node_c，不影响 node_b
        engine.revokeUnit("test_mod:prog/node_c")
        assertEquals(6, mNodeC.invoke(inst, 2, opImpl))
        assertEquals("tex#nodeB(5)", mNodeB.invoke(inst, "tex", 5))

        // 3. 成对 faultGroup = "stack_pair"：pair_head 报错满 2 次熔断后，pair_tail 同步一起旁路，且仍不影响旁边的 node_b
        mPairHead.invoke(inst)
        mPairTail.invoke(inst)
        assertEquals(1, wovenClass.getField("pairHeadCount").getInt(inst))
        assertEquals(1, wovenClass.getField("pairTailCount").getInt(inst))

        wovenClass.getField("throwOnPairHead").setBoolean(inst, true)
        mPairHead.invoke(inst)
        mPairHead.invoke(inst)
        assertFalse(engine.isUnitActive("tp.pair_head", "test_mod:prog/pair_head"))
        assertFalse(engine.isUnitActive("tp.pair_tail", "test_mod:prog/pair_tail"))
        mPairTail.invoke(inst) // 已随成对组同步旁路，计数保持为 1
        assertEquals(1, wovenClass.getField("pairTailCount").getInt(inst))
        assertTrue(engine.isUnitActive("tp.node_b", "test_mod:prog/node_b"))
    }
}
