// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.epiphy.objectmodel.ap.EomMixinAnnotationProcessor;
import dev.epiphy.objectmodel.api.EomFaultPolicy;
import dev.epiphy.objectmodel.api.EomMixinSide;
import dev.epiphy.objectmodel.api.EomScope;
import dev.epiphy.objectmodel.api.EomUnitSpec;
import dev.epiphy.objectmodel.runtime.EomFastGate;
import dev.epiphy.objectmodel.runtime.EomManagedNodeDescriptor;
import dev.epiphy.objectmodel.weave.EomMixinBytecodeWeaver;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

class EomMixinApAndWeaverTest {

    private record CompileResult(boolean ok, List<String> errors, List<String> warnings) {}

    @AfterEach
    void tearDown() {
        EomFastGate.resetForTestOnly();
    }

    private CompileResult compileWithEomAp(Path tempDir, String fileName, String javaSource) throws Exception {
        Path srcDir = tempDir.resolve("src");
        Path outDir = tempDir.resolve("classes");
        Files.createDirectories(srcDir);
        Files.createDirectories(outDir);
        Path srcFile = srcDir.resolve(fileName);
        Files.createDirectories(srcFile.getParent());
        Files.writeString(srcFile, javaSource, StandardCharsets.UTF_8);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjects(srcFile);
            String cp = System.getProperty("java.class.path");
            List<String> options = List.of("-classpath", cp, "-d", outDir.toAbsolutePath().toString(), "-proc:only");
            JavaCompiler.CompilationTask task = compiler.getTask(null, fm, diagnostics, options, null, units);
            task.setProcessors(List.of(new EomMixinAnnotationProcessor()));
            boolean ok = Boolean.TRUE.equals(task.call());
            List<String> errors = diagnostics.getDiagnostics().stream()
                    .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                    .map(d -> d.getMessage(Locale.ROOT))
                    .toList();
            List<String> warnings = diagnostics.getDiagnostics().stream()
                    .filter(d -> d.getKind() == Diagnostic.Kind.WARNING || d.getKind() == Diagnostic.Kind.MANDATORY_WARNING)
                    .map(d -> d.getMessage(Locale.ROOT))
                    .toList();
            return new CompileResult(ok, errors, warnings);
        }
    }

    @Test
    void v7EnvelopeApDefaultsToComposableBlocksOuterNonConstantsAndRedirectAndParsesColdMetadata(@TempDir Path tempDir)
            throws Exception {
        Path validDir = tempDir.resolve("valid");
        CompileResult validRes = compileWithEomAp(
                validDir,
                "demo/mixin/client/Item3DOverlayV7.java",
                """
                package demo.mixin.client;
                import dev.epiphy.objectmodel.api.EomFaultPolicy;
                import dev.epiphy.objectmodel.api.EomIntrusiveness;
                import dev.epiphy.objectmodel.api.EomMixinSide;
                import dev.epiphy.objectmodel.api.EomNode;
                import dev.epiphy.objectmodel.api.EomScope;
                import dev.epiphy.objectmodel.api.V7Envelope;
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

                        @EomNode(
                            id = "unsealed_replace",
                            intrusiveness = EomIntrusiveness.REPLACE
                        )
                        @Inject(method = "hashCode", at = @At("HEAD"))
                        private void onUnsealedReplace(CallbackInfo ci) {}
                    }
                }
                """
        );
        assertTrue(validRes.ok(), "Expected valid COMPOSABLE-default @V7Envelope source to compile, errors=" + validRes.errors());
        assertTrue(validRes.warnings().stream().anyMatch(w -> w.contains("without declaring sealedSlots")));

        Path indexFile = validDir.resolve("classes/META-INF/epiphy/eom-nodes.index");
        assertTrue(Files.isRegularFile(indexFile));
        List<String> indexedLines = Files.readAllLines(indexFile, StandardCharsets.UTF_8).stream()
                .filter(s -> !s.isBlank())
                .toList();
        assertEquals(4, indexedLines.size());

        try (URLClassLoader cl = new URLClassLoader(new URL[]{validDir.resolve("classes").toUri().toURL()}, getClass().getClassLoader())) {
            EomFastGate.ensureClasspathDescriptorsLoaded(cl);
            List<EomManagedNodeDescriptor> bakeNodes = EomFastGate.nodesForMixinClass("demo.mixin.client.Item3DOverlayV7$BakeryMixin");
            List<EomManagedNodeDescriptor> renderNodes = EomFastGate.nodesForMixinClass("demo.mixin.client.Item3DOverlayV7$RenderMixin");
            assertEquals(1, bakeNodes.size());
            assertEquals(3, renderNodes.size());
            assertEquals(EomScope.COMPOSABLE, bakeNodes.get(0).spec.scope());
            assertEquals(2.5, bakeNodes.get(0).spec.coldFields().get("layerWeight"));
            assertEquals("new_mat", bakeNodes.get(0).spec.presetRedirects().get(0).cleanTo());

            EomManagedNodeDescriptor slotTail = renderNodes.stream()
                    .filter(n -> "slot_tail".equals(n.nodeId))
                    .findFirst()
                    .orElseThrow();
            assertEquals(EomFaultPolicy.RECORD_AND_RETHROW, slotTail.faultPolicy);

            assertNotEquals(bakeNodes.get(0).slotId, renderNodes.get(0).slotId);
            EomManagedNodeDescriptor pairHead = renderNodes.stream()
                    .filter(n -> "slot_head".equals(n.nodeId))
                    .findFirst()
                    .orElseThrow();
            assertEquals(pairHead.slotId, slotTail.slotId);

            List<String> clientDiscovered = EomFastGate.discoverRelativeMixinClasses("demo.mixin", true);
            assertEquals(
                    List.of("client.Item3DOverlayV7$BakeryMixin", "client.Item3DOverlayV7$RenderMixin"),
                    clientDiscovered
            );
            assertTrue(EomFastGate.discoverRelativeMixinClasses("demo.mixin", false).isEmpty());
        }

        CompileResult outerFieldRes = compileWithEomAp(
                tempDir.resolve("c1_field"),
                "demo/OuterFieldV7.java",
                """
                package demo;
                import dev.epiphy.objectmodel.api.EomNode;
                import dev.epiphy.objectmodel.api.V7Envelope;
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
                """
        );
        assertFalse(outerFieldRes.ok());
        assertTrue(outerFieldRes.errors().stream().anyMatch(e -> e.contains("non-constant field")));
        assertTrue(outerFieldRes.errors().stream().anyMatch(e -> e.contains("cannot declare method")));

        CompileResult noSlotsRes = compileWithEomAp(
                tempDir.resolve("noslots"),
                "demo/MissingSlotsV7.java",
                """
                package demo;
                import dev.epiphy.objectmodel.api.EomNode;
                import dev.epiphy.objectmodel.api.EomScope;
                import dev.epiphy.objectmodel.api.V7Envelope;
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
                """
        );
        assertFalse(noSlotsRes.ok());
        assertTrue(noSlotsRes.errors().stream().anyMatch(e -> e.contains("isolatedSlots")));

        CompileResult redirectRes = compileWithEomAp(
                tempDir.resolve("redirect"),
                "demo/RedirectV7.java",
                """
                package demo;
                import dev.epiphy.objectmodel.api.EomNode;
                import dev.epiphy.objectmodel.api.V7Envelope;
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
                """
        );
        assertFalse(redirectRes.ok());
        assertTrue(redirectRes.errors().stream().anyMatch(e -> e.contains("@Redirect is forbidden")));

        CompileResult mismatchModifyRes = compileWithEomAp(
                tempDir.resolve("mismatch_modify"),
                "demo/MismatchModifyV7.java",
                """
                package demo;
                import dev.epiphy.objectmodel.api.EomNode;
                import dev.epiphy.objectmodel.api.V7Envelope;
                import org.spongepowered.asm.mixin.Mixin;
                import org.spongepowered.asm.mixin.injection.At;
                import org.spongepowered.asm.mixin.injection.ModifyVariable;

                @V7Envelope(owner = "epiphy_test", programId = "mismatch_sig")
                public final class MismatchModifyV7 {
                    @Mixin(String.class)
                    public static abstract class InnerMixin {
                        @EomNode(id = "bad_sig")
                        @ModifyVariable(method = "concat", at = @At("HEAD"), argsOnly = true)
                        private CharSequence widen(String input) { return input; }
                    }
                }
                """
        );
        assertTrue(mismatchModifyRes.ok());
        assertTrue(mismatchModifyRes.warnings().stream().anyMatch(w -> w.contains("automatic bypass/fallback gate weaving will be skipped")));
    }

    public static class MultiMethodSingleMixinTemplate {
        public int injectCountA = 0;
        public int pairHeadCount = 0;
        public int pairTailCount = 0;
        public boolean throwOnNodeA = false;
        public boolean throwOnPairHead = false;
        public boolean throwOnRethrow = false;
        public int rethrowExecCount = 0;
        public int wrapCondExecCount = 0;
        public boolean throwOnWrapCond = false;

        public void handler_zza000_onNodeA() {
            if (throwOnNodeA) {
                throw new IllegalStateException("nodeA failure");
            }
            injectCountA++;
        }

        public String modify_zzb000_onNodeB(String original, int extraFlag) {
            return original + "#nodeB(" + extraFlag + ")";
        }

        public int wrapMethod_zzc000_onNodeC(int base, Operation<Integer> op) {
            return op.call(base) * 10;
        }

        public void handler_zzd000_onPairHead() {
            if (throwOnPairHead) {
                throw new RuntimeException("pair head failure");
            }
            pairHeadCount++;
        }

        public void handler_zze000_onPairTail() {
            pairTailCount++;
        }

        public void handler_zzf000_onRethrow() {
            if (throwOnRethrow) {
                throw new IllegalStateException("stack sensitive failure");
            }
            rethrowExecCount++;
        }

        public boolean wrapWithCondition_zzg000_onCond(String tag) {
            if (throwOnWrapCond) {
                throw new IllegalArgumentException("cond error on " + tag);
            }
            wrapCondExecCount++;
            return false;
        }
    }

    private static EomManagedNodeDescriptor makeDesc(
            DefaultEomEngine engine,
            String nodeId,
            String srcMethod,
            String faultGroup,
            EomFaultPolicy faultPolicy,
            String injectorKind
    ) {
        String uid = "test_mod:prog/" + nodeId;
        EomUnitSpec spec = new EomUnitSpec(uid, "test_mod", "tp." + nodeId);
        String shareKey = !faultGroup.isEmpty() ? ("test_mod:prog#group:" + faultGroup) : uid;
        int slot = EomFastGate.allocateOrGetSlot(uid, shareKey, 2, true);
        engine.registerUnit(spec);
        return new EomManagedNodeDescriptor(
                spec,
                "prog",
                nodeId,
                "demo.EnvV7",
                "demo.EnvV7$SharedHostMixin",
                srcMethod,
                faultGroup,
                2,
                EomMixinSide.COMMON,
                slot,
                faultPolicy,
                injectorKind,
                ""
        );
    }

    @Test
    void bytecodeWeaverHandlesFaultGroupAndSyncRecordAndRethrowWrapWithConditionAndExpandFramesPipeline() throws Exception {
        DefaultEomEngine engine = new DefaultEomEngine(false);
        EomFastGate.setPrimaryEngine(engine);

        List<EomManagedNodeDescriptor> descriptors = List.of(
                makeDesc(engine, "node_a", "onNodeA", "", EomFaultPolicy.SWALLOW_AND_FALLBACK, "INJECT"),
                makeDesc(engine, "node_b", "onNodeB", "", EomFaultPolicy.SWALLOW_AND_FALLBACK, "INJECT"),
                makeDesc(engine, "node_c", "onNodeC", "", EomFaultPolicy.SWALLOW_AND_FALLBACK, "WRAP_METHOD"),
                makeDesc(engine, "pair_head", "onPairHead", "stack_pair", EomFaultPolicy.SWALLOW_AND_FALLBACK, "INJECT"),
                makeDesc(engine, "pair_tail", "onPairTail", "stack_pair", EomFaultPolicy.SWALLOW_AND_FALLBACK, "INJECT"),
                makeDesc(engine, "rethrow_node", "onRethrow", "", EomFaultPolicy.RECORD_AND_RETHROW, "INJECT"),
                makeDesc(engine, "cond_node", "onCond", "", EomFaultPolicy.SWALLOW_AND_FALLBACK, "WRAP_WITH_CONDITION")
        );

        String templateResource = MultiMethodSingleMixinTemplate.class.getName().replace('.', '/') + ".class";
        byte[] rawBytes;
        try (InputStream ins = MultiMethodSingleMixinTemplate.class.getClassLoader().getResourceAsStream(templateResource)) {
            rawBytes = ins.readAllBytes();
        }
        ClassNode cn = new ClassNode();
        new ClassReader(rawBytes).accept(cn, ClassReader.EXPAND_FRAMES);
        String oldInternalName = cn.name;
        String wovenInternalName = cn.name + "_MethodLevelWoven";
        cn.name = wovenInternalName;

        for (MethodNode m : cn.methods) {
            for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof FieldInsnNode fin && oldInternalName.equals(fin.owner)) {
                    fin.owner = wovenInternalName;
                } else if (insn instanceof MethodInsnNode min && oldInternalName.equals(min.owner)) {
                    min.owner = wovenInternalName;
                }
            }
            String nodeIdTag = switch (m.name) {
                case "handler_zza000_onNodeA" -> "node_a";
                case "modify_zzb000_onNodeB" -> "node_b";
                case "wrapMethod_zzc000_onNodeC" -> "node_c";
                case "handler_zzd000_onPairHead" -> "pair_head";
                case "handler_zze000_onPairTail" -> "pair_tail";
                case "handler_zzf000_onRethrow" -> "rethrow_node";
                case "wrapWithCondition_zzg000_onCond" -> "cond_node";
                default -> null;
            };
            if (nodeIdTag != null) {
                AnnotationNode mergedAnn = new AnnotationNode(EomMixinBytecodeWeaver.MIXIN_MERGED_DESC);
                mergedAnn.values = List.of("mixin", "demo.EnvV7$SharedHostMixin", "priority", 1000);
                AnnotationNode eomNodeAnn = new AnnotationNode(EomMixinBytecodeWeaver.EOM_NODE_DESC);
                eomNodeAnn.values = List.of("id", nodeIdTag);
                m.visibleAnnotations = new ArrayList<>(List.of(mergedAnn, eomNodeAnn));
            }
        }

        int wovenCount = EomMixinBytecodeWeaver.weaveMergedNodeMethods(cn, "demo.EnvV7$SharedHostMixin", descriptors);
        assertEquals(7, wovenCount);

        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        cn.accept(cw);
        byte[] wovenBytes = cw.toByteArray();

        Class<?> wovenClass = new ClassLoader(getClass().getClassLoader()) {
            Class<?> loadWoven(String name, byte[] bytes) {
                return defineClass(name, bytes, 0, bytes.length);
            }
        }.loadWoven(wovenInternalName.replace('/', '.'), wovenBytes);

        Object inst = wovenClass.getDeclaredConstructor().newInstance();
        Method mNodeA = wovenClass.getMethod("handler_zza000_onNodeA");
        Method mNodeB = wovenClass.getMethod("modify_zzb000_onNodeB", String.class, int.class);
        Method mNodeC = wovenClass.getMethod("wrapMethod_zzc000_onNodeC", int.class, Operation.class);
        Method mPairHead = wovenClass.getMethod("handler_zzd000_onPairHead");
        Method mPairTail = wovenClass.getMethod("handler_zze000_onPairTail");
        Method mRethrow = wovenClass.getMethod("handler_zzf000_onRethrow");
        Method mCond = wovenClass.getMethod("wrapWithCondition_zzg000_onCond", String.class);

        wovenClass.getField("throwOnNodeA").setBoolean(inst, true);
        mNodeA.invoke(inst);
        mNodeA.invoke(inst);
        assertFalse(engine.isUnitActive("tp.node_a", "test_mod:prog/node_a"));
        assertTrue(engine.isUnitActive("tp.node_b", "test_mod:prog/node_b"));
        assertEquals("tex#nodeB(9)", mNodeB.invoke(inst, "tex", 9));
        Operation<Integer> opImpl = args -> ((Integer) args[0]) + 4;
        assertEquals(60, mNodeC.invoke(inst, 2, opImpl));

        assertEquals(false, mCond.invoke(inst, "pass"));
        wovenClass.getField("throwOnWrapCond").setBoolean(inst, true);
        assertEquals(true, mCond.invoke(inst, "err1"));
        assertEquals(true, mCond.invoke(inst, "err2"));
        assertFalse(engine.isUnitActive("tp.cond_node", "test_mod:prog/cond_node"));

        wovenClass.getField("throwOnRethrow").setBoolean(inst, true);
        InvocationTargetException ex1 = assertThrows(InvocationTargetException.class, () -> mRethrow.invoke(inst));
        assertTrue(ex1.getCause() instanceof IllegalStateException);
        InvocationTargetException ex2 = assertThrows(InvocationTargetException.class, () -> mRethrow.invoke(inst));
        assertTrue(ex2.getCause() instanceof IllegalStateException);
        assertFalse(engine.isUnitActive("tp.rethrow_node", "test_mod:prog/rethrow_node"));
        wovenClass.getField("throwOnRethrow").setBoolean(inst, false);
        mRethrow.invoke(inst);
        assertEquals(0, wovenClass.getField("rethrowExecCount").getInt(inst));

        wovenClass.getField("throwOnPairHead").setBoolean(inst, true);
        mPairHead.invoke(inst);
        mPairHead.invoke(inst);
        assertFalse(engine.isUnitActive("tp.pair_head", "test_mod:prog/pair_head"));
        assertFalse(engine.isUnitActive("tp.pair_tail", "test_mod:prog/pair_tail"));
        engine.registerUnit(new EomUnitSpec("extra:observer", "extra", "tp.pair_tail"));
        mPairTail.invoke(inst);
        assertEquals(0, wovenClass.getField("pairTailCount").getInt(inst));

        int vmSlot = EomFastGate.allocateOrGetSlot("test_mod:prog/vm_err", "test_mod:prog/vm_err", 3, true);
        assertThrows(OutOfMemoryError.class, () ->
                EomFastGate.onMethodFault(vmSlot, new OutOfMemoryError("simulated fatal jvm error"))
        );
    }
}
