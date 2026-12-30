package com.tonic.j2cs.structured;

import com.tonic.yabr.analysis.source.ast.expr.BinaryExpr;
import com.tonic.yabr.analysis.source.ast.expr.BinaryOperator;
import com.tonic.yabr.analysis.source.ast.expr.Expression;
import com.tonic.yabr.analysis.source.ast.expr.LiteralExpr;
import com.tonic.yabr.analysis.source.ast.expr.MethodCallExpr;
import com.tonic.yabr.analysis.source.ast.expr.VarRefExpr;
import com.tonic.yabr.analysis.source.ast.stmt.BlockStmt;
import com.tonic.yabr.analysis.source.ast.stmt.CatchClause;
import com.tonic.yabr.analysis.source.ast.stmt.ExprStmt;
import com.tonic.yabr.analysis.source.ast.stmt.IfStmt;
import com.tonic.yabr.analysis.source.ast.stmt.Statement;
import com.tonic.yabr.analysis.source.ast.stmt.ThrowStmt;
import com.tonic.yabr.analysis.source.ast.stmt.TryCatchStmt;
import com.tonic.yabr.analysis.source.ast.stmt.VarDeclStmt;
import com.tonic.yabr.analysis.source.ast.type.PrimitiveSourceType;
import com.tonic.yabr.analysis.source.ast.type.ReferenceSourceType;
import com.tonic.yabr.analysis.source.ast.type.SourceType;
import com.tonic.yabr.analysis.source.ast.type.VoidSourceType;
import com.tonic.j2cs.emit.UnsupportedBodyException;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * Writes a try-with-resources out as the language specification defines it (JLS 14.20.3.1): each resource is
 * closed in a finally block, and an exception of close is added to the one the body threw.
 */
final class ResourceDesugaring {

    private static final SourceType THROWABLE = new ReferenceSourceType("java/lang/Throwable");

    private final UnaryOperator<String> freshNames;

    /** @param freshNames makes an unused variable name of a base name */
    ResourceDesugaring(UnaryOperator<String> freshNames) {
        this.freshNames = freshNames;
    }

    Statement desugar(TryCatchStmt statement) {
        Statement body = statement.getTryBlock();
        List<Statement> resources = statement.getResources();
        for (int i = resources.size() - 1; i >= 0; i--) {
            body = closing(resources.get(i), body);
        }
        return statement.getCatches().isEmpty() && statement.getFinallyBlock() == null ? body
                : new TryCatchStmt(body, statement.getCatches(), statement.getFinallyBlock());
    }

    private Statement closing(Statement resource, Statement body) {
        VarRefExpr held;
        List<Statement> opened;
        if (resource instanceof VarDeclStmt declared) {
            held = new VarRefExpr(declared.getName(), declared.getType());
            opened = List.of(declared);
        } else if (resource instanceof ExprStmt existing) {
            held = new VarRefExpr(freshNames.apply("__r"), existing.getExpression().getType());
            opened = List.of(new VarDeclStmt(held.getType(), held.getName(), existing.getExpression()));
        } else {
            throw new UnsupportedBodyException("structured: resource " + resource.getClass().getSimpleName());
        }
        String primary = freshNames.apply("__primary");
        String thrown = freshNames.apply("__thrown");
        String suppressed = freshNames.apply("__suppressed");
        Statement keep = block(
                new ExprStmt(new BinaryExpr(BinaryOperator.ASSIGN, throwable(primary), throwable(thrown), THROWABLE)),
                new ThrowStmt(throwable(thrown)));
        Statement addSuppressed = block(new ExprStmt(new MethodCallExpr(throwable(primary), "addSuppressed",
                "java/lang/Throwable", List.of(throwable(suppressed)), false, VoidSourceType.INSTANCE)
                .withDescriptor("(Ljava/lang/Throwable;)V")));
        Statement closeQuietly = new TryCatchStmt(block(close(held)),
                List.of(CatchClause.of(THROWABLE, suppressed, addSuppressed)));
        Statement close = new IfStmt(isNotNull(held), block(
                new IfStmt(isNotNull(throwable(primary)), block(closeQuietly), block(close(held)))));
        Statement guarded = new TryCatchStmt(body, List.of(CatchClause.of(THROWABLE, thrown, keep)), block(close));
        BlockStmt whole = new BlockStmt(opened);
        whole.getStatements().add(new VarDeclStmt(THROWABLE, primary, LiteralExpr.ofNull()));
        whole.getStatements().add(guarded);
        return whole;
    }

    private static Statement close(VarRefExpr resource) {
        if (!(resource.getType() instanceof ReferenceSourceType type)) {
            throw new UnsupportedBodyException("structured: resource of type " + resource.getType());
        }
        return new ExprStmt(new MethodCallExpr(new VarRefExpr(resource.getName(), type), "close", type.getInternalName(),
                List.of(), false, VoidSourceType.INSTANCE).withDescriptor("()V"));
    }

    private static VarRefExpr throwable(String name) {
        return new VarRefExpr(name, THROWABLE);
    }

    private static Expression isNotNull(VarRefExpr value) {
        return new BinaryExpr(BinaryOperator.NE, new VarRefExpr(value.getName(), value.getType()), LiteralExpr.ofNull(),
                PrimitiveSourceType.BOOLEAN);
    }

    private static BlockStmt block(Statement... statements) {
        return new BlockStmt(List.of(statements));
    }
}
