package com.tonic.j2cs.emit;

import com.tonic.j2cs.naming.MemberNamer;
import com.tonic.j2cs.naming.NamingContext;
import com.tonic.j2cs.shims.ShimRegistry;
import com.tonic.yabr.parser.MethodEntry;
import com.tonic.yabr.type.AccessFlags;

/**
 * C# modifier prefix for an emitted class method. Readability is a non-goal, so the rule is
 * uniform: every non-private instance method is public virtual, becoming public override when
 * its (name, descriptor) is declared by a closure ancestor class or belongs to the Object trio.
 * Interface implementations stay virtual (C# implicit implementation requires public).
 */
public final class MethodModifiers {

    private MethodModifiers() {
    }

    public static String prefixFor(NamingContext naming, String classInternalName, MethodEntry method) {
        int access = method.getAccess();
        if (AccessFlags.isStatic(access)) {
            return "internal static ";
        }
        if (AccessFlags.isPrivate(access)) {
            return "internal ";
        }
        boolean isAbstract = AccessFlags.isAbstract(access);
        boolean isRoot = classInternalName.equals("java/lang/Object");
        boolean isOverride = !isRoot
                && (MemberNamer.isObjectOverride(method.getName(), method.getDesc())
                || ancestorClassDeclares(naming, classInternalName, method.getName(), method.getDesc())
                || shimSuperDeclares(naming, classInternalName, method.getName(), method.getDesc())
                || naming.ancestorImplementsInterfaceMethod(classInternalName, method.getName(), method.getDesc()));
        if (isOverride) {
            return isAbstract ? "public abstract override " : "public override ";
        }
        String csName = naming.namerOf(classInternalName).methodName(method);
        if (!isRoot && MemberNamer.hidesObjectVirtual(csName, method.getDesc())) {
            return isAbstract ? "public abstract new " : "public new virtual ";
        }
        return isAbstract ? "public abstract " : "public virtual ";
    }

    private static boolean shimSuperDeclares(NamingContext naming, String classInternalName,
                                             String name, String desc) {
        String external = naming.hierarchy().firstExternalSuper(classInternalName);
        if (external == null || !ShimRegistry.isExtendable(external)) {
            return false;
        }
        if (ShimRegistry.EXTENDABLE_VIRTUALS_BY_SUPER
                .getOrDefault(external, java.util.Set.of()).contains(name + desc)) {
            return true;
        }
        return ShimRegistry.EXTENDABLE_VIRTUALS.containsKey(name + desc);
    }

    private static boolean ancestorClassDeclares(NamingContext naming, String classInternalName,
                                                 String name, String desc) {
        for (String ancestor : naming.hierarchy().classAncestors(classInternalName)) {
            MemberNamer namer = naming.namerOf(ancestor);
            if (namer.declaresKey(name, desc)) {
                Integer access = namer.methodAccessOf(name, desc);
                if (access != null && !AccessFlags.isPrivate(access) && !AccessFlags.isStatic(access)) {
                    return true;
                }
            }
        }
        return false;
    }
}
