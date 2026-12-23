// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy

import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.objectweb.asm.tree.*
import org.objectweb.asm.tree.analysis.*

/** May-reach check restricted to proven this/static receivers. Dynamic dispatch needs behaviour tests. */
internal object ConcurrentMutationGuard {
    private val types = setOf("ConcurrentHashMap", "CopyOnWriteArrayList", "CopyOnWriteArraySet",
        "ConcurrentMap", "ConcurrentSkipListMap", "ConcurrentSkipListSet").map { "java/util/concurrent/$it" }.toSet()
    private val inserts = setOf("put", "putAll", "putIfAbsent", "add", "addAll", "addIfAbsent",
        "addAllAbsent", "compute", "computeIfAbsent", "merge")

    // Keep the original producer through locals, DUP and compiler-inserted casts.
    private class Origins : SourceInterpreter(ASM9) {
        override fun copyOperation(insn: AbstractInsnNode, value: SourceValue): SourceValue =
            if (insn.opcode == ALOAD && value.insns.isEmpty()) super.copyOperation(insn, value) else value

        override fun unaryOperation(insn: AbstractInsnNode, value: SourceValue): SourceValue? =
            if (insn.opcode == CHECKCAST) value else super.unaryOperation(insn, value)
    }

    private class Effect {
        val clears = mutableSetOf<String>()
        val writes = mutableSetOf<String>()
        fun include(other: Effect): Boolean = clears.addAll(other.clears) or writes.addAll(other.writes)
    }

    private class Flow(owner: String, val method: MethodNode) {
        val edges = Array(method.instructions.size()) { mutableSetOf<Int>() }
        val events = mutableMapOf<Int, Effect>()
        val summary = Effect()
        val frames = object : Analyzer<SourceValue>(Origins()) {
            override fun newControlFlowEdge(insnIndex: Int, successorIndex: Int) {
                edges[insnIndex].add(successorIndex)
            }
            override fun newControlFlowExceptionEdge(insnIndex: Int, successorIndex: Int): Boolean {
                edges[insnIndex].add(successorIndex)
                return true
            }
        }.analyze(owner, method)

        fun isThis(value: SourceValue): Boolean {
            val load = value.insns.singleOrNull() as? VarInsnNode ?: return false
            return method.access and ACC_STATIC == 0 && load.opcode == ALOAD && load.`var` == 0
        }

        fun violations(): Set<String> {
            val found = mutableSetOf<String>()
            for (field in summary.clears.intersect(summary.writes)) {
                val seen = BooleanArray(edges.size)
                val pending = ArrayDeque<Int>()
                for ((pc, effect) in events) if (field in effect.clears) pending.addAll(edges[pc])
                while (pending.isNotEmpty()) {
                    val pc = pending.removeFirst()
                    if (seen[pc]) continue
                    seen[pc] = true
                    if (events[pc]?.writes?.contains(field) == true) {
                        found.add(field)
                        break
                    }
                    pending.addAll(edges[pc])
                }
            }
            return found
        }
    }

    fun inspect(cn: ClassNode): List<String> {
        if (cn.fields.isEmpty()) return emptyList()
        val fields = cn.fields.filter { Type.getType(it.desc).internalName in types }.mapTo(mutableSetOf()) { it.name }
        if (fields.isEmpty() && cn.methods.none { m -> m.instructions.any {
                it is TypeInsnNode && it.opcode == NEW && it.desc in types
            } }) return emptyList()
        val candidates = cn.methods.filter { m -> m.instructions.any {
            it is MethodInsnNode && (it.owner == cn.name || it.name == "clear" || it.name in inserts) ||
                it is TypeInsnNode && it.opcode == NEW && it.desc in types
        } }
        if (candidates.none { m -> m.instructions.any { it is MethodInsnNode && it.name == "clear" } }) return emptyList()
        val flows = candidates.associate { it.name + it.desc to Flow(cn.name, it) }
        for (flow in flows.values) {
            for ((pc, op) in flow.method.instructions.withIndex()) {
                if (op !is FieldInsnNode || op.owner != cn.name || (op.opcode != PUTFIELD && op.opcode != PUTSTATIC)) continue
                val frame = flow.frames[pc] ?: continue
                val origin = frame.getStack(frame.stackSize - 1).insns.singleOrNull() as? TypeInsnNode ?: continue
                if (origin.opcode == NEW && origin.desc in types) fields.add(op.name)
            }
        }
        if (fields.isEmpty()) return emptyList()
        for (flow in flows.values) {
            if (flow.method.name.startsWith("<")) continue
            for ((pc, op) in flow.method.instructions.withIndex()) {
                if (op !is MethodInsnNode) continue
                val frame = flow.frames[pc] ?: continue
                val receiver = if (op.opcode == INVOKESTATIC) null else
                    frame.getStack(frame.stackSize - Type.getArgumentTypes(op.desc).size - 1)
                if (op.owner == cn.name && (receiver == null || flow.isThis(receiver))) {
                    flows[op.name + op.desc]?.let { flow.events[pc] = it.summary }
                    continue
                }
                if (op.name != "clear" && op.name !in inserts) continue
                val field = receiver?.insns?.singleOrNull() as? FieldInsnNode ?: continue
                if (field.owner != cn.name || field.name !in fields) continue
                if (field.opcode == GETFIELD) {
                    val from = flow.frames[flow.method.instructions.indexOf(field)] ?: continue
                    if (!flow.isThis(from.getStack(from.stackSize - 1))) continue
                }
                val effect = Effect()
                if (op.name == "clear") effect.clears.add(field.name) else effect.writes.add(field.name)
                flow.events[pc] = effect
            }
        }
        // Shared summaries converge even for recursive helpers.
        do {
            var changed = false
            for (flow in flows.values) for (event in flow.events.values)
                if (flow.summary.include(event)) changed = true
        } while (changed)
        return flows.flatMap { (key, flow) -> flow.violations().map { "${cn.name}.$key clears then refills $it" } }
    }
}
