// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.ap

import dev.epiphy.api.objectmodel.EomNode
import dev.epiphy.api.objectmodel.EomScope
import dev.epiphy.api.objectmodel.V7Envelope
import dev.epiphy.objectmodel.runtime.EomFastGate
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.Properties
import javax.annotation.processing.AbstractProcessor
import javax.annotation.processing.RoundEnvironment
import javax.annotation.processing.SupportedAnnotationTypes
import javax.lang.model.SourceVersion
import javax.lang.model.element.ElementKind
import javax.lang.model.element.ExecutableElement
import javax.lang.model.element.Modifier
import javax.lang.model.element.TypeElement
import javax.tools.Diagnostic
import javax.tools.StandardLocation

/**
 * `@V7Envelope` 顶层信封与方法级 `@EomNode` 的编译期静态校验及描述符生成处理器。
 *
 * 编译期强制校验规则与已知边界：
 * 1. `@V7Envelope` 必须标注在顶层封装类上（`format == 7`），且外层类自身不得直接标注 `@Mixin`；
 * 2. 外层信封内部必须至少包含一个声明为 `static` 的 `@Mixin` 宿主内部类；
 * 3. 内部 `@Mixin` 类中严禁出现 `@Overwrite`；
 * 4. 内部 `@Mixin` 类中凡带有 Sponge Mixin 或 MixinExtras 注入注解（`@Inject`、`@Modify*`、`@Redirect`、`@Wrap*`）的方法，
 *    **必须显式标注 `@EomNode`**（纯 `@Shadow`、`@Unique` 私有辅助方法、`@Accessor`、`@Invoker` 无需标注）；
 * 5. 每个 `@EomNode` 在同一信封内的 `id` 必须唯一；当节点有效 `scope == ISOLATED` 时，该节点自身的 `isolatedSlots` 必须非空；
 * 6. 已知边界：本处理器作用于参与 `javac` / KAPT 阶段的源码单元。
 */
@SupportedAnnotationTypes(
    "dev.epiphy.api.objectmodel.V7Envelope",
    "dev.epiphy.api.objectmodel.EomNode"
)
class EomMixinAnnotationProcessor : AbstractProcessor() {

    companion object {
        private const val MIXIN_ANNOTATION_FQN = "org.spongepowered.asm.mixin.Mixin"
        private const val OVERWRITE_ANNOTATION_FQN = "org.spongepowered.asm.mixin.Overwrite"
        private val INJECTOR_ANNOTATION_FQNS = setOf(
            "org.spongepowered.asm.mixin.injection.Inject",
            "org.spongepowered.asm.mixin.injection.ModifyVariable",
            "org.spongepowered.asm.mixin.injection.ModifyArg",
            "org.spongepowered.asm.mixin.injection.ModifyArgs",
            "org.spongepowered.asm.mixin.injection.ModifyConstant",
            "org.spongepowered.asm.mixin.injection.Redirect",
            "com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod",
            "com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation",
            "com.llamalad7.mixinextras.injector.ModifyReturnValue",
            "com.llamalad7.mixinextras.injector.ModifyExpressionValue",
            "com.llamalad7.mixinextras.injector.ModifyReceiver",
            "com.llamalad7.mixinextras.injector.v2.WrapWithCondition"
        )
        private val ID_TOKEN_REGEX = Regex("^[a-z0-9_.-]{1,64}$")
        private val NODE_ID_REGEX = Regex("^[a-z0-9_.-]{1,96}$")
    }

    private val generatedResourcePaths = LinkedHashSet<String>()

    override fun getSupportedSourceVersion(): SourceVersion = SourceVersion.latestSupported()

    override fun process(annotations: Set<TypeElement>, roundEnv: RoundEnvironment): Boolean {
        val processedEnvelopes = HashSet<String>()
        for (elem in roundEnv.getElementsAnnotatedWith(V7Envelope::class.java)) {
            if (elem !is TypeElement || elem.kind != ElementKind.CLASS) {
                processingEnv.messager.printMessage(
                    Diagnostic.Kind.ERROR,
                    "@V7Envelope can only be applied to a top-level wrapper class.",
                    elem
                )
                continue
            }
            processedEnvelopes.add(elem.qualifiedName.toString())
            processEnvelope(elem)
        }

        // 检查是否有孤立的 @EomNode 未被包在 @V7Envelope 内部
        for (nodeElem in roundEnv.getElementsAnnotatedWith(EomNode::class.java)) {
            val mixinType = nodeElem.enclosingElement as? TypeElement
            val envType = mixinType?.enclosingElement as? TypeElement
            if (envType == null || envType.getAnnotation(V7Envelope::class.java) == null) {
                processingEnv.messager.printMessage(
                    Diagnostic.Kind.ERROR,
                    "@EomNode on '${nodeElem.simpleName}' must be enclosed inside a static @Mixin class within a top-level @V7Envelope class.",
                    nodeElem
                )
            }
        }

        if (roundEnv.processingOver() && generatedResourcePaths.isNotEmpty()) {
            writeIndexFile()
        }
        return false
    }

    private fun processEnvelope(enclosingType: TypeElement) {
        val messager = processingEnv.messager
        if (enclosingType.enclosingElement.kind != ElementKind.PACKAGE) {
            messager.printMessage(
                Diagnostic.Kind.ERROR,
                "@V7Envelope class '${enclosingType.qualifiedName}' must be a top-level class.",
                enclosingType
            )
            return
        }
        if (hasAnnotationFqn(enclosingType, MIXIN_ANNOTATION_FQN)) {
            messager.printMessage(
                Diagnostic.Kind.ERROR,
                "@V7Envelope '${enclosingType.qualifiedName}' must wrap static inner @Mixin classes rather than carrying @Mixin directly.",
                enclosingType
            )
            return
        }

        val env = enclosingType.getAnnotation(V7Envelope::class.java) ?: return
        if (env.format != 7) {
            messager.printMessage(
                Diagnostic.Kind.ERROR,
                "@V7Envelope format must be 7, got ${env.format}.",
                enclosingType
            )
            return
        }

        val owner = env.owner.trim().lowercase(Locale.ROOT)
        val programId = env.programId.trim().lowercase(Locale.ROOT)
        if (!ID_TOKEN_REGEX.matches(owner)) {
            messager.printMessage(
                Diagnostic.Kind.ERROR,
                "Invalid @V7Envelope owner '${env.owner}': expected lowercase [a-z0-9_.-]{1,64}.",
                enclosingType
            )
            return
        }
        if (!ID_TOKEN_REGEX.matches(programId)) {
            messager.printMessage(
                Diagnostic.Kind.ERROR,
                "Invalid @V7Envelope programId '${env.programId}': expected lowercase [a-z0-9_.-]{1,64}.",
                enclosingType
            )
            return
        }

        val enclosingBinaryName = processingEnv.elementUtils.getBinaryName(enclosingType).toString()
        val seenNodeIds = HashSet<String>()
        val pendingNodeProps = ArrayList<Pair<String, Properties>>()
        var innerMixinCount = 0
        var hasError = false

        for (enclosed in enclosingType.enclosedElements) {
            if (enclosed !is TypeElement) continue
            if (!hasAnnotationFqn(enclosed, MIXIN_ANNOTATION_FQN)) continue
            innerMixinCount++

            if (Modifier.STATIC !in enclosed.modifiers) {
                messager.printMessage(
                    Diagnostic.Kind.ERROR,
                    "Inner @Mixin class '${enclosed.simpleName}' inside @V7Envelope '${enclosingType.simpleName}' must be declared 'static'.",
                    enclosed
                )
                hasError = true
            }

            val mixinBinaryName = processingEnv.elementUtils.getBinaryName(enclosed).toString()
            for (member in enclosed.enclosedElements) {
                if (member !is ExecutableElement || member.kind != ElementKind.METHOD) continue

                if (hasAnnotationFqn(member, OVERWRITE_ANNOTATION_FQN)) {
                    messager.printMessage(
                        Diagnostic.Kind.ERROR,
                        "@Overwrite is forbidden inside @V7Envelope ('${enclosed.simpleName}.${member.simpleName}'): " +
                            "unconditional overwrites have no fallback original implementation; use an unwrapped raw @Mixin if strictly required.",
                        member
                    )
                    hasError = true
                    continue
                }

                val isInjectorMethod = INJECTOR_ANNOTATION_FQNS.any { hasAnnotationFqn(member, it) }
                val nodeAnn = member.getAnnotation(EomNode::class.java)

                if (isInjectorMethod && nodeAnn == null) {
                    messager.printMessage(
                        Diagnostic.Kind.ERROR,
                        "Injector method '${enclosed.simpleName}.${member.simpleName}' inside @V7Envelope '${enclosingType.simpleName}' " +
                            "must be annotated with @EomNode to declare its slot, intrusiveness, and fault policy.",
                        member
                    )
                    hasError = true
                    continue
                }
                if (nodeAnn == null) continue

                val nodeId = nodeAnn.id.trim().lowercase(Locale.ROOT)
                if (!NODE_ID_REGEX.matches(nodeId)) {
                    messager.printMessage(
                        Diagnostic.Kind.ERROR,
                        "Invalid @EomNode id '${nodeAnn.id}' on '${member.simpleName}': expected [a-z0-9_.-]{1,96}.",
                        member
                    )
                    hasError = true
                    continue
                }
                if (!seenNodeIds.add(nodeId)) {
                    messager.printMessage(
                        Diagnostic.Kind.ERROR,
                        "Duplicate @EomNode id '$nodeId' inside @V7Envelope '$owner:$programId'.",
                        member
                    )
                    hasError = true
                    continue
                }

                val effectiveScope = nodeAnn.scope.firstOrNull() ?: env.defaultScope
                val effectiveMissingDep = nodeAnn.onMissingDep.firstOrNull() ?: env.defaultOnMissingDep
                val effectiveFaultTrip = if (nodeAnn.faultTripThreshold >= 0) nodeAnn.faultTripThreshold else env.defaultFaultTripThreshold
                val isolatedClean = nodeAnn.isolatedSlots.map { it.trim() }.filter { it.isNotEmpty() }

                if (effectiveScope == EomScope.ISOLATED && isolatedClean.isEmpty()) {
                    messager.printMessage(
                        Diagnostic.Kind.ERROR,
                        "@EomNode '$owner:$programId/$nodeId' on '${enclosed.simpleName}.${member.simpleName}' resolves to ISOLATED scope " +
                            "and must declare non-empty isolatedSlots.",
                        member
                    )
                    hasError = true
                    continue
                }

                val unitId = "$owner:$programId/$nodeId"
                val safeStem = "${owner}__${programId}__${nodeId}".replace(Regex("[^a-zA-Z0-9_.-]"), "_")
                val relPath = "META-INF/epiphy/eom-nodes/$safeStem.properties"

                val props = Properties()
                props.setProperty("format", "7")
                props.setProperty("capability", "object_model@1")
                props.setProperty("owner", owner)
                props.setProperty("programId", programId)
                props.setProperty("nodeId", nodeId)
                props.setProperty("unitId", unitId)
                props.setProperty("targetPoint", nodeAnn.targetPoint.trim().ifEmpty { unitId })
                props.setProperty("scope", effectiveScope.name)
                props.setProperty("intrusiveness", nodeAnn.intrusiveness.name)
                props.setProperty("arbitrationPriority", nodeAnn.arbitrationPriority.toString())
                props.setProperty("isolatedSlots", isolatedClean.joinToString(","))
                props.setProperty("sealedSlots", nodeAnn.sealedSlots.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))
                props.setProperty("touchedSlots", nodeAnn.touchedSlots.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))
                props.setProperty("exportTag", nodeAnn.exportTag.trim())
                props.setProperty("optInTags", nodeAnn.optInTags.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))
                props.setProperty("targetModules", nodeAnn.targetModules.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))
                props.setProperty("deniedUnits", nodeAnn.deniedUnits.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))
                props.setProperty("deniedOwners", nodeAnn.deniedOwners.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))
                props.setProperty("exclusiveSlot", nodeAnn.exclusiveSlot.trim())
                props.setProperty("replacesUnits", nodeAnn.replacesUnits.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))
                props.setProperty("conflictsWith", nodeAnn.conflictsWith.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))
                props.setProperty("before", nodeAnn.before.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))
                props.setProperty("after", nodeAnn.after.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))
                props.setProperty("around", nodeAnn.around.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))
                props.setProperty("onMissingDep", effectiveMissingDep.name)
                props.setProperty("sharedStateKeys", nodeAnn.sharedStateKeys.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))
                props.setProperty("faultTripThreshold", effectiveFaultTrip.toString())
                props.setProperty("faultGroup", nodeAnn.faultGroup.trim().lowercase(Locale.ROOT))
                props.setProperty("isHostBaseline", nodeAnn.isHostBaseline.toString())
                props.setProperty("side", env.side.name)
                props.setProperty("enclosingClass", enclosingBinaryName)
                props.setProperty("mixinClass", mixinBinaryName)
                props.setProperty("sourceMethodName", member.simpleName.toString())

                pendingNodeProps.add(relPath to props)
            }
        }

        if (innerMixinCount == 0) {
            messager.printMessage(
                Diagnostic.Kind.ERROR,
                "@V7Envelope '${enclosingType.qualifiedName}' must enclose at least one static @Mixin inner class.",
                enclosingType
            )
            return
        }
        if (pendingNodeProps.isEmpty()) {
            messager.printMessage(
                Diagnostic.Kind.ERROR,
                "@V7Envelope '${enclosingType.qualifiedName}' must contain at least one @EomNode method inside its static @Mixin classes.",
                enclosingType
            )
            return
        }
        if (hasError) return

        for ((relPath, props) in pendingNodeProps) {
            val fileObj = processingEnv.filer.createResource(StandardLocation.CLASS_OUTPUT, "", relPath, enclosingType)
            fileObj.openOutputStream().use { os ->
                OutputStreamWriter(os, StandardCharsets.UTF_8).use { writer ->
                    props.store(writer, "Generated by EomMixinAnnotationProcessor (Method-level V7 EOM node descriptor)")
                }
            }
            generatedResourcePaths.add(relPath)
        }
    }

    private fun writeIndexFile() {
        val fileObj = processingEnv.filer.createResource(
            StandardLocation.CLASS_OUTPUT,
            "",
            EomFastGate.INDEX_RESOURCE_PATH
        )
        fileObj.openOutputStream().use { os ->
            val content = generatedResourcePaths.sorted().joinToString("\n") + "\n"
            os.write(content.toByteArray(StandardCharsets.UTF_8))
        }
    }

    private fun hasAnnotationFqn(element: javax.lang.model.element.Element, targetFqn: String): Boolean {
        for (mirror in element.annotationMirrors) {
            val annType = mirror.annotationType.asElement() as? TypeElement ?: continue
            if (annType.qualifiedName.toString() == targetFqn) return true
        }
        return false
    }
}
