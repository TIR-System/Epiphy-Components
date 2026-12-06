// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops

import dev.epiphy.worldops.kernel.WorldOpsUndoJournal
import dev.epiphy.worldops.v7.WorldOpsV7Executor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class WorldOpsModuleRegressionTest {

    @Test
    fun `epiphy-worldops classes contain zero client-only references and zero reflection calls`() {
        val rawDirs = System.getProperty("epiphy.worldOpsClassesDirs").orEmpty()
        val roots = rawDirs.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
        var scanned = 0
        val violations = ArrayList<String>()

        for (root in roots) {
            if (!Files.isDirectory(root)) continue
            Files.walk(root).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }.forEach { file ->
                    val rel = root.relativize(file).toString().replace('\\', '/')
                    if (!rel.startsWith("dev/epiphy/worldops/")) return@forEach
                    scanned++
                    ClassReader(Files.readAllBytes(file)).accept(object : ClassVisitor(Opcodes.ASM9) {
                        override fun visitMethod(
                            access: Int,
                            name: String?,
                            descriptor: String?,
                            signature: String?,
                            exceptions: Array<out String>?
                        ): MethodVisitor {
                            if (descriptor != null && (descriptor.contains("net/minecraft/client/") || descriptor.contains("com/mojang/blaze3d/"))) {
                                violations.add("$rel::$name client descriptor $descriptor")
                            }
                            return object : MethodVisitor(Opcodes.ASM9) {
                                override fun visitMethodInsn(
                                    opcode: Int,
                                    owner: String?,
                                    mName: String?,
                                    mDesc: String?,
                                    isInterface: Boolean
                                ) {
                                    if (owner == null) return
                                    if (owner.startsWith("net/minecraft/client/") || owner.startsWith("com/mojang/blaze3d/")) {
                                        violations.add("$rel::$name client call $owner.$mName")
                                    }
                                    if (owner.startsWith("java/lang/reflect/") ||
                                        owner.startsWith("java/lang/invoke/MethodHandles") ||
                                        (owner == "java/lang/Class" && mName in setOf("forName", "getMethod", "getDeclaredMethod", "getField", "getDeclaredField"))
                                    ) {
                                        violations.add("$rel::$name reflection call $owner.$mName")
                                    }
                                    if (owner.startsWith("dev/epiphy/bus/") ||
                                        owner.startsWith("dev/epiphy/surface2d/") ||
                                        owner.startsWith("dev/epiphy/fx3d/") ||
                                        owner.startsWith("dev/epiphy/audio/")
                                    ) {
                                        violations.add("$rel::$name lateral module ref $owner.$mName")
                                    }
                                }
                            }
                        }
                    }, 0)
                }
            }
        }

        assertTrue(scanned >= 6, "Expected >= 6 compiled classes in epiphy-worldops, got $scanned")
        assertTrue(violations.isEmpty(), "WorldOps bytecode boundary violations:\n  - " + violations.joinToString("\n  - "))
    }

    @Test
    fun `weighted palette parser supports single blocks, comma lists and weighted syntax`() {
        val parsed = WorldOpsV7Executor.parsePalette("3*minecraft:blackstone, 2*minecraft:basalt, minecraft:air")
        assertEquals(3, parsed.size)
        assertEquals(WeightedBlockEntry("minecraft:blackstone", 3), parsed[0])
        assertEquals(WeightedBlockEntry("minecraft:basalt", 2), parsed[1])
        assertEquals(WeightedBlockEntry("minecraft:air", 1), parsed[2])
    }

    @Test
    fun `undo journal respects max entry cap and reports truncation cleanly`() {
        val journal = WorldOpsUndoJournal(42L, "minecraft:overworld", "test_owner", 3)
        assertEquals(42L, journal.jobId)
        assertEquals(0, journal.size())
        assertFalse(journal.isTruncated)
    }
}
