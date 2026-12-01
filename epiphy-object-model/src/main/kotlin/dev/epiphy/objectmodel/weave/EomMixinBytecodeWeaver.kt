// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.weave

import dev.epiphy.api.objectmodel.EomFaultPolicy
import dev.epiphy.objectmodel.runtime.EomManagedNodeDescriptor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AnnotationNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FrameNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TryCatchBlockNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import java.util.Locale

/**
 * 在 `IMixinConfigPlugin.postApply` 阶段按单个方法级 `@EomNode` 精确匹配合并方法，并织入独立 `slotId` 门禁与节点故障策略的 ASM 织入器。
 *
 * 匹配策略与已知边界：
 * 1. **方法级双重锚点匹配**：优先读取合并进目标类的方法上保留的 `@EomNode(id = ...)` 注解直接匹配节点描述符；若被下游转换器剥离注解，则回退读取 `@MixinRenamed(originalName = ...)` 或合成方法名后缀 `$<sourceMethodName>` 匹配；
 * 2. **独立 `slotId` 隔离**：同一 `static @Mixin` 类下的多个不同 `@EomNode` 方法各自织入自己的 `slotId`（除非显式声明相同 `faultGroup`），支持按节点配置 `SWALLOW_AND_FALLBACK` 或 `RECORD_AND_RETHROW` 故障策略，并显式支持 `@WrapWithCondition`（旁路或回退时返回 `true` 放行原调用）；
 * 3. **已知边界**：Sponge Mixin 0.8.5 的 `TreeTransformer` 以 `ClassReader.EXPAND_FRAMES` 读取目标类并在写出时开启 `ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES`；本织入器仍保持规范帧结构以兼容离线无重算单测；对含 `Operation<R>` 参数的 `@WrapMethod` / `@WrapOperation` 方法仅织入首部旁路直通调用，不额外包裹全方法范围的 `catch (Throwable)`，防止原版被包裹方法自身抛出的业务异常被误计为当前节点故障。
 */
object EomMixinBytecodeWeaver {
    const val MIXIN_MERGED_DESC: String = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;"
    const val MIXIN_RENAMED_DESC: String = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinRenamed;"
    const val EOM_NODE_DESC: String = "Ldev/epiphy/api/objectmodel/EomNode;"
    const val WRAP_WITH_CONDITION_DESC: String = "Lcom/llamalad7/mixinextras/injector/v2/WrapWithCondition;"
    const val OPERATION_DESC: String = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;"
    const val OPERATION_INTERNAL_NAME: String = "com/llamalad7/mixinextras/injector/wrapoperation/Operation"
    const val FAST_GATE_INTERNAL_NAME: String = "dev/epiphy/objectmodel/runtime/EomFastGate"
    const val WEAVE_MARKER_DESC: String = "Ldev/epiphy/objectmodel/weave/EomWovenMarker;"

    @JvmStatic
    fun weaveMergedNodeMethods(
        targetClass: ClassNode,
        mixinBinaryName: String,
        nodeDescriptors: List<EomManagedNodeDescriptor>
    ): Int {
        if (nodeDescriptors.isEmpty()) return 0
        val normMixin = mixinBinaryName.replace('/', '.')
        val byNodeId = nodeDescriptors.associateBy { it.nodeId.lowercase(Locale.ROOT) }
        val bySourceMethod = nodeDescriptors.associateBy { it.sourceMethodName }

        var wovenCount = 0
        for (method in targetClass.methods) {
            val matchedNode = matchNodeForMergedMethod(method, normMixin, byNodeId, bySourceMethod) ?: continue
            if (weaveSingleMethod(targetClass.name, method, matchedNode)) {
                markMethodWoven(method)
                wovenCount++
            }
        }
        return wovenCount
    }

    private fun matchNodeForMergedMethod(
        method: MethodNode,
        expectedMixinDotName: String,
        byNodeId: Map<String, EomManagedNodeDescriptor>,
        bySourceMethod: Map<String, EomManagedNodeDescriptor>
    ): EomManagedNodeDescriptor? {
        if (method.name == "<init>" || method.name == "<clinit>") return null
        if ((method.access and (Opcodes.ACC_ABSTRACT or Opcodes.ACC_NATIVE)) != 0) return null
        if (method.instructions == null || method.instructions.size() == 0) return null
        if (method.name.startsWith("accessor$") || method.name.startsWith("invoker$")) return null

        val allAnns = ArrayList<AnnotationNode>()
        method.visibleAnnotations?.let { allAnns.addAll(it) }
        method.invisibleAnnotations?.let { allAnns.addAll(it) }

        if (allAnns.any { it.desc == WEAVE_MARKER_DESC }) return null

        val mergedAnn = allAnns.firstOrNull { it.desc == MIXIN_MERGED_DESC } ?: return null
        val mergedMixin = readAnnotationStringValue(mergedAnn, "mixin")?.replace('/', '.') ?: return null
        if (mergedMixin != expectedMixinDotName) return null

        // 锚点 1：直接读取合并方法保留的 @EomNode(id = "...")
        val eomNodeAnn = allAnns.firstOrNull { it.desc == EOM_NODE_DESC }
        if (eomNodeAnn != null) {
            val rawId = readAnnotationStringValue(eomNodeAnn, "id")?.trim()?.lowercase(Locale.ROOT)
            if (!rawId.isNullOrEmpty()) {
                byNodeId[rawId]?.let { return it }
            }
        }

        // 锚点 2：读取 Sponge Mixin 附加的 @MixinRenamed(originalName = "...")
        val renamedAnn = allAnns.firstOrNull { it.desc == MIXIN_RENAMED_DESC }
        if (renamedAnn != null) {
            val origName = readAnnotationStringValue(renamedAnn, "originalName")
            if (!origName.isNullOrEmpty()) {
                bySourceMethod[origName]?.let { return it }
            }
        }

        // 锚点 3：匹配方法名精确相等或 $<sourceMethodName> 后缀（如 handler$zza000$sourceMethodName）
        bySourceMethod[method.name]?.let { return it }
        for ((srcName, desc) in bySourceMethod) {
            if (method.name.endsWith("$$srcName")) {
                return desc
            }
        }
        return null
    }

    private fun weaveSingleMethod(
        ownerInternalName: String,
        method: MethodNode,
        descriptor: EomManagedNodeDescriptor
    ): Boolean {
        val slotId = descriptor.slotId
        val faultPolicy = descriptor.faultPolicy
        val isStatic = (method.access and Opcodes.ACC_STATIC) != 0
        val argTypes = Type.getArgumentTypes(method.desc)
        val returnType = Type.getReturnType(method.desc)
        val initialFrameLocals = buildInitialFrameLocals(ownerInternalName, isStatic, argTypes)

        val paramLocalIndices = IntArray(argTypes.size)
        var curLocal = if (isStatic) 0 else 1
        for (i in argTypes.indices) {
            paramLocalIndices[i] = curLocal
            curLocal += argTypes[i].size
        }

        val opParamIdx = argTypes.indexOfFirst { it.descriptor == OPERATION_DESC }
        if (opParamIdx >= 0) {
            val continueLabel = LabelNode()
            val prelude = InsnList()
            pushInt(prelude, slotId)
            prelude.add(
                MethodInsnNode(
                    Opcodes.INVOKESTATIC,
                    FAST_GATE_INTERNAL_NAME,
                    "isSlotActive",
                    "(I)Z",
                    false
                )
            )
            prelude.add(JumpInsnNode(Opcodes.IFNE, continueLabel))
            emitOperationPassthroughCall(prelude, argTypes, paramLocalIndices, opParamIdx, returnType)
            prelude.add(continueLabel)
            prelude.add(FrameNode(Opcodes.F_SAME, 0, null, 0, null))
            method.instructions.insert(prelude)
            method.maxStack = maxOf(method.maxStack, 6)
            return true
        }

        val hasWrapConditionAnn = (method.visibleAnnotations?.any { it.desc == WRAP_WITH_CONDITION_DESC } == true) ||
            (method.invisibleAnnotations?.any { it.desc == WRAP_WITH_CONDITION_DESC } == true)
        if ((descriptor.injectorKind == "WRAP_WITH_CONDITION" || hasWrapConditionAnn) && returnType == Type.BOOLEAN_TYPE) {
            emitGuardedBodyWithFallback(method, slotId, initialFrameLocals, curLocal, faultPolicy) { insns ->
                insns.add(InsnNode(Opcodes.ICONST_1))
                insns.add(InsnNode(Opcodes.IRETURN))
            }
            return true
        }

        if (returnType == Type.VOID_TYPE) {
            emitGuardedBodyWithFallback(method, slotId, initialFrameLocals, curLocal, faultPolicy) { insns ->
                insns.add(InsnNode(Opcodes.RETURN))
            }
            return true
        }

        if (argTypes.isNotEmpty() && argTypes[0] == returnType) {
            val firstArgLocal = paramLocalIndices[0]
            emitGuardedBodyWithFallback(method, slotId, initialFrameLocals, curLocal, faultPolicy) { insns ->
                insns.add(VarInsnNode(returnType.getOpcode(Opcodes.ILOAD), firstArgLocal))
                insns.add(InsnNode(returnType.getOpcode(Opcodes.IRETURN)))
            }
            return true
        }

        return false
    }

    private fun emitGuardedBodyWithFallback(
        method: MethodNode,
        slotId: Int,
        initialFrameLocals: List<Any>,
        minLocalsAfterParams: Int,
        faultPolicy: EomFaultPolicy,
        emitFallbackReturn: (InsnList) -> Unit
    ) {
        val bodyStartLabel = LabelNode()
        val bodyEndLabel = LabelNode()
        val catchHandlerLabel = LabelNode()

        val prelude = InsnList()
        pushInt(prelude, slotId)
        prelude.add(
            MethodInsnNode(
                Opcodes.INVOKESTATIC,
                FAST_GATE_INTERNAL_NAME,
                "isSlotActive",
                "(I)Z",
                false
            )
        )
        prelude.add(JumpInsnNode(Opcodes.IFNE, bodyStartLabel))
        emitFallbackReturn(prelude)
        prelude.add(bodyStartLabel)
        prelude.add(FrameNode(Opcodes.F_SAME, 0, null, 0, null))

        val epilogue = InsnList()
        epilogue.add(bodyEndLabel)
        epilogue.add(catchHandlerLabel)
        epilogue.add(
            FrameNode(
                Opcodes.F_FULL,
                initialFrameLocals.size,
                initialFrameLocals.toTypedArray(),
                1,
                arrayOf<Any>("java/lang/Throwable")
            )
        )
        val errLocal = maxOf(method.maxLocals, minLocalsAfterParams)
        method.maxLocals = errLocal + 1
        epilogue.add(VarInsnNode(Opcodes.ASTORE, errLocal))
        pushInt(epilogue, slotId)
        epilogue.add(VarInsnNode(Opcodes.ALOAD, errLocal))
        epilogue.add(
            MethodInsnNode(
                Opcodes.INVOKESTATIC,
                FAST_GATE_INTERNAL_NAME,
                "onMethodFault",
                "(ILjava/lang/Throwable;)V",
                false
            )
        )
        if (faultPolicy == EomFaultPolicy.RECORD_AND_RETHROW) {
            epilogue.add(VarInsnNode(Opcodes.ALOAD, errLocal))
            epilogue.add(InsnNode(Opcodes.ATHROW))
        } else {
            emitFallbackReturn(epilogue)
        }

        method.instructions.insert(prelude)
        method.instructions.add(epilogue)

        if (method.tryCatchBlocks == null) {
            method.tryCatchBlocks = ArrayList()
        }
        method.tryCatchBlocks.add(
            TryCatchBlockNode(bodyStartLabel, bodyEndLabel, catchHandlerLabel, "java/lang/Throwable")
        )
        method.maxStack = maxOf(method.maxStack, 4)
    }

    private fun buildInitialFrameLocals(ownerInternalName: String, isStatic: Boolean, argTypes: Array<Type>): List<Any> {
        val locals = ArrayList<Any>(argTypes.size + 1)
        if (!isStatic) {
            locals.add(ownerInternalName)
        }
        for (t in argTypes) {
            when (t.sort) {
                Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> locals.add(Opcodes.INTEGER)
                Type.FLOAT -> locals.add(Opcodes.FLOAT)
                Type.LONG -> locals.add(Opcodes.LONG)
                Type.DOUBLE -> locals.add(Opcodes.DOUBLE)
                else -> locals.add(t.internalName)
            }
        }
        return locals
    }

    private fun emitOperationPassthroughCall(
        insns: InsnList,
        argTypes: Array<Type>,
        paramLocalIndices: IntArray,
        opParamIdx: Int,
        returnType: Type
    ) {
        insns.add(VarInsnNode(Opcodes.ALOAD, paramLocalIndices[opParamIdx]))
        pushInt(insns, opParamIdx)
        insns.add(TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"))
        for (i in 0 until opParamIdx) {
            insns.add(InsnNode(Opcodes.DUP))
            pushInt(insns, i)
            val t = argTypes[i]
            insns.add(VarInsnNode(t.getOpcode(Opcodes.ILOAD), paramLocalIndices[i]))
            boxIfPrimitive(insns, t)
            insns.add(InsnNode(Opcodes.AASTORE))
        }
        insns.add(
            MethodInsnNode(
                Opcodes.INVOKEINTERFACE,
                OPERATION_INTERNAL_NAME,
                "call",
                "([Ljava/lang/Object;)Ljava/lang/Object;",
                true
            )
        )
        unboxOrCastReturn(insns, returnType)
    }

    private fun boxIfPrimitive(insns: InsnList, type: Type) {
        when (type.sort) {
            Type.BOOLEAN -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false))
            Type.BYTE -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;", false))
            Type.CHAR -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Character", "valueOf", "(C)Ljava/lang/Character;", false))
            Type.SHORT -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Short", "valueOf", "(S)Ljava/lang/Short;", false))
            Type.INT -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false))
            Type.FLOAT -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false))
            Type.LONG -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false))
            Type.DOUBLE -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false))
        }
    }

    private fun unboxOrCastReturn(insns: InsnList, returnType: Type) {
        when (returnType.sort) {
            Type.VOID -> {
                insns.add(InsnNode(Opcodes.POP))
                insns.add(InsnNode(Opcodes.RETURN))
            }
            Type.BOOLEAN -> {
                insns.add(TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Boolean"))
                insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false))
                insns.add(InsnNode(Opcodes.IRETURN))
            }
            Type.BYTE -> {
                insns.add(TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"))
                insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "byteValue", "()B", false))
                insns.add(InsnNode(Opcodes.IRETURN))
            }
            Type.CHAR -> {
                insns.add(TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Character"))
                insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Character", "charValue", "()C", false))
                insns.add(InsnNode(Opcodes.IRETURN))
            }
            Type.SHORT -> {
                insns.add(TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"))
                insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "shortValue", "()S", false))
                insns.add(InsnNode(Opcodes.IRETURN))
            }
            Type.INT -> {
                insns.add(TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"))
                insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "intValue", "()I", false))
                insns.add(InsnNode(Opcodes.IRETURN))
            }
            Type.FLOAT -> {
                insns.add(TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"))
                insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "floatValue", "()F", false))
                insns.add(InsnNode(Opcodes.FRETURN))
            }
            Type.LONG -> {
                insns.add(TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"))
                insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "longValue", "()J", false))
                insns.add(InsnNode(Opcodes.LRETURN))
            }
            Type.DOUBLE -> {
                insns.add(TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"))
                insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "doubleValue", "()D", false))
                insns.add(InsnNode(Opcodes.DRETURN))
            }
            else -> {
                if (returnType.internalName != "java/lang/Object") {
                    insns.add(TypeInsnNode(Opcodes.CHECKCAST, returnType.internalName))
                }
                insns.add(InsnNode(Opcodes.ARETURN))
            }
        }
    }

    private fun pushInt(insns: InsnList, value: Int) {
        when (value) {
            -1 -> insns.add(InsnNode(Opcodes.ICONST_M1))
            0 -> insns.add(InsnNode(Opcodes.ICONST_0))
            1 -> insns.add(InsnNode(Opcodes.ICONST_1))
            2 -> insns.add(InsnNode(Opcodes.ICONST_2))
            3 -> insns.add(InsnNode(Opcodes.ICONST_3))
            4 -> insns.add(InsnNode(Opcodes.ICONST_4))
            5 -> insns.add(InsnNode(Opcodes.ICONST_5))
            in Byte.MIN_VALUE..Byte.MAX_VALUE -> insns.add(IntInsnNode(Opcodes.BIPUSH, value))
            in Short.MIN_VALUE..Short.MAX_VALUE -> insns.add(IntInsnNode(Opcodes.SIPUSH, value))
            else -> insns.add(LdcInsnNode(value))
        }
    }

    private fun markMethodWoven(method: MethodNode) {
        if (method.invisibleAnnotations == null) {
            method.invisibleAnnotations = ArrayList()
        }
        method.invisibleAnnotations.add(AnnotationNode(WEAVE_MARKER_DESC))
    }

    private fun readAnnotationStringValue(ann: AnnotationNode, key: String): String? {
        val vals = ann.values ?: return null
        var i = 0
        while (i + 1 < vals.size) {
            if (vals[i] == key) return vals[i + 1] as? String
            i += 2
        }
        return null
    }
}
