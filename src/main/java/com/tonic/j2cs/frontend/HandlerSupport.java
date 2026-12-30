package com.tonic.j2cs.frontend;

import com.tonic.yabr.analysis.ssa.cfg.ExceptionHandler;
import com.tonic.yabr.analysis.ssa.cfg.IRBlock;
import com.tonic.yabr.analysis.ssa.cfg.IRMethod;
import com.tonic.yabr.analysis.ssa.type.IRType;
import com.tonic.yabr.analysis.ssa.type.ReferenceType;
import com.tonic.yabr.analysis.ssa.value.SSAValue;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pre-phi-elimination captures that exception emission depends on. Handler values shared by
 * several table entries with different catch types are widened to Throwable for slot typing.
 */
public final class HandlerSupport {

    public record Captures(
            Set<IRBlock> originalBlocks,
            Map<SSAValue, IRType> typeOverrides) {

    }

    private HandlerSupport() {
    }

    public static Captures capture(IRMethod ir) {
        Set<IRBlock> originalBlocks = new LinkedHashSet<>(ir.getBlocks());
        return new Captures(originalBlocks, multiCatchOverrides(ir));
    }

    private static Map<SSAValue, IRType> multiCatchOverrides(IRMethod ir) {
        Map<IRBlock, Set<String>> catchTypesByBlock = new HashMap<>();
        for (ExceptionHandler handler : ir.getExceptionHandlers()) {
            IRBlock block = handler.getHandlerBlock();
            if (block == null) {
                continue;
            }
            String key = handler.getCatchType() == null
                    ? "<any>"
                    : handler.getCatchType().getInternalName();
            catchTypesByBlock.computeIfAbsent(block, b -> new LinkedHashSet<>()).add(key);
        }
        Map<SSAValue, IRType> overrides = new LinkedHashMap<>();
        for (Map.Entry<IRBlock, Set<String>> entry : catchTypesByBlock.entrySet()) {
            if (entry.getValue().size() > 1) {
                SSAValue value = ir.getHandlerExceptionValue(entry.getKey());
                if (value != null) {
                    overrides.put(value, new ReferenceType("java/lang/Throwable"));
                }
            }
        }
        return overrides;
    }

    public static List<IRBlock> buildBlockOrder(IRMethod ir) {
        LinkedHashSet<IRBlock> order = new LinkedHashSet<>(ir.getReversePostOrder());
        for (ExceptionHandler handler : ir.getExceptionHandlers()) {
            IRBlock handlerBlock = handler.getHandlerBlock();
            if (handlerBlock != null && !order.contains(handlerBlock)) {
                appendReversePostOrderFrom(handlerBlock, order);
            }
        }
        return List.copyOf(order);
    }

    private static void appendReversePostOrderFrom(IRBlock root, LinkedHashSet<IRBlock> order) {
        List<IRBlock> postOrder = new ArrayList<>();
        Set<IRBlock> visited = new LinkedHashSet<>(order);
        depthFirst(root, visited, postOrder);
        for (int i = postOrder.size() - 1; i >= 0; i--) {
            order.add(postOrder.get(i));
        }
    }

    private static void depthFirst(IRBlock block, Set<IRBlock> visited, List<IRBlock> postOrder) {
        if (!visited.add(block)) {
            return;
        }
        for (IRBlock successor : block.getSuccessors()) {
            depthFirst(successor, visited, postOrder);
        }
        postOrder.add(Objects.requireNonNull(block));
    }
}
