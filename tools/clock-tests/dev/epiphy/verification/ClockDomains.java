// RAL-1.6 WITH RAL-ECO-MC-1.0
package dev.epiphy.verification;

import java.util.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;

/**
 * Track timestamps across JVM stack copies, control-flow joins and local helper returns.
 * Limitations: opaque external calls and reflective writes need runtime controls.
 */
public final class ClockDomains implements Opcodes {
    private static final int WALL = 1, LOGICAL = 2;
    private static final class Sources extends SourceInterpreter {
        Sources() { super(ASM9); }
        @Override public SourceValue copyOperation(AbstractInsnNode op, SourceValue input) { return input; }
    }

    private static int domain(SourceValue value, Map<AbstractInsnNode,Integer> tags) {
        int result = 0;
        for (var origin : value.insns) result |= tags.getOrDefault(origin, 0);
        return result;
    }

    public static List<String> inspect(Class<?> type) throws Exception {
        var owner = new ClassNode();
        try (var in = type.getResourceAsStream("/" + Type.getInternalName(type) + ".class")) {
            new ClassReader(Objects.requireNonNull(in)).accept(owner, ClassReader.SKIP_DEBUG);
        }
        Map<MethodNode, Frame<SourceValue>[]> frames = new LinkedHashMap<>();
        for (var method : owner.methods)
            frames.put(method, new Analyzer<>(new Sources()).analyze(owner.name, method));
        var tags = new IdentityHashMap<AbstractInsnNode,Integer>();
        var summaries = new HashMap<String,Integer>();
        var errors = new LinkedHashSet<String>();
        boolean changed;
        do {
            changed = false;
            for (var method : owner.methods) {
                var states = frames.get(method);
                for (int i = 0; i < states.length; i++) {
                    var frame = states[i];
                    if (frame == null) continue;
                    var insn = method.instructions.get(i);
                    int op = insn.getOpcode(), n = frame.getStackSize(), tag = 0;
                    if (insn instanceof MethodInsnNode m) {
                        if (m.owner.equals("java/lang/System") && m.name.equals("nanoTime")) tag = WALL;
                        if (m.owner.equals("dev/epiphy/core/time/AnimationTimeline") && m.name.equals("map")) tag = LOGICAL;
                        if (m.owner.equals("dev/epiphy/core/time/ManagedClientDirectWindow")
                                && (m.name.equals("readMonotonicNowNano") || m.name.equals("readMonotonicNowMs"))) tag = LOGICAL;
                        if (m.owner.equals(owner.name)) tag = summaries.getOrDefault(m.name + m.desc, 0);
                    } else if (insn instanceof FieldInsnNode field && field.owner.equals(owner.name)
                            && (field.desc.equals("J") || field.desc.equals("D"))) {
                        var key = field.name + ":" + field.desc;
                        int previous = summaries.getOrDefault(key, 0);
                        if (op == GETFIELD || op == GETSTATIC) tag = previous;
                        else if (!method.name.equals("<clinit>") && !method.name.equals("<init>")) {
                            int combined = previous | domain(frame.getStack(n-1), tags);
                            if (combined != previous) {
                                summaries.put(key, combined);
                                changed = true;
                            }
                        }
                    } else if (op == LRETURN || op == DRETURN) {
                        int result = domain(frame.getStack(n-1), tags);
                        var key = method.name + method.desc;
                        int previous = summaries.getOrDefault(key, 0);
                        if ((previous | result) != previous) {
                            summaries.put(key, previous | result);
                            changed = true;
                        }
                    } else if (op == LSUB || op == DSUB || op == LADD || op == DADD ||
                               op == LDIV || op == DDIV || op == LMUL || op == DMUL) {
                        int a = domain(frame.getStack(n-2), tags), b = domain(frame.getStack(n-1), tags);
                        if ((op == LSUB || op == DSUB) && a != 0 && b != 0 && (a | b) == (LOGICAL | WALL))
                            errors.add(method.name + method.desc + " mixes logical and physical clocks");
                        tag = a | b;
                    } else if (op == L2D || op == D2L) tag = domain(frame.getStack(n-1), tags);
                    if (tag != 0 && tags.getOrDefault(insn, 0) != tag) {
                        tags.put(insn, tag);
                        changed = true;
                    }
                }
            }
        } while (changed);
        if (!tags.containsValue(LOGICAL)) throw new AssertionError("No logical clock source in " + owner.name);
        return List.copyOf(errors);
    }
}
