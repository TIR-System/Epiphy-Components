// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.FileObject
import javax.tools.ForwardingJavaFileManager
import javax.tools.JavaFileObject
import javax.tools.SimpleJavaFileObject
import javax.tools.StandardJavaFileManager
import javax.tools.ToolProvider

/**
 * 基于编译产物（`.class` / ASM）的 Java + Kotlin 统一公开 `/api/` ABI 契约快照验证器。
 *
 * 相比纯源码 AST/词法层，编译产物层具备完整类型解析、泛型擦除后真实 JVM 描述符、
 * 隐式构造器、Record 规范构造器顺序、接口 default/abstract 位与字段 ACC_FINAL 可写性。
 */
class PublicApiBytecodeContractTest {

    data class AbiDiff(
        val added: Set<String>,
        val removed: Set<String>,
        val changed: Set<String>
    ) {
        val isBreaking: Boolean get() = removed.isNotEmpty() || changed.isNotEmpty()
    }

    object BytecodePublicApiSnapshot {
        fun extractFromClassBytes(classBytesList: List<ByteArray>): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (bytes in classBytesList) {
                val cn = ClassNode(Opcodes.ASM9)
                ClassReader(bytes).accept(cn, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
                if ((cn.access and Opcodes.ACC_PUBLIC) == 0 || (cn.access and Opcodes.ACC_SYNTHETIC) != 0) {
                    continue
                }
                val isInterface = (cn.access and Opcodes.ACC_INTERFACE) != 0
                val isEnum = (cn.access and Opcodes.ACC_ENUM) != 0
                val isRecord = (cn.access and Opcodes.ACC_RECORD) != 0 || cn.superName == "java/lang/Record"
                val kind = when {
                    isInterface -> "INTERFACE"
                    isEnum -> "ENUM"
                    isRecord -> "RECORD"
                    else -> "CLASS"
                }
                val typeFlags = buildList {
                    add(kind)
                    if ((cn.access and Opcodes.ACC_ABSTRACT) != 0 && !isInterface) add("abstract")
                    if ((cn.access and Opcodes.ACC_FINAL) != 0 && !isEnum && !isRecord) add("final")
                    if (cn.superName != null) add("ext:${cn.superName}")
                    if (!cn.interfaces.isNullOrEmpty()) add("impl:${cn.interfaces.sorted().joinToString(",")}")
                    if (isRecord && !cn.recordComponents.isNullOrEmpty()) {
                        add("components:${cn.recordComponents.joinToString(",") { "${it.name}:${it.descriptor}" }}")
                    }
                }
                out["type:${cn.name}"] = typeFlags.joinToString("|")

                for (fn in cn.fields) {
                    if ((fn.access and Opcodes.ACC_SYNTHETIC) != 0) continue
                    val isPublic = (fn.access and Opcodes.ACC_PUBLIC) != 0
                    val isProtectedInheritable = (fn.access and Opcodes.ACC_PROTECTED) != 0 && (cn.access and Opcodes.ACC_FINAL) == 0
                    if (!isPublic && !isProtectedInheritable) continue
                    if ((fn.access and Opcodes.ACC_ENUM) != 0) {
                        out["enum-const:${cn.name}.${fn.name}"] = "ENUM_CONST"
                    } else {
                        val vis = if (isPublic) "public" else "protected"
                        val scope = if ((fn.access and Opcodes.ACC_STATIC) != 0) "static" else "instance"
                        val mut = if ((fn.access and Opcodes.ACC_FINAL) != 0) "readonly" else "mutable"
                        out["field:${cn.name}.${fn.name}"] = "$vis|$scope|$mut|${fn.desc}"
                    }
                }

                for (mn in cn.methods) {
                    if ((mn.access and Opcodes.ACC_SYNTHETIC) != 0 && (mn.access and Opcodes.ACC_BRIDGE) == 0 &&
                        mn.name != "<init>" && !mn.name.endsWith("\$default")) continue
                    if (mn.name == "<clinit>") continue
                    val isPublic = (mn.access and Opcodes.ACC_PUBLIC) != 0
                    val isProtectedInheritable = (mn.access and Opcodes.ACC_PROTECTED) != 0 && (cn.access and Opcodes.ACC_FINAL) == 0
                    if (!isPublic && !isProtectedInheritable) continue
                    if (isEnum && (mn.name == "values" || mn.name == "valueOf")) continue

                    val vis = if (isPublic) "public" else "protected"
                    if (mn.name == "<init>") {
                        val effectiveVis = if ((cn.access and Opcodes.ACC_ABSTRACT) != 0) "protected" else vis
                        out["ctor:${cn.name}${mn.desc}"] = "$effectiveVis-ctor"
                    } else {
                        val scope = if ((mn.access and Opcodes.ACC_STATIC) != 0) "static" else "instance"
                        val impl = when {
                            (mn.access and Opcodes.ACC_ABSTRACT) != 0 -> "abstract"
                            isInterface && (mn.access and Opcodes.ACC_STATIC) == 0 -> "default"
                            (mn.access and Opcodes.ACC_FINAL) != 0 -> "final"
                            else -> "concrete"
                        }
                        val exc = if (mn.exceptions.isNullOrEmpty()) "" else "|throws:${mn.exceptions.sorted().joinToString(",")}"
                        out["method:${cn.name}.${mn.name}${mn.desc}"] = "$vis|$scope|$impl$exc"
                    }
                }
            }
            return out
        }

        fun diff(base: Map<String, String>, next: Map<String, String>): AbiDiff {
            val added = LinkedHashSet<String>()
            val removed = LinkedHashSet<String>()
            val changed = LinkedHashSet<String>()
            for ((k, v) in next) {
                val old = base[k]
                if (old == null) added.add(k)
                else if (old != v) changed.add("$k [$old -> $v]")
            }
            for (k in base.keys) {
                if (k !in next) removed.add(k)
            }
            return AbiDiff(added, removed, changed)
        }
    }

    private fun compileJavaInMemory(sources: Map<String, String>): List<ByteArray> {
        val compiler = ToolProvider.getSystemJavaCompiler() ?: error("JDK JavaCompiler required")
        val stdFm: StandardJavaFileManager = compiler.getStandardFileManager(null, null, null)
        val outputs = LinkedHashMap<String, ByteArrayOutputStream>()
        val memFm = object : ForwardingJavaFileManager<StandardJavaFileManager>(stdFm) {
            override fun getJavaFileForOutput(
                location: javax.tools.JavaFileManager.Location,
                className: String,
                kind: JavaFileObject.Kind,
                sibling: FileObject?
            ): JavaFileObject {
                val baos = ByteArrayOutputStream()
                outputs[className] = baos
                return object : SimpleJavaFileObject(
                    URI.create("mem:///${className.replace('.', '/')}${kind.extension}"),
                    kind
                ) {
                    override fun openOutputStream() = baos
                }
            }
        }
        val units = sources.map { (name, code) ->
            object : SimpleJavaFileObject(URI.create("string:///${name.replace('.', '/')}.java"), JavaFileObject.Kind.SOURCE) {
                override fun getCharContent(ignoreEncodingErrors: Boolean): CharSequence = code
            }
        }
        val ok = compiler.getTask(null, memFm, null, listOf("-proc:none"), null, units).call()
        assertTrue(ok, "In-memory javac compilation failed for ${sources.keys}")
        return outputs.values.map { it.toByteArray() }
    }

    @Test
    fun `bytecode public API snapshot detects all semantic and consumer-operation breaking changes with clean controls`() {
        // 1. java.util.Date -> java.sql.Date return type change (full JVM descriptor resolution)
        val dateV1 = BytecodePublicApiSnapshot.extractFromClassBytes(
            compileJavaInMemory(mapOf("demo.api.ClockApi" to "package demo.api; import java.util.Date; public interface ClockApi { Date now(); default int ver() { return 1; } }"))
        )
        val dateV2 = BytecodePublicApiSnapshot.extractFromClassBytes(
            compileJavaInMemory(mapOf("demo.api.ClockApi" to "package demo.api; import java.sql.Date; public interface ClockApi { Date now(); default int ver() { return 1; } }"))
        )
        val dateDiff = BytecodePublicApiSnapshot.diff(dateV1, dateV2)
        assertTrue(dateDiff.isBreaking, "Expected Date package change to be detected as breaking ABI diff: $dateDiff")

        // 2. Interface default -> abstract method change
        val abstractVer = BytecodePublicApiSnapshot.extractFromClassBytes(
            compileJavaInMemory(mapOf("demo.api.ClockApi" to "package demo.api; import java.util.Date; public interface ClockApi { Date now(); int ver(); }"))
        )
        val defaultDiff = BytecodePublicApiSnapshot.diff(dateV1, abstractVer)
        assertTrue(defaultDiff.changed.any { it.contains("ver()I") && it.contains("default -> ") && it.contains("abstract") },
            "Expected default -> abstract change to be detected: $defaultDiff")

        // 3. Record component swap (int x, long y) -> (long y, int x)
        val recV1 = BytecodePublicApiSnapshot.extractFromClassBytes(
            compileJavaInMemory(mapOf("demo.api.PairRec" to "package demo.api; public record PairRec(int x, long y) {}"))
        )
        val recV2 = BytecodePublicApiSnapshot.extractFromClassBytes(
            compileJavaInMemory(mapOf("demo.api.PairRec" to "package demo.api; public record PairRec(long y, int x) {}"))
        )
        val recDiff = BytecodePublicApiSnapshot.diff(recV1, recV2)
        assertTrue(recDiff.isBreaking && recDiff.removed.any { it.contains("PairRec(IJ)V") },
            "Expected record component reorder to break canonical constructor descriptor: $recDiff")

        // 4. Implicit default constructor removed by private ctor (Red) vs explicit equivalent public no-arg ctor (Control)
        val shapeImplicit = BytecodePublicApiSnapshot.extractFromClassBytes(
            compileJavaInMemory(mapOf("demo.api.Shape" to "package demo.api; public class Shape { public int size; }"))
        )
        val shapePrivateCtor = BytecodePublicApiSnapshot.extractFromClassBytes(
            compileJavaInMemory(mapOf("demo.api.Shape" to "package demo.api; public class Shape { public int size; private Shape() {} }"))
        )
        val shapeExplicitPublicCtor = BytecodePublicApiSnapshot.extractFromClassBytes(
            compileJavaInMemory(mapOf("demo.api.Shape" to "package demo.api; public class Shape { public int size; public Shape() {} }"))
        )
        val shapeFinalField = BytecodePublicApiSnapshot.extractFromClassBytes(
            compileJavaInMemory(mapOf("demo.api.Shape" to "package demo.api; public class Shape { public final int size = 0; }"))
        )
        assertTrue(BytecodePublicApiSnapshot.diff(shapeImplicit, shapePrivateCtor).removed.contains("ctor:demo/api/Shape()V"),
            "Expected loss of implicit public constructor to be detected")
        assertFalse(BytecodePublicApiSnapshot.diff(shapeImplicit, shapeExplicitPublicCtor).isBreaking,
            "Control failed: equivalent explicit public no-arg constructor must not be flagged as breaking")
        assertTrue(BytecodePublicApiSnapshot.diff(shapeImplicit, shapeFinalField).changed.any { it.contains("mutable") && it.contains("readonly") },
            "Expected public field losing writability (mutable -> final) to be detected")

        // 5. Enum constant removal & static -> instance method change
        val enumV1 = BytecodePublicApiSnapshot.extractFromClassBytes(
            compileJavaInMemory(mapOf("demo.api.Mode" to "package demo.api; public enum Mode { FAST, LEGACY; public static int rank() { return 1; } }"))
        )
        val enumV2 = BytecodePublicApiSnapshot.extractFromClassBytes(
            compileJavaInMemory(mapOf("demo.api.Mode" to "package demo.api; public enum Mode { FAST; public int rank() { return 1; } }"))
        )
        val enumDiff = BytecodePublicApiSnapshot.diff(enumV1, enumV2)
        assertTrue(enumDiff.removed.contains("enum-const:demo/api/Mode.LEGACY"), "Expected enum constant removal to be detected: $enumDiff")
        assertTrue(enumDiff.changed.any { it.contains("static") && it.contains("instance") }, "Expected static -> instance change to be detected: $enumDiff")

        // 6. Control: package-private class with public method produces empty public ABI snapshot
        val pkgPrivate = BytecodePublicApiSnapshot.extractFromClassBytes(
            compileJavaInMemory(mapOf("demo.api.PkgOnly" to "package demo.api; class PkgOnly { public int hidden() { return 1; } }"))
        )
        assertEquals(emptyMap<String, String>(), pkgPrivate, "Package-private class must not leak into public ABI snapshot")
    }

    @Test
    fun `compiled epiphy-api and epiphy-object-model api classes produce deterministic bytecode ABI snapshots`() {
        val repoRoot = Path.of("..").toAbsolutePath().normalize()
        val apiClassDirs = listOf(
            repoRoot.resolve("epiphy-api/build/classes/kotlin/main"),
            repoRoot.resolve("epiphy-api/build/classes/java/main"),
            repoRoot.resolve("epiphy-object-model/build/classes/java/main")
        ).filter { Files.isDirectory(it) }
        assertTrue(apiClassDirs.isNotEmpty(), "Expected compiled api class directories to exist")

        val apiBytes = ArrayList<ByteArray>()
        for (dir in apiClassDirs) {
            Files.walk(dir).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f) || !f.toString().endsWith(".class")) continue
                    val rel = dir.relativize(f).toString().replace('\\', '/')
                    if (rel.contains("/api/")) {
                        apiBytes.add(Files.readAllBytes(f))
                    }
                }
            }
        }
        val snap1 = BytecodePublicApiSnapshot.extractFromClassBytes(apiBytes)
        // Reviewed source lives outside build/. Never accept the current build automatically.
        val candidate = Path.of("build", "public-api.abi")
        val lines = snap1.toSortedMap().map { (key, value) -> "$key\t$value" }
        Files.write(candidate, lines)
        val baseline = Path.of("src/test/resources/public-api.abi")
        assertTrue(Files.isRegularFile(baseline), "Missing reviewed ABI baseline. Candidate: $candidate")
        val reviewed = Files.readAllLines(baseline)
        val expected = reviewed.associate {
            val (key, value) = it.split('\t', limit = 2)
            key to value
        }
        assertEquals(reviewed.size, expected.size, "Duplicate baseline keys")
        val changes = BytecodePublicApiSnapshot.diff(expected, snap1)
        assertEquals(AbiDiff(emptySet(), emptySet(), emptySet()), changes,
            "Review binary contract changes against $candidate before updating $baseline")
        val snap2 = BytecodePublicApiSnapshot.extractFromClassBytes(apiBytes.asReversed())
        assertTrue(snap1.size >= 50, "Expected substantial compiled public /api/ ABI surface, got ${snap1.size}")
        assertEquals(snap1, snap2, "Compiled bytecode public ABI snapshot must be deterministic")
        assertTrue(
            snap1.keys.any { it.startsWith("method:dev/epiphy/objectmodel/api/CompiledDispatchPlan.executeBoundTopology(") },
            "Expected CompiledDispatchPlan.executeBoundTopology in bytecode ABI snapshot"
        )
    }
}
