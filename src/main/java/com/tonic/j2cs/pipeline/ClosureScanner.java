package com.tonic.j2cs.pipeline;

import com.tonic.yabr.analysis.ssa.cfg.IRBlock;
import com.tonic.yabr.analysis.ssa.ir.IRInstruction;
import com.tonic.yabr.analysis.ssa.ir.InvokeInstruction;
import com.tonic.yabr.analysis.ssa.ir.InvokeType;
import com.tonic.yabr.analysis.ssa.ir.NewArrayInstruction;
import com.tonic.yabr.analysis.ssa.ir.TypeCheckInstruction;
import com.tonic.yabr.analysis.ssa.value.Constant;
import com.tonic.yabr.analysis.ssa.value.MethodHandleConstant;
import com.tonic.yabr.analysis.ssa.value.MethodTypeConstant;
import com.tonic.j2cs.model.LoweredMethod;
import com.tonic.j2cs.model.MethodPlan;
import com.tonic.j2cs.model.SlotDecl;
import com.tonic.yabr.parser.ClassFile;
import com.tonic.yabr.parser.FieldEntry;
import com.tonic.yabr.parser.MethodEntry;
import java.util.Map;
import java.util.Set;

/**
 * Collects every class internal name a generated class will reference: field and method
 * descriptors (signatures are emitted even for unsupported bodies), slot types, cast targets,
 * and array element types of supported bodies. Types that resolve neither to the input nor to
 * the shim become empty stubs so the solution always compiles.
 */
public final class ClosureScanner {

    private ClosureScanner() {
    }

    public static void collectReferencedTypes(ClassFile classFile,
                                              Map<MethodEntry, MethodPlan> plans,
                                              Set<String> out) {
        if (classFile.getSuperClassName() != null) {
            out.add(classFile.getSuperClassName());
        }
        out.addAll(classFile.getInterfaceNames());
        for (FieldEntry field : classFile.getFields()) {
            collectFromDescriptor(field.getDesc(), out);
        }
        for (MethodEntry method : classFile.getMethods()) {
            collectFromDescriptor(method.getDesc(), out);
            MethodPlan plan = plans.get(method);
            if (plan instanceof MethodPlan.Supported supported) {
                collectFromBody(supported.method(), out);
            }
        }
    }

    private static void collectFromBody(LoweredMethod lowered, Set<String> out) {
        for (SlotDecl slot : lowered.slots()) {
            collectFromDescriptor(slot.computeType().getDescriptor(), out);
        }
        for (com.tonic.yabr.analysis.ssa.cfg.ExceptionHandler handler : lowered.ir().getExceptionHandlers()) {
            if (handler.getCatchType() != null) {
                out.add(handler.getCatchType().getInternalName());
            }
        }
        for (IRBlock block : lowered.ir().getBlocks()) {
            for (IRInstruction instr : block.getInstructions()) {
                if (instr instanceof TypeCheckInstruction typeCheck) {
                    collectFromDescriptor(typeCheck.getTargetType().getDescriptor(), out);
                } else if (instr instanceof NewArrayInstruction newArray) {
                    collectFromDescriptor(newArray.getElementType().getDescriptor(), out);
                } else if (instr instanceof InvokeInstruction invoke
                        && invoke.getInvokeType() == InvokeType.DYNAMIC
                        && invoke.getBootstrapInfo() != null
                        && invoke.getBootstrapInfo().isLambdaMetafactory()) {
                    collectFromDescriptor(invoke.getDescriptor(), out);
                    for (Constant arg : invoke.getBootstrapInfo().getBootstrapArguments()) {
                        if (arg instanceof MethodTypeConstant mt) {
                            collectFromDescriptor(mt.getDescriptor(), out);
                        } else if (arg instanceof MethodHandleConstant mh) {
                            out.add(mh.getOwner());
                            collectFromDescriptor(mh.getDescriptor(), out);
                        }
                    }
                }
            }
        }
    }

    static void collectFromDescriptor(String descriptor, Set<String> out) {
        int i = 0;
        while ((i = descriptor.indexOf('L', i)) >= 0) {
            int end = descriptor.indexOf(';', i);
            if (end < 0) {
                return;
            }
            out.add(descriptor.substring(i + 1, end));
            i = end + 1;
        }
    }
}
