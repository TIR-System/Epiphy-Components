// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.ap;

import dev.epiphy.objectmodel.EomV7Codec;
import dev.epiphy.objectmodel.api.EomFaultPolicy;
import dev.epiphy.objectmodel.api.EomIntrusiveness;
import dev.epiphy.objectmodel.api.EomMissingDepPolicy;
import dev.epiphy.objectmodel.api.EomNode;
import dev.epiphy.objectmodel.api.EomScope;
import dev.epiphy.objectmodel.api.V7Envelope;
import dev.epiphy.objectmodel.runtime.EomFastGate;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.StandardLocation;

/**
 * {@code @V7Envelope} 顶层信封与方法级 {@code @EomNode} 的编译期静态校验及描述符生成处理器。
 *
 * <p>编译期强制校验规则与已知边界：
 * <ol>
 *   <li>{@code @V7Envelope} 必须标注在顶层封装类上（{@code format == 7}），且外层类自身不得直接标注 {@code @Mixin}；</li>
 *   <li>外层信封位于 {@code mixinPackage} 内且与目标类并非 JVM nestmate，不得声明非编译期常量字段或静态辅助方法；</li>
 *   <li>外层信封内部必须至少包含一个声明为 {@code static} 的 {@code @Mixin} 宿主内部类；</li>
 *   <li>内部 {@code @Mixin} 类中严禁出现 {@code @Overwrite} 与 {@code @Redirect}（需改用 {@code @WrapOperation} 或移出信封按豁免规范单独声明）；</li>
 *   <li>内部 {@code @Mixin} 类中凡带有 Sponge Mixin 或 MixinExtras 注入注解的方法，必须显式标注 {@code @EomNode}，且同一 {@code @Mixin} 内 {@code @EomNode} 源方法名不得同名重载；</li>
 *   <li>每个 {@code @EomNode} 在同一信封内的 {@code id} 必须唯一；仅当节点有效 {@code scope == ISOLATED} 时强制声明非空 {@code isolatedSlots}；</li>
 *   <li>已知边界：本处理器作用于参与 {@code javac} 注解处理阶段的源码单元。</li>
 * </ol>
 */
@SupportedAnnotationTypes({
    "dev.epiphy.objectmodel.api.V7Envelope",
    "dev.epiphy.objectmodel.api.EomNode"
})
public final class EomMixinAnnotationProcessor extends AbstractProcessor {

    private static final String MIXIN_ANNOTATION_FQN = "org.spongepowered.asm.mixin.Mixin";
    private static final String OVERWRITE_ANNOTATION_FQN = "org.spongepowered.asm.mixin.Overwrite";
    private static final String REDIRECT_ANNOTATION_FQN = "org.spongepowered.asm.mixin.injection.Redirect";
    private static final String WRAP_METHOD_FQN = "com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod";
    private static final String WRAP_OPERATION_FQN = "com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation";
    private static final String WRAP_WITH_CONDITION_FQN = "com.llamalad7.mixinextras.injector.v2.WrapWithCondition";
    private static final String INJECT_FQN = "org.spongepowered.asm.mixin.injection.Inject";

    private static final Set<String> INJECTOR_ANNOTATION_FQNS = Set.of(
            INJECT_FQN,
            "org.spongepowered.asm.mixin.injection.ModifyVariable",
            "org.spongepowered.asm.mixin.injection.ModifyArg",
            "org.spongepowered.asm.mixin.injection.ModifyArgs",
            "org.spongepowered.asm.mixin.injection.ModifyConstant",
            REDIRECT_ANNOTATION_FQN,
            WRAP_METHOD_FQN,
            WRAP_OPERATION_FQN,
            "com.llamalad7.mixinextras.injector.ModifyReturnValue",
            "com.llamalad7.mixinextras.injector.ModifyExpressionValue",
            "com.llamalad7.mixinextras.injector.ModifyReceiver",
            WRAP_WITH_CONDITION_FQN
    );

    private static final Pattern ID_TOKEN_PATTERN = Pattern.compile("^[a-z0-9_.-]{1,64}$");
    private static final Pattern NODE_ID_PATTERN = Pattern.compile("^[a-z0-9_.-]{1,96}$");
    private static final Pattern NON_SAFE_STEM_PATTERN = Pattern.compile("[^a-zA-Z0-9_.-]");

    private final Set<String> generatedResourcePaths = new LinkedHashSet<>();

    private record PendingNodeResource(String relPath, Properties props) {}

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        for (Element elem : roundEnv.getElementsAnnotatedWith(V7Envelope.class)) {
            if (!(elem instanceof TypeElement typeElem) || elem.getKind() != ElementKind.CLASS) {
                processingEnv.getMessager().printMessage(
                        Diagnostic.Kind.ERROR,
                        "@V7Envelope can only be applied to a top-level wrapper class.",
                        elem
                );
                continue;
            }
            processEnvelope(typeElem);
        }

        for (Element nodeElem : roundEnv.getElementsAnnotatedWith(EomNode.class)) {
            Element mixinElem = nodeElem.getEnclosingElement();
            Element envElem = mixinElem != null ? mixinElem.getEnclosingElement() : null;
            if (!(envElem instanceof TypeElement envType) || envType.getAnnotation(V7Envelope.class) == null) {
                processingEnv.getMessager().printMessage(
                        Diagnostic.Kind.ERROR,
                        "@EomNode on '" + nodeElem.getSimpleName() + "' must be enclosed inside a static @Mixin class within a top-level @V7Envelope class.",
                        nodeElem
                );
            }
        }

        if (roundEnv.processingOver() && !generatedResourcePaths.isEmpty()) {
            writeIndexFile();
        }
        return false;
    }

    private void processEnvelope(TypeElement enclosingType) {
        var messager = processingEnv.getMessager();
        if (enclosingType.getEnclosingElement().getKind() != ElementKind.PACKAGE) {
            messager.printMessage(
                    Diagnostic.Kind.ERROR,
                    "@V7Envelope class '" + enclosingType.getQualifiedName() + "' must be a top-level class.",
                    enclosingType
            );
            return;
        }
        if (hasAnnotationFqn(enclosingType, MIXIN_ANNOTATION_FQN)) {
            messager.printMessage(
                    Diagnostic.Kind.ERROR,
                    "@V7Envelope '" + enclosingType.getQualifiedName() + "' must wrap static inner @Mixin classes rather than carrying @Mixin directly.",
                    enclosingType
            );
            return;
        }

        V7Envelope env = enclosingType.getAnnotation(V7Envelope.class);
        if (env == null) {
            return;
        }
        if (env.format() != 7) {
            messager.printMessage(
                    Diagnostic.Kind.ERROR,
                    "@V7Envelope format must be 7, got " + env.format() + ".",
                    enclosingType
            );
            return;
        }

        String owner = env.owner().trim().toLowerCase(Locale.ROOT);
        String programId = env.programId().trim().toLowerCase(Locale.ROOT);
        if (!ID_TOKEN_PATTERN.matcher(owner).matches()) {
            messager.printMessage(
                    Diagnostic.Kind.ERROR,
                    "Invalid @V7Envelope owner '" + env.owner() + "': expected lowercase [a-z0-9_.-]{1,64}.",
                    enclosingType
            );
            return;
        }
        if (!ID_TOKEN_PATTERN.matcher(programId).matches()) {
            messager.printMessage(
                    Diagnostic.Kind.ERROR,
                    "Invalid @V7Envelope programId '" + env.programId() + "': expected lowercase [a-z0-9_.-]{1,64}.",
                    enclosingType
            );
            return;
        }

        String enclosingBinaryName = processingEnv.getElementUtils().getBinaryName(enclosingType).toString();
        Set<String> seenNodeIds = new HashSet<>();
        List<PendingNodeResource> pendingNodeProps = new ArrayList<>();
        int innerMixinCount = 0;
        boolean hasError = false;

        // C1 防护：外层 @V7Envelope 位于 mixinPackage 内且与目标类并非 nestmate，禁止声明非常量字段或静态方法
        for (Element enclosed : enclosingType.getEnclosedElements()) {
            if (enclosed instanceof VariableElement varElem) {
                boolean isCompileConstant = varElem.getModifiers().contains(Modifier.STATIC)
                        && varElem.getModifiers().contains(Modifier.FINAL)
                        && varElem.getConstantValue() != null;
                if (!isCompileConstant) {
                    messager.printMessage(
                            Diagnostic.Kind.ERROR,
                            "Outer @V7Envelope '" + enclosingType.getSimpleName() + "' cannot declare non-constant field '" + varElem.getSimpleName() + "': "
                                    + "Mixin package classes cannot be referenced directly from merged target code and are not nestmates of targets. "
                                    + "Move shared mutable state to a non-mixin host class or use @Share.",
                            varElem
                    );
                    hasError = true;
                }
            } else if (enclosed instanceof ExecutableElement execElem && execElem.getKind() == ElementKind.METHOD) {
                messager.printMessage(
                        Diagnostic.Kind.ERROR,
                        "Outer @V7Envelope '" + enclosingType.getSimpleName() + "' cannot declare method '" + execElem.getSimpleName() + "': "
                                + "Mixin package classes cannot be referenced directly from merged target code. "
                                + "Move shared helpers to a utility class outside mixinPackage.",
                        execElem
                );
                hasError = true;
            }
        }

        for (Element enclosed : enclosingType.getEnclosedElements()) {
            if (!(enclosed instanceof TypeElement innerMixin) || !hasAnnotationFqn(innerMixin, MIXIN_ANNOTATION_FQN)) {
                continue;
            }
            innerMixinCount++;

            if (!innerMixin.getModifiers().contains(Modifier.STATIC)) {
                messager.printMessage(
                        Diagnostic.Kind.ERROR,
                        "Inner @Mixin class '" + innerMixin.getSimpleName() + "' inside @V7Envelope '" + enclosingType.getSimpleName() + "' must be declared 'static'.",
                        innerMixin
                );
                hasError = true;
            }

            String mixinBinaryName = processingEnv.getElementUtils().getBinaryName(innerMixin).toString();
            Set<String> seenSourceMethodNames = new HashSet<>();

            for (Element memberElem : innerMixin.getEnclosedElements()) {
                if (!(memberElem instanceof ExecutableElement member) || member.getKind() != ElementKind.METHOD) {
                    continue;
                }

                if (hasAnnotationFqn(member, OVERWRITE_ANNOTATION_FQN)) {
                    messager.printMessage(
                            Diagnostic.Kind.ERROR,
                            "@Overwrite is forbidden inside @V7Envelope ('" + innerMixin.getSimpleName() + "." + member.getSimpleName() + "'): "
                                    + "unconditional overwrites have no fallback original implementation; use an unwrapped raw @Mixin if strictly required.",
                            member
                    );
                    hasError = true;
                    continue;
                }
                if (hasAnnotationFqn(member, REDIRECT_ANNOTATION_FQN)) {
                    messager.printMessage(
                            Diagnostic.Kind.ERROR,
                            "@Redirect is forbidden inside @V7Envelope ('" + innerMixin.getSimpleName() + "." + member.getSimpleName() + "'): "
                                    + "use MixinExtras @WrapOperation so original calls can safely passthrough on bypass.",
                            member
                    );
                    hasError = true;
                    continue;
                }

                boolean isInjectorMethod = false;
                for (String fqn : INJECTOR_ANNOTATION_FQNS) {
                    if (hasAnnotationFqn(member, fqn)) {
                        isInjectorMethod = true;
                        break;
                    }
                }
                EomNode nodeAnn = member.getAnnotation(EomNode.class);

                if (isInjectorMethod && nodeAnn == null) {
                    messager.printMessage(
                            Diagnostic.Kind.ERROR,
                            "Injector method '" + innerMixin.getSimpleName() + "." + member.getSimpleName() + "' inside @V7Envelope '" + enclosingType.getSimpleName() + "' "
                                    + "must be annotated with @EomNode to declare its slot, intrusiveness, and fault policy.",
                            member
                    );
                    hasError = true;
                    continue;
                }
                if (nodeAnn == null) {
                    continue;
                }

                String srcMethodName = member.getSimpleName().toString();
                if (!seenSourceMethodNames.add(srcMethodName)) {
                    messager.printMessage(
                            Diagnostic.Kind.ERROR,
                            "Duplicate @EomNode source method name '" + srcMethodName + "' inside '" + innerMixin.getSimpleName() + "': "
                                    + "overloaded @EomNode methods in the same @Mixin class must use distinct method names.",
                            member
                    );
                    hasError = true;
                    continue;
                }

                String nodeId = nodeAnn.id().trim().toLowerCase(Locale.ROOT);
                if (!NODE_ID_PATTERN.matcher(nodeId).matches()) {
                    messager.printMessage(
                            Diagnostic.Kind.ERROR,
                            "Invalid @EomNode id '" + nodeAnn.id() + "' on '" + member.getSimpleName() + "': expected [a-z0-9_.-]{1,96}.",
                            member
                    );
                    hasError = true;
                    continue;
                }
                if (!seenNodeIds.add(nodeId)) {
                    messager.printMessage(
                            Diagnostic.Kind.ERROR,
                            "Duplicate @EomNode id '" + nodeId + "' inside @V7Envelope '" + owner + ":" + programId + "'.",
                            member
                    );
                    hasError = true;
                    continue;
                }

                EomScope effectiveScope = nodeAnn.scope().length > 0 ? nodeAnn.scope()[0] : env.defaultScope();
                EomMissingDepPolicy effectiveMissingDep = nodeAnn.onMissingDep().length > 0 ? nodeAnn.onMissingDep()[0] : env.defaultOnMissingDep();
                int effectiveFaultTrip = nodeAnn.faultTripThreshold() >= 0 ? nodeAnn.faultTripThreshold() : env.defaultFaultTripThreshold();
                EomFaultPolicy effectiveFaultPolicy = nodeAnn.onFault().length > 0 ? nodeAnn.onFault()[0] : env.defaultOnFault();
                List<String> isolatedClean = cleanStringArray(nodeAnn.isolatedSlots(), false);
                List<String> sealedClean = cleanStringArray(nodeAnn.sealedSlots(), false);

                if (effectiveScope == EomScope.ISOLATED && isolatedClean.isEmpty()) {
                    messager.printMessage(
                            Diagnostic.Kind.ERROR,
                            "@EomNode '" + owner + ":" + programId + "/" + nodeId + "' on '" + innerMixin.getSimpleName() + "." + member.getSimpleName()
                                    + "' resolves to ISOLATED scope and must declare non-empty isolatedSlots.",
                            member
                    );
                    hasError = true;
                    continue;
                }

                if (effectiveScope == EomScope.COMPOSABLE
                        && (nodeAnn.intrusiveness() == EomIntrusiveness.REPLACE || nodeAnn.intrusiveness() == EomIntrusiveness.REWIRE)
                        && sealedClean.isEmpty()) {
                    messager.printMessage(
                            Diagnostic.Kind.WARNING,
                            "@EomNode '" + owner + ":" + programId + "/" + nodeId + "' uses COMPOSABLE scope with " + nodeAnn.intrusiveness().name()
                                    + " intrusiveness without declaring sealedSlots; consider sealing critical slots against accidental downstream modification.",
                            member
                    );
                }

                if (isInjectCancellable(member) && effectiveFaultPolicy == EomFaultPolicy.SWALLOW_AND_FALLBACK) {
                    messager.printMessage(
                            Diagnostic.Kind.WARNING,
                            "@EomNode '" + owner + ":" + programId + "/" + nodeId + "' uses @Inject(cancellable = true) with SWALLOW_AND_FALLBACK; "
                                    + "consider RECORD_AND_RETHROW if the body mutates PoseStack/shared state before ci.cancel().",
                            member
                    );
                }

                List<String> coldFieldsClean = cleanStringArray(nodeAnn.coldFields(), false);
                List<String> presetRedirectsClean = cleanStringArray(nodeAnn.presetRedirects(), false);
                List<String> injectionRedirectsClean = cleanStringArray(nodeAnn.injectionRedirects(), false);
                List<String> relationPatchesClean = cleanStringArray(nodeAnn.relationPatches(), false);

                boolean coldSpecError = false;
                for (String cf : coldFieldsClean) {
                    try {
                        EomV7Codec.parseColdFieldEntry(cf);
                    } catch (Throwable ex) {
                        messager.printMessage(Diagnostic.Kind.ERROR, "Invalid coldFields entry '" + cf + "': " + ex.getMessage(), member);
                        coldSpecError = true;
                    }
                }
                for (String pr : presetRedirectsClean) {
                    try {
                        EomV7Codec.parsePresetRedirectSpec(pr);
                    } catch (Throwable ex) {
                        messager.printMessage(Diagnostic.Kind.ERROR, "Invalid presetRedirects entry '" + pr + "': " + ex.getMessage(), member);
                        coldSpecError = true;
                    }
                }
                for (String ir : injectionRedirectsClean) {
                    try {
                        EomV7Codec.parseInjectionRedirectEntry(ir);
                    } catch (Throwable ex) {
                        messager.printMessage(Diagnostic.Kind.ERROR, "Invalid injectionRedirects entry '" + ir + "': " + ex.getMessage(), member);
                        coldSpecError = true;
                    }
                }
                for (String rp : relationPatchesClean) {
                    try {
                        EomV7Codec.parseRelationPatchSpec(rp);
                    } catch (Throwable ex) {
                        messager.printMessage(Diagnostic.Kind.ERROR, "Invalid relationPatches entry '" + rp + "': " + ex.getMessage(), member);
                        coldSpecError = true;
                    }
                }
                if (coldSpecError) {
                    hasError = true;
                    continue;
                }

                String injectorKind = resolveInjectorKind(member);
                String erasedDesc = buildErasedJvmDescriptor(member);
                if ("MODIFY".equals(injectorKind) && member.getReturnType().getKind() != TypeKind.VOID) {
                    List<? extends VariableElement> params = member.getParameters();
                    String retDesc = buildTypeDescriptor(processingEnv.getTypeUtils().erasure(member.getReturnType()));
                    String firstArgDesc = params.isEmpty()
                            ? ""
                            : buildTypeDescriptor(processingEnv.getTypeUtils().erasure(params.get(0).asType()));
                    if (params.isEmpty() || !retDesc.equals(firstArgDesc)) {
                        messager.printMessage(
                                Diagnostic.Kind.WARNING,
                                "@EomNode '" + owner + ":" + programId + "/" + nodeId + "' on '" + innerMixin.getSimpleName() + "." + member.getSimpleName()
                                        + "' has non-void MODIFY signature where arg[0] ('" + firstArgDesc + "') != return type ('" + retDesc
                                        + "'); automatic bypass/fallback gate weaving will be skipped unless arg[0] matches the return type.",
                                member
                        );
                    }
                }
                String unitId = owner + ":" + programId + "/" + nodeId;
                String safeStem = NON_SAFE_STEM_PATTERN.matcher(owner + "__" + programId + "__" + nodeId).replaceAll("_");
                String relPath = "META-INF/epiphy/eom-nodes/" + safeStem + ".properties";
                String targetPoint = nodeAnn.targetPoint().trim();

                Properties props = new Properties();
                props.setProperty("format", "7");
                props.setProperty("capability", "object_model@1");
                props.setProperty("owner", owner);
                props.setProperty("programId", programId);
                props.setProperty("nodeId", nodeId);
                props.setProperty("unitId", unitId);
                props.setProperty("targetPoint", targetPoint.isEmpty() ? unitId : targetPoint);
                props.setProperty("scope", effectiveScope.name());
                props.setProperty("intrusiveness", nodeAnn.intrusiveness().name());
                props.setProperty("arbitrationPriority", Integer.toString(nodeAnn.arbitrationPriority()));
                props.setProperty("isolatedSlots", String.join(",", isolatedClean));
                props.setProperty("sealedSlots", String.join(",", sealedClean));
                props.setProperty("touchedSlots", String.join(",", cleanStringArray(nodeAnn.touchedSlots(), false)));
                props.setProperty("exportTag", nodeAnn.exportTag().trim());
                props.setProperty("optInTags", String.join(",", cleanStringArray(nodeAnn.optInTags(), false)));
                props.setProperty("targetModules", String.join(",", cleanStringArray(nodeAnn.targetModules(), false)));
                props.setProperty("deniedUnits", String.join(",", cleanStringArray(nodeAnn.deniedUnits(), false)));
                props.setProperty("deniedOwners", String.join(",", cleanStringArray(nodeAnn.deniedOwners(), false)));
                props.setProperty("exclusiveSlot", nodeAnn.exclusiveSlot().trim());
                props.setProperty("replacesUnits", String.join(",", cleanStringArray(nodeAnn.replacesUnits(), false)));
                props.setProperty("conflictsWith", String.join(",", cleanStringArray(nodeAnn.conflictsWith(), false)));
                props.setProperty("before", String.join(",", cleanStringArray(nodeAnn.before(), false)));
                props.setProperty("after", String.join(",", cleanStringArray(nodeAnn.after(), false)));
                props.setProperty("around", String.join(",", cleanStringArray(nodeAnn.around(), false)));
                props.setProperty("mergeGroup", nodeAnn.mergeGroup().trim());
                props.setProperty("onMissingDep", effectiveMissingDep.name());
                props.setProperty("sharedStateKeys", String.join(",", cleanStringArray(nodeAnn.sharedStateKeys(), false)));
                props.setProperty("coldParents", String.join(",", cleanStringArray(nodeAnn.coldParents(), true)));
                props.setProperty("coldFields", String.join("|", coldFieldsClean));
                props.setProperty("presetRedirects", String.join("|", presetRedirectsClean));
                props.setProperty("injectionRedirects", String.join("|", injectionRedirectsClean));
                props.setProperty("relationPatches", String.join("|", relationPatchesClean));
                props.setProperty("faultTripThreshold", Integer.toString(effectiveFaultTrip));
                props.setProperty("faultPolicy", effectiveFaultPolicy.name());
                props.setProperty("faultGroup", nodeAnn.faultGroup().trim().toLowerCase(Locale.ROOT));
                props.setProperty("injectorKind", injectorKind);
                props.setProperty("isHostBaseline", Boolean.toString(nodeAnn.isHostBaseline()));
                props.setProperty("side", env.side().name());
                props.setProperty("enclosingClass", enclosingBinaryName);
                props.setProperty("mixinClass", mixinBinaryName);
                props.setProperty("sourceMethodName", srcMethodName);
                props.setProperty("sourceMethodDesc", erasedDesc);

                pendingNodeProps.add(new PendingNodeResource(relPath, props));
            }
        }

        if (innerMixinCount == 0) {
            messager.printMessage(
                    Diagnostic.Kind.ERROR,
                    "@V7Envelope '" + enclosingType.getQualifiedName() + "' must enclose at least one static @Mixin inner class.",
                    enclosingType
            );
            return;
        }
        if (pendingNodeProps.isEmpty()) {
            messager.printMessage(
                    Diagnostic.Kind.ERROR,
                    "@V7Envelope '" + enclosingType.getQualifiedName() + "' must contain at least one @EomNode method inside its static @Mixin classes.",
                    enclosingType
            );
            return;
        }
        if (hasError) {
            return;
        }

        for (PendingNodeResource item : pendingNodeProps) {
            try {
                FileObject fileObj = processingEnv.getFiler().createResource(
                        StandardLocation.CLASS_OUTPUT, "", item.relPath(), enclosingType
                );
                try (OutputStream os = fileObj.openOutputStream();
                     OutputStreamWriter writer = new OutputStreamWriter(os, StandardCharsets.UTF_8)) {
                    item.props().store(writer, "Generated by EomMixinAnnotationProcessor (Method-level V7 EOM node descriptor)");
                }
                generatedResourcePaths.add(item.relPath());
            } catch (IOException ex) {
                messager.printMessage(
                        Diagnostic.Kind.ERROR,
                        "Failed to write EOM node descriptor '" + item.relPath() + "': " + ex.getMessage(),
                        enclosingType
                );
            }
        }
    }

    private void writeIndexFile() {
        try {
            FileObject fileObj = processingEnv.getFiler().createResource(
                    StandardLocation.CLASS_OUTPUT,
                    "",
                    EomFastGate.INDEX_RESOURCE_PATH
            );
            Set<String> sorted = new TreeSet<>(generatedResourcePaths);
            String content = String.join("\n", sorted) + "\n";
            try (OutputStream os = fileObj.openOutputStream()) {
                os.write(content.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ex) {
            processingEnv.getMessager().printMessage(
                    Diagnostic.Kind.ERROR,
                    "Failed to write EOM node index '" + EomFastGate.INDEX_RESOURCE_PATH + "': " + ex.getMessage()
            );
        }
    }

    private static List<String> cleanStringArray(String[] raw, boolean lowercase) {
        if (raw == null || raw.length == 0) {
            return List.of();
        }
        List<String> out = new ArrayList<>(raw.length);
        for (String item : raw) {
            if (item == null) {
                continue;
            }
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                out.add(lowercase ? trimmed.toLowerCase(Locale.ROOT) : trimmed);
            }
        }
        return out;
    }

    private static boolean hasAnnotationFqn(Element element, String targetFqn) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            Element annElem = mirror.getAnnotationType().asElement();
            if (annElem instanceof TypeElement typeElem && typeElem.getQualifiedName().toString().equals(targetFqn)) {
                return true;
            }
        }
        return false;
    }

    private static String resolveInjectorKind(ExecutableElement member) {
        if (hasAnnotationFqn(member, WRAP_WITH_CONDITION_FQN)) {
            return "WRAP_WITH_CONDITION";
        }
        if (hasAnnotationFqn(member, WRAP_OPERATION_FQN)) {
            return "WRAP_OPERATION";
        }
        if (hasAnnotationFqn(member, WRAP_METHOD_FQN)) {
            return "WRAP_METHOD";
        }
        if (hasAnnotationFqn(member, INJECT_FQN)) {
            return "INJECT";
        }
        return "MODIFY";
    }

    private static boolean isInjectCancellable(ExecutableElement member) {
        for (AnnotationMirror mirror : member.getAnnotationMirrors()) {
            Element annElem = mirror.getAnnotationType().asElement();
            if (!(annElem instanceof TypeElement typeElem) || !INJECT_FQN.equals(typeElem.getQualifiedName().toString())) {
                continue;
            }
            for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry : mirror.getElementValues().entrySet()) {
                if ("cancellable".equals(entry.getKey().getSimpleName().toString())
                        && Boolean.TRUE.equals(entry.getValue().getValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    private String buildErasedJvmDescriptor(ExecutableElement method) {
        StringBuilder sb = new StringBuilder("(");
        for (VariableElement param : method.getParameters()) {
            appendTypeDescriptor(sb, processingEnv.getTypeUtils().erasure(param.asType()));
        }
        sb.append(')');
        appendTypeDescriptor(sb, processingEnv.getTypeUtils().erasure(method.getReturnType()));
        return sb.toString();
    }

    private String buildTypeDescriptor(TypeMirror type) {
        StringBuilder sb = new StringBuilder();
        appendTypeDescriptor(sb, type);
        return sb.toString();
    }

    private void appendTypeDescriptor(StringBuilder sb, TypeMirror type) {
        TypeKind kind = type.getKind();
        switch (kind) {
            case VOID -> sb.append('V');
            case BOOLEAN -> sb.append('Z');
            case BYTE -> sb.append('B');
            case CHAR -> sb.append('C');
            case SHORT -> sb.append('S');
            case INT -> sb.append('I');
            case LONG -> sb.append('J');
            case FLOAT -> sb.append('F');
            case DOUBLE -> sb.append('D');
            case ARRAY -> {
                sb.append('[');
                appendTypeDescriptor(sb, ((ArrayType) type).getComponentType());
            }
            case DECLARED -> {
                Element elem = ((DeclaredType) type).asElement();
                if (elem instanceof TypeElement te) {
                    String bin = processingEnv.getElementUtils().getBinaryName(te).toString().replace('.', '/');
                    sb.append('L').append(bin).append(';');
                } else {
                    sb.append("Ljava/lang/Object;");
                }
            }
            default -> sb.append("Ljava/lang/Object;");
        }
    }
}
