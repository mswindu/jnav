package dev.jnav.bytecode;

import dev.jnav.util.Text;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What the constants of an enum are created with, read from the static initializer: {@code FAIL_ON_NULL(true)}. Needs no
 * sources. Compilers write one {@code new} per constant, with its name, its ordinal and then the arguments.
 */
final class EnumArguments {
    /** The constructor's parameters of the compiler: name and ordinal. */
    private static final int NAME_AND_ORDINAL = 2;

    /**
     * @param constructor descriptor of the constructor
     * @param arguments   as in Java; null if one of them is no literal
     */
    record Creation(String constructor, List<String> arguments) {}

    private EnumArguments() {}

    /** By the name of the constant; one that is created in another way, or without arguments, is absent. */
    static Map<String, Creation> of(ClassNode enumClass) {
        Map<String, Creation> out = new HashMap<>();
        for (MethodNode m : enumClass.methods) {
            if (m.name.equals("<clinit>")) read(m, enumClass.name, out);
        }
        return out;
    }

    private static void read(MethodNode initializer, String enumName, Map<String, Creation> out) {
        List<Object> pushed = new ArrayList<>(); // since the last "new" of a constant
        boolean literals = false;
        Creation created = null;
        for (AbstractInsnNode i : initializer.instructions) {
            if (i.getOpcode() < 0 || i.getOpcode() == Opcodes.DUP) continue; // labels and line numbers
            if (i instanceof TypeInsnNode n && n.getOpcode() == Opcodes.NEW && isConstantClass(n.desc, enumName)) {
                pushed.clear();
                literals = true;
                created = null;
            } else if (isLiteral(i)) {
                pushed.add(literal(i));
            } else if (i instanceof MethodInsnNode c && c.name.equals("<init>") && isConstantClass(c.owner, enumName)) {
                created = creation(c.desc, literals ? pushed : null);
                literals = false; // it may have been an argument of the constant: an object of a nested class
            } else if (i instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTSTATIC && f.owner.equals(enumName)) {
                if (created != null) out.put(f.name, created);
                created = null;
            } else {
                literals = false;
            }
        }
    }

    /** The enum, or the class of a constant with a body. */
    private static boolean isConstantClass(String name, String enumName) {
        return name.equals(enumName) || name.startsWith(enumName + "$");
    }

    private static Creation creation(String constructor, List<Object> pushed) {
        Type[] types = Type.getArgumentTypes(constructor);
        if (types.length <= NAME_AND_ORDINAL) return null;
        // Kotlin's constructor with default values: a mask and a marker follow, and a 0 may stand for any default
        boolean defaults = types[types.length - 1].getClassName().equals("kotlin.jvm.internal.DefaultConstructorMarker");
        if (pushed == null || pushed.size() != types.length || defaults) return new Creation(constructor, null);
        List<String> arguments = new ArrayList<>();
        for (int i = NAME_AND_ORDINAL; i < types.length; i++) arguments.add(inJava(pushed.get(i), types[i]));
        return new Creation(constructor, arguments);
    }

    private static boolean isLiteral(AbstractInsnNode i) {
        int op = i.getOpcode();
        return op >= Opcodes.ACONST_NULL && op <= Opcodes.SIPUSH
                || i instanceof LdcInsnNode l && (l.cst instanceof Number || l.cst instanceof String || l.cst instanceof Type);
    }

    /** Null for {@code null}. */
    private static Object literal(AbstractInsnNode i) {
        if (i instanceof LdcInsnNode l) return l.cst;
        if (i instanceof IntInsnNode n) return n.operand;
        int op = ((InsnNode) i).getOpcode();
        if (op == Opcodes.ACONST_NULL) return null;
        if (op <= Opcodes.ICONST_5) return op - Opcodes.ICONST_0;
        if (op <= Opcodes.LCONST_1) return (long) (op - Opcodes.LCONST_0);
        if (op <= Opcodes.FCONST_2) return (float) (op - Opcodes.FCONST_0);
        return (double) (op - Opcodes.DCONST_0);
    }

    private static String inJava(Object value, Type type) {
        if (value instanceof Integer n && type.getSort() == Type.BOOLEAN) return String.valueOf(n != 0);
        if (value instanceof Integer n && type.getSort() == Type.CHAR) return "'" + escaped(String.valueOf((char) n.intValue()), '\'') + "'";
        if (value instanceof Long n) return n + "L";
        if (value instanceof Float n) return n + "f";
        if (value instanceof String s) return '"' + escaped(s, '"') + '"';
        if (value instanceof Type t) return Text.lastSegment(t.getClassName()) + ".class";
        return String.valueOf(value);
    }

    private static String escaped(String s, char quote) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\\' -> sb.append("\\\\");
                default -> {
                    if (c == quote) sb.append('\\').append(c);
                    else if (Character.isISOControl(c)) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }
}
