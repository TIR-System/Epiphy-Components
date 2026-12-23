// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy

import dev.epiphy.api.bus.ControlBusSpi
import dev.epiphy.api.bus.CoreFrameClockView
import dev.epiphy.api.bus.DirectCoreWindow
import dev.epiphy.api.bus.withDirectCore
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.tree.*
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * M0 字节码级安全门禁测试：
 * 1. 验证 `EpiphyMod.class` 绝不在字节码中直接引用任何客户端专属类（防止 Dedicated Server 启动触发 NoClassDefFoundError）；
 * 2. 验证 `PoseStackExtKt.withPose` 编译产物具备真正的 `try / finally` 异常表保护。
 */
class BytecodeSafetyGuardTest {

    private fun findMainClassFile(relPath: String): Path {
        val rawDirs = System.getProperty("epiphy.mainClassesDirs").orEmpty()
        val roots = rawDirs.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
        return roots.map { it.resolve(relPath) }.firstOrNull { Files.isRegularFile(it) }
            ?: error("Cannot find compiled class '$relPath' in roots: $roots")
    }

    private fun assertZeroClientReferences(classRelPath: String) {
        val classBytes = Files.readAllBytes(findMainClassFile(classRelPath))
        val referencedTypes = LinkedHashSet<String>()
        var isPureMarkerInterface = false
        var memberCount = 0

        ClassReader(classBytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visit(
                version: Int,
                access: Int,
                name: String?,
                signature: String?,
                superName: String?,
                interfaces: Array<out String>?
            ) {
                isPureMarkerInterface = (access and Opcodes.ACC_INTERFACE) != 0
                superName?.let { referencedTypes.add(it) }
                interfaces?.forEach { referencedTypes.add(it) }
            }

            override fun visitField(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                value: Any?
            ): org.objectweb.asm.FieldVisitor? {
                memberCount++
                descriptor?.let { referencedTypes.add(it) }
                return null
            }

            override fun visitMethod(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                exceptions: Array<out String>?
            ): MethodVisitor {
                memberCount++
                descriptor?.let { referencedTypes.add(it) }
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitMethodInsn(
                        opcode: Int,
                        owner: String?,
                        name: String?,
                        descriptor: String?,
                        isInterface: Boolean
                    ) {
                        owner?.let { referencedTypes.add(it) }
                        descriptor?.let { referencedTypes.add(it) }
                    }

                    override fun visitFieldInsn(opcode: Int, owner: String?, name: String?, descriptor: String?) {
                        owner?.let { referencedTypes.add(it) }
                        descriptor?.let { referencedTypes.add(it) }
                    }

                    override fun visitTypeInsn(opcode: Int, type: String?) {
                        type?.let { referencedTypes.add(it) }
                    }
                }
            }
        }, 0)

        assertTrue(
            referencedTypes.size >= 1 || (isPureMarkerInterface && memberCount == 0),
            "Non-empty bytecode guard failed for $classRelPath: extracted 0 class/member references"
        )

        val forbiddenClientPrefixes = listOf(
            "net/minecraft/client/",
            "com/mojang/blaze3d/",
            "net/minecraftforge/client/event/"
        )

        for (ref in referencedTypes) {
            for (prefix in forbiddenClientPrefixes) {
                assertFalse(
                    ref.contains(prefix),
                    "Dedicated Server safety violation! $classRelPath directly references client-only type '$prefix' via '$ref'"
                )
            }
        }
    }

    @Test
    fun `EpiphyMod and all non-client core classes contain zero references to client-only classes for Dedicated Server safety`() {
        val rawDirs = System.getProperty("epiphy.mainClassesDirs").orEmpty()
        val roots = rawDirs.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
        var checkedCount = 0
        for (root in roots) {
            if (!Files.isDirectory(root)) continue
            Files.walk(root).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }.forEach { clsFile ->
                    val rel = root.relativize(clsFile).toString().replace('\\', '/')
                    if (!rel.startsWith("dev/epiphy/")) return@forEach
                    if (rel.startsWith("dev/epiphy/client/") || rel.startsWith("dev/epiphy/mixin/client/")) return@forEach
                    checkedCount++
                    assertZeroClientReferences(rel)
                }
            }
        }
        assertTrue(checkedCount >= 30, "Dedicated-server safety guard expected >= 30 non-client core classes, got $checkedCount")
    }

    @Test
    fun `PoseStack withPose inline helper emits try-finally exception handler table`() {
        val extBytes = Files.readAllBytes(findMainClassFile("dev/epiphy/client/util/PoseStackExtKt.class"))
        var tryCatchBlocksCount = 0

        ClassReader(extBytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                exceptions: Array<out String>?
            ): MethodVisitor? {
                if (name != "withPose") return null
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitTryCatchBlock(start: Label?, end: Label?, handler: Label?, type: String?) {
                        if (type == null) {
                            // type == null 在 JVM 字节码中代表 finally (catch-any) 异常处理器
                            tryCatchBlocksCount++
                        }
                    }
                }
            }
        }, 0)

        assertTrue(
            tryCatchBlocksCount >= 1,
            "PoseStack.withPose must emit a real JVM finally exception table entry (got $tryCatchBlocksCount)"
        )
    }

    private fun sampleHotPathWithDirectCoreLongRead(
        bus: ControlBusSpi,
        window: DirectCoreWindow<CoreFrameClockView>
    ): Long = bus.withDirectCore(window) { it.nowNano() }

    @Test
    fun `top-level inline withDirectCore emits zero primitive boxing or Function1 closure dispatch`() {
        val selfBytes = BytecodeSafetyGuardTest::class.java
            .getResourceAsStream("/dev/epiphy/BytecodeSafetyGuardTest.class")
            ?.use { it.readAllBytes() }
            ?: error("Unable to read compiled BytecodeSafetyGuardTest.class")

        var foundSampleMethod = false
        var sawPrimitiveNowNano = false
        val boxingOrClosureCalls = ArrayList<String>()

        ClassReader(selfBytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                exceptions: Array<out String>?
            ): MethodVisitor? {
                if (name != "sampleHotPathWithDirectCoreLongRead") return null
                foundSampleMethod = true
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitMethodInsn(
                        opcode: Int,
                        owner: String?,
                        mName: String?,
                        mDesc: String?,
                        isInterface: Boolean
                    ) {
                        if (owner == "dev/epiphy/api/bus/CoreFrameClockView" && mName == "nowNano" && mDesc == "()J") {
                            sawPrimitiveNowNano = true
                        }
                        if (owner == "java/lang/Long" && (mName == "valueOf" || mName == "longValue")) {
                            boxingOrClosureCalls.add("$owner.$mName$mDesc")
                        }
                        if (owner != null && owner.startsWith("kotlin/jvm/functions/Function")) {
                            boxingOrClosureCalls.add("$owner.$mName$mDesc")
                        }
                    }
                }
            }
        }, 0)

        assertTrue(foundSampleMethod, "Expected sampleHotPathWithDirectCoreLongRead in compiled test class")
        assertTrue(sawPrimitiveNowNano, "Expected direct unboxed invocation of CoreFrameClockView.nowNano()J")
        assertTrue(
            boxingOrClosureCalls.isEmpty(),
            "withDirectCore hot path regressed to Object boxing or Function1 dispatch: $boxingOrClosureCalls"
        )
    }

    @Test
    fun `core production classes enforce strict reflection allowlist and zero setAccessible or dynamic Proxy`() {
        val allowedClassForNameProbes = setOf(
            "dev/epiphy/core/kernel/EomOptionalIntegration.class",
            "dev/epiphy/mixin/EpiphyMixinPlugin.class",
            "dev/epiphy/client/config/CoreEomPanelContributors.class"
        )
        val rawDirs = System.getProperty("epiphy.mainClassesDirs").orEmpty()
        val roots = ArrayList(rawDirs.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) })
        File("build/classes/kotlin/compat").takeIf { it.isDirectory }?.let { roots.add(it.toPath()) }
        val violations = ArrayList<String>()
        var scannedClasses = 0

        for (root in roots) {
            if (!Files.isDirectory(root)) continue
            Files.walk(root).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }.forEach { clsFile ->
                    val rel = root.relativize(clsFile).toString().replace('\\', '/')
                    if (!rel.startsWith("dev/epiphy/")) return@forEach
                    scannedClasses++
                    ClassReader(Files.readAllBytes(clsFile)).accept(object : ClassVisitor(Opcodes.ASM9) {
                        override fun visitMethod(
                            access: Int,
                            name: String?,
                            descriptor: String?,
                            signature: String?,
                            exceptions: Array<out String>?
                        ): MethodVisitor {
                            return object : MethodVisitor(Opcodes.ASM9) {
                                override fun visitMethodInsn(
                                    opcode: Int,
                                    owner: String?,
                                    mName: String?,
                                    mDesc: String?,
                                    isInterface: Boolean
                                ) {
                                    if (owner == null || mName == null) return
                                    if (owner == "java/lang/reflect/AccessibleObject" || mName == "setAccessible") {
                                        violations.add("$rel::$name -> forbidden $owner.$mName$mDesc")
                                    }
                                    if (owner == "java/lang/reflect/Proxy") {
                                        violations.add("$rel::$name -> forbidden $owner.$mName$mDesc")
                                    }
                                    if (owner.startsWith("java/lang/reflect/") || owner.startsWith("java/lang/invoke/MethodHandles")) {
                                        violations.add("$rel::$name -> unapproved reflection/MethodHandles $owner.$mName$mDesc")
                                    }
                                    if (owner == "java/lang/Class" && mName in setOf(
                                            "forName", "getMethod", "getDeclaredMethod",
                                            "getField", "getDeclaredField", "getDeclaredMethods", "getDeclaredFields"
                                        )
                                    ) {
                                        if (mName == "forName" && rel in allowedClassForNameProbes) return
                                        violations.add("$rel::$name -> unapproved Class.$mName$mDesc")
                                    }
                                }
                            }
                        }
                    }, 0)
                }
            }
        }

        assertTrue(scannedClasses >= 20, "Reflection allowlist guard must scan >= 20 core classes (got $scannedClasses)")
        assertTrue(
            violations.isEmpty(),
            "Charter §1.3 reflection boundary violations in epiphy-core:\n  - " + violations.joinToString("\n  - ")
        )
    }

    @Test
    fun `core hot-path methods emit zero reflection, ResourceLocation parsing, StringBuilder or primitive boxing`() {
        val hotMethods = listOf(
            Triple("dev/epiphy/core/world/BlockChangeHook.class", "onServerBlockChanged", null),
            Triple(
                "dev/epiphy/core/world/NativeSectionScanner.class",
                "scanSection",
                "(Lnet/minecraft/world/level/chunk/LevelChunkSection;IIILdev/epiphy/core/world/NativeSectionScanner\$CompiledTargetSet;)Ljava/util/List;"
            )
        )
        for ((clsRel, targetMethod, exactDesc) in hotMethods) {
            val bytes = Files.readAllBytes(findMainClassFile(clsRel))
            var matched = false
            val badCalls = ArrayList<String>()
            ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(
                    access: Int,
                    name: String?,
                    descriptor: String?,
                    signature: String?,
                    exceptions: Array<out String>?
                ): MethodVisitor? {
                    if (name != targetMethod) return null
                    if (exactDesc != null && descriptor != exactDesc) return null
                    matched = true
                    return object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitMethodInsn(
                            opcode: Int,
                            owner: String?,
                            mName: String?,
                            mDesc: String?,
                            isInterface: Boolean
                        ) {
                            if (owner == null || mName == null) return
                            if (owner.startsWith("java/lang/reflect/") ||
                                owner == "java/lang/StringBuilder" ||
                                (owner == "net/minecraft/resources/ResourceLocation" && mName == "tryParse") ||
                                ((owner == "java/lang/Integer" || owner == "java/lang/Long" || owner == "java/lang/Boolean") && mName == "valueOf")
                            ) {
                                badCalls.add("$owner.$mName$mDesc")
                            }
                        }

                        override fun visitInvokeDynamicInsn(
                            name: String?,
                            descriptor: String?,
                            bootstrapMethodHandle: org.objectweb.asm.Handle?,
                            vararg bootstrapMethodArguments: Any?
                        ) {
                            if (bootstrapMethodHandle?.owner == "java/lang/invoke/StringConcatFactory") {
                                badCalls.add("invokedynamic StringConcatFactory.$name$descriptor")
                            }
                        }
                    }
                }
            }, 0)
            assertTrue(matched, "Expected hot-path method $clsRel::$targetMethod${exactDesc ?: ""}")
            assertTrue(
                badCalls.isEmpty(),
                "Hot-path performance regression in $clsRel::$targetMethod: $badCalls"
            )
        }
    }

    @Test
    fun `C2S handlers discovered from registerC2SHandler bytecode enforce permission gating and off-tick IO`() {
        val svcClass = findMainClassFile("dev/epiphy/core/network/EpiphyAssetDistributionService.class")
        val cn = org.objectweb.asm.tree.ClassNode(Opcodes.ASM9)
        ClassReader(Files.readAllBytes(svcClass)).accept(cn, 0)

        // 1. Discover every handler target passed to EpiphyNetwork.registerC2SHandler(...) via bytecode (no hardcoded handler method names)
        val registeredLambdas = ArrayList<Pair<String, String>>()
        for (mn in cn.methods) {
            var lastSubchannelField: String? = null
            var lastLambdaMethod: String? = null
            for (insn in mn.instructions) {
                if (insn is org.objectweb.asm.tree.FieldInsnNode && insn.opcode == Opcodes.GETSTATIC) {
                    lastSubchannelField = insn.name
                } else if (insn is org.objectweb.asm.tree.InvokeDynamicInsnNode) {
                    val handle = insn.bsmArgs.filterIsInstance<org.objectweb.asm.Handle>().firstOrNull {
                        it.owner == cn.name
                    }
                    if (handle != null) {
                        lastLambdaMethod = handle.name + handle.desc
                    }
                } else if (insn is org.objectweb.asm.tree.MethodInsnNode &&
                    insn.owner == "dev/epiphy/core/network/EpiphyNetwork" &&
                    insn.name == "registerC2SHandler"
                ) {
                    val target = lastLambdaMethod
                    assertTrue(
                        target != null,
                        "registerC2SHandler call in ${cn.name}.${mn.name} did not resolve to a bytecode handler target"
                    )
                    registeredLambdas.add((lastSubchannelField ?: "unknown") to target!!)
                    lastLambdaMethod = null
                }
            }
        }
        assertTrue(registeredLambdas.size >= 3, "Expected at least 3 C2S handlers in EpiphyAssetDistributionService, found $registeredLambdas")

        val methodsByKey = cn.methods.associateBy { it.name + it.desc }
        val syncBlockingMethods = setOf("listSharedAssets", "offerAssetToPlayer")
        val violations = ArrayList<String>()

        for ((channel, lambdaKey) in registeredLambdas) {
            if (!channel.contains("CATALOG") && !channel.contains("AUDITION")) continue
            val directSyncCalls = HashSet<String>()
            val visited = HashSet<String>()
            val queue = ArrayDeque<String>()
            queue.add(lambdaKey)
            var foundAuthCheck = false

            while (queue.isNotEmpty()) {
                val curKey = queue.removeFirst()
                if (!visited.add(curKey)) continue
                val mn = methodsByKey[curKey] ?: continue
                for (insn in mn.instructions) {
                    if (insn is org.objectweb.asm.tree.MethodInsnNode) {
                        if (insn.name in setOf("canPlayerRequestSharedCatalog", "hasPermissions")) {
                            foundAuthCheck = true
                        }
                        if (insn.owner == cn.name && insn.name in syncBlockingMethods) {
                            directSyncCalls.add("${mn.name} -> ${insn.name}")
                        }
                        // Follow synchronous same-class helper calls (do NOT cross into async Executor.execute lambdas)
                        if (insn.owner == cn.name && !insn.name.startsWith("lambda$")) {
                            queue.add(insn.name + insn.desc)
                        }
                    }
                }
            }
            if (!foundAuthCheck) {
                violations.add("C2S handler for $channel ($lambdaKey) performs no server permission check")
            }
            if (directSyncCalls.isNotEmpty()) {
                violations.add("C2S handler for $channel ($lambdaKey) invokes blocking disk/hash IO synchronously on tick thread: $directSyncCalls")
            }
        }

        assertTrue(
            violations.isEmpty(),
            "Bytecode C2S handler contract violations:\n" + violations.joinToString("\n")
        )
    }

    @Test
    fun `fatal JVM Error propagation guard catches unfiltered Throwable swallowers across core runtime bytecode`() {
        // 1. Red + Control self-check on synthetic bytecode before scanning production classes
        val redViolations = findUnfilteredFatalErrorSwallowers(SyntheticSwallowingSample::class.java.name.replace('.', '/') + ".class")
        assertTrue(
            redViolations.isNotEmpty(),
            "Red self-check failed: unfiltered catch(Throwable) swallower was not detected"
        )
        for (method in listOf("bad", "partial", "observed", "different", "conditional")) {
            assertTrue(redViolations.any { ".$method(" in it }, "Missed fatal propagation defect in $method")
        }
        val controlViolations = findUnfilteredFatalErrorSwallowers(SyntheticSafeSample::class.java.name.replace('.', '/') + ".class")
        assertTrue(
            controlViolations.isEmpty(),
            "Control self-check failed: safe Exception-only / rethrowIfFatalJvmError handler was falsely flagged: $controlViolations"
        )

        // 2. Scan critical runtime packages in epiphy-core production bytecode
        val criticalPrefixes = listOf(
            "dev/epiphy/core/network/",
            "dev/epiphy/core/storage/",
            "dev/epiphy/bus/",
            "dev/epiphy/core/v7/",
            "dev/epiphy/core/world/",
            "dev/epiphy/core/log/"
        )
        val violations = ArrayList<String>()
        val covered = mutableSetOf<String>()
        for (root in System.getProperty("epiphy.fatalClassesDirs").split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }) {
            if (!Files.isDirectory(root)) continue
            Files.walk(root).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f) || !f.toString().endsWith(".class")) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    covered.add(criticalPrefixes.firstOrNull { rel.startsWith(it) } ?: continue)
                    val cn = org.objectweb.asm.tree.ClassNode(Opcodes.ASM9)
                    ClassReader(Files.readAllBytes(f)).accept(cn, 0)
                    violations.addAll(inspectClassNodeForFatalSwallowers(cn))
                }
            }
        }
        assertTrue(covered.containsAll(criticalPrefixes), "No bytecode scanned for ${criticalPrefixes - covered}")
        assertTrue(
            violations.isEmpty(),
            "Critical core runtime classes contain unfiltered catch(Throwable) handlers that swallow VirtualMachineError/LinkageError:\n" +
                violations.joinToString("\n")
        )
    }

    private fun findUnfilteredFatalErrorSwallowers(classResPath: String): List<String> {
        val bytes = BytecodeSafetyGuardTest::class.java.classLoader.getResourceAsStream(classResPath)?.use { it.readBytes() }
            ?: error("Missing test class resource: $classResPath")
        val cn = org.objectweb.asm.tree.ClassNode(Opcodes.ASM9)
        ClassReader(bytes).accept(cn, 0)
        return inspectClassNodeForFatalSwallowers(cn)
    }

    private fun inspectClassNodeForFatalSwallowers(cn: org.objectweb.asm.tree.ClassNode): List<String> {
        val violations = ArrayList<String>()
        for (mn in cn.methods) {
            for (handler in mn.tryCatchBlocks) {
                val caught = handler.type ?: continue // compiler-generated finally
                // Kotlin enum switch tables tolerate missing enum constants across binary versions.
                if (caught == "java/lang/NoSuchFieldError" && mn.name == "<clinit>" &&
                    cn.access and Opcodes.ACC_SYNTHETIC != 0 && cn.name.endsWith("\$WhenMappings")) continue
                for (fatal in listOf(VirtualMachineError::class.java, LinkageError::class.java)) {
                    val type = Class.forName(caught.replace('/', '.'), false, javaClass.classLoader)
                    if (!type.isAssignableFrom(fatal) && !fatal.isAssignableFrom(type)) continue
                    if (!propagates(handler.handler, if (fatal.isAssignableFrom(type)) type else fatal)) {
                        violations.add("${cn.name}.${mn.name}${mn.desc} cannot prove propagation of ${fatal.simpleName}")
                    }
                }
            }
        }
        return violations
    }

    // Prove the fatal prefix only. Once the fatal path throws, recovery code is unrestricted.
    // Unknown operations or a cycle before the rethrow require an explicit early fatal check.
    private fun propagates(start: LabelNode, fatal: Class<*>): Boolean {
        var pc: AbstractInsnNode? = start
        val seen = mutableSetOf<AbstractInsnNode>()
        val aliases = mutableSetOf<Int>()
        val original = Any()
        val stack = mutableListOf(original)
        while (pc != null && seen.add(pc)) {
            val insn = pc
            pc = insn.next
            when (insn.opcode) {
                -1, Opcodes.NOP -> Unit
                Opcodes.ASTORE -> {
                    if (stack.removeLastOrNull() !== original) return false
                    aliases.add((insn as VarInsnNode).`var`)
                }
                Opcodes.ALOAD -> {
                    if ((insn as VarInsnNode).`var` !in aliases) return false
                    stack.add(original)
                }
                Opcodes.DUP -> stack.add(stack.lastOrNull() ?: return false)
                Opcodes.INSTANCEOF -> {
                    if (stack.removeLastOrNull() !== original) return false
                    val tested = Class.forName((insn as TypeInsnNode).desc.replace('/', '.'), false, javaClass.classLoader)
                    if (!tested.isAssignableFrom(fatal) && fatal.isAssignableFrom(tested)) return false
                    stack.add(tested.isAssignableFrom(fatal))
                }
                Opcodes.IFEQ, Opcodes.IFNE -> {
                    val flag = stack.removeLastOrNull() as? Boolean ?: return false
                    if (flag == (insn.opcode == Opcodes.IFNE)) pc = (insn as JumpInsnNode).label
                }
                Opcodes.GOTO -> pc = (insn as JumpInsnNode).label
                Opcodes.ATHROW -> return stack.lastOrNull() === original
                else -> return false
            }
        }
        return false
    }

    @Test
    fun `shared concurrent collections forbid clear-then-repopulate empty windows`() {
        // 1. Red + Control self-check on synthetic bytecode
        val redViolations = findConcurrentClearRepopulateViolations(
            SyntheticClearRepopulateBad::class.java.name.replace('.', '/') + ".class"
        )
        assertTrue(
            redViolations.any { ".repopulateMap(" in it } && redViolations.any { ".repopulateList(" in it },
            "Red self-check failed: clear-then-repopulate on shared concurrent field was not detected: $redViolations"
        )
        for (method in listOf("throughInterface", "localAlias", "computed", "viaHelper")) {
            assertTrue(redViolations.any { ".$method(" in it }, "Missed $method: $redViolations")
        }
        val controlViolations = findConcurrentClearRepopulateViolations(
            SyntheticImmutableSwapGood::class.java.name.replace('.', '/') + ".class"
        )
        assertTrue(
            controlViolations.isEmpty(),
            "Control self-check failed: immutable snapshot swap / local collection was falsely flagged: $controlViolations"
        )

        // 2. Scan production bytecode across core/bus/object-model
        val root = GuardTestSupport.locateRepoRoot()
        val prodClassDirs = listOf(
            root.resolve("epiphy-object-model/build/classes/java/main"),
            root.resolve("epiphy-core/build/classes/kotlin/main"),
            root.resolve("epiphy-core/build/classes/java/main"),
            root.resolve("epiphy-bus/build/classes/kotlin/main")
        )
        val violations = ArrayList<String>()
        for (dir in prodClassDirs) {
            assertTrue(Files.isDirectory(dir), "Missing production output: $dir")
            var scanned = 0
            Files.walk(dir).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f) || !f.toString().endsWith(".class")) continue
                    scanned++
                    val cn = org.objectweb.asm.tree.ClassNode(Opcodes.ASM9)
                    ClassReader(Files.readAllBytes(f)).accept(cn, 0)
                    violations.addAll(inspectClassForConcurrentClearRepopulate(cn))
                }
            }
            assertTrue(scanned > 0, "Empty production output: $dir")
        }
        assertTrue(
            violations.isEmpty(),
            "Shared concurrent collection clear()-then-repopulate empty window detected:\n" + violations.joinToString("\n")
        )
    }

    @Test
    fun `CoreKernelBridge write facets never degrade to hollow no-op stubs`() {
        // 1. Red + Control self-check
        assertTrue(
            isMethodHollowNoOp(SyntheticHollowWriteFacet::class.java.name.replace('.', '/') + ".class", "recordSampleNanos"),
            "Red self-check failed: hollow no-op write facet method was not detected"
        )
        assertFalse(
            isMethodHollowNoOp(SyntheticActiveWriteFacet::class.java.name.replace('.', '/') + ".class", "recordSampleNanos"),
            "Control self-check failed: active write facet method was falsely flagged as hollow"
        )

        assertTrue(isMethodHollowNoOp(
            SyntheticDiscardedWrite::class.java.name.replace('.', '/') + ".class", "recordSampleNanos"
        ), "Discarded arithmetic cannot count as a write")

        // 2. Verify real CoreKernelBridge CoreTelemetryWriteView implementation class in production bytecode
        val root = GuardTestSupport.locateRepoRoot()
        val kernelDir = root.resolve("epiphy-core/build/classes/kotlin/main/dev/epiphy/core/kernel")
        assertTrue(Files.isDirectory(kernelDir), "Missing compiled epiphy-core kernel classes dir: $kernelDir")
        var checkedImpls = 0
        val hollowViolations = ArrayList<String>()
        Files.list(kernelDir).use { stream ->
            for (f in stream) {
                if (!Files.isRegularFile(f) || !f.fileName.toString().startsWith("CoreKernelBridge$") || !f.toString().endsWith(".class")) {
                    continue
                }
                val cn = org.objectweb.asm.tree.ClassNode(Opcodes.ASM9)
                ClassReader(Files.readAllBytes(f)).accept(cn, 0)
                if ("dev/epiphy/api/bus/CoreTelemetryWriteView" in cn.interfaces) {
                    checkedImpls++
                    val method = cn.methods.firstOrNull { it.name == "recordSampleNanos" && it.desc == "(Ljava/lang/String;J)V" }
                    if (method == null || isMethodNodeHollowNoOp(method)) {
                        hollowViolations.add("${cn.name}.recordSampleNanos is missing or degraded to a hollow no-op stub")
                    }
                }
            }
        }
        assertTrue(checkedImpls >= 1, "Expected at least 1 CoreTelemetryWriteView implementation inside CoreKernelBridge")
        assertTrue(hollowViolations.isEmpty(), "Hollow CoreKernelBridge write facet detected:\n" + hollowViolations.joinToString("\n"))
    }

    private fun findConcurrentClearRepopulateViolations(classResPath: String): List<String> {
        val bytes = BytecodeSafetyGuardTest::class.java.classLoader.getResourceAsStream(classResPath)?.use { it.readBytes() }
            ?: error("Missing test class resource: $classResPath")
        val cn = org.objectweb.asm.tree.ClassNode(Opcodes.ASM9)
        ClassReader(bytes).accept(cn, 0)
        return inspectClassForConcurrentClearRepopulate(cn)
    }

    private fun inspectClassForConcurrentClearRepopulate(cn: org.objectweb.asm.tree.ClassNode): List<String> {
        return ConcurrentMutationGuard.inspect(cn)
    }

    private fun isMethodHollowNoOp(classResPath: String, methodName: String): Boolean {
        val bytes = BytecodeSafetyGuardTest::class.java.classLoader.getResourceAsStream(classResPath)?.use { it.readBytes() }
            ?: error("Missing test class resource: $classResPath")
        val cn = org.objectweb.asm.tree.ClassNode(Opcodes.ASM9)
        ClassReader(bytes).accept(cn, 0)
        val mn = cn.methods.firstOrNull { it.name == methodName } ?: error("Missing method $methodName in $classResPath")
        return isMethodNodeHollowNoOp(mn)
    }

    private fun isMethodNodeHollowNoOp(mn: org.objectweb.asm.tree.MethodNode): Boolean {
        // Cheap negative filter only. Consumer tests establish channel, units and reset behaviour.
        return mn.instructions.none { insn ->
            when (insn.opcode) {
                Opcodes.PUTSTATIC, Opcodes.PUTFIELD, in Opcodes.IASTORE..Opcodes.SASTORE -> true
                else -> insn is org.objectweb.asm.tree.MethodInsnNode && insn.owner != "kotlin/jvm/internal/Intrinsics" &&
                    insn.owner != "java/lang/Math" && insn.owner != "java/lang/StrictMath" &&
                    !(insn.owner == "java/lang/String" && insn.name == "length") &&
                    !insn.owner.startsWith("org/slf4j/") && insn.owner != "java/io/PrintStream"
            }
        }
    }

    private class SyntheticDiscardedWrite {
        fun recordSampleNanos(channelId: String, durationNanos: Long) {
            Math.abs(durationNanos + channelId.length)
        }
    }

    @Suppress("unused")
    private class SyntheticClearRepopulateBad {
        private val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        private val list = java.util.concurrent.CopyOnWriteArrayList<String>()

        private val asMap: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()
        fun throughInterface(src: Map<String, String>) { asMap.clear(); asMap.putAll(src) }
        fun localAlias(src: Map<String, String>) { val ref = map; ref.clear(); ref.putAll(src) }
        fun computed(src: Map<String, String>) { map.clear(); map.putAll(src.toMap()) }
        private fun refill(src: Map<String, String>) { map.putAll(src) }
        fun viaHelper(src: Map<String, String>) { map.clear(); refill(src) }

        fun repopulateMap(src: Map<String, String>) {
            map.clear()
            map.putAll(src)
        }

        fun repopulateList(items: List<String>) {
            list.clear()
            list.addAll(items)
        }
    }

    @Suppress("unused")
    private class SyntheticImmutableSwapGood {
        private val shared = java.util.concurrent.ConcurrentHashMap<String, String>()
        fun exclusive(clear: Boolean, src: Map<String, String>) {
            if (clear) shared.clear() else shared.putAll(src)
        }
        fun otherReceiver(local: MutableMap<String, String>, src: Map<String, String>) {
            shared.clear()
            local.putAll(src)
        }
        fun anotherInstance(other: SyntheticImmutableSwapGood, src: Map<String, String>) {
            shared.clear()
            other.shared.putAll(src)
        }

        @Volatile
        private var snapshot: Map<String, String> = emptyMap()

        fun replaceSnapshot(src: Map<String, String>) {
            val copy = LinkedHashMap<String, String>(src)
            snapshot = java.util.Collections.unmodifiableMap(copy)
        }

        fun localClearAndFill(src: Map<String, String>): Map<String, String> {
            val local = LinkedHashMap<String, String>()
            local.clear()
            local.putAll(src)
            return local
        }
    }

    @Suppress("unused")
    private class SyntheticHollowWriteFacet : dev.epiphy.api.bus.CoreTelemetryWriteView {
        override fun recordSampleNanos(channelId: String, durationNanos: Long) {
            // hollow no-op
        }
    }

    @Suppress("unused")
    private class SyntheticActiveWriteFacet : dev.epiphy.api.bus.CoreTelemetryWriteView {
        private var last: Long = 0L
        override fun recordSampleNanos(channelId: String, durationNanos: Long) {
            last = durationNanos
        }
    }

    @Suppress("unused")
    private class SyntheticSwallowingSample {
        fun partial(): Int = try { 1 } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            0
        }
        fun observed(): Boolean = try { false } catch (t: Throwable) { t is Error }
        fun different(): Int = try { 1 } catch (t: Throwable) { throw IllegalStateException(t) }
        fun conditional(flag: Boolean): Int = try { 1 } catch (t: Throwable) {
            if (flag) throw t
            0
        }
        fun bad(): Int = try {
            42
        } catch (_: Throwable) {
            0
        }
    }

    @Suppress("unused")
    private class SyntheticSafeSample {
        fun unconditional(): Int = try { 42 } catch (t: Throwable) { throw t }
        fun safeExceptionOnly(): Int = try {
            42
        } catch (_: Exception) {
            0
        }

        fun safeWithFatalFilter(): Int = try {
            42
        } catch (t: Throwable) {
            if (t is VirtualMachineError || t is LinkageError) throw t
            0
        }
    }
}
