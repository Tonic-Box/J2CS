package com.tonic.j2cs.frontend;

import com.tonic.yabr.analysis.ssa.analysis.SlotDefinitions;
import com.tonic.yabr.analysis.ssa.cfg.ExceptionHandler;
import com.tonic.yabr.analysis.ssa.cfg.IRBlock;
import com.tonic.yabr.analysis.ssa.cfg.IRMethod;
import com.tonic.yabr.analysis.ssa.ir.CopyInstruction;
import com.tonic.yabr.analysis.ssa.ir.LoadLocalInstruction;
import com.tonic.yabr.analysis.ssa.ir.PhiInstruction;
import com.tonic.yabr.analysis.ssa.ir.IRInstruction;
import com.tonic.yabr.analysis.ssa.ir.StoreLocalInstruction;
import com.tonic.yabr.analysis.ssa.lower.CopyInfo;
import com.tonic.yabr.analysis.ssa.type.IRType;
import com.tonic.yabr.analysis.ssa.value.SSAValue;
import com.tonic.yabr.analysis.ssa.value.Value;
import com.tonic.j2cs.J2csException;
import com.tonic.j2cs.model.LoweredMethod;
import com.tonic.j2cs.model.SlotDecl;
import com.tonic.j2cs.types.TypeMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Groups SSA values into C# local slots. A phi result and every copy that feeds it share one
 * slot (union-find over the phi-copy mapping written by PhiEliminator), and every other value gets
 * its own slot. The JVM local slot accesses left in the IR get slots of their own after those.
 * Slot ids are dense and assigned in deterministic traversal order over the full block order,
 * which also covers exception-handler subgraphs unreachable by normal edges.
 */
public final class PhiCoalescer {

    private PhiCoalescer() {
    }

    public static LoweredMethod coalesce(IRMethod ir, TypeMapper typeMapper,
                                         HandlerSupport.Captures captures) {
        Map<SSAValue, SSAValue> parent = new HashMap<>();
        for (Map.Entry<SSAValue, List<CopyInfo>> entry : ir.getPhiCopyMapping().entrySet()) {
            for (CopyInfo copy : entry.getValue()) {
                union(parent, entry.getKey(), copy.copyValue());
            }
        }

        List<IRBlock> blockOrder = HandlerSupport.buildBlockOrder(ir);
        Set<SSAValue> members = new LinkedHashSet<>(ir.getParameters());
        for (IRBlock block : blockOrder) {
            for (IRInstruction instr : block.getInstructions()) {
                if (instr.getResult() != null) {
                    members.add(instr.getResult());
                }
            }
        }
        for (Map.Entry<SSAValue, List<CopyInfo>> entry : ir.getPhiCopyMapping().entrySet()) {
            members.add(entry.getKey());
            for (CopyInfo copy : entry.getValue()) {
                members.add(copy.copyValue());
            }
        }
        // A phi the eliminator left in place is stack-resident: it keeps its value on the JVM operand
        // stack instead of taking a copy, so nothing maps it to a slot. C# has no operand stack, so
        // coalesce it with its incomings - each arm's own instruction then writes the shared slot and
        // the merge reads it, which is the destruction the copies would have performed.
        for (IRBlock block : blockOrder) {
            for (PhiInstruction phi : block.getPhiInstructions()) {
                if (phi.getResult() == null) {
                    continue;
                }
                members.add(phi.getResult());
                for (Value incoming : phi.getIncomingValues().values()) {
                    if (incoming instanceof SSAValue incomingValue) {
                        members.add(incomingValue);
                        union(parent, phi.getResult(), incomingValue);
                    }
                }
            }
        }
        for (ExceptionHandler handler : ir.getExceptionHandlers()) {
            SSAValue handlerValue = ir.getHandlerExceptionValue(handler.getHandlerBlock());
            if (handlerValue != null) {
                members.add(handlerValue);
            }
        }

        Map<SSAValue, Integer> slotByRoot = new LinkedHashMap<>();
        Map<SSAValue, Integer> slotOf = new LinkedHashMap<>();
        List<SlotDecl> slots = new ArrayList<>();
        Map<Integer, String> slotTypes = new HashMap<>();
        for (SSAValue value : members) {
            IRType effectiveType = captures.typeOverrides().getOrDefault(value, value.getType());
            if (effectiveType == null) {
                throw new J2csException("value v" + value.getId() + " has no type");
            }
            slotOf.put(value, joinSlot(find(parent, value), effectiveType, "phi group",
                    "v" + value.getId(), slotByRoot, slots, slotTypes, typeMapper));
        }
        // A copy that materializes a type-pun phi lands a primitive value in a separate, specific
        // reference slot (the phi's other arms coalesced to that reference type). Coercing the copy
        // would emit a nonsensical box+cast (e.g. (Vector3f)Float.valueOf(x)). Widen such a target
        // slot to Object so the primitive boxes cleanly and its reference uses narrow with a cast.
        IRType objectType = IRType.fromInternalName("java/lang/Object");
        for (IRBlock block : blockOrder) {
            for (IRInstruction instr : block.getInstructions()) {
                if (!(instr instanceof CopyInstruction copy) || copy.getResult() == null
                        || !(copy.getSource() instanceof SSAValue source)) {
                    continue;
                }
                Integer targetSlot = slotOf.get(copy.getResult());
                Integer sourceSlot = slotOf.get(source);
                if (targetSlot == null || sourceSlot == null || targetSlot.equals(sourceSlot)) {
                    continue;
                }
                IRType targetType = slots.get(targetSlot).computeType();
                IRType sourceType = slots.get(sourceSlot).computeType();
                if (sourceType.isPrimitive()
                        && targetType.isReference() && !targetType.equals(objectType)) {
                    slots.set(targetSlot, new SlotDecl(targetSlot, objectType));
                } else if (sourceType.isPrimitive() && targetType.isPrimitive()) {
                    // A copy lands a primitive value in a slot of a different primitive type — a reused
                    // JVM slot that holds, say, a float on one path and an int on another. When the
                    // source does not implicitly widen to the target (float into int), no cast is
                    // value-preserving, so widen the target to Object: the source boxes cleanly and each
                    // read unboxes to the type it expects (Number.floatValue/intValue), matching the
                    // JVM's path-consistent typing. A widening copy (int into float) compiles as-is.
                    String src = typeMapper.computeType(sourceType).csText();
                    String dst = typeMapper.computeType(targetType).csText();
                    if (!src.equals(dst) && !primitiveWidens(src, dst)) {
                        slots.set(targetSlot, new SlotDecl(targetSlot, objectType));
                    }
                }
            }
        }
        Map<IRInstruction, Integer> localSlotOf = localSlots(ir, blockOrder, typeMapper, slots, slotTypes);
        return new LoweredMethod(ir, slotOf, slots, blockOrder,
                Set.copyOf(captures.originalBlocks().isEmpty()
                        ? new LinkedHashSet<>(ir.getBlocks())
                        : captures.originalBlocks()),
                localSlotOf);
    }

    /**
     * Puts a member of the given type into the slot of its group, creating the slot for the group's
     * first member. A JVM slot reused across a merge can carry values of different but compatible
     * reference types (e.g. an Object arm and a Throwable arm of a phi). C# needs one declared
     * type, so the slot widens to java.lang.Object: every reference value stores into it and use
     * sites narrow with a cast. A primitive on either side is a genuine type pun (int vs long,
     * reference vs primitive) and stays an error.
     */
    private static <K> int joinSlot(K root, IRType type, String group, String member,
                                    Map<K, Integer> slotByRoot, List<SlotDecl> slots,
                                    Map<Integer, String> slotTypes, TypeMapper typeMapper) {
        String csText = typeMapper.computeType(type).csText();
        Integer slot = slotByRoot.get(root);
        if (slot == null) {
            slot = slots.size();
            slotByRoot.put(root, slot);
            slots.add(new SlotDecl(slot, type));
            slotTypes.put(slot, csText);
        } else if (!slotTypes.get(slot).equals(csText)) {
            boolean bothReference = slots.get(slot).computeType().isReference() && type.isReference();
            if (!bothReference) {
                throw new J2csException(group + " type conflict in slot s" + slot + ": "
                        + slotTypes.get(slot) + " vs " + csText + " (" + member + ")");
            }
            IRType objectType = IRType.fromInternalName("java/lang/Object");
            String objectCs = typeMapper.computeType(objectType).csText();
            if (!objectCs.equals(slotTypes.get(slot))) {
                slots.set(slot, new SlotDecl(slot, objectType));
                slotTypes.put(slot, objectCs);
            }
        }
        return slot;
    }

    /**
     * Gives the JVM local slot accesses left in the IR their slots. A read shares one with every
     * store it can observe, so the slot holds what the JVM local held when the read runs.
     */
    private static Map<IRInstruction, Integer> localSlots(IRMethod ir, List<IRBlock> blockOrder,
                                                          TypeMapper typeMapper, List<SlotDecl> slots,
                                                          Map<Integer, String> slotTypes) {
        Map<IRInstruction, IRInstruction> parent = new IdentityHashMap<>();
        Map<IRInstruction, Integer> localIndexOf = new LinkedHashMap<>();
        SlotDefinitions definitions = new SlotDefinitions(ir);
        for (IRBlock block : blockOrder) {
            for (IRInstruction instr : block.getInstructions()) {
                if (instr instanceof StoreLocalInstruction store) {
                    localIndexOf.put(store, store.getLocalIndex());
                } else if (instr instanceof LoadLocalInstruction read) {
                    localIndexOf.put(read, read.getLocalIndex());
                    for (StoreLocalInstruction store : definitions.reaching(read).getStores()) {
                        union(parent, read, store);
                    }
                }
            }
        }
        Map<IRInstruction, Integer> slotByRoot = new IdentityHashMap<>();
        Map<IRInstruction, Integer> localSlotOf = new IdentityHashMap<>();
        for (Map.Entry<IRInstruction, Integer> access : localIndexOf.entrySet()) {
            IRInstruction instr = access.getKey();
            IRType type = instr instanceof StoreLocalInstruction store
                    ? store.getValue().getType()
                    : instr.getResult().getType();
            if (type == null) {
                throw new J2csException("access to local " + access.getValue() + " has no type");
            }
            localSlotOf.put(instr, joinSlot(find(parent, instr), type, "local slot",
                    "local " + access.getValue(), slotByRoot, slots, slotTypes, typeMapper));
        }
        return localSlotOf;
    }

    /**
     * Whether a value of C# primitive {@code from} implicitly converts to {@code to}. Compute-typed
     * slots only ever carry int/long/float/double (byte/short/char fold to int), so this covers the
     * numeric widening conversions among those; any other cross-primitive pairing is a narrowing that
     * has no value-preserving cast.
     */
    private static boolean primitiveWidens(String from, String to) {
        return switch (from) {
            case "int" -> to.equals("long") || to.equals("float") || to.equals("double");
            case "long" -> to.equals("float") || to.equals("double");
            case "float" -> to.equals("double");
            default -> false;
        };
    }

    private static <T> T find(Map<T, T> parent, T value) {
        T root = value;
        while (parent.containsKey(root)) {
            root = parent.get(root);
        }
        T current = value;
        while (parent.containsKey(current)) {
            T next = parent.get(current);
            parent.put(current, root);
            current = next;
        }
        return root;
    }

    private static <T> void union(Map<T, T> parent, T a, T b) {
        T rootA = find(parent, a);
        T rootB = find(parent, b);
        if (!rootA.equals(rootB)) {
            parent.put(rootB, rootA);
        }
    }
}
