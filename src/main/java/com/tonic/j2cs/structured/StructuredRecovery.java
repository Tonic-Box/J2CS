package com.tonic.j2cs.structured;

import com.tonic.yabr.analysis.source.ast.stmt.BlockStmt;
import com.tonic.yabr.analysis.source.ast.stmt.IRRegionStmt;
import com.tonic.yabr.analysis.source.ast.stmt.LabeledStmt;
import com.tonic.yabr.analysis.source.recovery.EnumSwitchMapRegistry;
import com.tonic.yabr.analysis.source.decompile.BodyNormalizer;
import com.tonic.yabr.analysis.source.decompile.DecompilerConfig;
import com.tonic.yabr.analysis.source.recovery.MethodRecoverer;
import com.tonic.yabr.analysis.source.recovery.RecoveryLifter;
import com.tonic.yabr.analysis.ssa.cfg.IRBlock;
import com.tonic.yabr.analysis.ssa.cfg.IRMethod;
import com.tonic.yabr.analysis.ssa.ir.IRInstruction;
import com.tonic.yabr.analysis.ssa.ir.InvokeInstruction;
import com.tonic.yabr.analysis.ssa.ir.InvokeType;
import com.tonic.yabr.analysis.ssa.transform.ControlFlowReducibility;
import com.tonic.yabr.analysis.ssa.transform.DuplicateBlockMerging;
import com.tonic.yabr.analysis.ssa.value.Constant;
import com.tonic.yabr.analysis.ssa.value.MethodHandleConstant;
import com.tonic.yabr.analysis.ssa.value.SSAValue;
import com.tonic.yabr.parser.ClassFile;
import com.tonic.yabr.parser.MethodEntry;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Recovers a structured AST body for one method via YABR's decompiler recovery: the recovery
 * lift, the recoverer, then the
 * normalization chain. Empty when recovery fails or degrades (irreducible region, dispatch
 * loop) — the caller falls back to the goto emitter.
 */
final class StructuredRecovery {

    /**
     * A recovered body plus what lambda emission needs: the recoverer (its naming maps SSA
     * values to recovered variable names) and the method's lambda indy sites keyed by impl
     * method name+descriptor plus the functional interface — the same pair a recovered
     * LambdaExpr/MethodRefExpr carries (the interface disambiguates e.g. a bound and an
     * unbound reference to one method). A key shared by two sites maps to null (ambiguous;
     * the method degrades if it needs it).
     */
    record Recovered(BlockStmt body, IRMethod ir, MethodRecoverer recoverer,
                     Map<String, InvokeInstruction> indySites) {
    }

    private final EnumSwitchMapRegistry enumSwitchMaps;

    StructuredRecovery(EnumSwitchMapRegistry enumSwitchMaps) {
        this.enumSwitchMaps = enumSwitchMaps;
    }

    static String siteKey(String implMethodKey, String ifaceInternal) {
        return implMethodKey + "|" + ifaceInternal;
    }

    Optional<Recovered> recover(ClassFile classFile, MethodEntry method) {
        if (method.getCodeAttribute() == null) {
            return Optional.empty();
        }
        try {
            IRMethod ir = new RecoveryLifter(classFile.getConstPool()).lift(method);
            if (method.getName().equals("<init>") || method.getName().equals("<clinit>")) {
                new ControlFlowReducibility().run(ir);
                new DuplicateBlockMerging().run(ir);
            }
            Map<String, InvokeInstruction> indySites = collectLambdaSites(ir);
            MethodRecoverer recoverer = new MethodRecoverer(ir, method);
            recoverer.setEnumSwitchMaps(enumSwitchMaps);
            BlockStmt body = recoverer.recover();
            Set<String> parameterNames = new HashSet<>();
            for (SSAValue parameter : ir.getParameters()) {
                parameterNames.add(recoverer.getRecoveryContext().getVariableName(parameter));
            }
            new BodyNormalizer(classFile, DecompilerConfig.defaults())
                    .normalize(body, recoverer, method, parameterNames, Map.of());
            if (!body.findAll(IRRegionStmt.class).isEmpty() || hasDispatchLoop(body)) {
                return Optional.empty();
            }
            return Optional.of(new Recovered(body, ir, recoverer, indySites));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static Map<String, InvokeInstruction> collectLambdaSites(IRMethod ir) {
        Map<String, InvokeInstruction> sites = new HashMap<>();
        for (IRBlock block : ir.getBlocks()) {
            for (IRInstruction instr : block.getInstructions()) {
                if (!(instr instanceof InvokeInstruction invoke)
                        || invoke.getInvokeType() != InvokeType.DYNAMIC
                        || invoke.getBootstrapInfo() == null
                        || !invoke.getBootstrapInfo().isLambdaMetafactory()) {
                    continue;
                }
                List<Constant> args = invoke.getBootstrapInfo().getBootstrapArguments();
                if (args.size() < 2 || !(args.get(1) instanceof MethodHandleConstant impl)) {
                    continue;
                }
                String iface = com.tonic.j2cs.types.TypeMapper.unwrapReference(
                        com.tonic.j2cs.types.TypeMapper.returnDescriptor(invoke.getDescriptor()));
                String key = siteKey(impl.getName() + impl.getDescriptor(), iface);
                sites.put(key, sites.containsKey(key) ? null : invoke);
            }
        }
        return sites;
    }

    private static boolean hasDispatchLoop(BlockStmt body) {
        return body.findAll(LabeledStmt.class).stream()
                .anyMatch(l -> "$dispatch$".equals(l.getLabel()));
    }
}
