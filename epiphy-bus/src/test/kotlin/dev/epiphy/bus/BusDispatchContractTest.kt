// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus

import dev.epiphy.api.v7.V7Capability
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.objectweb.asm.*
import java.io.File

/** Trace executable call sites across helpers. Governance may filter submitted steps and forward them. */
class BusDispatchContractTest {
    private data class Call(val owner: String, val name: String, val desc: String = "")
    private val governed = "dev/epiphy/bus/GovernedControlBus"
    private val api = "dev/epiphy/api/v7/"
    private val featurePackages = V7Capability.values().map { it.ownerModId }
        .filter { it.startsWith("epiphy_") }
        .map { "dev/epiphy/" + it.removePrefix("epiphy_") + "/" }.toSet()
    private val forwarding = mapOf(
        "triggerRuntimeSteps" to setOf("triggerV7Runtime"),
        "loadBatch" to setOf("submitV7Batch", "upsertV7Batch", "reloadV7All"),
        "upsertBatch" to setOf("submitV7Batch", "upsertV7Batch", "reloadV7All"),
        "reloadAll" to setOf("submitV7Batch", "upsertV7Batch", "reloadV7All")
    )

    private fun violations(calls: List<Pair<Call, Call>>, internal: Set<Call>): List<String> {
        val callers = calls.groupBy({ it.second }, { it.first })
        val problems = mutableListOf<String>()
        for ((from, target) in calls) {
            val method = target.name.substringBefore('$')
            val type = target.owner.removePrefix(api)
            if (featurePackages.any { target.owner.startsWith(it) } ||
                type == "V7CapabilityExecutor" ||
                (type in setOf("V7RunStep", "V7ResolvedStep") && method in setOf("<init>", "copy")) ||
                (type == "V7ProgramManifest" && method == "<init>") ||
                (type.startsWith("V7ProgramParser") && method.startsWith("parse")) ||
                (target.owner in setOf(governed, "dev/epiphy/api/bus/ControlBusSpi") && method in forwarding.values.flatten())) {
                problems.add("Bus originates work: $from -> $target")
            }
            if (type != "V7ProgramRuntime" || method !in forwarding) continue
            val seen = mutableSetOf<Call>()
            val queue = ArrayDeque<Call>()
            queue.add(from)
            var entryFound = false
            while (queue.isNotEmpty()) {
                val caller = queue.removeFirst()
                if (!seen.add(caller)) continue
                if (caller in internal) {
                    val parents = callers[caller].orEmpty()
                    if (parents.isEmpty()) problems.add("Unattributed dispatch from $caller")
                    queue.addAll(parents)
                } else if (caller.owner == governed && caller.name in forwarding.getValue(method)) {
                    entryFound = true
                } else problems.add("Unauthorized dispatch path: $caller -> $from -> $target")
            }
            if (!entryFound) problems.add("No forwarding entry for $from")
        }
        return problems
    }

    @Test
    fun `each origin rule rejects an independent mutation while forwarding remains legal`() {
        val forward = Call(governed, "triggerV7Runtime")
        val helper = Call(governed, "helper")
        val signal = Call(governed, "emitModuleSignal")
        val sink = Call(api + "V7ProgramRuntime", "triggerRuntimeSteps")
        val valid = listOf(forward to helper, helper to sink)
        assertEquals(emptyList<String>(), violations(valid, setOf(helper)))
        assertTrue(featurePackages.isNotEmpty())
        for (edge in listOf(signal to helper, signal to sink, signal to Call(featurePackages.first() + "Engine", "start"),
            forward to Call(api + "V7RunStep", "copy"),
            signal to Call(api + "V7CapabilityExecutor", "applyStatic"), signal to forward)) {
            assertTrue(violations(valid + edge, setOf(helper)).isNotEmpty(), "Missed $edge")
        }
    }

    @Test
    fun `bus does not originate feature work through generic dispatch`() {
        val calls = mutableListOf<Pair<Call, Call>>()
        val internal = mutableSetOf<Call>()
        for (dir in System.getProperty("epiphy.busClassesDirs").split(File.pathSeparator).filter { it.isNotBlank() }) {
            for (file in File(dir).walkTopDown().filter { it.extension == "class" }) {
                val reader = ClassReader(file.readBytes())
                reader.accept(object : ClassVisitor(Opcodes.ASM9) {
                    override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?,
                                             exceptions: Array<out String>?): MethodVisitor {
                        val from = Call(reader.className, name, descriptor)
                        if (access and Opcodes.ACC_PRIVATE != 0) internal.add(from)
                        return object : MethodVisitor(Opcodes.ASM9) {
                            override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                                calls.add(from to Call(owner, name, descriptor))
                            }
                            override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                                if (featurePackages.any { owner.startsWith(it) }) calls.add(from to Call(owner, name, descriptor))
                            }
                            override fun visitInvokeDynamicInsn(name: String, descriptor: String, handle: Handle, vararg args: Any) {
                                for (ref in args.filterIsInstance<Handle>()) calls.add(from to Call(ref.owner, ref.name, ref.desc))
                            }
                        }
                    }
                }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            }
        }
        for (name in forwarding.keys) {
            assertTrue(calls.any { it.second.owner == api + "V7ProgramRuntime" && it.second.name == name },
                "Expected governed forwarding for $name")
        }
        assertEquals(emptyList<String>(), violations(calls, internal))
    }
}
