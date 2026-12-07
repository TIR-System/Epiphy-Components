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

    @Test
    fun `EpiphyClientBootstrap and EpiphyKubeJSPlugin avoid runtime java lang reflect calls`() {
        val compatDirs = File("build/classes/kotlin/compat").takeIf { it.isDirectory }
        val targets = mutableListOf(findMainClassFile("dev/epiphy/client/EpiphyClientBootstrap.class"))
        if (compatDirs != null) {
            val kjsPkgDir = compatDirs.toPath().resolve("dev/epiphy/compat/kubejs")
            if (Files.isDirectory(kjsPkgDir)) {
                Files.walk(kjsPkgDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }
                        .forEach { targets.add(it) }
                }
            }
        }

        for (clsPath in targets) {
            val reflectionCalls = ArrayList<String>()
            ClassReader(Files.readAllBytes(clsPath)).accept(object : ClassVisitor(Opcodes.ASM9) {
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
                            if (owner == "java/lang/Class" && (mName == "forName" || mName == "getField" || mName == "getDeclaredField" || mName == "getMethod" || mName == "getDeclaredMethod")) {
                                reflectionCalls.add("$owner.$mName$mDesc")
                            }
                            if (owner != null && owner.startsWith("java/lang/reflect/")) {
                                reflectionCalls.add("$owner.$mName$mDesc")
                            }
                        }
                    }
                }
            }, 0)

            assertTrue(
                reflectionCalls.isEmpty(),
                "Unexpected reflection calls found in ${clsPath.fileName}: $reflectionCalls"
            )
        }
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
        val roots = rawDirs.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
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
}
