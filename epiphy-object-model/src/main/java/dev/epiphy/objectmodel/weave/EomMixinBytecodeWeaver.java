// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.weave;

import dev.epiphy.objectmodel.api.EomFaultPolicy;
import dev.epiphy.objectmodel.runtime.EomFastGate;
import dev.epiphy.objectmodel.runtime.EomManagedNodeDescriptor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * 在 {@code IMixinConfigPlugin.postApply} 阶段按单个方法级 {@code @EomNode} 精确匹配合并方法，并织入独立 {@code slotId} 门禁与节点故障策略的 ASM 织入器。
 *
 * <p>匹配策略与已知边界：
 * <ol>
 *   <li><b>方法级三重锚点匹配</b>：优先读取合并进目标类的方法上保留的 {@code @EomNode(id = ...)} 注解直接匹配节点描述符；若被下游转换器剥离注解，则依次匹配 {@code sourceMethodName + sourceMethodDesc}、{@code @MixinRenamed(originalName = ...)} 或合成方法名后缀 {@code $<sourceMethodName>}；</li>
 *   <li><b>独立 {@code slotId} 隔离</b>：同一 {@code static @Mixin} 类下的多个不同 {@code @EomNode} 方法各自织入独立 {@code slotId}（显式声明相同 {@code faultGroup} 时共享槽位），支持按节点配置 {@code SWALLOW_AND_FALLBACK} 或 {@code RECORD_AND_RETHROW} 故障策略（{@link VirtualMachineError} 与 {@link LinkageError} 在 {@code EomFastGate.onMethodFault} 中始终原样重抛）；</li>
 *   <li><b>已知边界</b>：Sponge Mixin 0.8.5 的 {@code TreeTransformer} 以 {@code ClassReader.EXPAND_FRAMES} 读取目标类并在写出时开启 {@code ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES}；本织入器保持规范帧结构以兼容离线单测；对含 {@code Operation<R>} 参数的 {@code @WrapMethod} / {@code @WrapOperation} 方法仅织入首部旁路直通调用，不额外包裹全方法范围的 {@code catch (Throwable)}，防止原版被包裹方法自身抛出的业务异常被误计为当前节点故障。</li>
 * </ol>
 */
public final class EomMixinBytecodeWeaver {

    public static final String MIXIN_MERGED_DESC = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
    public static final String MIXIN_RENAMED_DESC = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinRenamed;";
    public static final String EOM_NODE_DESC = "Ldev/epiphy/objectmodel/api/EomNode;";
    public static final String WRAP_WITH_CONDITION_DESC = "Lcom/llamalad7/mixinextras/injector/v2/WrapWithCondition;";
    public static final String OPERATION_DESC = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
    public static final String OPERATION_INTERNAL_NAME = "com/llamalad7/mixinextras/injector/wrapoperation/Operation";
    public static final String FAST_GATE_INTERNAL_NAME = "dev/epiphy/objectmodel/runtime/EomFastGate";
    public static final String WEAVE_MARKER_DESC = "Ldev/epiphy/objectmodel/weave/EomWovenMarker;";

    private EomMixinBytecodeWeaver() {}

    public static int weaveMergedNodeMethods(
            ClassNode targetClass,
            String mixinBinaryName,
            List<EomManagedNodeDescriptor> nodeDescriptors
    ) {
        if (nodeDescriptors == null || nodeDescriptors.isEmpty() || targetClass == null || targetClass.methods == null) {
            return 0;
        }
        String normMixin = mixinBinaryName.replace('/', '.');
        Map<String, EomManagedNodeDescriptor> byNodeId = new LinkedHashMap<>(nodeDescriptors.size());
        Map<String, EomManagedNodeDescriptor> byNameAndDesc = new LinkedHashMap<>(nodeDescriptors.size());
        Map<String, EomManagedNodeDescriptor> bySourceMethod = new LinkedHashMap<>(nodeDescriptors.size());
        for (EomManagedNodeDescriptor desc : nodeDescriptors) {
            byNodeId.put(desc.nodeId.toLowerCase(Locale.ROOT), desc);
            if (!desc.sourceMethodDesc.isEmpty()) {
                byNameAndDesc.put(desc.sourceMethodName + "|" + desc.sourceMethodDesc, desc);
            }
            bySourceMethod.putIfAbsent(desc.sourceMethodName, desc);
        }

        int wovenCount = 0;
        for (MethodNode method : targetClass.methods) {
            EomManagedNodeDescriptor matchedNode = matchNodeForMergedMethod(
                    method, normMixin, byNodeId, byNameAndDesc, bySourceMethod
            );
            if (matchedNode == null) {
                continue;
            }
            if (weaveSingleMethod(targetClass.name, method, matchedNode)) {
                markMethodWoven(method);
                wovenCount++;
            }
        }
        return wovenCount;
    }

    private static EomManagedNodeDescriptor matchNodeForMergedMethod(
            MethodNode method,
            String expectedMixinDotName,
            Map<String, EomManagedNodeDescriptor> byNodeId,
            Map<String, EomManagedNodeDescriptor> byNameAndDesc,
            Map<String, EomManagedNodeDescriptor> bySourceMethod
    ) {
        if ("<init>".equals(method.name) || "<clinit>".equals(method.name)) {
            return null;
        }
        if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
            return null;
        }
        if (method.instructions == null || method.instructions.size() == 0) {
            return null;
        }
        if (method.name.startsWith("accessor$") || method.name.startsWith("invoker$")) {
            return null;
        }

        List<AnnotationNode> allAnns = new ArrayList<>();
        if (method.visibleAnnotations != null) {
            allAnns.addAll(method.visibleAnnotations);
        }
        if (method.invisibleAnnotations != null) {
            allAnns.addAll(method.invisibleAnnotations);
        }

        for (AnnotationNode ann : allAnns) {
            if (WEAVE_MARKER_DESC.equals(ann.desc)) {
                return null;
            }
        }

        AnnotationNode mergedAnn = findFirstAnnotation(allAnns, MIXIN_MERGED_DESC);
        if (mergedAnn == null) {
            return null;
        }
        String rawMixin = readAnnotationStringValue(mergedAnn, "mixin");
        if (rawMixin == null || !rawMixin.replace('/', '.').equals(expectedMixinDotName)) {
            return null;
        }

        // 锚点 1：直接读取合并方法保留的 @EomNode(id = "...")
        AnnotationNode eomNodeAnn = findFirstAnnotation(allAnns, EOM_NODE_DESC);
        if (eomNodeAnn != null) {
            String rawId = readAnnotationStringValue(eomNodeAnn, "id");
            if (rawId != null) {
                String cleanId = rawId.trim().toLowerCase(Locale.ROOT);
                EomManagedNodeDescriptor found = byNodeId.get(cleanId);
                if (found != null) {
                    return found;
                }
            }
        }

        // 锚点 2：读取 Sponge Mixin 附加的 @MixinRenamed(originalName = "...")
        AnnotationNode renamedAnn = findFirstAnnotation(allAnns, MIXIN_RENAMED_DESC);
        if (renamedAnn != null) {
            String origName = readAnnotationStringValue(renamedAnn, "originalName");
            if (origName != null && !origName.isEmpty()) {
                EomManagedNodeDescriptor exactSig = byNameAndDesc.get(origName + "|" + method.desc);
                if (exactSig != null) {
                    return exactSig;
                }
                EomManagedNodeDescriptor found = bySourceMethod.get(origName);
                if (found != null) {
                    return found;
                }
            }
        }

        // 锚点 3：匹配方法名 + 描述符，或 $<sourceMethodName> 后缀（如 handler$zza000$sourceMethodName）
        EomManagedNodeDescriptor exactDirect = byNameAndDesc.get(method.name + "|" + method.desc);
        if (exactDirect != null) {
            return exactDirect;
        }
        EomManagedNodeDescriptor direct = bySourceMethod.get(method.name);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, EomManagedNodeDescriptor> entry : byNameAndDesc.entrySet()) {
            int pipe = entry.getKey().indexOf('|');
            if (pipe > 0) {
                String srcName = entry.getKey().substring(0, pipe);
                String srcDesc = entry.getKey().substring(pipe + 1);
                if (method.name.endsWith("$" + srcName) && srcDesc.equals(method.desc)) {
                    return entry.getValue();
                }
            }
        }
        for (Map.Entry<String, EomManagedNodeDescriptor> entry : bySourceMethod.entrySet()) {
            if (method.name.endsWith("$" + entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static boolean weaveSingleMethod(
            String ownerInternalName,
            MethodNode method,
            EomManagedNodeDescriptor descriptor
    ) {
        int slotId = descriptor.slotId;
        EomFaultPolicy faultPolicy = descriptor.faultPolicy;
        boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;
        Type[] argTypes = Type.getArgumentTypes(method.desc);
        Type returnType = Type.getReturnType(method.desc);
        List<Object> initialFrameLocals = buildInitialFrameLocals(ownerInternalName, isStatic, argTypes);

        int[] paramLocalIndices = new int[argTypes.length];
        int curLocal = isStatic ? 0 : 1;
        for (int i = 0; i < argTypes.length; i++) {
            paramLocalIndices[i] = curLocal;
            curLocal += argTypes[i].getSize();
        }

        int opParamIdx = -1;
        for (int i = 0; i < argTypes.length; i++) {
            if (OPERATION_DESC.equals(argTypes[i].getDescriptor())) {
                opParamIdx = i;
                break;
            }
        }
        if (opParamIdx >= 0) {
            LabelNode continueLabel = new LabelNode();
            InsnList prelude = new InsnList();
            pushInt(prelude, slotId);
            prelude.add(new MethodInsnNode(
                    Opcodes.INVOKESTATIC,
                    FAST_GATE_INTERNAL_NAME,
                    "isSlotActive",
                    "(I)Z",
                    false
            ));
            prelude.add(new JumpInsnNode(Opcodes.IFNE, continueLabel));
            emitOperationPassthroughCall(prelude, argTypes, paramLocalIndices, opParamIdx, returnType);
            prelude.add(continueLabel);
            prelude.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
            method.instructions.insert(prelude);
            method.maxStack = Math.max(method.maxStack, 6);
            return true;
        }

        boolean hasWrapConditionAnn = hasAnnotationDesc(method.visibleAnnotations, WRAP_WITH_CONDITION_DESC)
                || hasAnnotationDesc(method.invisibleAnnotations, WRAP_WITH_CONDITION_DESC);
        if (("WRAP_WITH_CONDITION".equals(descriptor.injectorKind) || hasWrapConditionAnn)
                && returnType.equals(Type.BOOLEAN_TYPE)) {
            emitGuardedBodyWithFallback(method, slotId, initialFrameLocals, curLocal, faultPolicy, insns -> {
                insns.add(new InsnNode(Opcodes.ICONST_1));
                insns.add(new InsnNode(Opcodes.IRETURN));
            });
            return true;
        }

        if (returnType.equals(Type.VOID_TYPE)) {
            emitGuardedBodyWithFallback(method, slotId, initialFrameLocals, curLocal, faultPolicy, insns ->
                    insns.add(new InsnNode(Opcodes.RETURN))
            );
            return true;
        }

        if (argTypes.length > 0 && argTypes[0].equals(returnType)) {
            int firstArgLocal = paramLocalIndices[0];
            emitGuardedBodyWithFallback(method, slotId, initialFrameLocals, curLocal, faultPolicy, insns -> {
                insns.add(new VarInsnNode(returnType.getOpcode(Opcodes.ILOAD), firstArgLocal));
                insns.add(new InsnNode(returnType.getOpcode(Opcodes.IRETURN)));
            });
            return true;
        }

        EomFastGate.emitDiagnostic(
                "[EOM][WARN] Skipped bytecode gate weaving for '" + ownerInternalName + "." + method.name + method.desc
                        + "' (unitId=" + descriptor.spec.unitId() + ", injectorKind=" + descriptor.injectorKind
                        + "): unsupported non-void fallback signature (expected arg[0] type == return type, Operation<R>, or @WrapWithCondition boolean)."
        );
        return false;
    }

    private static void emitGuardedBodyWithFallback(
            MethodNode method,
            int slotId,
            List<Object> initialFrameLocals,
            int minLocalsAfterParams,
            EomFaultPolicy faultPolicy,
            Consumer<InsnList> emitFallbackReturn
    ) {
        LabelNode bodyStartLabel = new LabelNode();
        LabelNode bodyEndLabel = new LabelNode();
        LabelNode catchHandlerLabel = new LabelNode();

        InsnList prelude = new InsnList();
        pushInt(prelude, slotId);
        prelude.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                FAST_GATE_INTERNAL_NAME,
                "isSlotActive",
                "(I)Z",
                false
        ));
        prelude.add(new JumpInsnNode(Opcodes.IFNE, bodyStartLabel));
        emitFallbackReturn.accept(prelude);
        prelude.add(bodyStartLabel);
        prelude.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));

        InsnList epilogue = new InsnList();
        epilogue.add(bodyEndLabel);
        epilogue.add(catchHandlerLabel);
        epilogue.add(new FrameNode(
                Opcodes.F_FULL,
                initialFrameLocals.size(),
                initialFrameLocals.toArray(),
                1,
                new Object[]{"java/lang/Throwable"}
        ));
        int errLocal = Math.max(method.maxLocals, minLocalsAfterParams);
        method.maxLocals = errLocal + 1;
        epilogue.add(new VarInsnNode(Opcodes.ASTORE, errLocal));
        pushInt(epilogue, slotId);
        epilogue.add(new VarInsnNode(Opcodes.ALOAD, errLocal));
        epilogue.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                FAST_GATE_INTERNAL_NAME,
                "onMethodFault",
                "(ILjava/lang/Throwable;)V",
                false
        ));
        if (faultPolicy == EomFaultPolicy.RECORD_AND_RETHROW) {
            epilogue.add(new VarInsnNode(Opcodes.ALOAD, errLocal));
            epilogue.add(new InsnNode(Opcodes.ATHROW));
        } else {
            emitFallbackReturn.accept(epilogue);
        }

        method.instructions.insert(prelude);
        method.instructions.add(epilogue);

        if (method.tryCatchBlocks == null) {
            method.tryCatchBlocks = new ArrayList<>();
        }
        method.tryCatchBlocks.add(new TryCatchBlockNode(
                bodyStartLabel, bodyEndLabel, catchHandlerLabel, "java/lang/Throwable"
        ));
        method.maxStack = Math.max(method.maxStack, 4);
    }

    private static List<Object> buildInitialFrameLocals(String ownerInternalName, boolean isStatic, Type[] argTypes) {
        List<Object> locals = new ArrayList<>(argTypes.length + 1);
        if (!isStatic) {
            locals.add(ownerInternalName);
        }
        for (Type t : argTypes) {
            switch (t.getSort()) {
                case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> locals.add(Opcodes.INTEGER);
                case Type.FLOAT -> locals.add(Opcodes.FLOAT);
                case Type.LONG -> locals.add(Opcodes.LONG);
                case Type.DOUBLE -> locals.add(Opcodes.DOUBLE);
                default -> locals.add(t.getInternalName());
            }
        }
        return locals;
    }

    private static void emitOperationPassthroughCall(
            InsnList insns,
            Type[] argTypes,
            int[] paramLocalIndices,
            int opParamIdx,
            Type returnType
    ) {
        insns.add(new VarInsnNode(Opcodes.ALOAD, paramLocalIndices[opParamIdx]));
        pushInt(insns, opParamIdx);
        insns.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
        for (int i = 0; i < opParamIdx; i++) {
            insns.add(new InsnNode(Opcodes.DUP));
            pushInt(insns, i);
            Type t = argTypes[i];
            insns.add(new VarInsnNode(t.getOpcode(Opcodes.ILOAD), paramLocalIndices[i]));
            boxIfPrimitive(insns, t);
            insns.add(new InsnNode(Opcodes.AASTORE));
        }
        insns.add(new MethodInsnNode(
                Opcodes.INVOKEINTERFACE,
                OPERATION_INTERNAL_NAME,
                "call",
                "([Ljava/lang/Object;)Ljava/lang/Object;",
                true
        ));
        unboxOrCastReturn(insns, returnType);
    }

    private static void boxIfPrimitive(InsnList insns, Type type) {
        switch (type.getSort()) {
            case Type.BOOLEAN -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false));
            case Type.BYTE -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;", false));
            case Type.CHAR -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Character", "valueOf", "(C)Ljava/lang/Character;", false));
            case Type.SHORT -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Short", "valueOf", "(S)Ljava/lang/Short;", false));
            case Type.INT -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false));
            case Type.FLOAT -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false));
            case Type.LONG -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false));
            case Type.DOUBLE -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false));
            default -> {}
        }
    }

    private static void unboxOrCastReturn(InsnList insns, Type returnType) {
        switch (returnType.getSort()) {
            case Type.VOID -> {
                insns.add(new InsnNode(Opcodes.POP));
                insns.add(new InsnNode(Opcodes.RETURN));
            }
            case Type.BOOLEAN -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Boolean"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false));
                insns.add(new InsnNode(Opcodes.IRETURN));
            }
            case Type.BYTE -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "byteValue", "()B", false));
                insns.add(new InsnNode(Opcodes.IRETURN));
            }
            case Type.CHAR -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Character"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Character", "charValue", "()C", false));
                insns.add(new InsnNode(Opcodes.IRETURN));
            }
            case Type.SHORT -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "shortValue", "()S", false));
                insns.add(new InsnNode(Opcodes.IRETURN));
            }
            case Type.INT -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "intValue", "()I", false));
                insns.add(new InsnNode(Opcodes.IRETURN));
            }
            case Type.FLOAT -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "floatValue", "()F", false));
                insns.add(new InsnNode(Opcodes.FRETURN));
            }
            case Type.LONG -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "longValue", "()J", false));
                insns.add(new InsnNode(Opcodes.LRETURN));
            }
            case Type.DOUBLE -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "doubleValue", "()D", false));
                insns.add(new InsnNode(Opcodes.DRETURN));
            }
            default -> {
                if (!"java/lang/Object".equals(returnType.getInternalName())) {
                    insns.add(new TypeInsnNode(Opcodes.CHECKCAST, returnType.getInternalName()));
                }
                insns.add(new InsnNode(Opcodes.ARETURN));
            }
        }
    }

    private static void pushInt(InsnList insns, int value) {
        if (value >= -1 && value <= 5) {
            insns.add(new InsnNode(Opcodes.ICONST_0 + value));
        } else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
            insns.add(new IntInsnNode(Opcodes.BIPUSH, value));
        } else if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
            insns.add(new IntInsnNode(Opcodes.SIPUSH, value));
        } else {
            insns.add(new LdcInsnNode(value));
        }
    }

    private static void markMethodWoven(MethodNode method) {
        if (method.invisibleAnnotations == null) {
            method.invisibleAnnotations = new ArrayList<>();
        }
        method.invisibleAnnotations.add(new AnnotationNode(WEAVE_MARKER_DESC));
    }

    private static AnnotationNode findFirstAnnotation(List<AnnotationNode> list, String desc) {
        for (AnnotationNode ann : list) {
            if (desc.equals(ann.desc)) {
                return ann;
            }
        }
        return null;
    }

    private static boolean hasAnnotationDesc(List<AnnotationNode> list, String desc) {
        return list != null && findFirstAnnotation(list, desc) != null;
    }

    private static String readAnnotationStringValue(AnnotationNode ann, String key) {
        List<Object> vals = ann.values;
        if (vals == null) {
            return null;
        }
        for (int i = 0; i + 1 < vals.size(); i += 2) {
            if (key.equals(vals.get(i)) && vals.get(i + 1) instanceof String s) {
                return s;
            }
        }
        return null;
    }
}
