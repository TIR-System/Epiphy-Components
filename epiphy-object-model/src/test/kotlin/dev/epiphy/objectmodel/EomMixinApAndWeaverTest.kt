// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import dev.epiphy.api.objectmodel.EomFaultPolicy
import dev.epiphy.api.objectmodel.EomMixinSide
import dev.epiphy.api.objectmodel.EomScope
import dev.epiphy.api.objectmodel.EomUnitSpec
import dev.epiphy.objectmodel.ap.EomMixinAnnotationProcessor
import dev.epiphy.objectmodel.runtime.EomFastGate
import dev.epiphy.objectmodel.runtime.EomManagedNodeDescriptor
import dev.epiphy.objectmodel.weave.EomMixinBytecodeWeaver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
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

    private fun compileWithEomAp(
        tempDir: Path,
        fileName: String,
        javaSource: String
    ): Triple<Boolean, List<String>, List<String>> {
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
            val warnings = diagnostics.diagnostics
                .filter { it.kind == Diagnostic.Kind.WARNING || it.kind == Diagnostic.Kind.MANDATORY_WARNING }
                .map { it.getMessage(Locale.ROOT) }
            return Triple(ok, errors, warnings)
        }
    }

    @Test
    fun `V7Envelope AP defaults to COMPOSABLE, blocks C1 outer non-constants & @Redirect, and parses cold metadata`(@TempDir tempDir: Path) {
        val validDir = tempDir.resolve("valid")
        val (okValid, validErrors, validWarnings) = compileWithEomAp(
            validDir,
            "demo/mixin/client/Item3DOverlayV7.java",
            """
            package demo.mixin.client;
            import dev.epiphy.api.objectmodel.EomFaultPolicy;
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
                defaultFaultTripThreshold = 2,
                side = EomMixinSide.CLIENT
            )
            public final class Item3DOverlayV7 {
                // 编译期常量合法，javac 直接内联，不引爆 Mixin 包跨加载
                private static final int CONST_TAG = 7;

                private Item3DOverlayV7() {}

                @Mixin(String.class)
                public static abstract class BakeryMixin {
                    @EomNode(
                        id = "bake_observe",
                        targetPoint = "mc.model.bake",
                        intrusiveness = EomIntrusiveness.OBSERVE,
                        coldFields = {"layerWeight=2.5", "enabled=true"},
                        presetRedirects = {"fx3d.material:old_mat->new_mat"},
                        injectionRedirects = {"mc.render->custom.render"},
                        relationPatches = {"LINK_EDGE:epiphy_test:item_overlay/bake_observe->epiphy_test:item_overlay/slot_head@paired"}
                    )
                    @Inject(method = "toString", at = @At("HEAD"))
                    private void onBake(CallbackInfo ci) {}
                }

                @Mixin(Integer.class)
                public static abstract class RenderMixin {
                    @EomNode(
                        id = "slot_head",
                        sealedSlots = {"render.head"},
                        faultGroup = "pose_pair"
                    )
                    @Inject(method = "toString", at = @At("HEAD"))
                    private void onHead(CallbackInfo ci) {}

                    @EomNode(
                        id = "slot_tail",
                        scope = EomScope.ISOLATED,
                        isolatedSlots = {"render.tail"},
                        faultGroup = "pose_pair",
                        onFault = EomFaultPolicy.RECORD_AND_RETHROW
                    )
                    @Inject(method = "toString", at = @At("RETURN"))
                    private void onTail(CallbackInfo ci) {}

                    // 测试 REPLACE 未配 sealedSlots 时发出编译期告警
                    @EomNode(
                        id = "unsealed_replace",
                        intrusiveness = EomIntrusiveness.REPLACE
                    )
                    @Inject(method = "hashCode", at = @At("HEAD"))
                    private void onUnsealedReplace(CallbackInfo ci) {}
                }
            }
            """.trimIndent()
        )
        assertTrue(okValid, "Expected valid COMPOSABLE-default @V7Envelope source to compile, errors=$validErrors")
        assertTrue(validWarnings.any { it.contains("without declaring sealedSlots") })
        val indexFile = validDir.resolve("classes/META-INF/epiphy/eom-nodes.index")
        assertTrue(Files.isRegularFile(indexFile))
        val indexedLines = Files.readAllLines(indexFile, StandardCharsets.UTF_8).filter { it.isNotBlank() }
        assertEquals(4, indexedLines.size)

        URLClassLoader(arrayOf(validDir.resolve("classes").toUri().toURL()), javaClass.classLoader).use { cl ->
            EomFastGate.ensureClasspathDescriptorsLoaded(cl)
            val bakeNodes = EomFastGate.nodesForMixinClass("demo.mixin.client.Item3DOverlayV7\$BakeryMixin")
            val renderNodes = EomFastGate.nodesForMixinClass("demo.mixin.client.Item3DOverlayV7\$RenderMixin")
            assertEquals(1, bakeNodes.size)
            assertEquals(3, renderNodes.size)
            assertEquals(EomScope.COMPOSABLE, bakeNodes[0].spec.scope)
            assertEquals(2.5, bakeNodes[0].spec.coldFields["layerWeight"])
            assertEquals("new_mat", bakeNodes[0].spec.presetRedirects.single().cleanTo)
            assertEquals(EomFaultPolicy.RECORD_AND_RETHROW, renderNodes.first { it.nodeId == "slot_tail" }.faultPolicy)

            assertNotEquals(bakeNodes[0].slotId, renderNodes[0].slotId)
            val pairHead = renderNodes.first { it.nodeId == "slot_head" }
            val pairTail = renderNodes.first { it.nodeId == "slot_tail" }
            assertEquals(pairHead.slotId, pairTail.slotId)

            val clientDiscovered = EomFastGate.discoverRelativeMixinClasses("demo.mixin", true)
            assertEquals(
                listOf("client.Item3DOverlayV7\$BakeryMixin", "client.Item3DOverlayV7\$RenderMixin"),
                clientDiscovered
            )
            val serverDiscovered = EomFastGate.discoverRelativeMixinClasses("demo.mixin", false)
            assertTrue(serverDiscovered.isEmpty())
        }

        // C1 Reject: 外层 @V7Envelope 不得声明非常量字段或静态辅助方法
        val (okOuterField, errOuterField, _) = compileWithEomAp(
            tempDir.resolve("c1_field"),
            "demo/OuterFieldV7.java",
            """
            package demo;
            import dev.epiphy.api.objectmodel.EomNode;
            import dev.epiphy.api.objectmodel.V7Envelope;
            import org.spongepowered.asm.mixin.Mixin;
            import org.spongepowered.asm.mixin.injection.At;
            import org.spongepowered.asm.mixin.injection.Inject;
            import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

            @V7Envelope(owner = "epiphy_test", programId = "outer_state")
            public final class OuterFieldV7 {
                private static boolean SHARED_FLAG = false;
                private static void helper() {}
                @Mixin(String.class)
                public static abstract class InnerMixin {
                    @EomNode(id = "n1")
                    @Inject(method = "toString", at = @At("HEAD"))
                    private void okHook(CallbackInfo ci) {}
                }
            }
            """.trimIndent()
        )
        assertFalse(okOuterField)
        assertTrue(errOuterField.any { it.contains("non-constant field") })
        assertTrue(errOuterField.any { it.contains("cannot declare method") })

        // Reject 2: 显式 ISOLATED 仍必须填 isolatedSlots
        val (okNoSlots, errNoSlots, _) = compileWithEomAp(
            tempDir.resolve("noslots"),
            "demo/MissingSlotsV7.java",
            """
            package demo;
            import dev.epiphy.api.objectmodel.EomNode;
            import dev.epiphy.api.objectmodel.EomScope;
            import dev.epiphy.api.objectmodel.V7Envelope;
            import org.spongepowered.asm.mixin.Mixin;
            import org.spongepowered.asm.mixin.injection.At;
            import org.spongepowered.asm.mixin.injection.Inject;
            import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

            @V7Envelope(owner = "epiphy_test", programId = "bad_isolated", defaultScope = EomScope.ISOLATED)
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

        // E1 & @Overwrite Reject
        val (okRedirect, errRedirect, _) = compileWithEomAp(
            tempDir.resolve("redirect"),
            "demo/RedirectV7.java",
            """
            package demo;
            import dev.epiphy.api.objectmodel.EomNode;
            import dev.epiphy.api.objectmodel.V7Envelope;
            import org.spongepowered.asm.mixin.Mixin;
            import org.spongepowered.asm.mixin.injection.At;
            import org.spongepowered.asm.mixin.injection.Redirect;

            @V7Envelope(owner = "epiphy_test", programId = "bad_redirect")
            public final class RedirectV7 {
                @Mixin(String.class)
                public static abstract class InnerMixin {
                    @EomNode(id = "red_node")
                    @Redirect(method = "trim", at = @At("HEAD"))
                    private String red() { return ""; }
                }
            }
            """.trimIndent()
        )
        assertFalse(okRedirect)
        assertTrue(errRedirect.any { it.contains("@Redirect is forbidden") })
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

        @JvmField
        var throwOnRethrow: Boolean = false

        @JvmField
        var rethrowExecCount: Int = 0

        @JvmField
        var wrapCondExecCount: Int = 0

        @JvmField
        var throwOnWrapCond: Boolean = false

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

        fun handler_zzf000_onRethrow() {
            if (throwOnRethrow) throw IllegalStateException("stack sensitive failure")
            rethrowExecCount++
        }

        fun wrapWithCondition_zzg000_onCond(tag: String): Boolean {
            if (throwOnWrapCond) throw IllegalArgumentException("cond error on $tag")
            wrapCondExecCount++
            return false
        }
    }

    @Test
    fun `EomMixinBytecodeWeaver handles faultGroup AND sync (H2), RECORD_AND_RETHROW (H6), WrapWithCondition (M2), and EXPAND_FRAMES pipeline (M1)`() {
        val engine = DefaultEomEngine(bindFastGateOnInit = false)
        EomFastGate.setPrimaryEngine(engine)

        fun makeDesc(
            nodeId: String,
            srcMethod: String,
            faultGroup: String = "",
            faultPolicy: EomFaultPolicy = EomFaultPolicy.SWALLOW_AND_FALLBACK,
            injectorKind: String = "INJECT"
        ): EomManagedNodeDescriptor {
            val uid = "test_mod:prog/$nodeId"
            val spec = EomUnitSpec(unitId = uid, owner = "test_mod", targetPoint = "tp.$nodeId")
            val shareKey = if (faultGroup.isNotEmpty()) "test_mod:prog#group:$faultGroup" else uid
            val slot = EomFastGate.allocateOrGetSlot(uid, shareKey, 2, true)
            engine.registerUnit(spec)
            return EomManagedNodeDescriptor(
                spec,
                "prog",
                nodeId,
                "demo.EnvV7",
                "demo.EnvV7\$SharedHostMixin",
                srcMethod,
                faultGroup,
                2,
                EomMixinSide.COMMON,
                slot,
                faultPolicy,
                injectorKind,
                ""
            )
        }

        val descriptors = listOf(
            makeDesc("node_a", "onNodeA"),
            makeDesc("node_b", "onNodeB"),
            makeDesc("node_c", "onNodeC", injectorKind = "WRAP_METHOD"),
            makeDesc("pair_head", "onPairHead", faultGroup = "stack_pair"),
            makeDesc("pair_tail", "onPairTail", faultGroup = "stack_pair"),
            makeDesc("rethrow_node", "onRethrow", faultPolicy = EomFaultPolicy.RECORD_AND_RETHROW),
            makeDesc("cond_node", "onCond", injectorKind = "WRAP_WITH_CONDITION")
        )

        val templateResource = MultiMethodSingleMixinTemplate::class.java.name.replace('.', '/') + ".class"
        val rawBytes = MultiMethodSingleMixinTemplate::class.java.classLoader.getResourceAsStream(templateResource)!!.readBytes()
        val cn = ClassNode()
        // M1: 对齐 Sponge Mixin 0.8.5 TreeTransformer 使用 EXPAND_FRAMES 读取
        ClassReader(rawBytes).accept(cn, ClassReader.EXPAND_FRAMES)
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
                "handler_zzf000_onRethrow" -> "rethrow_node"
                "wrapWithCondition_zzg000_onCond" -> "cond_node"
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
        assertEquals(7, wovenCount)

        // M1: 对齐真实 Sponge Mixin 0.8.5 TreeTransformer 写出标志（COMPUTE_MAXS | COMPUTE_FRAMES）
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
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
        val mRethrow = wovenClass.getMethod("handler_zzf000_onRethrow")
        val mCond = wovenClass.getMethod("wrapWithCondition_zzg000_onCond", String::class.java)

        // 1. 独立熔断不连坐同类其他方法
        wovenClass.getField("throwOnNodeA").setBoolean(inst, true)
        mNodeA.invoke(inst)
        mNodeA.invoke(inst)
        assertFalse(engine.isUnitActive("tp.node_a", "test_mod:prog/node_a"))
        assertTrue(engine.isUnitActive("tp.node_b", "test_mod:prog/node_b"))
        assertEquals("tex#nodeB(9)", mNodeB.invoke(inst, "tex", 9))
        val opImpl = Operation<Int> { args -> (args[0] as Int) + 4 }
        assertEquals(60, mNodeC.invoke(inst, 2, opImpl))

        // 2. M2: @WrapWithCondition 正常运行返回 false，抛错/熔断旁路后返回 true（放行原调用）
        assertEquals(false, mCond.invoke(inst, "pass"))
        wovenClass.getField("throwOnWrapCond").setBoolean(inst, true)
        assertEquals(true, mCond.invoke(inst, "err1"))
        assertEquals(true, mCond.invoke(inst, "err2"))
        assertFalse(engine.isUnitActive("tp.cond_node", "test_mod:prog/cond_node"))

        // 3. H6: RECORD_AND_RETHROW 在前 2 次抛出原异常，达到阈值 2 次后才旁路停止执行
        wovenClass.getField("throwOnRethrow").setBoolean(inst, true)
        val ex1 = assertThrows(java.lang.reflect.InvocationTargetException::class.java) { mRethrow.invoke(inst) }
        assertTrue(ex1.cause is IllegalStateException)
        val ex2 = assertThrows(java.lang.reflect.InvocationTargetException::class.java) { mRethrow.invoke(inst) }
        assertTrue(ex2.cause is IllegalStateException)
        assertFalse(engine.isUnitActive("tp.rethrow_node", "test_mod:prog/rethrow_node"))
        wovenClass.getField("throwOnRethrow").setBoolean(inst, false)
        mRethrow.invoke(inst) // 已熔断旁路，不再执行
        assertEquals(0, wovenClass.getField("rethrowExecCount").getInt(inst))

        // 4. H2: faultGroup="stack_pair" 一半熔断后，为另一半重编译目标点不得错误重开共享槽
        wovenClass.getField("throwOnPairHead").setBoolean(inst, true)
        mPairHead.invoke(inst)
        mPairHead.invoke(inst)
        assertFalse(engine.isUnitActive("tp.pair_head", "test_mod:prog/pair_head"))
        assertFalse(engine.isUnitActive("tp.pair_tail", "test_mod:prog/pair_tail"))
        // 触发 tp.pair_tail 上的新节点注册以重编译 tp.pair_tail
        engine.registerUnit(EomUnitSpec(unitId = "extra:observer", owner = "extra", targetPoint = "tp.pair_tail"))
        // 共享槽仍须维持关闭，mPairTail 保持旁路不递增
        mPairTail.invoke(inst)
        assertEquals(0, wovenClass.getField("pairTailCount").getInt(inst))

        // 5. VirtualMachineError / LinkageError 严禁被 SWALLOW_AND_FALLBACK 静默吞没，必须原样重抛
        val vmSlot = EomFastGate.allocateOrGetSlot("test_mod:prog/vm_err", "test_mod:prog/vm_err", 3, true)
        assertThrows(OutOfMemoryError::class.java) {
            EomFastGate.onMethodFault(vmSlot, OutOfMemoryError("simulated fatal jvm error"))
        }
    }
}
